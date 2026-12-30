package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.os.Looper
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.R as AppCompatR
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.FakeAnalysisApp.OTHER_KEY
import com.samourai.sentinel.ui.webview.FakeAnalysisApp.PUBLISHED_KEY
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * #904: "Analyze externally" with and without the site's own Android
 * app. Drives the dialogs the user sees, then checks what left Sentinel:
 * [pages] is what its own view was asked to load, and the started
 * activity is what the other app got.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ShadowWebViewFeatureProxySupported::class],
    instrumentedPackages = ["androidx.webkit"],
)
class ExplorerHandoffTest {

    private val activities = LiveActivities()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val txid = "0123456789abcdef".repeat(4)
    private val page = "https://am-i.exposed/#?tx=$txid"
    private val inApp = "Open in the am-i.exposed app"
    private val inSentinel = "Open in Sentinel"
    private val pages = mutableListOf<String>()

    private lateinit var prefs: PrefsUtil
    private lateinit var activity: ExplorerAdvisoryHostActivity

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        prefs = PrefsUtil(app)
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { ExplorerRepository() }
                }
            )
        }
        requireTor(false)
        setTor(EnumTorState.OFF)
        activity = activities.track(Robolectric.buildActivity(ExplorerAdvisoryHostActivity::class.java)).setup().get()
        idle()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            requireTor(false)
            setTor(EnumTorState.OFF)
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `without the app this is the page and its own warning`() {
        opener().openExternalAnalysis(txid)
        assertPageWarningThenPage()
    }

    @Test
    fun `a disabled app changes nothing`() {
        FakeAnalysisApp.install(PUBLISHED_KEY, enabled = false)
        opener().openExternalAnalysis(txid)
        assertPageWarningThenPage()
    }

    @Test
    fun `the installed app is a choice next to the page`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(" $txid ")
        assertEquals("Analyze externally", title())
        assertEquals(listOf(inApp, inSentinel), choices())
        press(DialogInterface.BUTTON_NEGATIVE)
        assertFalse(dialog().isShowing)
        assertNothingSent()
    }

    @Test
    fun `the app gets only the link and only after its own warning`() {
        // A paired Dojo: none of this may reach the other app.
        prefs.apiEndPoint = "http://synthetic-dojo.onion/v2"
        prefs.dojoExplorerUrl = "http://synthetic-explorer.onion"
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertEquals("Another app", title())
        val warning = warning()
        assertTrue(warning, warning.startsWith("This sends the transaction ID to the am-i.exposed app."))
        assertTrue(warning, warning.contains("uses its own network settings, not Sentinel's"))
        assertTrue(warning, warning.contains("scan history on this device"))
        assertFalse(warning, warning.contains("testnet"))
        assertFalse(warning, warning.contains("%"))
        assertNothingSent()

        press(DialogInterface.BUTTON_POSITIVE)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)
        assertNothingSent()
    }

    @Test
    fun `closing the app's warning sends nothing and remembers nothing`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inApp)
        dontShowAgain()
        press(DialogInterface.BUTTON_NEGATIVE)
        assertNothingSent()

        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertEquals("Another app", title())
        assertNothingSent()
    }

    @Test
    fun `the page keeps its warning when the app is installed`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inSentinel)
        assertPageWarningThenPage()
    }

    @Test
    fun `silencing one warning leaves the other`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inApp)
        dontShowAgain()
        press(DialogInterface.BUTTON_POSITIVE)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)

        // The app's own warning is gone. The choice and the page's warning stay.
        opener().openExternalAnalysis(txid)
        choose(inApp)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)
        opener().openExternalAnalysis(txid)
        choose(inSentinel)
        assertPageWarningThenPage()
    }

    @Test
    fun `silencing the page's warning leaves the app's`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inSentinel)
        dontShowAgain()
        press(DialogInterface.BUTTON_POSITIVE)
        opener().openExternalAnalysis(txid)
        choose(inSentinel)
        assertEquals(listOf(page, page), pages)

        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertEquals("Another app", title())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `a silenced app warning comes back when Sentinel itself would use or need Tor`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        val covers = "Sentinel's Tor connection does not cover this lookup."
        val refuses = "Sentinel would not make this lookup without Tor. The app may still connect without it."

        // Tor off and not required: Sentinel would load directly too.
        val direct = warnThenSilence()
        assertFalse(direct, direct.contains(covers))
        assertFalse(direct, direct.contains(refuses))
        assertTrue(direct, direct.contains("may connect over Tor or directly"))
        assertSilent()

        setTor(EnumTorState.ON)
        val tor = warnThenSilence()
        assertTrue(tor, tor.contains(covers))
        assertSilent()

        // Tor required but off: Sentinel's own view would send nothing.
        requireTor(true)
        setTor(EnumTorState.OFF)
        val blocked = warnThenSilence()
        assertTrue(blocked, blocked.contains(refuses))
        assertSilent()

        // Each of these gives up less than what was accepted.
        setTor(EnumTorState.ON)
        assertSilent()
        requireTor(false)
        setTor(EnumTorState.OFF)
        assertSilent()
    }

    @Test
    fun `Tor still starting says the app may connect without it`() {
        setTor(EnumTorState.STARTING)
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertTrue(warning(), warning().contains("The app may still connect without it."))
        assertNothingSent()
    }

    @Test
    fun `an app signed with another key gets nothing and the page is offered`() {
        FakeAnalysisApp.install(OTHER_KEY)
        opener().openExternalAnalysis(txid)
        assertUnverifiedThenPage()
    }

    @Test
    fun `by default an app without the published certificate gets nothing`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        ExplorerOpener(activity) { url, _ -> pages += url }.openExternalAnalysis(txid)
        assertUnverifiedThenPage()
    }

    @Test
    fun `an app replaced behind the warning gets nothing`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().openExternalAnalysis(txid)
        choose(inApp)
        FakeAnalysisApp.install(OTHER_KEY)
        press(DialogInterface.BUTTON_POSITIVE)
        assertUnverifiedThenPage()
    }

    @Test
    fun `a failed start says so and goes on to the page and its warning`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        val broken = AnalysisApp(
            FakeAnalysisApp.FailingContext(activity, ActivityNotFoundException()),
            FakeAnalysisApp.CERTIFICATES,
        )
        opener(broken).openExternalAnalysis(txid)
        choose(inApp)
        ShadowToast.reset()
        press(DialogInterface.BUTTON_POSITIVE)
        assertEquals(
            "Could not open the am-i.exposed app. Opening in Sentinel instead.",
            ShadowToast.getTextOfLatestToast(),
        )
        assertPageWarningThenPage()
    }

    @Test
    fun `testnet says to match the network, whatever was silenced on mainnet`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        warnThenSilence()
        prefs.testnet = true
        val testnet = warnThenSilence()
        assertTrue(testnet, testnet.contains("This is a testnet transaction"))
        assertTrue(testnet, testnet.contains("The app must be on the same network to find it."))
        assertSilent()
    }

    @Test
    fun `the unbound dialog gives the same choice`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        opener().open(ExplorerBinding.ExplorerPage.TX, txid, offerAnalysis = true)
        assertEquals("No block explorer", title())
        press(DialogInterface.BUTTON_NEUTRAL)
        assertEquals("Analyze externally", title())
        assertEquals(listOf(inApp, inSentinel), choices())
        choose(inApp)
        press(DialogInterface.BUTTON_POSITIVE)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)
        assertNothingSent()
    }

    private fun opener(
        target: AnalysisApp = AnalysisApp(activity, FakeAnalysisApp.CERTIFICATES),
    ) = ExplorerOpener(activity, analysisApp = target) { url, title ->
        assertEquals(txid, title)
        pages += url
    }

    /** Picks the app, checks it warned, ticks the box and goes on. */
    private fun warnThenSilence(): String {
        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertEquals("Another app", title())
        val shown = warning()
        assertNothingSent()
        dontShowAgain()
        press(DialogInterface.BUTTON_POSITIVE)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)
        return shown
    }

    /** Picking the app goes straight there. */
    private fun assertSilent() {
        opener().openExternalAnalysis(txid)
        choose(inApp)
        assertFalse(dialog().isShowing)
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(activity).nextStartedActivity)
    }

    private fun assertPageWarningThenPage() {
        assertEquals("Third party", title())
        assertTrue(warning(), warning().startsWith("This opens am-i.exposed, a third party."))
        assertNothingSent()
        press(DialogInterface.BUTTON_POSITIVE)
        assertEquals(listOf(page), pages)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun assertUnverifiedThenPage() {
        assertEquals("App not verified", title())
        val message = dialog().findViewById<TextView>(android.R.id.message)?.text.toString()
        assertTrue(message, message.contains("not signed with the key am-i.exposed publishes"))
        assertTrue(message, message.contains("Nothing was sent to it."))
        assertNothingSent()
        assertEquals(inSentinel, dialog().getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        press(DialogInterface.BUTTON_POSITIVE)
        assertPageWarningThenPage()
    }

    private fun assertNothingSent() {
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(emptyList<String>(), pages)
    }

    private fun dialog() = ShadowDialog.getLatestDialog() as AlertDialog

    private fun title() = dialog().findViewById<TextView>(AppCompatR.id.alertTitle)?.text.toString()

    private fun warning() = dialog().findViewById<TextView>(R.id.explorer_advisory_message)?.text.toString()

    private fun choices(): List<String> =
        dialog().listView.adapter.let { rows -> (0 until rows.count).map { rows.getItem(it).toString() } }

    private fun choose(label: String) {
        val list = dialog().listView
        val row = choices().indexOf(label)
        list.performItemClick(list.adapter.getView(row, null, list), row, list.adapter.getItemId(row))
        idle()
    }

    private fun dontShowAgain() {
        dialog().findViewById<CheckBox>(R.id.explorer_advisory_dont_show)?.isChecked = true
    }

    private fun press(button: Int) {
        dialog().getButton(button).performClick()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /**
     * SentinelState keeps the first PrefsUtil and DojoUtility it saw in
     * this process, which can belong to an earlier test.
     */
    private fun requireTor(required: Boolean) {
        val paired = DojoUtility::class.java.getDeclaredField("dojoPayload").apply { isAccessible = true }
        paired.set(captured<DojoUtility>("dojoUtility\$delegate"), null)
        prefs.enableTor = required
        captured<PrefsUtil>("prefsUtil\$delegate").enableTor = required
        assertEquals(required, SentinelState.isTorRequired())
    }

    private fun <T> captured(field: String): T {
        val lazy = SentinelState::class.java.getDeclaredField(field).apply { isAccessible = true }.get(null)
        @Suppress("UNCHECKED_CAST")
        return (lazy as Lazy<*>).value as T
    }

    private fun setTor(state: EnumTorState) {
        val on = state == EnumTorState.ON
        SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
            .set(SentinelTorManager, if (on) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9)) else null)
        val live = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (live.get(SentinelTorManager) as MutableLiveData<TorState>).value =
            TorState().apply { this.state = state; progressIndicator = if (on) 100 else 0 }
    }
}
