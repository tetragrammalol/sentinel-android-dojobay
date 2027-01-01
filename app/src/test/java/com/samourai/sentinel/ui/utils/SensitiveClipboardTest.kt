package com.samourai.sentinel.ui.utils

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.fragments.QRBottomSheetDialog
import com.samourai.sentinel.ui.fragments.TransactionsDetailsBottomSheet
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
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
// Reuse Android versions that other tests already load, to limit test memory.
@Config(sdk = [24, 28, 34], application = Application::class)
class SensitiveClipboardTest {

    private lateinit var app: Application
    private lateinit var cm: ClipboardManager
    private var controller: ActivityController<AppCompatActivity>? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("", ""))
        GlobalContext.getOrNull()?.let { stopKoin() }
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        // Finish any timer this test left behind.
        advance(SensitiveClipboard.CLEAR_AFTER_MS)
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun text(): String {
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0).text?.toString().orEmpty()
    }

    private fun copy(value: String) {
        SensitiveClipboard.copy(app, cm, SensitiveClipboard.sensitivePlainText("label", value))
    }

    private fun assertSensitive(value: String) {
        assertEquals(value, text())
        assertTrue(cm.primaryClip!!.description.extras!!.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false))
    }

    @Test
    fun sensitiveCopyClearsAfterOneMinuteOnlyBeforeAndroid13() {
        copy("secret value")
        assertSensitive("secret value")
        advance(SensitiveClipboard.CLEAR_AFTER_MS - 1_000)
        assertEquals("secret value", text())
        advance(1_000)
        if (Build.VERSION.SDK_INT < 33) {
            assertEquals("", text())
        } else {
            assertEquals("secret value", text())
        }
    }

    @Test
    fun timedClearKeepsAClipboardThatSomeoneElseReplaced() {
        copy("secret value")
        cm.setPrimaryClip(ClipData.newPlainText("other", "copied elsewhere"))
        advance(SensitiveClipboard.CLEAR_AFTER_MS)
        assertEquals("copied elsewhere", text())

        // Even the same text is a different clip if we did not write it.
        copy("secret value")
        cm.setPrimaryClip(ClipData.newPlainText("label", "secret value"))
        advance(SensitiveClipboard.CLEAR_AFTER_MS)
        assertEquals("secret value", text())
    }

    @Test
    @Config(sdk = [24, 28])
    fun aNewSensitiveCopyStartsANewMinute() {
        copy("first")
        advance(40_000)
        copy("second")
        advance(40_000)
        assertEquals("second", text())
        advance(20_000)
        assertEquals("", text())
    }

    private fun host(): AppCompatActivity {
        val c = Robolectric.buildActivity(AppCompatActivity::class.java)
        c.get().setTheme(R.style.AppThemeV3)
        controller = c.setup()
        return c.get()
    }

    @Test
    @Config(sdk = [24])
    fun qrSheetMarksCopiedDataSensitive() {
        val activity = host()
        val sheet = QRBottomSheetDialog.newInstance("xpub-test-value", "Public key", "xpub")
        sheet.show(activity.supportFragmentManager, "qr")
        activity.supportFragmentManager.executePendingTransactions()
        sheet.requireView().findViewById<android.view.View>(R.id.qrDialogCopyToClipBoard).performClick()
        assertSensitive("xpub-test-value")
        assertEquals("xpub", cm.primaryClip!!.description.label.toString())
        advance(SensitiveClipboard.CLEAR_AFTER_MS)
        assertEquals(if (Build.VERSION.SDK_INT < 33) "" else "xpub-test-value", text())
    }

    @Test
    @Config(sdk = [24])
    fun transactionDetailsMarkCopiedTextSensitive() {
        val activity = host()
        // Attach the fragment without creating its view, which needs the
        // whole transaction service graph.
        val sheet = objectFragment(activity)
        val view = TextView(activity).apply { text = "transaction label and hash" }
        val method = TransactionsDetailsBottomSheet::class.java.getDeclaredMethod("copyToClipBoard", TextView::class.java)
        method.isAccessible = true
        method.invoke(sheet, view)
        assertSensitive("transaction label and hash")
    }

    private fun objectFragment(activity: AppCompatActivity): TransactionsDetailsBottomSheet {
        val attached = androidx.fragment.app.Fragment()
        activity.supportFragmentManager.beginTransaction().add(attached, "host").commitNow()
        val field = androidx.fragment.app.Fragment::class.java.getDeclaredField("mHost")
        field.isAccessible = true
        val sheet = TransactionsDetailsBottomSheet()
        field.set(sheet, field.get(attached))
        return sheet
    }

    @Test
    @Config(sdk = [34])
    fun psbtAndUtxoCopiesUseSensitiveClipboard() {
        val psbt = source("ui/collectionDetails/send/SendFragment.kt")
            .substringAfter("psbtCopyBtn.setOnClickListener")
            .substringBefore("// #612")
        assertTrue(psbt.contains("SensitiveClipboard.sensitivePlainText(\"PSBT\", psbt)"))
        assertTrue(psbt.contains("SensitiveClipboard.copy(context, cm, clipData)"))
        assertFalse(psbt.contains("setPrimaryClip"))

        val tx = source("ui/fragments/TransactionsDetailsBottomSheet.kt")
            .substringAfter("private fun copyToClipBoard")
            .substringBefore("override fun onDestroy")
        assertTrue(tx.contains("SensitiveClipboard.copy(context, cm, clipData)"))
    }

    private fun source(relative: String): String =
        listOf(
            File("src/main/java/com/samourai/sentinel/$relative"),
            File("app/src/main/java/com/samourai/sentinel/$relative"),
        ).first { it.isFile }.readText()
}
