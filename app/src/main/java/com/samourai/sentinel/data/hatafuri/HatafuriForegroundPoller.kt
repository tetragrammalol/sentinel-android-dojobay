package com.samourai.sentinel.data.hatafuri

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.utils.Preferences
import com.samourai.sentinel.ui.utils.PrefsUtil
import timber.log.Timber
import kotlin.reflect.KProperty

/** #921: process-wide gate. Null means no application lifecycle is attached, as in isolated tests. */
internal object HatafuriForeground {
    @Volatile private var foreground: Boolean? = null

    fun set(value: Boolean) {
        foreground = value
    }

    fun allowed(): Boolean = foreground != false

    internal fun resetForTest() {
        foreground = null
    }
}

/**
 * #921: polls Hatafuri about every ten minutes, only while the process
 * is started. Registered on ProcessLifecycleOwner. No work manager,
 * alarm, service or wake lock.
 */
internal class HatafuriForegroundPoller(
    private val prefs: PrefsUtil,
    private val lastAttempt: () -> Long?,
    private val poll: () -> Unit,
    private val cancel: () -> Unit,
    private val torReady: () -> Boolean = { SentinelTorManager.isTorReady() },
    private val observeTor: Boolean = true,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) : DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private val tick = Runnable { check() }
    private var waitingForTor = false
    private val torObserver = Observer<TorState> {
        if (active && waitingForTor && torReady()) {
            waitingForTor = false
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
    }
    private val listener = object : Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: KProperty<*>) {
            if (property.name in setOf("exchangeSelection", "selectedCurrency", "fiatDisabled", "hatafuriOnion", "testnet")) {
                handler.post {
                    if (active) {
                        handler.removeCallbacks(tick)
                        // Give the Settings action that changed the source time to start its own fetch.
                        handler.postDelayed(tick, START_DELAY_MS)
                    }
                }
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (active) return
        active = true
        HatafuriForeground.set(true)
        prefs.addListener(listener)
        if (observeTor) SentinelTorManager.getTorStateLiveData().observeForever(torObserver)
        handler.postDelayed(tick, START_DELAY_MS)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!active) return
        active = false
        HatafuriForeground.set(false)
        prefs.removeListener(listener)
        if (observeTor) SentinelTorManager.getTorStateLiveData().removeObserver(torObserver)
        handler.removeCallbacksAndMessages(null)
        cancel()
    }

    private fun eligible(): Boolean =
        prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY &&
            prefs.fiatDisabled != true &&
            prefs.selectedCurrency == "USD" &&
            prefs.testnet != true &&
            !prefs.hatafuriOnion.isNullOrBlank()

    private fun check() {
        handler.removeCallbacks(tick)
        if (!active || !eligible()) return
        waitingForTor = false
        val last = lastAttempt()
        val elapsed = if (last == null) INTERVAL_MS else clock() - last
        if (last != null && elapsed >= 0L && elapsed < INTERVAL_MS) {
            handler.postDelayed(tick, INTERVAL_MS - elapsed)
            return
        }
        if (!torReady()) {
            waitingForTor = true
            handler.postDelayed(tick, TOR_RECHECK_MS)
            return
        }
        try {
            poll()
        } catch (e: Exception) {
            Timber.i("hatafuri foreground poll skipped: %s", e.javaClass.simpleName)
        }
        val after = lastAttempt()
        handler.postDelayed(tick, if (after != null && after != last) INTERVAL_MS else TOR_RECHECK_MS)
    }

    companion object {
        const val INTERVAL_MS = 10 * 60 * 1000L
        const val START_DELAY_MS = 2_000L
        const val TOR_RECHECK_MS = 30_000L
    }
}
