package com.samourai.sentinel.ui.webview

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import timber.log.Timber
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #580: browser data left by the explorer and PayNym pages (cookies, the
 * HTTP cache, DOM storage, form data and HTTP auth data) belongs to the
 * app, not to one wallet. Erase removes it, so a page opened for the next
 * wallet cannot recognise the previous one.
 *
 * The wipe runs on the main thread, because the WebView APIs need it.
 * Erase also leaves a marker file in noBackupFilesDir. Preferences are
 * cleared by Erase, so the marker is a file, which that clearing does not
 * touch. While the marker exists, the next explorer WebView clears the
 * browser data again before its first load. That covers a wipe that could
 * not run, for example when the main thread did not answer in time, and a
 * process death before the wipe finished.
 */
internal object BrowserData {

    /** Marker file name inside noBackupFilesDir. Holds no data. */
    const val MARKER_NAME = "browser_data_clear_pending"

    /** How long Erase waits for the main thread to run the wipe. */
    private const val MAIN_THREAD_WAIT_MS = 5_000L

    fun marker(noBackupDir: File): File = File(noBackupDir, MARKER_NAME)

    fun isClearPending(noBackupDir: File): Boolean = marker(noBackupDir).exists()

    /** Writes the marker. Returns false when it could not be written. */
    fun markClearPending(noBackupDir: File): Boolean = try {
        noBackupDir.mkdirs()
        marker(noBackupDir).exists() || marker(noBackupDir).createNewFile()
    } catch (e: Exception) {
        Timber.e("Erase: could not mark the browser data for clearing: %s", e.javaClass.simpleName)
        false
    }

    /**
     * Called from the shared Erase, on its IO thread or any other thread.
     * Never throws: a browser data failure must not stop the wallet erase.
     * The marker is written first, so a wipe that fails or times out is
     * repeated by the next explorer WebView.
     */
    fun clearForErase(context: Context, noBackupDir: File) {
        try {
            markClearPending(noBackupDir)
            // The marker stays until an explorer WebView has cleared the
            // data again before its first load: cookie removal finishes
            // asynchronously, and a page still open during Erase could
            // write data back before it is destroyed.
            val wipe = { clearAll(context.applicationContext, null) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                wipe()
                return
            }
            val done = CountDownLatch(1)
            val posted = Handler(Looper.getMainLooper()).post {
                try {
                    wipe()
                } finally {
                    done.countDown()
                }
            }
            if (posted && !done.await(MAIN_THREAD_WAIT_MS, TimeUnit.MILLISECONDS)) {
                Timber.w("Erase: the browser data wipe did not finish in time; the next page clears it")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Timber.e("Erase: could not clear the browser data: %s", e.javaClass.simpleName)
        }
    }

    /**
     * Before the first load of an explorer WebView: when Erase left the
     * marker, clear the browser data on this WebView, then remove the
     * marker. Returns false when the data could not be cleared; the marker
     * then stays for the next try.
     */
    fun clearBeforeFirstLoadIfPending(context: Context, webView: WebView): Boolean {
        val noBackupDir = context.noBackupFilesDir
        if (!isClearPending(noBackupDir)) return true
        if (!clearAll(context.applicationContext, webView)) return false
        return marker(noBackupDir).delete() || !marker(noBackupDir).exists()
    }

    /**
     * Clears cookies, DOM storage, form data, HTTP auth data and the HTTP
     * cache. The cache needs a WebView: [live] when the caller has one,
     * otherwise a short-lived one made for the wipe. Main thread only.
     * Returns true when every step ran without error.
     */
    @Suppress("DEPRECATION")
    fun clearAll(context: Context, live: WebView?): Boolean {
        var ok = true
        fun step(name: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                ok = false
                Timber.e("Browser data: could not clear %s: %s", name, e.javaClass.simpleName)
            }
        }
        step("cookies") {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        step("DOM storage") { WebStorage.getInstance().deleteAllData() }
        step("form and HTTP auth data") {
            val db = WebViewDatabase.getInstance(context)
            // Deprecated but still the only way to clear saved form data, including on API 24 and 25.
            // WebView.clearFormData() only removes the autocomplete popup.
            db.clearFormData()
            db.clearHttpAuthUsernamePassword()
        }
        var temporary: WebView? = null
        step("cache") {
            if (live == null) {
                val created = WebView(context)
                temporary = created
                created.settings.allowContentAccess = false
                created.settings.allowFileAccess = false
            }
            val view = live ?: temporary!!
            view.clearCache(true)
            view.clearHistory()
            view.clearFormData()
        }
        temporary?.let { view -> step("temporary WebView") { view.destroy() } }
        return ok
    }
}
