package com.samourai.sentinel.data.exchange

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.helpers.SafeJson
import okhttp3.Request
import okhttp3.Response
import org.koin.java.KoinJavaComponent
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import com.samourai.sentinel.data.hatafuri.PriceState
import kotlin.coroutines.cancellation.CancellationException

/**
 * sentinel-android
 *
 * @author Sarath
 */
class CoinGeckoExchangeProvider : ExchangeProviderImpl {

    private val coingeckoEndpoint = "https://api.coingecko.com/api/v3/simple/price?ids=bitcoin&vs_currencies="
    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val availableCurrencies = arrayListOf(
        "USD",
        "EUR",
        "GBP",
        "JPY",
        "RUB",
        "CHF",
        "CNY"
    )
    private var rate: Long = 1L

    override fun getRate(): Long {
        if (prefsUtil.selectedCurrency.isNullOrBlank()) {
            return 1L
        }
        return rate
    }

    override fun parse(response: Response) {

    }

    override fun getCurrencies(): ArrayList<String> {
        return availableCurrencies
    }

    override fun getCurrency(): String {
        return prefsUtil.selectedCurrency!!
    }

    override fun setRate(rate: Long) {
        this.rate = rate
        PriceState.record(prefsUtil, prefsUtil.selectedCurrency, rate)
    }

    override fun getKey(): String {
        return "coingecko.com"
    }

    override suspend fun fetch() {
        val tag = PriceState.tag(prefsUtil, getKey())
        try {
            val request = Request.Builder()
                .url(coingeckoEndpoint + tag.currency?.lowercase())
                .build()
            val tagged = PriceState.Tagged(tag, apiService.request(request))
            val response = tagged.value
            if (!tagged.tag.isCurrent(prefsUtil)) {
                response.close()
                return
            }
            if (response.isSuccessful) {
                val body = response.body?.string()
                body?.let { responseBody ->
                    val jsonObject = SafeJson.parseObject(responseBody)
                    var avgPrice: Long? = null
                    when {
                        jsonObject.has("bitcoin") -> {
                            avgPrice = jsonObject.getJSONObject("bitcoin").getLong(tagged.tag.currency!!.lowercase());
                        }
                    }
                    avgPrice?.let {
                        synchronized(PriceState.lock) {
                            if (tagged.tag.isCurrent(prefsUtil)) setRate(it)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiService.ApiNotConfigured) {
            // Throwable, not Exception. Rethrow it so the rate job fails
            // for real instead of looking cancelled.
            Timber.e(e, "coingecko rate fetch has no API endpoint")
            throw e
        } catch (e: Exception) {
            Timber.e(e, "coingecko rate fetch failed")
            throw e
        }
    }
}
