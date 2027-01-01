package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.preference.Preference
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.SensitiveClipboard
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.util.ExportImportUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * #789: backup export asks for the password twice in one sheet, warns
 * (without blocking) about short passwords, offers Save to file first,
 * and marks the clipboard copy sensitive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupExportSheetTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private lateinit var collections: CollectionRepository
    private var controller: ActivityController<SettingsActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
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
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        collections = CollectionRepository()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { collections }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { ExplorerRepository() }
                    single { Bip329Importer(db) }
                    single { Bip329Exporter(db.utxoLabelDao(), db.labelEntryDao()) }
                }
            )
        }
        // An intentional reset marks the (empty) collections as loaded.
        collections.reset()
        clipboard().clearPrimaryClip()
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (this::db.isInitialized) db.close()
        access.reset()
        access.clearDataKey()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `export opens one sheet with password, confirm, Save to file first, then Copy to clipboard`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        assertNotNull(root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput))
        assertNotNull(root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput))
        val save = root.findViewById<View>(R.id.backupExportSaveToFileBtn)
        val copy = root.findViewById<View>(R.id.backupExportCopyBtn)
        assertEquals("Save to file", (save as TextView).text.toString())
        assertEquals("Copy to clipboard", (copy as TextView).text.toString())
        val saveNote = root.findViewById<View>(R.id.backupExportSaveNote)
        assertTrue("Save to file sits above Copy to clipboard", save.bottom <= copy.top)
        assertTrue("note sits under Save to file", saveNote.top >= save.bottom - 1)
        val note = root.findViewById<TextView>(R.id.backupExportSaveNote)
        assertTrue(note.text.toString().contains("clipboard history"))
        val passwordLayout = root.findViewById<TextInputLayout>(R.id.backupExportPasswordLayout)
        assertEquals(TextInputLayout.END_ICON_PASSWORD_TOGGLE, passwordLayout.endIconMode)
    }

    @Test
    fun `blank password is rejected with an inline error and nothing is exported`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText("   ")
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText("   ")
        root.findViewById<View>(R.id.backupExportSaveToFileBtn).performClick()
        idle()
        assertTrue(sheet.isAdded)
        assertEquals(
            app.getString(R.string.backup_export_password_blank),
            root.findViewById<TextInputLayout>(R.id.backupExportPasswordLayout).error?.toString()
        )
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
        assertNull(clipboard().primaryClip)
    }

    @Test
    fun `mismatched password and confirm are rejected and nothing is exported`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText("correct horse battery")
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText("correct horse batteru")
        root.findViewById<View>(R.id.backupExportCopyBtn).performClick()
        idle()
        assertTrue(sheet.isAdded)
        assertEquals(
            app.getString(R.string.backup_export_password_mismatch),
            root.findViewById<TextInputLayout>(R.id.backupExportConfirmLayout).error?.toString()
        )
        assertNull(clipboard().primaryClip)
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
    }

    @Test
    fun `short password shows a non-blocking hint and still exports to a file`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        val warning = root.findViewById<TextView>(R.id.backupExportShortWarning)
        assertEquals(View.GONE, warning.visibility)
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText("short1")
        idle()
        assertEquals(View.VISIBLE, warning.visibility)
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText("short1")
        root.findViewById<View>(R.id.backupExportSaveToFileBtn).performClick()
        idle()
        val started = waitForStartedActivity()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
        assertTrue(started.intent.categories?.contains(Intent.CATEGORY_OPENABLE) == true)
        val title = started.intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty()
        val today = SimpleDateFormat("dd-MM-yyyy", Locale.getDefault()).format(Calendar.getInstance().time)
        assertTrue(title, title.startsWith("sentinel_backup") && title.endsWith("_${today}.txt"))
    }

    @Test
    fun `password of 15 characters exports without the short password warning`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        val fifteen = "abcdefghijklmno"
        assertEquals(15, fifteen.length)
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText(fifteen)
        idle()
        assertEquals(View.GONE, root.findViewById<TextView>(R.id.backupExportShortWarning).visibility)
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText("abcdefghijklmn")
        idle()
        assertEquals(View.VISIBLE, root.findViewById<TextView>(R.id.backupExportShortWarning).visibility)
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText(fifteen)
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText(fifteen)
        root.findViewById<View>(R.id.backupExportSaveToFileBtn).performClick()
        idle()
        val started = waitForStartedActivity()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
    }

    @Test
    fun `Copy to clipboard puts the encrypted backup on the clipboard marked sensitive`() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        val password = "a short one"
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText(password)
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText(password)
        root.findViewById<View>(R.id.backupExportCopyBtn).performClick()
        idle()
        waitUntil("clipboard copy") { clipboard().primaryClip != null }
        val clip = clipboard().primaryClip!!
        assertTrue(clip.description.extras?.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false) == true)
        val copied = clip.getItemAt(0).text.toString()
        // Short password backups stay importable.
        val (cols, _, _) = ExportImportUtil().decryptSentinel(copied, password)
        assertNotNull(cols)
    }

    @Test
    fun `sensitive flag is set on older Android releases too`() {
        val clip: ClipData = SensitiveClipboard.sensitivePlainText("label", "value")
        assertEquals("android.content.extra.IS_SENSITIVE", SensitiveClipboard.EXTRA_IS_SENSITIVE)
        assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE", false))
    }

    @Test
    fun `collections not loaded refuses the export and opens no file picker`() {
        val field = CollectionRepository::class.java.getDeclaredField("isPayloadUsable")
        field.isAccessible = true
        field.setBoolean(collections, false)
        assertFalse(collections.isPayloadLoaded())
        val sheet = openExportSheet()
        val root = sheet.requireView()
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText("a long enough password")
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText("a long enough password")
        root.findViewById<View>(R.id.backupExportSaveToFileBtn).performClick()
        idle()
        waitUntil("refusal toast") {
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == "Backup not created. Unlock the wallet and try again."
        }
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
        assertNull(clipboard().primaryClip)
    }

    private fun fillPasswords(sheet: BackupExportBottomSheet, password: String, confirm: String = password) {
        val root = sheet.requireView()
        root.findViewById<TextInputEditText>(R.id.backupExportPasswordInput).setText(password)
        root.findViewById<TextInputEditText>(R.id.backupExportConfirmInput).setText(confirm)
        idle()
    }

    private fun sheetSecure(sheet: BackupExportBottomSheet): Boolean {
        val flags = sheet.requireDialog().window!!.attributes.flags
        return flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun currentSheet(): BackupExportBottomSheet =
        exportSheet(controller!!.get())!!

    @Test
    fun disableScreenshotsSecuresTheExportSheetAfterRecreation() {
        prefs.displaySecure = true
        val sheet = openExportSheet()
        assertTrue(sheetSecure(sheet))
        controller!!.recreate()
        idle()
        assertTrue(sheetSecure(currentSheet()))
    }

    @Test
    fun hideAsTasksSecuresTheExportSheet() {
        prefs.hideAsTasks = true
        assertTrue(sheetSecure(openExportSheet()))
    }

    @Test
    fun exportSheetIsNotSecureWhenBothScreenshotSettingsAreOff() {
        prefs.displaySecure = false
        prefs.hideAsTasks = false
        assertFalse(sheetSecure(openExportSheet()))
    }

    @Test
    fun passwordFieldsAreNotSavedAndAreEmptyAfterRecreation() {
        val sheet = openExportSheet()
        fillPasswords(sheet, "correct horse battery")
        val password = sheet.requireView().findViewById<TextInputEditText>(R.id.backupExportPasswordInput)
        val confirm = sheet.requireView().findViewById<TextInputEditText>(R.id.backupExportConfirmInput)
        assertFalse(password.isSaveEnabled)
        assertFalse(confirm.isSaveEnabled)

        controller!!.recreate()
        idle()
        val restored = currentSheet()
        assertEquals("", password.text.toString())
        assertEquals("", confirm.text.toString())
        assertEquals("", restored.requireView().findViewById<TextInputEditText>(R.id.backupExportPasswordInput).text.toString())
        assertEquals("", restored.requireView().findViewById<TextInputEditText>(R.id.backupExportConfirmInput).text.toString())
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
        assertNull(clipboard().primaryClip)

        // The restored sheet still needs a matching pair before it exports.
        restored.requireView().findViewById<View>(R.id.backupExportCopyBtn).performClick()
        idle()
        assertTrue(restored.isAdded)
        assertNull(clipboard().primaryClip)
        fillPasswords(restored, "correct horse battery")
        restored.requireView().findViewById<View>(R.id.backupExportCopyBtn).performClick()
        idle()
        waitUntil("clipboard copy after recreation") { clipboard().primaryClip != null }
        val (cols, _, _) = ExportImportUtil().decryptSentinel(
            clipboard().primaryClip!!.getItemAt(0).text.toString(),
            "correct horse battery"
        )
        assertNotNull(cols)
    }

    @Test
    @Suppress("DEPRECATION")
    fun confirmedPasswordIsNeverStoredAsAFragmentResult() {
        val sheet = openExportSheet()
        val password = "confirmed password stays in memory"
        fillPasswords(sheet, password)
        val fm = controller!!.get().supportFragmentManager
        var delivered = false
        fm.setFragmentResultListener("backup_export_sheet_request", sheet) { _, _ -> delivered = true }
        sheet.requireView().findViewById<View>(R.id.backupExportSaveToFileBtn).performClick()
        assertFalse(delivered)
        idle()
        assertFalse(delivered)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, waitForStartedActivity().intent.action)
    }

    @Test
    fun confirmedPasswordIsDroppedWhenSettingsIsStopped() {
        val sheet = openExportSheet()
        fillPasswords(sheet, "correct horse battery")
        controller!!.pause().stop()
        sheet.requireView().findViewById<View>(R.id.backupExportCopyBtn).performClick()
        controller!!.restart().start().resume()
        idle()

        val field = androidx.fragment.app.FragmentManager::class.java.getDeclaredField("mResults")
        field.isAccessible = true
        val results = field.get(controller!!.get().supportFragmentManager) as Map<*, *>
        assertFalse(results.containsKey("backup_export_sheet_request"))
        assertNull(clipboard().primaryClip)
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
        assertTrue(sheet.requireView().findViewById<View>(R.id.backupExportCopyBtn).isEnabled)
    }

    @Test
    fun confirmedPasswordArrayIsWipedAfterExportOrRefusal() {
        openExportSheet()
        val settings = controller!!.get().supportFragmentManager.fragments
            .filterIsInstance<MainSettingsFragment>().single()

        val blank = "   ".toCharArray()
        settings.onBackupExportChosen(blank, false)
        assertTrue(blank.all { it == '\u0000' })

        val secret = "a long enough password".toCharArray()
        settings.onBackupExportChosen(secret, false)
        waitUntil("password wiped") { secret.all { it == '\u0000' } }
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, waitForStartedActivity().intent.action)

        val field = CollectionRepository::class.java.getDeclaredField("isPayloadUsable")
        field.isAccessible = true
        field.setBoolean(collections, false)
        val refused = "another long password".toCharArray()
        settings.onBackupExportChosen(refused, true)
        waitUntil("refused password wiped") { refused.all { it == '\u0000' } }
    }

    @Test
    fun repeatedTapsAfterAValidSubmissionOpenOnlyOneFilePicker() {
        val sheet = openExportSheet()
        val root = sheet.requireView()
        val save = root.findViewById<View>(R.id.backupExportSaveToFileBtn)
        val copy = root.findViewById<View>(R.id.backupExportCopyBtn)

        fillPasswords(sheet, "correct horse battery", "different password")
        save.performClick()
        assertTrue(save.isEnabled)
        assertTrue(copy.isEnabled)

        fillPasswords(sheet, "correct horse battery")
        repeat(3) { save.performClick() }
        copy.performClick()
        assertFalse(save.isEnabled)
        assertFalse(copy.isEnabled)
        idle()
        val activity = controller!!.get()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, waitForStartedActivity().intent.action)
        shadowOf(activity).nextStartedActivityForResult

        // Give any additional encryption time to finish.
        val until = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < until) {
            idle()
            Thread.sleep(20)
        }
        assertNull(shadowOf(activity).peekNextStartedActivityForResult())
        assertNull(clipboard().primaryClip)
    }

    @Test
    @Suppress("DEPRECATION")
    fun backClosesTheExportSheetWithoutExporting() {
        val sheet = openExportSheet()
        fillPasswords(sheet, "correct horse battery")
        sheet.requireDialog().onBackPressed()
        idle()
        assertNull(exportSheet(controller!!.get()))
        assertNull(shadowOf(controller!!.get()).peekNextStartedActivityForResult())
        assertNull(clipboard().primaryClip)
    }

    private fun openExportSheet(): BackupExportBottomSheet {
        val built = Robolectric.buildActivity(SettingsActivity::class.java)
        built.get().setTheme(R.style.AppThemeV3)
        controller = built.setup()
        idle()
        val activity = controller!!.get()
        val settings = activity.supportFragmentManager.fragments.filterIsInstance<MainSettingsFragment>().single()
        val pref = settings.findPreference<Preference>("export")
        assertNotNull(pref)
        pref!!.performClick()
        idle()
        waitUntil("export sheet") { exportSheet(activity) != null }
        return exportSheet(activity)!!
    }

    private fun exportSheet(activity: SettingsActivity): BackupExportBottomSheet? =
        activity.supportFragmentManager.findFragmentByTag(BackupExportBottomSheet.TAG) as? BackupExportBottomSheet

    private fun waitForStartedActivity(): org.robolectric.shadows.ShadowActivity.IntentForResult {
        waitUntil("document picker") { shadowOf(controller!!.get()).peekNextStartedActivityForResult() != null }
        return shadowOf(controller!!.get()).peekNextStartedActivityForResult()
    }

    private fun clipboard(): ClipboardManager =
        app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun waitUntil(desc: String, timeoutMs: Long = 60_000, pred: () -> Boolean) {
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
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        looper.runToEndOfTasks()
    }
}
