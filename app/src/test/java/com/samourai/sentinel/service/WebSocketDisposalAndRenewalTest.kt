package com.samourai.sentinel.service

import android.app.Application
import android.util.Base64
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.Pairing
import com.samourai.sentinel.ui.home.liveUpdatesText
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

/** Disposal stops the websocket, and a rejected sign-in renews through the shared refresh flow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebSocketDisposalAndRenewalTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined).also { it.cancel() }
    private lateinit var controller: DojoLiveUpdatesController
    private lateinit var handler: WebSocketHandler
    private lateinit var prefs: PrefsUtil
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<String>()
    private val serverSockets = CopyOnWriteArrayList<WebSocket>()
    private val refreshStarted = CountDownLatch(1)
    private val releaseRefresh = CountDownLatch(1)

    @Volatile private var holdRefresh = false
    @Volatile private var refreshCode = 200
    @Volatile private var loginCode = 200

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        DojoUtility.skipAsyncPayloadRead = true
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                requests.add(path)
                val body = """{"authorizations":{"access_token":"renewed-access","refresh_token":"renewed-refresh"}}"""
                return when {
                    path.endsWith("/auth/refresh") -> {
                        refreshStarted.countDown()
                        if (holdRefresh) releaseRefresh.await(10, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(refreshCode).setBody(body)
                    }
                    path.endsWith("/auth/login") -> MockResponse().setResponseCode(loginCode).setBody(body)
                    path.endsWith("/inv") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            serverSockets.add(webSocket)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        controller = DojoLiveUpdatesController(
            scope = scope,
            refreshWatched = { true },
            syncRoundInFlight = { false },
            causeNow = { LiveUpdatesCause.DOJO },
        )
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { CollectionRepository() }
                    single { controller }
                },
            )
        }
        setTor(true)

        prefs = GlobalContext.get().get()
        prefs.clearAll()
        prefs.enableTor = false
        prefs.apiEndPoint = server.url("/v2").toString()
        prefs.apiEndPointTor = server.url("/v2").toString()
        prefs.authorization = jwt(System.currentTimeMillis() / 1000 + 3600)
        prefs.refreshToken = "test-refresh"
        setPairing(true)
        handler = WebSocketHandler()
    }

    @After
    fun tearDown() {
        releaseRefresh.countDown()
        handler.dispose()
        setPairing(false)
        setTor(false)
        controller.stop()
        prefs.clearAll()
        stopKoin()
        server.shutdown()
    }

    @Test
    fun disposingDuringRenewalSendsNoRequestAfterwards() {
        holdRefresh = true
        prefs.authorization = jwt(1000)
        val connecting = checkNotNull(handler.connect())
        assertTrue("renewal started", refreshStarted.await(5, TimeUnit.SECONDS))
        val scopeBefore = get("mainJob") as Job

        handler.dispose()
        holdRefresh = false
        releaseRefresh.countDown()
        await { connecting.isCompleted }

        // Longer than the first reconnect delay (about one second).
        Thread.sleep(2_500)
        assertEquals(listOf("/v2/auth/refresh"), requests.toList())
        assertTrue(connecting.isCancelled)
        assertSame(scopeBefore, get("mainJob"))
        assertFalse((get("mainJob") as Job).isActive)
        assertNull(get("reconnectJob"))

        // Automatic retries and resets stay stopped too.
        call("scheduleReconnect")
        handler.connect(reason = "net-available")
        val reset = WebSocketHandler::class.java.getDeclaredMethod("resetAndReconnect", String::class.java)
        reset.isAccessible = true
        reset.invoke(handler, "tor-ready")
        Thread.sleep(1_500)
        assertEquals(listOf("/v2/auth/refresh"), requests.toList())
        assertFalse((get("mainJob") as Job).isActive)

        // An explicit start by the service or Home still works.
        prefs.authorization = jwt(System.currentTimeMillis() / 1000 + 3600)
        handler.connect()
        await { (get("socketStatus") == WebSocketHandler.Status.CONNECTED) }
        assertEquals(listOf("/v2/auth/refresh", "/v2/inv"), requests.toList())
    }

    @Test
    fun rejectedSignInRefreshesBeforeTryingTheApiKey() {
        val current = openSocket()
        handler.onMessage(current, REJECTED)
        await { requests.count { it == "/v2/inv" } == 2 }
        assertEquals(listOf("/v2/inv", "/v2/auth/refresh", "/v2/inv"), requests.toList())
        assertFalse(controller.state.value.authFailed)
        assertEquals("renewed-access", prefs.authorization)
    }

    @Test
    fun rejectedSignInFallsBackToLoginWhenRefreshFails() {
        refreshCode = 401
        val current = openSocket()
        handler.onMessage(current, REJECTED)
        await { requests.count { it == "/v2/inv" } == 2 }
        assertEquals(
            listOf("/v2/inv", "/v2/auth/refresh", "/v2/auth/login", "/v2/inv"),
            requests.toList(),
        )
        assertFalse(controller.state.value.authFailed)
    }

    @Test
    fun failedLoginAfterRejectedSignInShowsTheSignInError() {
        refreshCode = 401
        loginCode = 403
        val current = openSocket()
        handler.onMessage(current, REJECTED)
        handler.onClosed(current, 1008, "rejected")
        await { controller.state.value.authFailed }

        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val shown = liveUpdatesText(ctx, LiveUpdatesState(LiveUpdatesPhase.CHECKING, authFailed = controller.state.value.authFailed))
        assertTrue(shown.detail.contains("could not sign in"))
        // The failed renewal backs off instead of reconnecting at once.
        assertEquals(
            listOf("/v2/inv", "/v2/auth/refresh", "/v2/auth/login"),
            requests.take(3),
        )
        assertFalse((get("jwtReauthPending") as java.util.concurrent.atomic.AtomicBoolean).get())
    }

    @Test
    fun renewalFinishingAfterDisposalDoesNotReconnect() {
        val current = openSocket()
        holdRefresh = true
        handler.onMessage(current, REJECTED)
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        handler.dispose()
        releaseRefresh.countDown()
        await { !(get("jwtReauthPending") as java.util.concurrent.atomic.AtomicBoolean).get() }
        Thread.sleep(1_500)
        assertEquals(listOf("/v2/inv", "/v2/auth/refresh"), requests.toList())
        assertFalse((get("mainJob") as Job).isActive)
    }

    private fun cancelReconnectForTest(): Job? {
        val mutex = checkNotNull(get("socketMutex"))
        return synchronized(mutex) {
            val job = get("reconnectJob") as Job?
            job?.cancel()
            job
        }
    }

    private fun controllerAuthRejected(): Boolean =
        DojoLiveUpdatesController::class.java.getDeclaredField("authRejected")
            .apply { isAccessible = true }
            .getBoolean(controller)

    @Test
    fun duplicateRejectionsAfterFailedRenewalDoNotRenewTheSameSocket() {
        refreshCode = 401
        loginCode = 403
        holdRefresh = true
        val current = openSocket()
        handler.onMessage(current, REJECTED)
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        handler.onMessage(current, REJECTED)
        releaseRefresh.countDown()
        await { get("reconnectJob") != null }
        val reconnect = checkNotNull(cancelReconnectForTest())

        repeat(3) { handler.onMessage(current, REJECTED) }
        assertSame(reconnect, get("reconnectJob"))
        assertFalse(controllerAuthRejected())
        assertSame(current, get("socket"))
        handler.onClosed(current, 1008, "rejected")
        val afterClose = checkNotNull(cancelReconnectForTest())
        repeat(3) { handler.onMessage(current, REJECTED) }

        Thread.sleep(300)
        assertEquals(
            listOf("/v2/inv", "/v2/auth/refresh", "/v2/auth/login"),
            requests.toList(),
        )
        assertSame(afterClose, get("reconnectJob"))
    }

    @Test
    fun rejectionFromClosedSocketDoesNotStartRenewal() {
        val current = openSocket()
        handler.onClosed(current, 1008, "closed")
        val reconnect = checkNotNull(cancelReconnectForTest())

        handler.onMessage(current, REJECTED)

        Thread.sleep(300)
        assertEquals(listOf("/v2/inv"), requests.toList())
        assertSame(reconnect, get("reconnectJob"))
        assertFalse(controllerAuthRejected())

        // A new connection can still renew its own rejected sign-in.
        val next = openSocket()
        handler.onMessage(next, REJECTED)
        await { requests.count { it == "/v2/auth/refresh" } == 1 }
        await { requests.count { it == "/v2/inv" } == 3 }
    }

    @Test
    fun staleRejectionIsIgnoredAndTheNewSocketCanRenew() {
        holdRefresh = true
        val first = openSocket()
        handler.onMessage(first, REJECTED)
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
        // The first rejection still reconnects if Dojo closes during renewal.
        handler.onClosed(first, 1008, "rejected")
        cancelReconnectForTest()
        holdRefresh = false
        releaseRefresh.countDown()
        await {
            requests.count { it == "/v2/inv" } == 2 &&
                get("socket") != null && get("socket") !== first &&
                get("socketStatus") == WebSocketHandler.Status.CONNECTED
        }
        val second = get("socket") as WebSocket
        DojoLiveUpdatesController::class.java.getDeclaredField("authRejected")
            .apply { isAccessible = true }
            .setBoolean(controller, false)

        handler.onMessage(first, REJECTED)
        Thread.sleep(300)
        assertEquals(listOf("/v2/inv", "/v2/auth/refresh", "/v2/inv"), requests.toList())
        assertSame(second, get("socket"))
        assertNull(get("authRejectedSocket"))
        assertFalse(controllerAuthRejected())

        handler.onMessage(second, REJECTED)
        await { requests.count { it == "/v2/auth/refresh" } == 2 }
    }

    private fun setTor(on: Boolean) {
        SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
            .set(SentinelTorManager, if (on) java.net.Proxy.NO_PROXY else null)
        @Suppress("UNCHECKED_CAST")
        val tor = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
            .apply { isAccessible = true }
            .get(SentinelTorManager) as MutableLiveData<TorState>
        tor.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }

    private fun openSocket(): WebSocket {
        handler.connect()
        await { get("socketStatus") == WebSocketHandler.Status.CONNECTED }
        return get("socket") as WebSocket
    }

    private fun jwt(exp: Long): String {
        val enc = { s: String ->
            Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }
        return enc("""{"alg":"HS256"}""") + "." + enc("""{"exp":$exp}""") + ".signature"
    }

    private fun setPairing(on: Boolean) {
        val lazy = SentinelState::class.java.getDeclaredField("dojoUtility\$delegate")
            .apply { isAccessible = true }
            .get(null) as Lazy<*>
        val targets = mutableListOf<DojoUtility>(GlobalContext.get().get())
        if (lazy.isInitialized() && !targets.contains(lazy.value)) targets.add(lazy.value as DojoUtility)
        val payload = DojoUtility::class.java.getDeclaredField("dojoPayload").apply { isAccessible = true }
        val key = DojoUtility::class.java.getDeclaredField("apiKey").apply { isAccessible = true }
        for (target in targets) {
            payload.set(target, if (on) DojoPairing(Pairing(apikey = "test-key")) else null)
            key.set(target, if (on) "test-key" else null)
        }
    }

    private fun get(name: String): Any? =
        WebSocketHandler::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
            .get(handler)

    private fun call(name: String) {
        WebSocketHandler::class.java.getDeclaredMethod(name)
            .apply { isAccessible = true }
            .invoke(handler)
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > end) throw AssertionError("Timed out; requests: " + requests)
            Thread.sleep(10)
        }
    }

    private companion object {
        const val REJECTED = """{"status":"error","error":"Invalid JSON Web Token"}"""
    }
}
