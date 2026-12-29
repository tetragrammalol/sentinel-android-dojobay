package com.samourai.sentinel.ui.webview

import android.app.Application
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.MemorySealMarker
import com.samourai.sentinel.ui.settings.eraseWalletData
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #580: Erase clears the explorer and PayNym browser data, leaves a
 * marker that survives the preference clearing, and the next explorer
 * WebView clears again before its first load.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowserDataEraseTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        BrowserData.marker(app.noBackupFilesDir).delete()
    }

    @After
    fun tearDown() {
        BrowserData.marker(app.noBackupFilesDir).delete()
        CookieManager.getInstance().removeAllCookies(null)
    }

    private fun erase(clearBrowserData: () -> Unit) {
        eraseWalletData(
            payloadFilesDir = app.filesDir,
            noBackupDir = app.noBackupFilesDir,
            prefsUtil = prefs,
            eraseStoredRows = {},
            erasePayloadFiles = {},
            clearDojo = {},
            resetCollections = {},
            marker = MemorySealMarker(),
            access = AccessFactory.getInstance(null),
            clearBrowserData = clearBrowserData,
        )
    }

    @Test
    fun `erase clears cookies and leaves the marker after the preferences are cleared`() {
        CookieManager.getInstance().setCookie("http://example.onion", "seen=1")
        prefs.pinEnabled = true
        erase { BrowserData.clearForErase(app, app.noBackupFilesDir) }
        assertTrue(prefs.pinEnabled != true)
        assertNull(CookieManager.getInstance().getCookie("http://example.onion"))
        assertTrue(BrowserData.isClearPending(app.noBackupFilesDir))
    }

    @Test
    fun `a browser data failure does not stop the wallet erase`() {
        prefs.pinEnabled = true
        erase { throw IllegalStateException("synthetic") }
        assertTrue(prefs.pinEnabled != true)
    }

    @Test
    fun `the next WebView clears before its first load and then removes the marker`() {
        BrowserData.markClearPending(app.noBackupFilesDir)
        CookieManager.getInstance().setCookie("http://example.onion", "seen=1")
        val view = WebView(app)
        assertTrue(BrowserData.clearBeforeFirstLoadIfPending(app, view))
        assertNull(CookieManager.getInstance().getCookie("http://example.onion"))
        assertFalse(BrowserData.isClearPending(app.noBackupFilesDir))
        view.destroy()
    }

    @Test
    fun `without the marker the next WebView leaves browser data alone`() {
        CookieManager.getInstance().setCookie("http://example.onion", "seen=1")
        val view = WebView(app)
        assertTrue(BrowserData.clearBeforeFirstLoadIfPending(app, view))
        assertTrue(CookieManager.getInstance().getCookie("http://example.onion")?.contains("seen=1") == true)
        view.destroy()
    }
}
