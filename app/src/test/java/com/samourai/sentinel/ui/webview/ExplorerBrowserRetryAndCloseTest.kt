package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewDatabase
import android.widget.PopupMenu
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.PayNymPage
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView

@Implements(WebView::class)
class BrowserRetryWebViewShadow : ShadowWebView() {
    @RealObject
    private lateinit var real: WebView

    @Implementation
    protected override fun clearCache(includeDiskFiles: Boolean) {
        cleared.add(Snapshot(real, real.settings.allowContentAccess, real.settings.allowFileAccess))
        if (failClear) throw IllegalStateException("synthetic clear failure")
        super.clearCache(includeDiskFiles)
    }

    @Implementation
    protected override fun loadUrl(url: String) {
        loads.add(url)
        super.loadUrl(url)
    }

    data class Snapshot(val view: WebView, val contentAccess: Boolean, val fileAccess: Boolean)

    companion object {
        var failClear = false
        val cleared = mutableListOf<Snapshot>()
        val loads = mutableListOf<String>()
        fun reset() {
            failClear = false
            cleared.clear()
            loads.clear()
        }
    }
}

@Implements(ProxyController::class)
class BrowserRetryProxyControllerShadow {
    companion object {
        @JvmStatic
        @Implementation
        fun getInstance(): ProxyController = object : ProxyController() {
            override fun setProxyOverride(proxyConfig: ProxyConfig, executor: Executor, listener: Runnable) {
                executor.execute { listener.run() }
            }

            override fun clearProxyOverride(executor: Executor, listener: Runnable) {
                throw AssertionError("the proxy override must not be cleared")
            }
        }
    }
}

