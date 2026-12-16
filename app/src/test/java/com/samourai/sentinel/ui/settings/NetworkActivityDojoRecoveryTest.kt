package com.samourai.sentinel.ui.settings

import android.app.Application
import android.os.Looper
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoRecovery
import com.samourai.sentinel.core.DojoRecoveryGate
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * #819 review: the Network screen's own probe, not a source grep.
 * Time is the main looper, so the 10s, 30s and 45s bounds run without
 * waiting them out on the wall clock. The fees call is a real
 * [FeeRepository.getDynamicFees] against a loopback Dojo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NetworkActivityDojoRecoveryTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var dojo: DojoUtility
    private var controller: ActivityController<NetworkActivity>? = null
    private var savedAdmitted = false
    private val feesHits = AtomicInteger(0)

    @Volatile
    private var feesMode = FeesMode.ERROR

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (path.endsWith("/auth/refresh") || path.endsWith("/auth/login")) {
                    return MockResponse().setResponseCode(200).setBody(
                        """{"authorizations":{"access_token":"t","refresh_token":"r"}}""",
                    )
                }
                if (!path.endsWith("/fees")) return MockResponse().setResponseCode(404)
                feesHits.incrementAndGet()
                return when (feesMode) {
                    FeesMode.ERROR -> MockResponse().setResponseCode(500).setBody("{}")
                    FeesMode.OK -> MockResponse().setResponseCode(200).setBody("""{"2":1,"6":1,"24":1}""")
                    FeesMode.HANG -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }
        }
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        val base = server.url("/").toString().trimEnd('/')
        prefs.apiEndPoint = base
        prefs.apiEndPointTor = base
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
        DojoRecoveryGate.clear()
        setTor(on = false)
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { FeeRepository() }
                    single { ExplorerRepository() }
                },
            )
        }
        dojo = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
        idle()
    }

    @After
    fun tearDown() {
        try {
            controller?.pause()?.stop()?.destroy()
            controller = null
            KeyRegistrationBurst.markFinished()
            setPairing(null)
            DojoReachability.reset()
            DojoRecoveryGate.clear()
            setTor(on = false)
            if (GlobalContext.getOrNull() != null) stopKoin()
            val access = AccessFactory.getInstance(ApplicationProvider.getApplicationContext<Application>())
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        } finally {
            DojoUtility.skipAsyncPayloadRead = false
            // Drop delayed tasks from this activity before the next test,
            // which shares the main looper.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
            server.shutdown()
        }
    }

    @Test(timeout = 30_000)
    fun aStalledFeeReadReplacesAGreenThatPredatesTheProbe() {
        feesMode = FeesMode.HANG
        DojoReachability.recordHttp(200, errorEnvelope = false, now = 10L)
        val older = DojoReachability.current as DojoContact.Reachable
        DojoRecoveryGate.onTorInterrupted()
        val activity = launch(torOn = true)
        awaitFees(1)
        assertTrue(DojoReachability.current === older)

        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()

        val after = DojoReachability.current
        assertTrue("a pre-existing green must not survive the stall: $after", after is DojoContact.Unreachable)
        assertEquals("timeout", (after as DojoContact.Unreachable).transport)
        assertTrue(
            "the stall must not be counted as a successful recovery",
            DojoRecoveryGate.allowsProbe(),
        )
        assertFalse(activity.status().text.toString() == DojoStatusRow.CONNECTED)
    }

    @Test(timeout = 30_000)
    fun aReachableThatArrivesDuringAStalledFeeReadIsKept() {
        feesMode = FeesMode.HANG
        DojoReachability.recordHttp(200, errorEnvelope = false, now = 10L)
        val older = DojoReachability.current as DojoContact.Reachable
        DojoRecoveryGate.onTorInterrupted()
        val activity = launch(torOn = true)
        awaitFees(1)
        assertTrue(DojoReachability.current === older)

        DojoReachability.recordHttp(200, errorEnvelope = false, now = 20L)
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()

        assertEquals(DojoContact.Reachable(20L), DojoReachability.current)
        assertFalse(DojoRecoveryGate.allowsProbe())
        assertEquals(DojoStatusRow.CONNECTED, activity.status().text.toString())
    }

    @Test(timeout = 30_000)
    fun aTorRestartRechecksAHardFailureThenWaitsCapsAndAcceptsATap() {
        feesMode = FeesMode.ERROR
        setPairing(DojoPairing())
        check(observerCount() == 0) { "leaked tor observers ${observerCount()}" }
        val activity = launch(torOn = false)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 5L)
        assertTrue(DojoReachability.current is DojoContact.DojoError)

        SentinelTorManager.publish(EnumTorState.STARTING, 0)
        idle()
        setTor(on = true)
        awaitFees(1)
        awaitText(activity, DojoStatusRow.CHECKING)
        // The first check can open more than one fees read. The waits
        // are measured from whatever that opening burst settled at.
        val opened = feesHits.get()

        advance(9_000L)
        idle()
        assertEquals("the 10s wait has not elapsed", opened, feesHits.get())
        advance(2_000L)
        awaitFees(opened + 1)
        awaitText(activity, DojoStatusRow.CHECKING)
        val afterTen = feesHits.get()

        advance(29_000L)
        idle()
        assertEquals("the 30s wait has not elapsed", afterTen, feesHits.get())
        advance(2_000L)
        awaitFees(afterTen + 1)
        awaitText(activity, DojoStatusRow.DOJO_ERROR)
        assertFalse(DojoRecoveryGate.allowsProbe())
        assertEquals(
            activity.getString(R.string.explorer_status_tap_to_retry),
            activity.detail().text.toString(),
        )

        feesMode = FeesMode.HANG
        val beforeTap = feesHits.get()
        activity.status().performClick()
        idle()
        awaitFees(beforeTap + 1)
        advance(40_000L)
        idle()
        assertEquals(
            "40s is inside the 45s cap, so the row is still checking",
            DojoStatusRow.CHECKING,
            activity.status().text.toString(),
        )
        advance(10_000L)
        idle()
        awaitText(activity, DojoStatusRow.TIMEOUT_LAYER)
        assertTrue(DojoReachability.current is DojoContact.Unreachable)
        assertEquals("timeout", (DojoReachability.current as DojoContact.Unreachable).transport)

        feesMode = FeesMode.OK
        activity.status().performClick()
        idle()
        awaitText(activity, DojoStatusRow.CONNECTED)
        assertTrue(DojoReachability.current is DojoContact.Reachable)
    }

    private fun launch(torOn: Boolean): NetworkActivity {
        setPairing(DojoPairing())
        setTor(on = torOn)
        controller = Robolectric.buildActivity(NetworkActivity::class.java).setup()
        idle()
        return controller!!.get()
    }

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojo, pairing)
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        @Suppress("UNCHECKED_CAST")
        (SentinelTorManager.getTorStateLiveData() as MutableLiveData<TorState>).value =
            TorState().apply {
                state = if (on) EnumTorState.ON else EnumTorState.OFF
                progressIndicator = if (on) 100 else 0
            }
        idle()
    }

    private fun NetworkActivity.status(): TextView = findViewById(R.id.network_dojo_status)

    private fun NetworkActivity.detail(): TextView = findViewById(R.id.network_dojo_detail)

    /**
     * Run tasks that are already due. [ShadowLooper.idle] also runs
     * delayed tasks, which would skip the 10s and 30s waits.
     */
    private fun observerCount(): Int {
        val live = SentinelTorManager.getTorStateLiveData()
        val field = androidx.lifecycle.LiveData::class.java.getDeclaredField("mObservers")
        field.isAccessible = true
        val map = field.get(live) as Iterable<*>
        return map.count()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun awaitFees(atLeast: Int) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            idle()
            if (feesHits.get() >= atLeast) return
            Thread.sleep(20)
        }
        error("wanted $atLeast fee reads, saw ${feesHits.get()}, contact=${DojoReachability.current}")
    }

    private fun awaitText(activity: NetworkActivity, text: String) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            idle()
            if (activity.status().text.toString() == text) return
            Thread.sleep(20)
        }
        error("status stayed '${activity.status().text}', contact=${DojoReachability.current}")
    }

    private enum class FeesMode { ERROR, OK, HANG }
}
