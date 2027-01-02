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

/** #917: websocket opens and disposal reach the live-updates controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebSocketLiveUpdatesWiringTest {

    // Cancelled scope: the controller still publishes state, and no refresh runs.
    private val scope = CoroutineScope(Dispatchers.Unconfined).also { it.cancel() }
    private lateinit var controller: DojoLiveUpdatesController
    private lateinit var handler: WebSocketHandler
    private lateinit var prefs: PrefsUtil
    private var onBlocksSent: () -> Unit = {}
    private lateinit var socket: WebSocket
    private val endpoint = "https://dojo.example/v2"

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        DojoUtility.skipAsyncPayloadRead = true
        controller = DojoLiveUpdatesController(
            scope = scope,
            refreshWatched = { true },
            syncRoundInFlight = { false },
            causeNow = { LiveUpdatesCause.DOJO },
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
        socket = fakeSocket()
        set("socket", socket)
    }

    @After
    fun tearDown() {
        handler.dispose()
        controller.stop()
        prefs.clearAll()
        stopKoin()
    }

    @Test
    fun `disposing a connected socket reports the disconnect`() {
        connect()
        assertEquals(LiveUpdatesPhase.LIVE, controller.state.value.phase)

        handler.dispose()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
        handler.onFailure(socket, IOException("cancelled"), null)
        handler.dispose()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    @Test
    fun `opening the current socket reports it as live`() {
        markReconnecting()
        connect()
        assertEquals(LiveUpdatesPhase.LIVE, controller.state.value.phase)
    }

    @Test
    fun `an address subscription origin mismatch does not report the socket open`() {
        markReconnecting()
        onBlocksSent = {
            prefs.apiEndPoint = "https://other.example/v2"
        }
        // The cancelled socket's terminal callback arrives immediately.
        onCancel = { handler.onFailure(socket, IOException("cancelled"), null) }
        connect()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    @Test
    fun `an address subscription mismatch is not reported open before cancellation arrives`() {
        markReconnecting()
        onBlocksSent = { prefs.apiEndPoint = "https://other.example/v2" }
        connect()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    @Test
    fun `a socket that closed while subscribing is not reported open`() {
        markReconnecting()
        onAddressSent = { handler.onClosed(socket, 1000, "closed") }
        connect()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    @Test
    fun `a socket replaced while subscribing is not reported open`() {
        markReconnecting()
        onAddressSent = { set("socket", fakeSocket()) }
        connect()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    private var onAddressSent: () -> Unit = {}
    private var onCancel: () -> Unit = {}

    private fun markReconnecting() {
        controller.onSocketOpened()
        controller.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, controller.state.value.phase)
    }

    private fun connect() {
        val request = Request.Builder().url(endpoint).build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()
        handler.onOpen(socket, response)
    }

    private fun fakeSocket(): WebSocket {
        val request = Request.Builder().url(endpoint).build()
        return Proxy.newProxyInstance(
            WebSocket::class.java.classLoader,
            arrayOf(WebSocket::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "request" -> request
                "queueSize" -> 0L
                "send" -> {
                    val op = JSONObject(args[0] as String).optString("op")
                    if (op == "blocks_sub") onBlocksSent()
                    if (op == "addr_sub") onAddressSent()
                    true
                }
                "close" -> true
                "cancel" -> {
                    onCancel()
                    null
                }
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakeWebSocket"
                else -> null
            }
        } as WebSocket
    }

    private fun set(name: String, value: Any?) {
        WebSocketHandler::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
            .set(handler, value)
    }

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
