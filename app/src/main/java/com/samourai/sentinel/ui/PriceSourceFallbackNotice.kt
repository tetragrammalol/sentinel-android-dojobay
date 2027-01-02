package com.samourai.sentinel.ui

import android.os.Handler
import android.os.Looper
import com.google.android.material.snackbar.Snackbar
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.lang.ref.WeakReference

/** #920: one-time, non-blocking note after an unavailable saved price source was replaced. */
internal object PriceSourceFallbackNotice {
    private var resumed: WeakReference<SentinelActivity>? = null

    fun notifyPending() {
        Handler(Looper.getMainLooper()).post {
            resumed?.get()?.let { show(it, it.priceSourceNoticePrefs()) }
        }
    }

    fun onResumed(activity: SentinelActivity, prefs: PrefsUtil, reload: () -> Unit) {
        resumed = WeakReference(activity)
        reload()
        activity.window.decorView.post {
            if (resumed?.get() === activity) show(activity, prefs)
        }
    }

    fun onPaused(activity: SentinelActivity) {
        if (resumed?.get() === activity) resumed = null
    }

    internal fun take(prefs: PrefsUtil): Boolean = synchronized(this) {
        if (prefs.priceSourceFallbackPending != true) return false
        prefs.priceSourceFallbackPending = false
        true
    }

    private fun show(activity: SentinelActivity, prefs: PrefsUtil) {
        if (activity.isFinishing || activity.isDestroyed ||
            activity.priceSourceNoticeLocked()) return
        val content = activity.findViewById<android.view.View>(android.R.id.content) ?: return
        if (take(prefs) && prefs.exchangeSelection == "coingecko.com") {
            Snackbar.make(content, R.string.price_source_fallback_notice, Snackbar.LENGTH_LONG).show()
        }
    }
}
