package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.PayNymPage
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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

/**
 * #580: when the WebView renderer dies, the screen stays open and shows
 * the status panel with Retry. PayNym offers Copy link, explorer pages
 * offer Close. Retry makes a new WebView and routes it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExplorerRendererGoneTest {

    private val activities = LiveActivities()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun admitSession() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { access }
                    single { PrefsUtil(app) }
                    single { ExplorerRepository() }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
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
            val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
            field.isAccessible = true
            field.setBoolean(null, false)
        }
    }

    private fun openPayNym(): ExplorerWebViewActivity {
        val intent = PayNymPage.intent(app, PayNymPage.urlFor("+91xTx93x3")!!)!!
        return activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, intent)).setup().get()
    }

    private fun openExplorer(): ExplorerWebViewActivity {
        val intent = Intent(app, ExplorerWebViewActivity::class.java)
            .putExtra(ExplorerWebViewActivity.EXTRA_URL, "https://example.com/tx/txid")
            .putExtra(ExplorerWebViewActivity.EXTRA_TITLE, "txid")
        return activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, intent)).setup().get()
    }

    private fun ExplorerWebViewActivity.web(): WebView = findViewById(R.id.webView)
    private fun ExplorerWebViewActivity.text(id: Int) = findViewById<TextView>(id).text.toString()

    @Test
    fun `PayNym renderer death shows the panel with Retry and Copy link`() {
        val a = openPayNym()
        val dead = a.web()
        a.onRendererGone(dead)
        assertFalse(a.isFinishing)
        assertFalse(a.isDestroyed)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.payNymStatus).visibility)
        assertEquals("The page stopped", a.text(R.id.payNymStatusTitle))
        assertEquals("Retry", a.text(R.id.payNymRetry))
        assertEquals("Copy link", a.text(R.id.payNymCopyLink))
        assertNull(dead.parent)
    }

    @Test
    fun `explorer renderer death shows the panel with Retry and Close, and Close finishes`() {
        val a = openExplorer()
        a.onRendererGone(a.web())
        assertFalse(a.isFinishing)
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.payNymStatus).visibility)
        assertEquals("The page stopped", a.text(R.id.payNymStatusTitle))
        assertEquals("Retry", a.text(R.id.payNymRetry))
        assertEquals("Close", a.text(R.id.payNymCopyLink))
        a.findViewById<View>(R.id.payNymCopyLink).performClick()
        assertTrue(a.isFinishing)
    }

    @Test
    fun `Retry after renderer death puts a new WebView in place`() {
        val a = openExplorer()
        val dead = a.web()
        a.onRendererGone(dead)
        a.findViewById<View>(R.id.payNymRetry).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val fresh = a.web()
        assertNotSame(dead, fresh)
        assertTrue(fresh.parent is ViewGroup)
        assertFalse(a.isFinishing)
    }

    @Test
    fun `the client overrides onRenderProcessGone and returns true`() {
        val web = sequenceOf(
            java.io.File("app/src/main/java/com/samourai/sentinel/ui/webview/ExplorerWebViewActivity.kt"),
            java.io.File("src/main/java/com/samourai/sentinel/ui/webview/ExplorerWebViewActivity.kt"),
        ).first { it.isFile }.readText()
        val handler = web.substringAfter("override fun onRenderProcessGone(").substringBefore("\n            }")
        assertTrue(web.contains("override fun onRenderProcessGone("))
        assertTrue(handler.contains("return true"))
    }
}
