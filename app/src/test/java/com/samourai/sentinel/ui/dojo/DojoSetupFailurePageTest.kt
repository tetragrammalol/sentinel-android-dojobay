package com.samourai.sentinel.ui.dojo

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.home.noDojoCardVisible
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowToast
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * #223: a failed pairing while no Dojo is paired keeps the setup sheet
 * open on a failure page with Try again, Choose another Dojo and Not now.
 * Try again retries the same Dojo through a fresh confirmation while its
 * details are still held in memory, and falls back to the first page when
 * they are gone. Choose another Dojo goes back to the first page and
 * clears the failed attempt; nothing is resent.
 * A failed replacement of a paired Dojo keeps the old toast and close.
 * Throwaway payloads only; nothing reaches the network.
 *
 * With DOJO_223_SHOTS_DIR set, the failure page is saved as a PNG.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DojoSetupFailurePageTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var dojoUtil: DojoUtility
    private lateinit var controller: ActivityController<AppCompatActivity>

    private var previousSkipAsyncPayloadRead = false

    @Before
    fun setUp() {
        // The tests supply their own paired or unpaired state. The initial
        // background read of the empty store must not overwrite it later.
        previousSkipAsyncPayloadRead = DojoUtility.skipAsyncPayloadRead
        DojoUtility.skipAsyncPayloadRead = true
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.firstRun = false
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                }
            )
        }
        dojoUtil = GlobalContext.get().get<DojoUtility>()
        val f = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(SentinelTorManager) as MutableLiveData<TorState>).value =
            TorState().apply { state = EnumTorState.OFF; progressIndicator = 0 }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            DojoUtility.skipAsyncPayloadRead = previousSkipAsyncPayloadRead
            GlobalContext.getOrNull()?.let { stopKoin() }
        }
    }

    private fun settle() {
        val shadow = shadowOf(Looper.getMainLooper())
        repeat(5) { shadow.idle() }
        shadow.idleFor(java.time.Duration.ofSeconds(1))
    }

    private fun openSheet(): Pair<AppCompatActivity, DojoConfigureBottomSheet> {
        controller = activities.track(Robolectric.buildActivity(AppCompatActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        val sheet = DojoConfigureBottomSheet.newInstance("failure_test", pairingScan = true)
        sheet.show(activity.supportFragmentManager, "dojo_configure")
        settle()
        return activity to sheet
    }

    private fun fail(sheet: DojoConfigureBottomSheet, reason: PairingFailureReason = PairingFailureReason.DOJO_NO_ANSWER) {
        sheet.dismissAllOrToast(false, reason)
        settle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        settle()
    }

    private fun View.pager() = findViewById<ViewPager2>(R.id.pager)

    private fun shot(sheet: DojoConfigureBottomSheet, name: String) {
        val dir = System.getenv("DOJO_223_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val decor = sheet.dialog?.window?.decorView ?: return
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(decor.width.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(decor.height.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
        )
        val bmp = Bitmap.createBitmap(decor.width.coerceAtLeast(1), decor.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        decor.draw(android.graphics.Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // --- pure decisions ---

    @Test
    fun `failure page only while no Dojo is paired`() {
        assertEquals(PairingFailureOutcome.SHOW_FAILURE_PAGE, pairingFailureOutcome(dojoAlreadyPaired = false))
        assertEquals(PairingFailureOutcome.TOAST_AND_CLOSE, pairingFailureOutcome(dojoAlreadyPaired = true))
    }

    @Test
    fun `Try again re-arms a gate that Pair had spent, and the next selection asks again`() {
        val gate = PairingAckGate()
        assertEquals(PairingAckDecision.SHOW_CONFIRMATION, gate.onPairingSelected())
        assertEquals(PairingAckDecision.START_CONNECT, gate.onUserConfirmed())
        // Spent: a new selection shows nothing until Try again.
        assertEquals(PairingAckDecision.NOOP, gate.onPairingSelected())
        gate.rearmAfterFailure()
        assertEquals(PairingAckDecision.SHOW_CONFIRMATION, gate.onPairingSelected())
    }

    @Test
    fun `Home card shows only when unpaired, setup started, no setup sheet and unlocked`() {
        assertTrue(noDojoCardVisible(dojoPaired = false, setupStarted = true, setupSheetShowing = false, sessionUnlocked = true))
        assertFalse(noDojoCardVisible(dojoPaired = true, setupStarted = true, setupSheetShowing = false, sessionUnlocked = true))
        assertFalse(noDojoCardVisible(dojoPaired = false, setupStarted = false, setupSheetShowing = false, sessionUnlocked = true))
        assertFalse(noDojoCardVisible(dojoPaired = false, setupStarted = true, setupSheetShowing = true, sessionUnlocked = true))
        assertFalse(noDojoCardVisible(dojoPaired = false, setupStarted = true, setupSheetShowing = false, sessionUnlocked = false))
    }

    // --- the sheet ---

    @Test
    fun `a failed pairing with no Dojo paired keeps the sheet open on the failure page`() {
        val (_, sheet) = openSheet()
        fail(sheet)
        assertTrue("sheet stays open", sheet.isAdded && sheet.dialog?.isShowing == true)
        val root = sheet.requireView()
        val page = root.findViewById<View>(R.id.dojoSetupFailure)
        assertEquals(View.VISIBLE, page.visibility)
        assertEquals(View.GONE, root.pager().visibility)
        assertEquals(
            "Couldn't connect to this Dojo",
            root.findViewById<TextView>(R.id.dojoSetupFailureTitle).text.toString(),
        )
        assertEquals(
            "Nothing was paired and no wallet data was sent.",
            root.findViewById<TextView>(R.id.dojoSetupFailureBody).text.toString(),
        )
        val reason = root.findViewById<TextView>(R.id.dojoSetupFailureReason)
        assertEquals(View.VISIBLE, reason.visibility)
        assertEquals("The Dojo didn't answer.", reason.text.toString())
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.dojoSetupFailureChooseAnother).visibility)
        assertNull(prefs.apiEndPoint)
        shot(sheet, "v4-01-failure-page")
    }

    @Test
    fun `an unknown reason shows no reason line`() {
        val (_, sheet) = openSheet()
        fail(sheet, PairingFailureReason.UNKNOWN)
        val reason = sheet.requireView().findViewById<TextView>(R.id.dojoSetupFailureReason)
        assertEquals(View.GONE, reason.visibility)
        shot(sheet, "v4-02-failure-page-no-reason")
    }

    @Test
    fun `Tor reasons use the fixed Tor wording`() {
        val (_, sheet) = openSheet()
        fail(sheet, PairingFailureReason.TOR_NOT_CONNECTED)
        val reason = sheet.requireView().findViewById<TextView>(R.id.dojoSetupFailureReason)
        assertEquals("Tor isn't connected.", reason.text.toString())
        shot(sheet, "v4-03-failure-page-tor")
    }

    @Test
    fun `Choose another Dojo returns to the first page with the failed attempt cleared and nothing sent`() {
        val (_, sheet) = openSheet()
        // Put a payload in hand, as a scan would, without connecting.
        val payloadField = DojoConfigureBottomSheet::class.java.getDeclaredField("payload").apply { isAccessible = true }
        payloadField.set(sheet, DojoBayTestVectors.TEST_PAIRING_JSON)
        fail(sheet)
        val choose = sheet.requireView().findViewById<Button>(R.id.dojoSetupFailureChooseAnother)
        assertEquals("Choose another Dojo", choose.text.toString())
        choose.performClick()
        settle()
        val root = sheet.requireView()
        assertTrue(sheet.dialog?.isShowing == true)
        assertEquals(View.GONE, root.findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertEquals(View.VISIBLE, root.pager().visibility)
        assertEquals(0, root.pager().currentItem)
        assertEquals("", payloadField.get(sheet))
        val started = DojoConfigureBottomSheet::class.java.getDeclaredField("connectStarted").apply { isAccessible = true }
        assertEquals(false, started.get(sheet))
        assertNull(prefs.apiEndPoint)
        assertFalse(dojoUtil.isDojoEnabled())
    }

    @Test
    fun `Try again retries the same Dojo through a fresh confirmation and sends nothing before Pair`() {
        readyTor()
        val (_, sheet) = openSheet()
        val snapshot = DojoDisplaySnapshot(
            url = "http://example.onion", name = "Test Dojo", flag = null, jurisdiction = null,
        )
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON, snapshot, "test-signer"))
        settle()
        val first = pairingDialog(sheet)
        assertTrue(first != null && first.isShowing)
        val gate = field(sheet, "pairingAckGate").get(sheet) as PairingAckGate
        assertEquals(PairingAckDecision.START_CONNECT, gate.onUserConfirmed())
        first!!.dismiss()
        fail(sheet)
        // Held in memory while the failure page is open.
        assertEquals(DojoBayTestVectors.TEST_PAIRING_JSON, field(sheet, "payload").get(sheet))
        assertNotNull(pending(sheet, "pendingSnapshot"))
        assertEquals("test-signer", pending(sheet, "pendingSignerPin"))

        sheet.requireView().findViewById<Button>(R.id.dojoSetupFailureTryAgain).performClick()
        settle()
        val root = sheet.requireView()
        assertEquals(View.GONE, root.findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertEquals(2, root.pager().currentItem)
        assertEquals(DojoBayTestVectors.TEST_PAIRING_JSON, field(sheet, "payload").get(sheet))
        assertNotNull(pending(sheet, "pendingSnapshot"))
        assertEquals("test-signer", pending(sheet, "pendingSignerPin"))
        val again = pairingDialog(sheet)
        assertTrue("the same Dojo is confirmed again", again != null && again.isShowing && again !== first)
        assertNull(prefs.apiEndPoint)
        assertNull(prefs.apiEndPointTor)
        assertFalse(dojoUtil.isDojoEnabled())
    }

    @Test
    fun `showing the failure page retries nothing by itself`() {
        readyTor()
        val (_, sheet) = openSheet()
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON))
        settle()
        pairingDialog(sheet)?.dismiss()
        fail(sheet)
        sheet.onConnectViewReady()
        settle()
        assertEquals(View.VISIBLE, sheet.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertFalse(pairingDialog(sheet)?.isShowing == true)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `after recreation the failed details are gone and Try again falls back to choosing a Dojo`() {
        readyTor()
        val (_, sheet) = openSheet()
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON))
        settle()
        pairingDialog(sheet)?.dismiss()
        fail(sheet)
        recreateHost()
        settle()
        val restored = controller.get().supportFragmentManager
            .findFragmentByTag("dojo_configure") as DojoConfigureBottomSheet
        assertEquals(View.VISIBLE, restored.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertEquals("", field(restored, "payload").get(restored))
        restored.requireView().findViewById<Button>(R.id.dojoSetupFailureTryAgain).performClick()
        settle()
        assertEquals(View.GONE, restored.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertEquals(0, restored.requireView().pager().currentItem)
        assertFalse(pairingDialog(restored)?.isShowing == true)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `Not now clears the failed details`() {
        readyTor()
        val (_, sheet) = openSheet()
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON))
        settle()
        pairingDialog(sheet)?.dismiss()
        fail(sheet)
        assertEquals(DojoBayTestVectors.TEST_PAIRING_JSON, field(sheet, "payload").get(sheet))
        sheet.requireView().findViewById<Button>(R.id.dojoSetupFailureNotNow).performClick()
        settle()
        assertFalse(sheet.dialog?.isShowing == true)
        assertEquals("", field(sheet, "payload").get(sheet))
    }

    @Test
    fun `the saved state of the failure page holds no pairing details`() {
        readyTor()
        val (_, sheet) = openSheet()
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON))
        settle()
        pairingDialog(sheet)?.dismiss()
        fail(sheet)
        val saved = Bundle()
        sheet.onSaveInstanceState(saved)
        val text = saved.keySet().joinToString(" ") { k -> "$k=${saved.get(k)}" }
        assertFalse(text, text.contains("testonly-apikey"))
        assertFalse(text, text.contains("onion"))
    }

    @Test
    fun `Not now closes the sheet`() {
        val (_, sheet) = openSheet()
        fail(sheet)
        sheet.requireView().findViewById<Button>(R.id.dojoSetupFailureNotNow).performClick()
        settle()
        assertFalse(sheet.dialog?.isShowing == true)
    }

    @Test
    fun `a failed replacement of a paired Dojo keeps the old toast and close`() {
        dojoUtil.commitPairedDojo(DojoBayTestVectors.TEST_PAIRING_JSON, "http://example.onion", null)
        assertTrue(dojoUtil.isDojoEnabled())
        val (_, sheet) = openSheet()
        fail(sheet)
        assertFalse("sheet closes as before", sheet.dialog?.isShowing == true)
    }
    private fun recreateHost() {
        // Restore into a new activity with the theme already set, as the
        // manifest does for the app's own activities.
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        controller = activities.track(Robolectric.buildActivity(AppCompatActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        controller.setup(saved)
    }

    private fun field(sheet: DojoConfigureBottomSheet, name: String) =
        DojoConfigureBottomSheet::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun pending(sheet: DojoConfigureBottomSheet, name: String): Any? {
        val holder = field(sheet, name).get(sheet)!!
        return holder.javaClass.getDeclaredField("pending").apply { isAccessible = true }.get(holder)
    }

    private fun pairingDialog(sheet: DojoConfigureBottomSheet) = field(sheet, "pairingConfirmDialog").get(sheet) as AlertDialog?

    private fun readyTor() {
        val f = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(SentinelTorManager) as MutableLiveData<TorState>).value =
            TorState().apply { state = EnumTorState.ON; progressIndicator = 100 }
    }

    @Test
    fun `selecting a Dojo after Choose another Dojo shows a fresh confirmation and sends nothing before Pair`() {
        readyTor()
        val (_, sheet) = openSheet()
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON))
        settle()
        val first = pairingDialog(sheet)
        assertTrue("first confirmation is showing", first != null && first.isShowing)
        // Spend the gate as Pair does, without starting a network request.
        val gate = field(sheet, "pairingAckGate").get(sheet) as PairingAckGate
        assertEquals(PairingAckDecision.START_CONNECT, gate.onUserConfirmed())
        first!!.dismiss()
        fail(sheet)
        assertEquals(View.VISIBLE, sheet.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)

        sheet.requireView().findViewById<Button>(R.id.dojoSetupFailureChooseAnother).performClick()
        settle()
        assertEquals(0, sheet.requireView().pager().currentItem)
        assertFalse("Try again itself opens no confirmation", pairingDialog(sheet)?.isShowing == true)

        val secondPayload = DojoBayTestVectors.TEST_PAIRING_JSON.replace("testonly-apikey", "testonly-second-apikey")
        assertTrue(sheet.onScanPayload(secondPayload))
        settle()
        val second = pairingDialog(sheet)
        assertTrue("the next selection asks again", second != null && second.isShowing && second !== first)
        assertEquals(secondPayload, field(sheet, "payload").get(sheet))
        assertNull(prefs.apiEndPoint)
        assertNull(prefs.apiEndPointTor)
        assertFalse(dojoUtil.isDojoEnabled())
    }

    @Test
    fun `the failure page keeps the failed details in memory and never restarts the attempt`() {
        readyTor()
        val (_, sheet) = openSheet()
        val snapshot = DojoDisplaySnapshot(
            url = "http://example.onion", name = "Test Dojo", flag = null, jurisdiction = null,
        )
        sheet.setPayload(DojoBayTestVectors.TEST_PAIRING_JSON)
        assertTrue(sheet.onScanPayload(DojoBayTestVectors.TEST_PAIRING_JSON, snapshot, "test-signer"))
        settle()
        assertNotNull(pending(sheet, "pendingSnapshot"))
        assertEquals("test-signer", pending(sheet, "pendingSignerPin"))
        fail(sheet)
        sheet.onConnectViewReady()
        settle()
        assertEquals(DojoBayTestVectors.TEST_PAIRING_JSON, field(sheet, "payload").get(sheet))
        assertNull(field(sheet, "payloadPassed").get(sheet))
        assertNotNull(pending(sheet, "pendingSnapshot"))
        assertEquals("test-signer", pending(sheet, "pendingSignerPin"))
        assertEquals(View.VISIBLE, sheet.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)
        assertEquals(2, sheet.requireView().pager().currentItem)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `a failed replacement closes with a toast when only the stored endpoint remains`() {
        prefs.apiEndPoint = "http://example.onion"
        assertFalse(dojoUtil.isDojoEnabled())
        val (_, sheet) = openSheet()
        fail(sheet)
        assertFalse("sheet closes as before", sheet.dialog?.isShowing == true)
        assertEquals(
            ApplicationProvider.getApplicationContext<Application>().getString(R.string.dojo_pairing_failed),
            ShadowToast.getTextOfLatestToast(),
        )
        assertEquals("http://example.onion", prefs.apiEndPoint)
    }

    @Test
    fun `a failed pairing with an empty stored endpoint still shows the failure page`() {
        prefs.apiEndPoint = ""
        val (_, sheet) = openSheet()
        fail(sheet)
        assertTrue(sheet.isAdded && sheet.dialog?.isShowing == true)
        assertEquals(View.VISIBLE, sheet.requireView().findViewById<View>(R.id.dojoSetupFailure).visibility)
    }

    private fun box(view: View): android.graphics.Rect {
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        return android.graphics.Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    private fun checkSheetLayout(large: Boolean) {
        if (large) org.robolectric.RuntimeEnvironment.setFontScale(2.0f)
        try {
            val (_, sheet) = openSheet()
            val root = sheet.requireView()
            val suffix = if (large) "-large-font" else ""
            val firstTitle = root.findViewById<TextView>(R.id.textView16)
            val firstDivider = root.findViewById<View>(R.id.view5)
            val firstBody = root.findViewById<TextView>(R.id.textView42)
            val firstButton = root.findViewById<Button>(R.id.connect_dojo)
            assertNotNull(firstTitle)
            shot(sheet, "v4-00-first-setup-page$suffix")
            fun rel(v: View) = box(v).apply { offset(-box(root).left, -box(root).top) }
            val title = rel(firstTitle)
            val divider = rel(firstDivider)
            val body = rel(firstBody)
            val button = rel(firstButton)

            fail(sheet)
            settle()
            if (large) shot(sheet, "v4-01-failure-page-large-font")
            val ft = root.findViewById<TextView>(R.id.dojoSetupFailureTitle)
            val fd = root.findViewById<View>(R.id.dojoSetupFailureDivider)
            val fr = root.findViewById<TextView>(R.id.dojoSetupFailureReason)
            val fb = root.findViewById<TextView>(R.id.dojoSetupFailureBody)
            val buttons = listOf(
                R.id.dojoSetupFailureTryAgain,
                R.id.dojoSetupFailureChooseAnother,
                R.id.dojoSetupFailureNotNow,
            ).map { root.findViewById<com.google.android.material.button.MaterialButton>(it) }
            val d = root.resources.displayMetrics.density
            assertEquals(title.left, rel(ft).left)
            assertEquals(title.right, rel(ft).right)
            assertEquals(title.top, rel(ft).top)
            assertEquals(rel(ft).left, root.width - rel(ft).right)
            assertEquals(divider.left, rel(fd).left)
            assertEquals(divider.right, rel(fd).right)
            assertEquals(divider.top - title.bottom, rel(fd).top - rel(ft).bottom)
            assertEquals(body.left, rel(fr).left)
            assertEquals(body.right, rel(fr).right)
            assertEquals(body.left, rel(fb).left)
            assertEquals(body.top - title.bottom, rel(fr).top - rel(ft).bottom)
            assertTrue("reason comes before the result", rel(fr).bottom < rel(fb).top)
            val reference = firstButton as com.google.android.material.button.MaterialButton
            for (b in buttons) {
                assertEquals(button.left, rel(b).left)
                assertEquals(button.right, rel(b).right)
            }
            assertEquals(reference.insetTop, buttons[0].insetTop)
            assertEquals(reference.insetBottom, buttons[0].insetBottom)
            if (!large) {
                assertEquals(button.height(), buttons[0].height)
                assertEquals(button.height(), buttons[1].height)
            }
            assertEquals((8 * d).toInt(), rel(buttons[1]).top - rel(buttons[0]).bottom)
            assertEquals((8 * d).toInt(), rel(buttons[2]).top - rel(buttons[1]).bottom)
        } finally {
            if (large) org.robolectric.RuntimeEnvironment.setFontScale(1.0f)
        }
    }

    @Test
    fun `the failure page matches the first setup page layout`() = checkSheetLayout(false)

    @Test
    fun `the failure page matches the first setup page layout at a large font size`() = checkSheetLayout(true)
}
