package com.samourai.sentinel.ui.webview

import android.app.Application
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewDatabase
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
import org.robolectric.Shadows.shadowOf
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

    @Test
    @Config(sdk = [24, 34])
    fun `erase clears saved web form data from the WebView database`() {
        val db = shadowOf(WebViewDatabase.getInstance(app))
        db.resetClearFormData()
        assertFalse(db.wasClearFormDataCalled())
        erase { BrowserData.clearForErase(app, app.noBackupFilesDir) }
        assertTrue(db.wasClearFormDataCalled())

        // The next WebView repeats the clear before its first load.
        db.resetClearFormData()
        val view = WebView(app)
        try {
            assertTrue(BrowserData.clearBeforeFirstLoadIfPending(app, view))
            assertTrue(db.wasClearFormDataCalled())
            assertFalse(shadowOf(view).wasDestroyCalled())
        } finally {
            view.destroy()
        }
    }
}
