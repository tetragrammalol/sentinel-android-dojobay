package com.samourai.sentinel.data.exchange

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.hatafuri.HatafuriOnion
import com.samourai.sentinel.data.hatafuri.HatafuriPriceParser
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.utils.PrefsUtil
import okhttp3.Request
import okhttp3.Response
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import kotlin.coroutines.cancellation.CancellationException

/**
 * #921: price source that reads /price.json from the user's own Hatafuri
 * over its v3 onion address.
 *
 * Uses ApiService.request(), the third-party path that attaches no Dojo
 * API key and no Dojo authenticator, and whose client follows no
 * redirects. Nothing here falls back to an exchange: a failed or
 * unusable reading keeps the last good Hatafuri price and records the
 * failure so the shared note can say the price may be out of date.
 * The onion address is never logged.
 */
class HatafuriPriceProvider : ExchangeProviderImpl {

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)

    override fun getRate(): Long = prefsUtil.hatafuriPrice ?: 0L

    override fun parse(response: Response) {}

    override fun getCurrencies(): ArrayList<String> = arrayListOf("USD")

    override fun getCurrency(): String = "USD"

    override fun setRate(rate: Long) {
        prefsUtil.hatafuriPrice = rate
    }

    override fun getKey(): String = KEY

    override suspend fun fetch() {
        // USD only: never label a USD figure with another currency, and
        // never ask anyone else for a price instead.
        if (prefsUtil.selectedCurrency != "USD") {
            Timber.i("hatafuri price fetch skipped: currency is not USD")
            return
        }
        // Same Tor-only rule as the repository gate (#384), checked again
        // here so this provider can never go out directly.
        if (!SentinelTorManager.isTorReady()) {
            Timber.i("hatafuri price fetch skipped: Tor not ready")
            markFailed()
            return
        }
        val checked = HatafuriOnion.validate(prefsUtil.hatafuriOnion)
        if (checked !is HatafuriOnion.Result.Valid) {
            Timber.i("hatafuri price fetch skipped: no valid Hatafuri address saved")
            markFailed()
            return
        }
        try {
            val request = Request.Builder()
                .url(HatafuriOnion.priceUrl(checked.baseUrl))
                .get()
                .build()
            apiService.request(request).use { response ->
                if (response.code in 300..399) {
                    fail("redirect")
                    return
                }
                val body = response.body?.string()
                when (val outcome = HatafuriPriceParser.parse(response.code, body, System.currentTimeMillis())) {
                    is HatafuriPriceParser.Outcome.Fresh -> {
                        prefsUtil.hatafuriPrice = outcome.priceUsd
                        prefsUtil.hatafuriDataTime = outcome.dataTimeMs
                        prefsUtil.hatafuriLastFetchFailed = false
                        prefsUtil.exchangeRate = outcome.priceUsd
                    }
                    is HatafuriPriceParser.Outcome.NotFresh -> fail(outcome.reason)
                    is HatafuriPriceParser.Outcome.Invalid -> fail(outcome.reason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The exception text can carry the host, so log only its type.
            fail(e.javaClass.simpleName)
        }
    }

    private fun fail(reason: String) {
        Timber.i("hatafuri price not updated: %s", reason)
        markFailed()
    }

    /** Keeps the last good Hatafuri price, if there is one, and flags it. */
    private fun markFailed() {
        prefsUtil.hatafuriLastFetchFailed = true
        val last = prefsUtil.hatafuriPrice ?: 0L
        if (last > 0L && prefsUtil.selectedCurrency == "USD") {
            prefsUtil.exchangeRate = last
        }
    }

    companion object {
        const val KEY = "hatafuri"
    }
}
