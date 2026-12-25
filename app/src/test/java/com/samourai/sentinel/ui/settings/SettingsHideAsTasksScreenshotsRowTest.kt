package com.samourai.sentinel.ui.settings

import android.app.Application
import android.app.Dialog
import android.content.ComponentName
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.CheckBoxPreference
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.disguise.DisguiseController
import com.samourai.sentinel.disguise.DisguiseCoordinator
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.tasks.TaskStore
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration

/**
 * Hide as Tasks in Settings: the Disable Screenshots row follows Hide as
 * Tasks without touching the saved Disable Screenshots choice, and the
 * PIN-removal block while hidden has its own dialog title.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsHideAsTasksScreenshotsRowTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private lateinit var states: FakeStates
    private var controller: ActivityController<SettingsActivity>? = null

    private val main = ComponentName("com.samourai.sentinel", DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName("com.samourai.sentinel", DisguiseController.STEALTH_ENTRY)

    private class FakeStates : DisguiseController.ComponentStates {
        private val map = HashMap<ComponentName, Int>()
        override fun get(component: ComponentName) = map[component] ?: 0
        override fun set(component: ComponentName, newState: Int) {
            map[component] = newState
        }
    }

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        access.admitSession()
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.displaySecure = false
        prefs.hideAsTasks = false
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        states = FakeStates()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { ExplorerRepository() }
                    single { Bip329Importer(db) }
                    single { Bip329Exporter(db.utxoLabelDao(), db.labelEntryDao()) }
                }
            )
        }
    }

    @After
    fun tearDown() {
        closeActivity()
        if (this::db.isInitialized) db.close()
        if (this::prefs.isInitialized) {
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
            prefs.displaySecure = false
            prefs.hideAsTasks = false
        }
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    // ---- Disable Screenshots row ----

    @Test
    fun `while hidden the row shows checked and disabled with the note and leaves the saved choice off`() {
        prefs.displaySecure = false
        hideNow()
        val settings = openSettings()
        val row = secureRow(settings)

        assertTrue(row.isChecked)
        assertFalse(row.isEnabled)
        assertEquals(settings.getString(R.string.display_secure_blocked_hidden_summary), row.summary.toString())
        assertFalse("the saved Disable Screenshots choice must not be overwritten", prefs.displaySecure == true)
        assertFalse(row.isPersistent)
    }

    @Test
    fun `while hidden the row stays checked when the saved choice is on`() {
        prefs.displaySecure = true
        hideNow()
        val settings = openSettings()
        val row = secureRow(settings)

        assertTrue(row.isChecked)
        assertFalse(row.isEnabled)
        assertEquals(true, prefs.displaySecure)
    }

    @Test
    fun `a tap on the locked row changes nothing`() {
        prefs.displaySecure = false
        hideNow()
        val settings = openSettings()
        val row = secureRow(settings)

        row.performClick()
        idle()
        // Even a change that reaches the listener is refused.
        row.callChangeListener(false)
        idle()

        assertTrue(row.isChecked)
        assertFalse(prefs.displaySecure == true)
        assertTrue(isSecure(settings))
    }

    @Test
    fun `while shown the row is enabled and follows the saved choice off`() {
        prefs.displaySecure = false
        val settings = openSettings()
        val row = secureRow(settings)

        assertFalse(row.isChecked)
        assertTrue(row.isEnabled)
        assertEquals(settings.getString(R.string.setting_summary_displaySecure), row.summary.toString())
    }

    @Test
    fun `while shown the row is enabled and follows the saved choice on`() {
        prefs.displaySecure = true
        val settings = openSettings()
        val row = secureRow(settings)

        assertTrue(row.isChecked)
        assertTrue(row.isEnabled)
        assertEquals(settings.getString(R.string.setting_summary_displaySecure), row.summary.toString())
    }

    @Test
    fun `while shown toggling the row still saves the choice and applies it to the window`() {
        prefs.displaySecure = false
        val settings = openSettings()
        val row = secureRow(settings)

        row.performClick()
        idle()
        assertTrue(row.isChecked)
        assertEquals(true, prefs.displaySecure)
        assertTrue(isSecure(settings))

        row.performClick()
        idle()
        assertFalse(row.isChecked)
        assertEquals(false, prefs.displaySecure)
        assertFalse(isSecure(settings))
    }

    @Test
    fun `turning Hide as Tasks on locks the row and turning it off restores the saved choice`() {
        storePinInVault()
        prefs.displaySecure = false
        var settings = openSettings()
        wireCoordinator(settings)
        var row = secureRow(settings)
        assertFalse(row.isChecked)
        assertTrue(row.isEnabled)

        // Turn on: confirmations, countdown, final confirm, PIN, closing OK.
        fragment(settings).findPreference<CheckBoxPreference>("hideAsTasks")!!.performClick()
        idle()
        advance(5_500)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        enterGatePin(settings)
        waitUntil("closing dialog") { anyDialogContains("Sentinel will close now") }
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Hide as Tasks on") { prefs.hideAsTasks == true && !row.isEnabled }

        assertTrue(row.isChecked)
        assertFalse(row.isEnabled)
        assertEquals(settings.getString(R.string.display_secure_blocked_hidden_summary), row.summary.toString())
        assertFalse("turning on must not save the displayed checked state", prefs.displaySecure == true)

        // Reopen while hidden: same locked state.
        settings = openSettings()
        wireCoordinator(settings)
        row = secureRow(settings)
        assertTrue(row.isChecked)
        assertFalse(row.isEnabled)

        // Turn off: short confirm, closing OK.
        fragment(settings).findPreference<CheckBoxPreference>("hideAsTasks")!!.performClick()
        idle()
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        enterGatePin(settings)
        waitUntil("closing dialog") { anyDialogContains("Sentinel will close now") }
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Hide as Tasks off") { prefs.hideAsTasks == false && row.isEnabled }

        assertFalse("the saved choice (off) comes back", row.isChecked)
        assertTrue(row.isEnabled)
        assertEquals(settings.getString(R.string.setting_summary_displaySecure), row.summary.toString())
        assertFalse(prefs.displaySecure == true)
    }

    @Test
    fun `on resume the row picks up a Hide as Tasks change made elsewhere`() {
        prefs.displaySecure = false
        val settings = openSettings()
        val row = secureRow(settings)
        assertTrue(row.isEnabled)

        hideNow()
        controller!!.pause().resume()
        idle()
        assertTrue(row.isChecked)
        assertFalse(row.isEnabled)
        assertFalse(prefs.displaySecure == true)

        showNow()
        controller!!.pause().resume()
        idle()
        assertFalse(row.isChecked)
        assertTrue(row.isEnabled)
    }

    // ---- dialog titles ----

    @Test
    fun `blocking PIN removal while hidden is titled Turn off Hide as Tasks first`() {
        storePinInVault()
        prefs.pinEnabled = true
        hideNow()
        val settings = openSettings()
        val pinBox = fragment(settings).findPreference<CheckBoxPreference>("pinEnabled")!!
        pinBox.isChecked = true
        pinBox.performClick()
        idle()

        val text = dialogText(topAlert())
        assertTrue(text, text.contains("Turn off Hide as Tasks first"))
        assertTrue(text, text.contains("Turn off Hide as Tasks before you remove the User PIN"))
        assertFalse("a PIN is already set, so the title must not say to set one", text.contains("Set a User PIN first"))
        assertTrue(prefs.isPinConfigured())
    }

    @Test
    fun `turning on Hide as Tasks with no PIN is still titled Set a User PIN first`() {
        assertFalse(prefs.isPinConfigured())
        val settings = openSettings()
        fragment(settings).findPreference<CheckBoxPreference>("hideAsTasks")!!.performClick()
        idle()

        val text = dialogText(topAlert())
        assertTrue(text, text.contains("Set a User PIN first"))
        assertTrue(text, text.contains("Hide as Tasks needs a User PIN"))
        assertFalse(text.contains("Turn off Hide as Tasks first"))
    }

    @Test
    fun `the two dialogs map to their own titles and messages`() {
        val settings = openSettings()
        assertEquals("Set a User PIN first", settings.getString(R.string.hide_as_tasks_pin_required_title))
        assertEquals("Turn off Hide as Tasks first", settings.getString(R.string.pin_remove_blocked_hidden_title))
    }

    // ---- helpers ----

    private fun enterGatePin(activity: SettingsActivity) {
        val pad = activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_GATE) as com.samourai.sentinel.ui.views.LockScreenDialog
        com.samourai.sentinel.test.confirmPinOnPad(pad, RIGHT_PIN)
        idle()
    }

    private fun storePinInVault() {
        PinVault(prefs).enable(RIGHT_PIN)
        prefs.pinHash = ""
        assertTrue(prefs.isPinConfigured())
        access.updatePin()
    }

    private fun hideNow() = setHidden(true)
    private fun showNow() = setHidden(false)

    private fun setHidden(hidden: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val coordinator = DisguiseCoordinator(
            DisguiseController(states, main, stealth), prefs, TaskStore(File(folder.root, "tasks.json")), {}, {},
        )
        assertEquals(DisguiseController.Result.SWITCHED, coordinator.setHidden(hidden))
    }

    private fun openSettings(): SettingsActivity {
        closeActivity()
        val built = Robolectric.buildActivity(SettingsActivity::class.java)
        built.get().setTheme(R.style.AppThemeV3)
        controller = built.setup()
        idle()
        return controller!!.get()
    }

    private fun wireCoordinator(settings: SettingsActivity) {
        fragment(settings).disguiseCoordinatorProvider = {
            DisguiseCoordinator(
                DisguiseController(states, main, stealth), prefs, TaskStore(File(folder.root, "tasks.json")), {}, {},
            )
        }
        fragment(settings).taskCloser = { }
    }

    private fun closeActivity() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        idle()
    }

    private fun fragment(activity: SettingsActivity): MainSettingsFragment =
        activity.supportFragmentManager.fragments.filterIsInstance<MainSettingsFragment>().single()

    private fun secureRow(activity: SettingsActivity): CheckBoxPreference =
        fragment(activity).findPreference("displaySecure")!!

    private fun isSecure(activity: SettingsActivity): Boolean =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun showingDialogs(): List<Dialog> = ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun topAlert(): AlertDialog = showingDialogs().filterIsInstance<AlertDialog>().last()

    private fun anyDialogContains(needle: String): Boolean =
        showingDialogs().any { dialogText(it).contains(needle) }

    private fun dialogText(root: Any): String {
        val view: View = when (root) {
            is Dialog -> root.window?.decorView
            is View -> root
            else -> null
        } ?: return ""
        val parts = ArrayList<String>()
        val pending = ArrayDeque<View>()
        pending.add(view)
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (next is TextView) {
                val t = next.text?.toString().orEmpty()
                if (t.isNotEmpty()) parts.add(t)
            }
            if (next is ViewGroup) for (i in 0 until next.childCount) pending.add(next.getChildAt(i))
        }
        return parts.joinToString("\n")
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        idle()
    }

    private fun waitUntil(desc: String, timeoutMs: Long = 20_000, pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!pred()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $desc" }
            idle()
            Thread.sleep(20)
        }
        idle()
    }

    private fun idle() {
        controller?.get()?.supportFragmentManager?.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
    }

    companion object {
        // Obviously fake test values, not a real user PIN.
        private const val RIGHT_PIN = "24680"
    }
}