/**
 * #580: Retry after a failed browser-data clear, closing on early returns,
 * and keeping a dead or previously used WebView from loading.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [BrowserRetryWebViewShadow::class, BrowserRetryProxyControllerShadow::class, ShadowWebViewFeatureProxySupported::class],
    instrumentedPackages = ["androidx.webkit"],
)
class ExplorerBrowserRetryAndCloseTest {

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
        resetBrowser()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            BrowserRetryWebViewShadow.reset()
            BrowserData.marker(app.noBackupFilesDir).delete()
            setTor(false)
            if (GlobalContext.getOrNull() != null) stopKoin()
            val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
            field.isAccessible = true
            field.setBoolean(null, false)
        }
    }

    private val page = "https://example.com/tx/txid"
    private val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }

    private fun setTor(on: Boolean) {
        proxyField.set(
            SentinelTorManager,
            if (on) Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 9050)) else null,
        )
        val f = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(SentinelTorManager) as MutableLiveData<TorState>).value =
            TorState().apply {
                state = if (on) EnumTorState.ON else EnumTorState.OFF
                progressIndicator = if (on) 100 else 0
            }
    }

    private fun resetBrowser() {
        BrowserRetryWebViewShadow.reset()
        BrowserData.marker(app.noBackupFilesDir).delete()
        SentinelState.selectedTx = null
        PrefsUtil(app).enableTor = false
        setTor(false)
    }

    private fun explorerIntent() = Intent(app, ExplorerWebViewActivity::class.java)
        .putExtra(ExplorerWebViewActivity.EXTRA_URL, page)
        .putExtra(ExplorerWebViewActivity.EXTRA_TITLE, "txid")

    private fun open(intent: Intent = explorerIntent()): ExplorerWebViewActivity {
        val activity = activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, intent)).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun ExplorerWebViewActivity.web(): WebView = binding.webView
    private fun ExplorerWebViewActivity.status(): View = findViewById(R.id.payNymStatus)
    private fun pending() = BrowserData.isClearPending(app.noBackupFilesDir)

    @Test
    fun `Retry after a failed browser data clear shows the explorer page again`() {
        BrowserData.markClearPending(app.noBackupFilesDir)
        BrowserRetryWebViewShadow.failClear = true
        val a = open()
        assertEquals(View.INVISIBLE, a.web().visibility)
        assertEquals(View.VISIBLE, a.status().visibility)
        assertNull(shadowOf(a.web()).lastLoadedUrl)

        // A second failure keeps the page hidden and the panel available.
        a.findViewById<View>(R.id.payNymRetry).performClick()
        assertEquals(View.INVISIBLE, a.web().visibility)
        assertEquals(View.VISIBLE, a.status().visibility)
        assertNull(shadowOf(a.web()).lastLoadedUrl)
        assertTrue(pending())

        BrowserRetryWebViewShadow.failClear = false
        a.findViewById<View>(R.id.payNymRetry).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(page, shadowOf(a.web()).lastLoadedUrl)
        assertEquals(View.VISIBLE, a.web().visibility)
        assertEquals(View.GONE, a.status().visibility)
        assertFalse(pending())
    }

    private fun assertEarlyCloseDestroysWebView(intent: Intent) {
        val a = open(intent)
        assertTrue(a.isFinishing)
        val inflated = a.findViewById<WebView>(R.id.webView)
        assertNotNull(inflated)
        assertFalse(shadowOf(inflated).wasDestroyCalled())
        activities.closeAll()
        assertTrue(a.isDestroyed)
        assertTrue(shadowOf(inflated).wasDestroyCalled())
        assertTrue(BrowserRetryWebViewShadow.loads.isEmpty())
    }

    @Test
    fun `closing without a URL or a transaction destroys the inflated WebView`() {
        assertEarlyCloseDestroysWebView(Intent(app, ExplorerWebViewActivity::class.java))
    }

    @Test
    fun `closing an invalid PayNym link destroys the inflated WebView`() {
        assertEarlyCloseDestroysWebView(
            Intent(app, ExplorerWebViewActivity::class.java)
                .putExtra(ExplorerWebViewActivity.EXTRA_PAGE, PayNymPage.PAGE_KIND)
                .putExtra(ExplorerWebViewActivity.EXTRA_URL, page)
        )
    }

    @Test
    fun `closing after Retry destroys the replacement WebView`() {
        val a = open()
        val dead = a.web()
        a.onRendererGone(dead)
        a.findViewById<View>(R.id.payNymRetry).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val fresh = findWebView(a.window.decorView)
        assertNotNull(fresh)
        assertNotSame(dead, fresh)
        assertFalse(shadowOf(fresh!!).wasDestroyCalled())
        activities.closeAll()
        assertTrue(shadowOf(fresh).wasDestroyCalled())
    }

    private fun findWebView(v: View): WebView? {
        if (v is WebView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val found = findWebView(v.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun watchTor(a: ExplorerWebViewActivity) {
        val menu = PopupMenu(a, a.window.decorView).menu
        a.onCreateOptionsMenu(menu)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `Tor becoming ready after renderer death does not load into the dead WebView`() {
        val a = open()
        assertEquals(page, shadowOf(a.web()).lastLoadedUrl)
        watchTor(a)
        // Prove that the observer does load through Tor while the renderer is alive.
        val initialLoads = BrowserRetryWebViewShadow.loads.size
        setTor(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(BrowserRetryWebViewShadow.loads.size > initialLoads)
        val loadsBeforeDeath = BrowserRetryWebViewShadow.loads.toList()

        val dead = a.web()
        val client = dead.webViewClient
        a.onRendererGone(dead)
        assertTrue(shadowOf(dead).wasDestroyCalled())

        // A pending clear would be consumed if load() went past its guard.
        BrowserData.markClearPending(app.noBackupFilesDir)
        a.intent.putExtra(ExplorerWebViewActivity.EXTRA_URL, "https://example.com/tx/later")
        setTor(false)
        setTor(true)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(loadsBeforeDeath, BrowserRetryWebViewShadow.loads)
        assertSame(client, dead.webViewClient)
        assertTrue(pending())
        assertEquals(View.VISIBLE, a.status().visibility)

        // Only Retry loads again, in a new WebView.
        a.findViewById<View>(R.id.payNymRetry).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val fresh = findWebView(a.window.decorView)
        assertNotNull(fresh)
        assertNotSame(dead, fresh)
        assertEquals("https://example.com/tx/later", shadowOf(fresh!!).lastLoadedUrl)
        assertEquals(page, shadowOf(dead).lastLoadedUrl)
        assertFalse(pending())
    }

    @Test
    fun `a failed browser data clear keeps the marker and loads nothing until a later clear succeeds`() {
        BrowserData.markClearPending(app.noBackupFilesDir)
        CookieManager.getInstance().setCookie("http://example.onion", "seen=1")
        BrowserRetryWebViewShadow.failClear = true

        val direct = WebView(app)
        assertFalse(BrowserData.clearBeforeFirstLoadIfPending(app, direct))
        assertTrue(pending())
        direct.destroy()

        val a = open()
        assertTrue(pending())
        assertNull(shadowOf(a.web()).lastLoadedUrl)
        assertTrue(BrowserRetryWebViewShadow.loads.isEmpty())
        assertEquals(View.VISIBLE, a.status().visibility)

        a.findViewById<View>(R.id.payNymRetry).performClick()
        assertTrue(pending())
        assertTrue(BrowserRetryWebViewShadow.loads.isEmpty())

        BrowserRetryWebViewShadow.failClear = false
        a.findViewById<View>(R.id.payNymRetry).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(pending())
        assertNull(CookieManager.getInstance().getCookie("http://example.onion"))
        assertEquals(listOf(page), BrowserRetryWebViewShadow.loads)
    }

    @Test
    fun `the temporary WebView used by Erase turns off file and content access and clears HTTP auth data`() {
        val db = WebViewDatabase.getInstance(app)
        db.setHttpAuthUsernamePassword("example.com", "realm", "synthetic-user", "synthetic-password")
        assertTrue(BrowserData.clearAll(app, null))
        assertFalse(db.hasHttpAuthUsernamePassword())

        assertEquals(1, BrowserRetryWebViewShadow.cleared.size)
        val snapshot = BrowserRetryWebViewShadow.cleared.single()
        assertFalse(snapshot.contentAccess)
        assertFalse(snapshot.fileAccess)
        assertNull(shadowOf(snapshot.view).lastLoadedUrl)
        assertTrue(shadowOf(snapshot.view).wasDestroyCalled())
        assertTrue(shadowOf(snapshot.view).wasClearFormDataCalled())
    }
}
