package com.samourai.sentinel.ui.dojo

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.SensitiveClipboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** #789: Dojo credential copies are marked sensitive on the clipboard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoCredentialsSensitiveClipboardTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var app: Application
    private val onion = "d".repeat(56) + ".onion"

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        GlobalContext.getOrNull()?.let { stopKoin() }
        prefs = PrefsUtil(app)
        prefs.clearAll()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { ApiService() }
                    single { DojoUtility() }
                }
            )
        }
        KoinJavaComponent.get(DojoUtility::class.java).setDojoPayload(
            """{"pairing":{"type":"dojo.api","version":"1.0.0","apikey":"synthetic-node-key","url":"http://$onion/v2"}}""",
        )
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            DojoUtility.skipAsyncPayloadRead = false
            File(app.filesDir, "app_wallet/dojo.payload").delete()
            File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun copyingTheApiKeyMarksTheClipSensitive() {
        val sheet = show()
        sheet.requireView().findViewById<View>(R.id.dojoCopyApiKeyButton).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val clip = clipboard().primaryClip
        assertNotNull(clip)
        assertEquals("synthetic-node-key", clip!!.getItemAt(0).text.toString())
        assertTrue(clip.description.extras?.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false) == true)
    }

    @Test
    fun copyingThePairingPayloadMarksTheClipSensitive() {
        val sheet = show()
        sheet.requireView().findViewById<View>(R.id.dojoCopyPayloadButton).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val clip = clipboard().primaryClip
        assertNotNull(clip)
        assertTrue(clip!!.getItemAt(0).text.toString().contains("synthetic-node-key"))
        assertTrue(clip.description.extras?.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false) == true)
    }

    private fun clipboard() = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun show(): DojoCredentialsBottomSheet {
        val activity = activities.track(Robolectric.buildActivity(AppCompatActivity::class.java))
            .also { it.get().setTheme(R.style.AppThemeV3) }
            .setup()
            .get()
        val sheet = DojoCredentialsBottomSheet()
        sheet.show(activity.supportFragmentManager, "dojo_sensitive_clip")
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        return sheet
    }
}
