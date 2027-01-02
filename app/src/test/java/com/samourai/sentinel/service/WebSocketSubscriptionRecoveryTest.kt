package com.samourai.sentinel.service

import android.app.Application
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.WebSocketListener
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** #917: subscriptions respect the Dojo duplicate window, and server closes are answered. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebSocketSubscriptionRecoveryTest {

    // Controller whose catch-up timing is controlled separately from subscriptions.
    private val scope = CoroutineScope(Dispatchers.Default)
    private val refreshCount = AtomicInteger(0)
    private val controllerClock = AtomicLong(0)
    private lateinit var controller: DojoLiveUpdatesController
    private lateinit var handler: WebSocketHandler
    private lateinit var prefs: PrefsUtil
    private lateinit var socket: WebSocket
    private val endpoint = "https://dojo.example/v2"

    @Volatile private var onCause: (() -> Unit)? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        DojoUtility.skipAsyncPayloadRead = true
        controller = DojoLiveUpdatesController(
            scope = scope,
            refreshWatched = { refreshCount.incrementAndGet(); true },
            coalesceMs = 1L,
            nowMs = { controllerClock.get() },
            syncRoundInFlight = { false },
            causeNow = {
                onCause?.invoke()
                LiveUpdatesCause.DOJO
            },
        )
        val repo = CollectionRepository()
        @Suppress("UNCHECKED_CAST")
        val stored = CollectionRepository::class.java.getDeclaredField("pubKeyCollections")
            .apply { isAccessible = true }
            .get(repo) as ArrayList<PubKeyCollection>
        stored.add(
            PubKeyCollection(
                id = "watched",
                pubs = arrayListOf(PubKeyModel(pubKey = "test-pub", label = "Test", type = null)),
            ),
        )
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { repo }
                    single { controller }
                },
            )
        }
        setTor(false)
        prefs = GlobalContext.get().get()
        prefs.clearAll()
        prefs.enableTor = false
        setPairingOff()
        prefs.apiEndPoint = endpoint
        handler = WebSocketHandler()
        timing = FakeTiming()
        handler.subscriptionTiming = timing
        socket = FakeSocket().ws
        set("socket", socket)
    }

    private val collections: ArrayList<PubKeyCollection>
        get() {
            val repo: CollectionRepository = GlobalContext.get().get()
            @Suppress("UNCHECKED_CAST")
            return CollectionRepository::class.java.getDeclaredField("pubKeyCollections")
                .apply { isAccessible = true }
                .get(repo) as ArrayList<PubKeyCollection>
        }

    private class Wait(val ms: Long) {
        val release = CompletableDeferred<Unit>()
    }

    private class FakeTiming : DojoSubscriptionTiming() {
        @Volatile var now = 1_000L
        val waits = LinkedBlockingQueue<Wait>()
        override fun nowMs(): Long = now
        override suspend fun waitMs(ms: Long) {
            val wait = Wait(ms)
            waits.put(wait)
            wait.release.await()
        }

        fun nextWait(): Wait = checkNotNull(waits.poll(5, TimeUnit.SECONDS)) { "No subscription wait scheduled" }

        fun finish(wait: Wait) {
            now += wait.ms
            wait.release.complete(Unit)
        }
    }

    private inner class FakeSocket(val url: String = endpoint) {
        val frames = CopyOnWriteArrayList<JSONObject>()
        val closes = CopyOnWriteArrayList<Int>()
        var onSend: (String) -> Unit = {}
        val ws: WebSocket = run {
            val request = Request.Builder().url(url).build()
            Proxy.newProxyInstance(
                WebSocket::class.java.classLoader,
                arrayOf(WebSocket::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "request" -> request
                    "queueSize" -> 0L
                    "send" -> {
                        val frame = JSONObject(args[0] as String)
                        frames.add(frame)
                        onSend(frame.optString("op"))
                        true
                    }
                    "close" -> {
                        closes.add(args[0] as Int)
                        true
                    }
                    "cancel" -> null
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "FakeWebSocket"
                    else -> null
                }
            } as WebSocket
        }

        fun keys(): List<String> = frames.filter { it.optString("op") == "addr_sub" }.map { it.getString("addr") }
        fun ops(): List<String> = frames.map { it.optString("op") }
    }

    private lateinit var timing: FakeTiming

    @After
    fun tearDown() {
        handler.dispose()
        controller.stop()
        scope.cancel()
        prefs.clearAll()
        stopKoin()
    }

    @Test
    fun duplicateKeysAcrossCollectionsAreSubscribedOnce() {
        collections.add(collection("second", "test-pub", "other-pub", ""))
        collections.add(collection("third", "other-pub", "test-pub"))

        val first = open(FakeSocket())

        assertEquals(listOf("blocks_sub", "addr_sub", "addr_sub"), first.ops())
        assertEquals(listOf("test-pub", "other-pub"), first.keys())
        handler.refreshSubscription()
        assertEquals(listOf("test-pub", "other-pub"), first.keys())
        assertTrue(timing.waits.isEmpty())
    }

    @Test
    fun reconnectWithin60SecondsWaitsToResubscribeWhileCatchUpRuns() {
        val first = open(FakeSocket())
        await { refreshCount.get() == 1 }
        assertEquals(listOf("test-pub"), first.keys())

        handler.onClosing(first.ws, 1008, "policy")
        controllerClock.addAndGet(60_000L)
        timing.now += 10_000L
        val second = open(FakeSocket())

        assertEquals(listOf("blocks_sub"), second.ops())
        val wait = timing.nextWait()
        assertEquals(52_000L, wait.ms)
        await { refreshCount.get() == 2 }
        assertTrue(second.keys().isEmpty())
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)

        // Just before the 60-second window ends, the key is still not sent.
        timing.now = 1_000L + 59_999L
        wait.release.complete(Unit)
        val remaining = timing.nextWait()
        assertEquals(2_001L, remaining.ms)
        assertTrue(second.keys().isEmpty())

        // After 60 seconds, the safety margin still remains.
        timing.now = 1_000L + 60_000L
        remaining.release.complete(Unit)
        val margin = timing.nextWait()
        assertEquals(2_000L, margin.ms)
        assertTrue(second.keys().isEmpty())

        controllerClock.addAndGet(60_000L)
        timing.finish(margin)
        await { second.keys().isNotEmpty() }
        assertEquals(listOf("test-pub"), second.keys())
        await { controller.state.value.phase == LiveUpdatesPhase.LIVE }
        await { refreshCount.get() == 3 }
    }

    @Test
    fun torAndAuthenticationResetsKeepTheRecordOfSentSubscriptions() {
        for (reason in listOf("tor-ready", "jwt-refresh")) {
            handler.dispose()
            timing.waits.clear()
            handler = WebSocketHandler()
            handler.subscriptionTiming = timing
            val first = open(FakeSocket())
            assertEquals(listOf("test-pub"), first.keys())

            // Keep the reset from opening a real network connection.
            prefs.apiEndPoint = null
            val reset = WebSocketHandler::class.java.getDeclaredMethod("resetAndReconnect", String::class.java)
            reset.isAccessible = true
            reset.invoke(handler, reason)
            prefs.apiEndPoint = endpoint

            val second = open(FakeSocket())
            val wait = timing.nextWait()
            assertEquals(DOJO_RESUBSCRIBE_AFTER_MS, wait.ms)
            assertTrue(second.keys().isEmpty())

            // A socket replaced during the wait never sends its pending key.
            handler.onClosing(second.ws, 1000, "again")
            val third = open(FakeSocket())
            val thirdWait = timing.nextWait()
            timing.finish(thirdWait)
            await { third.keys().isNotEmpty() }
            assertTrue(second.keys().isEmpty())
            assertEquals(listOf("test-pub"), third.keys())
        }
    }

    @Test
    fun keyIsSentImmediatelyAfterTheFullWindow() {
        val first = open(FakeSocket())
        handler.onClosing(first.ws, 1000, "")
        timing.now += DOJO_RESUBSCRIBE_AFTER_MS
        collections.add(collection("second", "new-pub"))
        val second = open(FakeSocket())
        assertEquals(listOf("test-pub", "new-pub"), second.keys())
    }

    @Test
    fun newKeysAreSentWhileRecentlySentKeysWait() {
        val first = open(FakeSocket())
        handler.onClosing(first.ws, 1000, "")
        collections.add(collection("second", "new-pub"))
        val second = open(FakeSocket())
        assertEquals(listOf("new-pub"), second.keys())
        timing.finish(timing.nextWait())
        await { second.keys().size == 2 }
        assertEquals(listOf("new-pub", "test-pub"), second.keys())
    }

    @Test
    fun onClosingAnswersTheServerAndMarksTheSocketDisconnectedOnce() {
        val first = open(FakeSocket())
        assertEquals(WebSocketHandler.Status.CONNECTED, get("socketStatus"))

        handler.onClosing(first.ws, 1008, "policy")

        assertEquals(listOf(1000), first.closes.toList())
        assertEquals(WebSocketHandler.Status.DISCONNECTED, get("socketStatus"))
        assertEquals("IDLE", get("socketState").toString())
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
        val reconnect = get("reconnectJob")
        assertNotNull(reconnect)
        assertEquals(1, attempts())
        assertEquals(1, drops(controller))

        handler.onClosed(first.ws, 1008, "policy")
        handler.onFailure(first.ws, IOException("later"), null)
        assertEquals(1, attempts())
        assertEquals(1, drops(controller))
        assertTrue(reconnect === get("reconnectJob"))

        val second = open(FakeSocket())
        // A close from a superseded socket is answered without dropping the new one.
        handler.onClosing(first.ws, 1000, "")
        assertEquals(WebSocketHandler.Status.CONNECTED, get("socketStatus"))
        assertEquals(1, drops(controller))
        handler.onClosing(second.ws, 1008, "policy")
        assertEquals(2, drops(controller))
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    @Test
    fun disposingCancelsAPendingSubscription() {
        val first = open(FakeSocket())
        handler.onClosing(first.ws, 1000, "")
        val second = open(FakeSocket())
        val wait = timing.nextWait()
        val job = get("subscriptionJob") as kotlinx.coroutines.Job

        handler.dispose()
        timing.finish(wait)

        assertTrue(job.isCancelled)
        assertTrue(second.keys().isEmpty())
        assertNull(get("subscriptionJob"))
    }

    @Test
    fun repeated1008ClosesIncreaseBackoffAndDoNotResendSubscriptions() {
        val sent = mutableListOf<String>()
        val phases = mutableListOf<LiveUpdatesPhase>()
        for (i in 1..6) {
            val current = FakeSocket()
            current.onSend = { op ->
                if (op == "addr_sub") handler.onClosing(current.ws, 1008, "policy")
            }
            open(current)
            if (get("socketStatus") == WebSocketHandler.Status.CONNECTED) {
                handler.onClosing(current.ws, 1008, "policy")
            }
            handler.onClosed(current.ws, 1008, "policy")
            sent.addAll(current.keys())
            assertEquals(i, attempts())
            assertEquals(minOf(i, LIVE_UPDATES_DROPS_BEFORE_POLLING), drops(controller))
            phases.add(controller.state.value.phase)
            timing.now += 1_000L
        }
        assertEquals(listOf("test-pub"), sent)
        // Three quick closes do not reach the grace period, so no Checking state yet.
        assertEquals(LiveUpdatesPhase.CONNECTING, phases[2])

        // A connection that stayed subscribed for the stability period clears backoff.
        timing.now += DOJO_RESUBSCRIBE_AFTER_MS
        val stable = open(FakeSocket())
        assertEquals(listOf("test-pub"), stable.keys())
        timing.now += LIVE_UPDATES_STABLE_MS
        handler.onClosing(stable.ws, 1000, "")
        assertEquals(1, attempts())
    }

    @Test
    fun localServerClosingRepeatedlyWith1008SeesGrowingReconnectDelays() {
        val connections = CopyOnWriteArrayList<Long>()
        val serverCloses = LinkedBlockingQueue<Int>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                connections.add(System.nanoTime())
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private var closing = false
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!closing) {
                            closing = true
                            webSocket.close(1008, "policy")
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        serverCloses.offer(code)
                        webSocket.close(1000, null)
                    }
                })
            }
        }
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            set("socket", null)
            prefs.apiEndPoint = server.url("/v2").toString()
            handler.connect("test")
            for (i in 1..3) {
                assertEquals(1000, serverCloses.poll(6, TimeUnit.SECONDS))
            }
            assertEquals(3, connections.size)
            val firstGap = TimeUnit.NANOSECONDS.toMillis(connections[1] - connections[0])
            val secondGap = TimeUnit.NANOSECONDS.toMillis(connections[2] - connections[1])
            assertTrue("first gap " + firstGap, firstGap >= 700L)
            assertTrue("second gap " + secondGap, secondGap >= 1_500L)
            await { drops(controller) == LIVE_UPDATES_DROPS_BEFORE_POLLING }
        } finally {
            handler.dispose()
            server.shutdown()
        }
    }

    private fun collection(id: String, vararg keys: String) = PubKeyCollection(
        id = id,
        pubs = ArrayList(keys.map { PubKeyModel(pubKey = it, label = "Test", type = null) }),
    )

    @Test
    fun switchingDojosSendsImmediatelyAndReturningKeepsTheRemainingWait() {
        val dojoB = "https://other-dojo.example/v2"
        val onA = open(FakeSocket())
        assertEquals(listOf("test-pub"), onA.keys())

        handler.onClosing(onA.ws, 1000, "")
        timing.now += 10_000L
        prefs.apiEndPoint = dojoB
        val onB = open(FakeSocket(dojoB))
        assertEquals(listOf("test-pub"), onB.keys())
        assertTrue(timing.waits.isEmpty())

        // A's own window ends before B's, so returning to A must use A's time.
        handler.onClosing(onB.ws, 1000, "")
        timing.now += 5_000L
        prefs.apiEndPoint = endpoint
        val backOnA = open(FakeSocket())
        assertEquals(listOf("blocks_sub"), backOnA.ops())
        val wait = timing.nextWait()
        assertEquals(47_000L, wait.ms)
        assertTrue(backOnA.keys().isEmpty())

        timing.finish(wait)
        await { backOnA.keys().isNotEmpty() }
        assertEquals(listOf("test-pub"), backOnA.keys())
    }

    @Test
    fun disconnectNotificationFinishesBeforeANewSocketReportsOpen() {
        val first = open(FakeSocket())
        timing.now += DOJO_RESUBSCRIBE_AFTER_MS
        val second = FakeSocket()
        val mutex = get("socketMutex")!!
        val disconnectEntered = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        val openDone = CountDownLatch(1)
        val heldLock = AtomicBoolean(false)
        val failures = CopyOnWriteArrayList<Throwable>()
        val intercept = AtomicBoolean(true)

        val closer = Thread {
            try {
                handler.onClosing(first.ws, 1008, "policy")
            } catch (e: Throwable) {
                failures.add(e)
            }
        }
        val opener = Thread {
            try {
                open(second)
            } catch (e: Throwable) {
                failures.add(e)
            } finally {
                openDone.countDown()
            }
        }
        onCause = {
            if (Thread.currentThread() === closer && intercept.compareAndSet(true, false)) {
                heldLock.set(Thread.holdsLock(mutex))
                disconnectEntered.countDown()
                check(releaseDisconnect.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            closer.start()
            assertTrue(disconnectEntered.await(5, TimeUnit.SECONDS))
            opener.start()

            val finishedWhileDisconnectWasPending = openDone.await(300, TimeUnit.MILLISECONDS)
            assertFalse(finishedWhileDisconnectWasPending)
            assertTrue(heldLock.get())
            releaseDisconnect.countDown()

            closer.join(5_000)
            opener.join(5_000)
            assertFalse(closer.isAlive)
            assertFalse(opener.isAlive)
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(listOf("test-pub"), second.keys())
            assertEquals(WebSocketHandler.Status.CONNECTED, get("socketStatus"))
            assertEquals(LiveUpdatesPhase.LIVE, controller.state.value.phase)

            // A late callback from the old socket does not affect the new one.
            handler.onClosed(first.ws, 1008, "late")
            assertEquals(LiveUpdatesPhase.LIVE, controller.state.value.phase)
            assertEquals(1, drops(controller))
        } finally {
            onCause = null
            releaseDisconnect.countDown()
            closer.join(5_000)
            if (opener.state != Thread.State.NEW) opener.join(5_000)
        }
    }

    private fun open(fake: FakeSocket): FakeSocket {
        synchronized(get("socketMutex")!!) { set("socket", fake.ws) }
        val request = Request.Builder().url(fake.url).build()
        handler.onOpen(
            fake.ws,
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build(),
        )
        return fake
    }

    private fun attempts(): Int {
        val policy = get("reconnectPolicy") as ReconnectPolicy
        return (ReconnectPolicy::class.java.getDeclaredField("attempt")
            .apply { isAccessible = true }.get(policy) as AtomicInteger).get()
    }

    private fun drops(c: DojoLiveUpdatesController): Int {
        val lock = DojoLiveUpdatesController::class.java.getDeclaredField("lock")
            .apply { isAccessible = true }.get(c)!!
        return synchronized(lock) {
            (DojoLiveUpdatesController::class.java.getDeclaredField("recentDrops")
                .apply { isAccessible = true }.get(c) as Collection<*>).size
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > end) throw AssertionError("Timed out waiting for condition")
            Thread.sleep(10)
        }
    }

    private fun set(name: String, value: Any?) {
        WebSocketHandler::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
            .set(handler, value)
    }

    private fun get(name: String): Any? =
        WebSocketHandler::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
            .get(handler)

    private fun setPairingOff() {
        val lazy = SentinelState::class.java.getDeclaredField("dojoUtility\$delegate")
            .apply { isAccessible = true }
            .get(null) as Lazy<*>
        val targets = mutableListOf<DojoUtility>(GlobalContext.get().get())
        if (lazy.isInitialized()) targets.add(lazy.value as DojoUtility)
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload").apply { isAccessible = true }
        targets.forEach { field.set(it, null) }
    }

    private fun setTor(on: Boolean) {
        SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
            .apply { isAccessible = true }
            .get(SentinelTorManager)
            .let {
                @Suppress("UNCHECKED_CAST")
                val live = it as MutableLiveData<TorState>
                live.value = TorState().apply { state = if (on) EnumTorState.ON else EnumTorState.OFF }
            }
    }
}
