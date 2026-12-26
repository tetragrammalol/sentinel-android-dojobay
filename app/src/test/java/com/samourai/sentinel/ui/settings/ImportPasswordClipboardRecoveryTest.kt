package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.crypto.BackupCodec
import org.json.JSONObject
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import android.content.Context
import org.robolectric.Shadows.shadowOf

/**
 * A backup cut by the password field, or split by a keyboard paste, is
 * replaced by the whole backup still on the clipboard. A backup that is
 * truncated on the clipboard itself is still reported damaged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportPasswordClipboardRecoveryTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private var controller: ActivityController<ImportBackUpActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { access }
                single { SentinelCollectionStore() }
                single { CollectionRepository() }
            })
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a cut prefix of the clipboard backup is replaced by the whole clipboard backup`() {
        val backup = largeCurrentBackup()
        assertTrue(backup.length > 5000)
        val cut = backup.take(5000)
        assertFalse(isCompleteBackupEnvelope(cut))
        assertEquals(backup, clipboardBackupForPasswordCandidate(cut, backup))
        assertNull(clipboardBackupForPasswordCandidate(backup, backup))
        assertNull(clipboardBackupForPasswordCandidate(cut, cut))
        assertNull(clipboardBackupForPasswordCandidate("correct horse battery staple", backup))
    }

    @Test
    fun `a keyboard chunk from inside the clipboard backup is replaced by the whole backup`() {
        val backup = largeCurrentBackup()
        val chunk = backup.substring(200, 900)
        assertEquals(backup, clipboardBackupForPasswordCandidate(chunk, backup))
    }

    @Test
    fun `the password paste icon loads the clipboard backup when the icon read is a cut prefix`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        // The icon path reroutes what it read. A cut read is recovered
        // from the clipboard inside the reroute.
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(backup.take(5000))
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertTrue(seen.contains(activity.getString(R.string.import_backup_moved_note)))
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a keyboard paste cut to 5000 characters loads the whole clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        connection.commitText(backup.take(5000), 1)
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `a keyboard paste split into chunks loads the whole clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val connection = password.onCreateInputConnection(EditorInfo())!!
        var offset = 0
        val chunk = 800
        while (offset < backup.length) {
            val end = minOf(backup.length, offset + chunk)
            connection.commitText(backup.substring(offset, end), 1)
            offset = end
        }
        val seen = awaitSeen(activity) { loaded(activity) }
        assertEquals("", password.text.toString())
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
    }

    @Test
    fun `the password paste icon still loads a full clipboard backup`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val layout = activity.findViewById<com.google.android.material.textfield.TextInputLayout>(
            R.id.importPasswordInputLayout
        )
        layout.findViewById<View>(com.google.android.material.R.id.text_input_start_icon).performClick()
        val seen = awaitSeen(activity) { loaded(activity) }
        assertFalse(seen.contains(activity.getString(R.string.backup_damaged_or_incomplete)))
        assertEquals("", activity.findViewById<TextInputEditText>(R.id.importPasswordInput).text.toString())
    }

    @Test
    fun `a backup that is truncated on the clipboard itself is still reported damaged`() {
        val activity = launch()
        val truncated = largeCurrentBackup().dropLast(40)
        assertFalse(truncated.trimEnd().endsWith("}"))
        setClipboard(truncated)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(truncated.take(5000))
        val damaged = activity.getString(R.string.backup_damaged_or_incomplete)
        val seen = awaitSeen(activity) { snackbarTexts(activity).contains(damaged) }
        assertTrue(seen.contains(damaged))
        assertFalse(loaded(activity))
    }

    @Test
    fun `rerouting from the password field hides the soft keyboard`() {
        val activity = launch()
        val backup = largeCurrentBackup()
        setClipboard(backup)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.requestFocus()
        val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        password.setText(backup.take(5000))
        awaitSeen(activity) { loaded(activity) }
        assertFalse(shadowOf(imm).isSoftInputVisible)
    }

    private fun loaded(activity: ImportBackUpActivity): Boolean =
        activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
            .contains(activity.getString(R.string.import_backup_loaded))

    private fun setClipboard(text: String) {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Sentinel BackUp", text))
    }

    private fun largeCurrentBackup(): String {
        val labels = org.json.JSONArray()
        for (i in 0 until 200) {
            labels.put(JSONObject().put("addr", "bc1qexample" + i).put("label", "payment " + i))
        }
        val inner = JSONObject()
            .put("collections", org.json.JSONArray())
            .put("prefs", JSONObject().put("selectedCurrency", "USD"))
            .put("labels", labels)
            .toString()
        return BackupCodec.encrypt(inner, "correct horse", 55, 1_700_000_000_000L)
    }

    private fun launch(): ImportBackUpActivity {
        val created = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        controller = created
        return created.get()
    }

    private fun awaitSeen(
        activity: ImportBackUpActivity,
        timeoutMs: Long = 10_000L,
        predicate: () -> Boolean,
    ): Set<String> {
        val seen = LinkedHashSet<String>()
        var met = false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            seen.addAll(snackbarTexts(activity))
            if (predicate()) {
                met = true
                break
            }
            Thread.sleep(20)
        }
        assertTrue("Timed out waiting for condition, saw " + seen, met)
        return seen
    }

    private fun snackbarTexts(activity: ImportBackUpActivity): List<String> {
        val found = ArrayList<String>()
        fun walk(view: View) {
            if (view.id == R.id.mainText && view is TextView && view.isShown) {
                val text = view.text?.toString().orEmpty()
                if (text.isNotEmpty()) found.add(text)
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return found
    }
}
