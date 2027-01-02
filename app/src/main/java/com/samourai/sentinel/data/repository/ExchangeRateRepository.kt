package com.samourai.sentinel.data.repository

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.data.exchange.CexIoExchangeProvider
import com.samourai.sentinel.data.exchange.CoinGeckoExchangeProvider
import com.samourai.sentinel.data.exchange.CryptoCompareExchangeProvider
import com.samourai.sentinel.data.exchange.ExchangeProviderImpl
import com.samourai.sentinel.data.exchange.HatafuriPriceProvider
import com.samourai.sentinel.data.hatafuri.HatafuriOnion
import com.samourai.sentinel.data.hatafuri.HatafuriPriceNote
import com.samourai.sentinel.data.hatafuri.PriceState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent
import timber.log.Timber

/**
 * sentinel-android
 *
 * @author Sarath
 */

class ExchangeRateRepository {

    data class Rate(var currency: String, var rate: Long)

    private var job: Job? = null;
    private val selectionLock = Any()
    @Volatile private var hatafuriJob: Job? = null
    @Volatile private var hatafuriLastAttempt: Long? = null
    private val prefsUtil: PrefsUtil by KoinJavaComponent.inject(PrefsUtil::class.java);
    private val rateLiveData: MutableLiveData<Rate> = MutableLiveData()
    private val message: MutableLiveData<String> = MutableLiveData()

    // #921: bumped whenever a fetch finishes, so note observers re-read
    // the note even when the price itself did not change.
    private val noteTick: MutableLiveData<Long> = MutableLiveData(0L)

    private val exchanges: ArrayList<ExchangeProviderImpl> = arrayListOf(
        CoinGeckoExchangeProvider(),
        CryptoCompareExchangeProvider(),
        CexIoExchangeProvider(),
        HatafuriPriceProvider()
    )

    private var selectedExchange: ExchangeProviderImpl = exchanges.first()
    private var publishedClearCount = PriceState.clearCount

