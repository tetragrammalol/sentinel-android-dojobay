package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.crypto.BackupCodec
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * #825: a backup envelope pasted or typed into the password field is
 * moved to the backup box; an ordinary password with braces or quotes
 * stays put; an empty clipboard paste says so; the guard logs nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportPasswordGuardTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private var savedPinHash: String? = null
    private var savedPinKey: String? = null
    private var savedPinEnabled: Boolean? = null
    private var savedAdmitted = false
    private var savedLastPin = 0L
    private var controller: ActivityController<ImportBackUpActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        savedPinHash = prefs.pinHash
        savedPinKey = prefs.pinKeyMaterial
        savedPinEnabled = prefs.pinEnabled
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        savedAdmitted = staticBoolean("sessionAdmitted")
        savedLastPin = staticLong("lastPin")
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
        prefs.pinHash = savedPinHash
        prefs.pinKeyMaterial = savedPinKey
        prefs.pinEnabled = savedPinEnabled
        staticBoolean("sessionAdmitted", savedAdmitted)
        staticLong("lastPin", savedLastPin)
    }

    @Test
    fun `only backup shaped text counts as an envelope`() {
        assertTrue(looksLikeBackupEnvelope("""{"format":3,"version":55,"time":1,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("""{"version":2,"time":1,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("""{"external":true,"payload":"abc"}"""))
        assertTrue(looksLikeBackupEnvelope("  {\"time\":1,\"payload\":\"x\"}  "))
        assertFalse(looksLikeBackupEnvelope("""{"payload":"x"}"""))
        assertFalse(looksLikeBackupEnvelope("""p@ss{"word"}"""))
        assertFalse(looksLikeBackupEnvelope("""{"quoted":"password"}"""))
        assertFalse(looksLikeBackupEnvelope(""))
        assertFalse(looksLikeBackupEnvelope("correct horse battery staple"))
    }

    @Test
    fun `an envelope typed into the password field moves to the backup box`() {
        val activity = launch()
        val valid = BackupCodec.encrypt(VALID_INNER, PASSWORD, 55, 1_700_000_000_000L)
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        password.setText(valid)
        awaitCondition {
            activity.findViewById<View>(R.id.importStartBtn).visibility == View.VISIBLE &&
                activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
                    .contains(activity.getString(R.string.import_backup_loaded))
        }
        assertEquals("", password.text.toString())
        val card = activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString()
        assertTrue(card.startsWith(activity.getString(R.string.import_backup_loaded)))
        assertTrue(snackbarTexts(activity).contains(activity.getString(R.string.import_backup_moved_note)))
    }

    @Test
    fun `a password with braces or quotes is not rerouted`() {
        val activity = launch()
        val password = activity.findViewById<TextInputEditText>(R.id.importPasswordInput)
        val typed = "p@ss{\"word\"}"
        password.setText(typed)
        ShadowLooper.idleMainLooper()
        assertEquals(typed, password.text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.importPayloadTextView).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.importStartBtn).visibility)
        assertTrue(snackbarTexts(activity).isEmpty())
    }

    @Test
    fun `an empty clipboard paste says so`() {
        val activity = launch()
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("empty", ""))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            listOf(activity.getString(R.string.import_clipboard_empty)),
            snackbarTexts(activity),
        )
    }

    @Test
    fun `a clip with no text counts as empty`() {
        val activity = launch()
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("empty", null))
        activity.findViewById<View>(R.id.importPastePayloadBtn).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            listOf(activity.getString(R.string.import_clipboard_empty)),
            snackbarTexts(activity),
        )
    }

    @Test
    fun `the guard helper logs nothing`() {
        val shape = source("app/src/main/java/com/samourai/sentinel/ui/settings/BackupEnvelopeShape.kt")
        assertFalse(shape.contains("Timber"))
        assertFalse(shape.contains("Log."))
        assertFalse(shape.contains("println"))
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/settings/ImportBackUpActivity.kt")
        val guard = activity.substringAfter("addTextChangedListener(afterTextChanged = {")
            .substringBefore("binding.importPastePayloadBtn.setOnClickListener")
        assertTrue(guard.contains("looksLikeBackupEnvelope(typed)"))
        assertFalse(guard.contains("Timber"))
        assertFalse(guard.contains("Log."))
        assertFalse(guard.contains("println"))
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            if (predicate()) return
            Thread.sleep(20)
        }
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun snackbarTexts(activity: ImportBackUpActivity): List<String> {
        val found = ArrayList<String>()
        fun walk(view: View) {
            if (view.id == R.id.mainText && view is TextView && view.isShown) {
                val text = view.text?.toString().orEmpty()
                if (text.isNotEmpty()) found.add(text)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(activity.window.decorView)
        return found
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun launch(): ImportBackUpActivity {
        val created = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        controller = created
        return created.get()
    }

    private fun staticBoolean(name: String): Boolean {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.getBoolean(null)
    }

    private fun staticBoolean(name: String, value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setBoolean(null, value)
    }

    private fun staticLong(name: String): Long {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.getLong(null)
    }

    private fun staticLong(name: String, value: Long) {
        val field = AccessFactory::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.setLong(null, value)
    }

    companion object {
        private const val PASSWORD = "correct horse"
        private const val VALID_INNER = """{"collections":[],"prefs":{"selectedCurrency":"USD"}}"""
    }
}
