package com.samourai.sentinel.data.hatafuri

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.samourai.sentinel.R
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.utils.Preferences
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.StreetModeDisplay
import org.koin.java.KoinJavaComponent
import kotlin.reflect.KProperty

/**
 * #921: paints the quiet price note the same way on every surface.
 * The note is text only: it never disables or blocks anything.
 */
fun TextView.showPriceNote(note: HatafuriPriceNote.Note, fiatVisible: Boolean) {
    val res = when (note) {
        HatafuriPriceNote.Note.NONE -> null
        HatafuriPriceNote.Note.OUT_OF_DATE -> R.string.price_may_be_out_of_date
        HatafuriPriceNote.Note.USD_ONLY -> R.string.price_hatafuri_usd_only
        HatafuriPriceNote.Note.MAINNET_ONLY -> R.string.price_hatafuri_mainnet_only
        HatafuriPriceNote.Note.DIFFERENT_PRICE -> R.string.price_hatafuri_different
        HatafuriPriceNote.Note.DIFFERENT_PRICE_AND_OUT_OF_DATE -> R.string.price_hatafuri_different_out_of_date
    }
    if (res == null || !fiatVisible) {
        text = ""
        visibility = View.GONE
    } else {
        setText(res)
        visibility = View.VISIBLE
    }
}

/**
 * #921: the single binding used by every surface that shows fiat.
 * It reads the shared repository state and schedules the change to
 * "Price may be out of date" at data_time plus two hours. Work happens
 * only while [owner] is started: no wake locks and no background work.
 */
internal fun TextView.bindPriceNote(
    owner: LifecycleOwner,
    extraVisible: () -> Boolean = { true },
    onRefresh: (() -> Unit)? = null,
): PriceNoteBinding {
    val repository = KoinJavaComponent.get<ExchangeRateRepository>(ExchangeRateRepository::class.java)
    val prefs = KoinJavaComponent.get<PrefsUtil>(PrefsUtil::class.java)
    val bound = PriceNoteBinding(this, repository, prefs, extraVisible, onRefresh)
    if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
        owner.lifecycle.addObserver(bound)
    }
    return bound
}

internal class PriceNoteBinding(
    private val view: TextView,
    private val repository: ExchangeRateRepository,
    private val prefs: PrefsUtil,
    private val extraVisible: () -> Boolean,
    private val onRefresh: (() -> Unit)?,
) : DefaultLifecycleObserver {

    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private val tick = Runnable { refresh() }
    private val deferred = Runnable { refresh() }
    private val updates = Observer<Long> { scheduleDeferred() }
    private val rates = Observer<ExchangeRateRepository.Rate?> { scheduleDeferred() }
    private val prefListener = object : Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: KProperty<*>) {
            // Preferences notify before the new value is written.
            if (property.name in RELEVANT) scheduleDeferred()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (active) return
        active = true
        prefs.addListener(prefListener)
        repository.getNoteTick().observeForever(updates)
        repository.getRateLive().observeForever(rates)
        refresh()
    }

    override fun onResume(owner: LifecycleOwner) {
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        stop()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        stop()
        owner.lifecycle.removeObserver(this)
    }

    private fun stop() {
        if (!active) return
        active = false
        prefs.removeListener(prefListener)
        repository.getNoteTick().removeObserver(updates)
        repository.getRateLive().removeObserver(rates)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(deferred)
    }

    private fun scheduleDeferred() {
        handler.removeCallbacks(deferred)
        handler.post(deferred)
    }

    fun refresh() {
        if (!active) return
        handler.removeCallbacks(tick)
        val visible = BalanceDisplayFormatter.showsFiat(
            BalanceDisplayMode.fromString(prefs.balanceDisplayMode),
            StreetModeDisplay.masks(prefs.streetMode == true, StreetModeDisplay.Surface.BALANCE),
            prefs.fiatDisabled == true,
        ) && extraVisible()
        val now = clock()
        val note = repository.currentPriceNote(now)
        view.showPriceNote(note, visible)
        onRefresh?.invoke()
        if (prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY &&
            (note == HatafuriPriceNote.Note.NONE || note == HatafuriPriceNote.Note.DIFFERENT_PRICE)
        ) {
            val delay = HatafuriPriceNote.delayUntilStale(prefs.hatafuriDataTime ?: 0L, now)
            if (delay != null) {
                // Recheck at least once a minute while visible, in case
                // the device clock changes.
                handler.postDelayed(tick, minOf(delay, RECHECK_MS))
            }
        }
    }

    companion object {
        private const val RECHECK_MS = 60_000L
        internal var clock: () -> Long = { System.currentTimeMillis() }
        private val RELEVANT = setOf(
            "exchangeSelection", "selectedCurrency", "fiatDisabled",
            "hatafuriOnion", "hatafuriPrice", "hatafuriDataTime",
            "hatafuriLastFetchFailed", "hatafuriAdvisoryReference", "streetMode", "balanceDisplayMode", "testnet",
        )
    }
}