    private val priceContextListener = object : com.samourai.sentinel.ui.utils.Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: kotlin.reflect.KProperty<*>) {
            if (property.name == "selectedCurrency" || property.name == "hatafuriOnion" ||
                property.name == "exchangeSelection") {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    synchronized(PriceState.lock) {
                        if (publishedClearCount != PriceState.clearCount ||
                            (prefsUtil.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY &&
                                prefsUtil.selectedCurrency != "USD")) {
                            emitChanges()
                            noteTick.postValue(System.nanoTime())
                        }
                    }
                }
            }
        }
    }

    init {
        // #920: selectedExchange starts as CoinGecko, so apply the saved
        // source here. Otherwise every restart fetched from CoinGecko
        // until the user changed the Exchange setting again.
        reloadChanges()
        PriceState.rememberCurrent(prefsUtil)
        emitChanges()
        prefsUtil.addListener(priceContextListener)
    }

    fun getCurrencies(): ArrayList<String> {
        return selectedExchange.getCurrencies()
    }

    fun reloadChanges() {
        synchronized(selectionLock) {
            val saved = prefsUtil.exchangeSelection
            val match = exchanges.find { it.getKey() == saved }
            if (match != null) {
                selectedExchange = match
            } else {
                // #920: new and existing repositories behave the same.
                selectedExchange = exchanges.first()
                if (saved != null) {
                    prefsUtil.priceSourceFallbackPending = true
                }
                prefsUtil.exchangeSelection = selectedExchange.getKey()
                if (saved != null) {
                    com.samourai.sentinel.ui.PriceSourceFallbackNotice.notifyPending()
                }
            }
        }
    }

    fun getExchanges(): ArrayList<String> {
        return ArrayList<String>().apply {
            this.addAll(exchanges.map { it.getKey() }.toTypedArray())
        }
    }

    fun getRateLive(): LiveData<Rate> {
        return rateLiveData
    }

    fun getNoteTick(): LiveData<Long> = noteTick

    /**
     * #921: the quiet note under fiat values, decided in one place
     * ([HatafuriPriceNote]) for Home, collection details and Send.
     * Recomputed on every read, so a price that ages past two hours is
     * marked the next time a surface renders.
     */
    fun currentPriceNote(nowMs: Long = System.currentTimeMillis()): HatafuriPriceNote.Note {
        val source = prefsUtil.exchangeSelection
        if (source != HatafuriPriceNote.HATAFURI_KEY) return HatafuriPriceNote.Note.NONE
        val currency = prefsUtil.selectedCurrency
        val configured = HatafuriOnion.validate(prefsUtil.hatafuriOnion) is HatafuriOnion.Result.Valid
        val hatafuriPrice = prefsUtil.hatafuriPrice ?: 0L
        // A Hatafuri price is only ever shown in USD.
        if (currency == "USD" && prefsUtil.fiatDisabled != true) {
            val shown = prefsUtil.exchangeRate ?: 0L
            if (hatafuriPrice > 0L && shown != hatafuriPrice) {
                // Settings clears the stored rate when it opens; put the
                // last good Hatafuri price back rather than blanking it.
                prefsUtil.exchangeRate = hatafuriPrice
                emitChanges()
            }
        }
        val note = HatafuriPriceNote.decide(
            sourceKey = source,
            currency = currency,
            fiatHidden = prefsUtil.fiatDisabled == true,
            configured = configured,
            lastFetchFailed = prefsUtil.hatafuriLastFetchFailed == true,
            hasPrice = hatafuriPrice > 0L && (prefsUtil.exchangeRate ?: 0L) > 1L,
            dataTimeMs = prefsUtil.hatafuriDataTime ?: 0L,
            nowMs = nowMs,
            testnet = prefsUtil.testnet == true,
        )
        return HatafuriPriceNote.withAdvisory(note, (prefsUtil.hatafuriAdvisoryReference ?: 0L) > 1L)
    }

    fun fetch() {
        // #920: the provider used is always the saved one, even if the
        // preference changed without going through the Settings listener.
        reloadChanges()
        if (publishedClearCount != PriceState.clearCount) emitChanges()
        if (prefsUtil.fiatDisabled!!) {
            return;
        }
        val hatafuri = selectedExchange.getKey() == HatafuriPriceNote.HATAFURI_KEY
        if (hatafuri && !com.samourai.sentinel.data.hatafuri.HatafuriForeground.allowed()) {
            Timber.i("hatafuri price fetch skipped: app in background")
            return
        }
        // #384: fiat prices leave the device only through Tor. With Tor
        // off and no Dojo paired, a fetch told the selected exchange that
        // someone at this IP runs Sentinel - and the rate is only useful
        // next to balances, which already wait for Tor. Same early-return
        // shape as fiatDisabled above: the last stored rate keeps
        // rendering (emitChanges), and the next fetch once Tor is ready
        // refreshes it. The gate sits before the job churn so a refused
        // fetch also never cancels an in-flight Tor-routed one.
        if (!SentinelTorManager.isTorReady()) {
            Timber.i("exchange rate fetch skipped: Tor not ready (#384)")
            return;
        }

        job?.let {
            if (it.isActive) {
                it.cancel()
            }
        }
        // #530: a failure stays the real throwable. invokeOnCompletion
        // skips emitChanges whenever the cause is non-null, and the
        // scope handler contains it. A fake cancellation hid both.
        val provider = selectedExchange
        val tag = PriceState.tag(prefsUtil, provider.getKey())
        val started = apiScope.launch {
            if (tag.isCurrent(prefsUtil)) provider.fetch()
        }
        job = started
        hatafuriJob = if (hatafuri) started else null
        if (hatafuri) {
            hatafuriLastAttempt = android.os.SystemClock.elapsedRealtime()
            // The app may have moved to the background while this job started.
            if (!com.samourai.sentinel.data.hatafuri.HatafuriForeground.allowed()) {
                cancelHatafuriForBackground()
            }
        }
        started.invokeOnCompletion {
            synchronized(PriceState.lock) {
                if (it != null) {
                    if (tag.isCurrent(prefsUtil)) message.postValue(it.message)
                } else if (tag.isCurrent(prefsUtil)) {
                    emitChanges()
                } else if (publishedClearCount != PriceState.clearCount) {
                    emitChanges()
                }
            }
            noteTick.postValue(System.nanoTime())
        }
    }

    internal fun lastHatafuriAttempt(): Long? = hatafuriLastAttempt

    /** Periodic foreground poll. Never polls another exchange or restarts an active request. */
    internal fun pollHatafuri() {
        if (prefsUtil.exchangeSelection != HatafuriPriceNote.HATAFURI_KEY) return
        if (!com.samourai.sentinel.data.hatafuri.HatafuriForeground.allowed()) return
        if (job?.isActive == true) return
        fetch()
    }

    internal fun cancelHatafuriForBackground() {
        val current = hatafuriJob ?: return
        if (current.isActive) {
            current.cancel()
            hatafuriLastAttempt = null
        }
    }

    private fun emitChanges() {
        synchronized(PriceState.lock) {
            val clearedNow = publishedClearCount != PriceState.clearCount
            publishedClearCount = PriceState.clearCount
            // #921: Hatafuri publishes USD only. If the saved currency is not
            // USD, show no fiat rather than a USD figure under another label.
            if (prefsUtil.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY &&
                prefsUtil.selectedCurrency != "USD"
            ) {
                if ((prefsUtil.exchangeRate ?: 0L) > 1L) PriceState.clearDisplayed(prefsUtil)
                publishedClearCount = PriceState.clearCount
                rateLiveData.postValue(Rate(prefsUtil.selectedCurrency ?: "USD", 0L))
                return
            }
            if (prefsUtil.exchangeRate!! <= 1) {
                if (clearedNow) {
                    rateLiveData.postValue(Rate(prefsUtil.selectedCurrency ?: "USD", 0L))
                }
                return
            }
            rateLiveData.postValue(Rate(prefsUtil.selectedCurrency!!, prefsUtil.exchangeRate!!))
            Timber.i("emitChanges: ")
        }
    }

}
