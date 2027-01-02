package com.samourai.sentinel.ui.webview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #580: the explorer and PayNym WebView turns off content and file
 * access before its first load, routes loopback hosts through the proxy,
 * does not use Safe Browsing, handles renderer death, and never clears
 * the process-wide proxy override.
 */
class ExplorerHardeningTest {

    private val web = source("app/src/main/java/com/samourai/sentinel/ui/webview/ExplorerWebViewActivity.kt")

    /** The body of load(), up to and including its first loadUrl call. */
    private fun load(): String = web.substringAfter("private fun load() {")
        .substringBefore("pageView.loadUrl(url)") + "pageView.loadUrl(url)"

    @Test
    fun `content and file access are off before the first load`() {
        val load = load()
        val file = load.indexOf("allowFileAccess = false")
        val content = load.indexOf("allowContentAccess = false")
        val first = load.indexOf("loadUrl(")
        assertTrue("allowFileAccess is not turned off in load()", file >= 0)
        assertTrue("allowContentAccess is not turned off in load()", content >= 0)
        assertTrue("the first load comes after the flags", first >= 0 && first > file && first > content)
        assertFalse(web.contains("allowFileAccess = true"))
        assertFalse(web.contains("allowContentAccess = true"))
    }

    @Test
    fun `the proxy config removes the implicit loopback bypass`() {
        val proxy = web.substringAfter("private fun setProxy()").substringBefore("private fun proxyFailed")
        assertTrue(proxy.contains(".removeImplicitRules()"))
        assertTrue(proxy.indexOf(".removeImplicitRules()") < proxy.indexOf(".build()"))
    }

    @Test
    fun `Safe Browsing is off for this screen and is not started`() {
        assertFalse(web.contains("startSafeBrowsing"))
        assertTrue(load().contains("safeBrowsingEnabled = false"))
        assertTrue(load().indexOf("safeBrowsingEnabled = false") < load().indexOf("loadUrl("))
    }

    @Test
    fun `renderer death is handled and keeps the app open`() {
        val handler = web.substringAfter("override fun onRenderProcessGone(")
            .substringBefore("}")
        assertTrue(handler.contains("onRendererGone(view)"))
        assertTrue(handler.contains("return true"))
        val gone = web.substringAfter("internal fun onRendererGone(").substringBefore("private fun showRendererGonePanel")
        assertTrue(gone.contains("removeView(view)"))
        assertTrue(gone.contains("view.destroy()"))
        assertTrue(gone.contains("payNymTimer.removeCallbacks(payNymTimeout)"))
    }

    @Test
    fun `Retry after renderer death makes a new WebView and routes again before loading`() {
        val retry = web.substringAfter("private fun retryAfterRendererGone()").substringBefore("override fun onCreateOptionsMenu")
        assertTrue(retry.contains("WebView(this)"))
        assertTrue(retry.contains("rendererGone = false"))
        assertTrue(retry.contains("beginRouting()"))
        assertFalse(retry.contains("loadUrl"))
        assertFalse(retry.contains("load()"))
    }

    @Test
    fun `the proxy override is never cleared`() {
        assertFalse(web.contains("clearProxyOverride"))
        val erase = source("app/src/main/java/com/samourai/sentinel/ui/settings/WalletErase.kt")
        val data = source("app/src/main/java/com/samourai/sentinel/ui/webview/BrowserData.kt")
        assertFalse(erase.contains("clearProxyOverride"))
        assertFalse(data.contains("clearProxyOverride"))
        assertFalse(data.contains("ProxyController"))
    }

    @Test
    fun `both erase paths clear the browser data through the shared erase`() {
        val erase = source("app/src/main/java/com/samourai/sentinel/ui/settings/WalletErase.kt")
        assertTrue(erase.contains("clearBrowserData()"))
        assertTrue(erase.indexOf("prefsUtil.clearAll()") < erase.lastIndexOf("clearBrowserData()"))
        val settings = source("app/src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt")
        val lock = source("app/src/main/java/com/samourai/sentinel/ui/EntryActivity.kt")
        assertTrue(settings.contains("BrowserData.clearForErase("))
        assertTrue(lock.contains("BrowserData.clearForErase("))
    }

    @Test
    fun `a WebView clears pending browser data before its first load`() {
        val load = load()
        val clear = load.indexOf("BrowserData.clearBeforeFirstLoadIfPending(")
        assertTrue(clear >= 0)
        assertTrue(clear < load.indexOf("loadUrl("))
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("source not found from ${File(".").absolutePath}: $relative")
        return file.readText()
    }
}
