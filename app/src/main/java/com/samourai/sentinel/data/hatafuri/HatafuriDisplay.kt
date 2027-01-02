package com.samourai.sentinel.data.hatafuri

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.samourai.sentinel.R
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.utils.Preferences
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.StreetModeDisplay
import java.text.NumberFormat
import kotlin.reflect.KProperty

/** #921: marks displayed Hatafuri amounts as estimates. Other exchanges are unchanged. */
internal object HatafuriFiat {
    fun active(prefs: PrefsUtil): Boolean =
        prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY && prefs.selectedCurrency == "USD"

    fun visible(prefs: PrefsUtil): Boolean = BalanceDisplayFormatter.showsFiat(
        BalanceDisplayMode.fromString(prefs.balanceDisplayMode),
        StreetModeDisplay.masks(prefs.streetMode == true, StreetModeDisplay.Surface.BALANCE),
        prefs.fiatDisabled == true,
    )

    fun format(text: String, prefs: PrefsUtil): String {
        if (!active(prefs)) return text
        if (text.isBlank() || text == BalanceDisplayFormatter.MASKED_TEXT) return text
        if (text.startsWith("~")) return text
        return "~" + text
    }

    /** Send keeps the editable value numeric and draws the estimate mark as a separate prefix. */
    fun sendPrefix(prefs: PrefsUtil, input: CharSequence?): String? =
        if (active(prefs) && visible(prefs) && !input.isNullOrEmpty()) "~" else null
}

internal object HatafuriStatus {
    fun text(context: Context, prefs: PrefsUtil, nowMs: Long = System.currentTimeMillis()): String? {
        if (prefs.exchangeSelection != HatafuriPriceNote.HATAFURI_KEY) return null
        val price = prefs.hatafuriPrice ?: 0L
        val time = prefs.hatafuriDataTime ?: 0L
        val configured = HatafuriOnion.validate(prefs.hatafuriOnion) is HatafuriOnion.Result.Valid
        val note = HatafuriPriceNote.decide(
            sourceKey = prefs.exchangeSelection,
            currency = prefs.selectedCurrency,
            fiatHidden = false,
            configured = configured,
            lastFetchFailed = prefs.hatafuriLastFetchFailed == true,
            hasPrice = price > 0L,
            dataTimeMs = time,
            nowMs = nowMs,
            testnet = prefs.testnet == true,
        )
        when (note) {
            HatafuriPriceNote.Note.USD_ONLY -> return context.getString(R.string.price_hatafuri_usd_only)
            HatafuriPriceNote.Note.MAINNET_ONLY -> return context.getString(R.string.price_hatafuri_mainnet_only)
            else -> Unit
        }
        if (price <= 0L || time <= 0L) return context.getString(R.string.hatafuri_status_none)

        val ageMs = (nowMs - time).coerceAtLeast(0L)
        val minutes = ageMs / 60_000L
        val age = when {
            minutes < 1L -> context.getString(R.string.hatafuri_age_now)
            minutes < 60L -> context.getString(R.string.hatafuri_age_minutes, minutes.toInt())
            minutes < 48L * 60L -> context.getString(R.string.hatafuri_age_hours, (minutes / 60L).toInt())
            else -> context.getString(R.string.hatafuri_age_days, (minutes / (24L * 60L)).toInt())
        }
        val height = prefs.hatafuriHeight ?: -1L
        val reading = if (height >= 0L) {
            context.getString(
                R.string.hatafuri_status_reading,
                NumberFormat.getIntegerInstance().format(height),
                age,
            )
        } else {
            context.getString(R.string.hatafuri_status_age_only, age)
        }
        val status = if (note == HatafuriPriceNote.Note.NONE) reading
        else context.getString(R.string.hatafuri_status_out_of_date, context.getString(R.string.price_may_be_out_of_date), reading)
        return if ((prefs.hatafuriAdvisoryReference ?: 0L) > 1L)
            context.getString(R.string.hatafuri_status_out_of_date, context.getString(R.string.price_hatafuri_different), status)
        else status
    }
}

/** Updates the Settings status only while that screen is started. */
internal class HatafuriStatusBinding(
    private val prefs: PrefsUtil,
    private val repository: ExchangeRateRepository,
    private val render: (String?) -> Unit,
) : DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val status = HatafuriStatus.text(
                context ?: return,
                prefs,
                PriceNoteBinding.clock(),
            )
            render(status)
            handler.removeCallbacks(this)
            if (status != null) {
                val time = prefs.hatafuriDataTime ?: 0L
                val staleIn = HatafuriPriceNote.delayUntilStale(time, PriceNoteBinding.clock())
                handler.postDelayed(this, if (staleIn != null) minOf(staleIn, 60_000L) else 60_000L)
            }
        }
    }
    private var context: Context? = null
    private val updates = Observer<Long> { schedule() }
    private val listener = object : Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: KProperty<*>) {
            if (property.name == "exchangeSelection" || property.name == "selectedCurrency" ||
                property.name == "testnet" || property.name?.startsWith("hatafuri") == true
            ) schedule()
        }
    }

    constructor(
        context: Context,
        prefs: PrefsUtil,
        repository: ExchangeRateRepository,
        render: (String?) -> Unit,
    ) : this(prefs, repository, render) {
        this.context = context
    }

    private fun schedule() {
        if (!active) return
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    fun refresh() = schedule()

    override fun onStart(owner: LifecycleOwner) {
        if (active) return
        active = true
        prefs.addListener(listener)
        repository.getNoteTick().observeForever(updates)
        tick.run()
    }

    override fun onResume(owner: LifecycleOwner) = schedule()

    override fun onStop(owner: LifecycleOwner) = stop()

    override fun onDestroy(owner: LifecycleOwner) {
        stop()
        owner.lifecycle.removeObserver(this)
    }

    private fun stop() {
        if (!active) return
        active = false
        prefs.removeListener(listener)
        repository.getNoteTick().removeObserver(updates)
        handler.removeCallbacks(tick)
    }
}
