package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #789: explorer copies of the transaction id and page URL are marked sensitive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExplorerSensitiveClipboardTest {

    private val activities = LiveActivities()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var access: AccessFactory

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        access = AccessFactory.getInstance(app)
        setSessionAdmitted(true)
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { access }
                    single { PrefsUtil(app) }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { ExplorerRepository() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (GlobalContext.getOrNull() != null) stopKoin()
            setSessionAdmitted(false)
        }
    }

    @Test
    fun copyTransactionIdMarksTheClipSensitive() {
        val activity = open()
        val menu = shadowOf(activity).optionsMenu
        assertNotNull(menu)
        activity.onOptionsItemSelected(menu.findItem(R.id.menu_web_copy_tx))
        val clip = clipboard().primaryClip
        assertNotNull(clip)
        assertEquals("txid", clip!!.getItemAt(0).text.toString())
        assertTrue(clip.description.extras?.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false) == true)
    }

    @Test
    fun copyPageUrlMarksTheClipSensitive() {
        val activity = open()
        val web = activity.findViewById<android.webkit.WebView>(R.id.webView)
        web.loadUrl("https://example.com/tx/txid")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val menu = shadowOf(activity).optionsMenu
        assertNotNull(menu)
        activity.onOptionsItemSelected(menu.findItem(R.id.menu_web_copy_url))
        val clip = clipboard().primaryClip
        assertNotNull(clip)
        assertTrue(clip!!.description.extras?.getBoolean(SensitiveClipboard.EXTRA_IS_SENSITIVE, false) == true)
    }

    private fun clipboard() = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun open(): ExplorerWebViewActivity {
        val activity = activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, pageIntent())).setup().get()
        activity.invalidateOptionsMenu()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return activity
    }

    private fun pageIntent(): Intent =
        Intent(app, ExplorerWebViewActivity::class.java)
            .putExtra(ExplorerWebViewActivity.EXTRA_URL, "https://example.com/tx/txid")
            .putExtra(ExplorerWebViewActivity.EXTRA_TITLE, "txid")

    private fun setSessionAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }
}
