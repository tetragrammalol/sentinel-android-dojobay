package com.samourai.sentinel.data.exchange

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.hatafuri.HatafuriOnion
import com.samourai.sentinel.data.hatafuri.HatafuriPriceParser
import com.samourai.sentinel.data.hatafuri.HatafuriResponseCache
import com.samourai.sentinel.data.hatafuri.PriceState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Request
import okhttp3.Response
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * #921: price source that reads /price.json from the user's own Hatafuri
 * over its v3 onion address.
 *
 * Uses ApiService.hatafuriRequest(), which attaches no Dojo API key and
 * no Dojo authenticator, does not depend on Dojo pairing, and whose
 * client follows no redirects. Nothing here falls back to an exchange: a failed or
 * unusable reading keeps the last good Hatafuri price and records the
 * failure so the shared note can say the price may be out of date.
 * The onion address is never logged.
 */
class HatafuriPriceProvider : ExchangeProviderImpl {

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)

    internal var transport: (suspend (Request) -> Response)? = null
    internal var torReady: () -> Boolean = { SentinelTorManager.isTorReady() }
    internal var clock: () -> Long = { System.currentTimeMillis() }
    internal var pause: suspend (Long) -> Unit = { delay(it) }

    override fun getRate(): Long = prefsUtil.hatafuriPrice ?: 0L

    override fun parse(response: Response) {}

    override fun getCurrencies(): ArrayList<String> = arrayListOf("USD")

    override fun getCurrency(): String = "USD"

    override fun setRate(rate: Long) {
        prefsUtil.hatafuriPrice = rate
    }

    override fun getKey(): String = KEY

    override suspend fun fetch() {
        val tag = PriceState.tag(prefsUtil, KEY)
        if (!com.samourai.sentinel.data.hatafuri.HatafuriForeground.allowed()) {
            Timber.i("hatafuri price fetch skipped: app in background")
            return
        }
        // USD only: never label a USD figure with another currency, and
        // never ask anyone else for a price instead.
        if (prefsUtil.selectedCurrency != "USD") {
            Timber.i("hatafuri price fetch skipped: currency is not USD")
            return
        }
        if (prefsUtil.testnet == true) {
            Timber.i("hatafuri price fetch skipped: mainnet only")
            if (current(tag)) markFailed()
            return
        }
        // Same Tor-only rule as the repository gate (#384), checked again
        // here so this provider can never go out directly.
        if (!torReady()) {
            Timber.i("hatafuri price fetch skipped: Tor not ready")
            if (current(tag)) markFailed()
            return
        }
        val saved = tag.onion
        val checked = HatafuriOnion.validate(saved)
        if (checked !is HatafuriOnion.Result.Valid) {
            Timber.i("hatafuri price fetch skipped: no valid Hatafuri address saved")
            if (current(tag)) markFailed()
            return
        }
        val url = HatafuriOnion.priceUrl(checked.baseUrl)
        try {
            var outcome = read(url)
            coroutineContext.ensureActive()
            // A degraded reading gets one retry before the note appears.
            if (outcome is HatafuriPriceParser.Outcome.NotFresh && outcome.degraded) {
                Timber.i("hatafuri price degraded, retrying once: %s", outcome.reason)
                pause(DEGRADED_RETRY_MS)
                coroutineContext.ensureActive()
                if (!current(tag)) return
                if (!torReady()) {
                    synchronized(PriceState.lock) {
                        if (current(tag)) fail("Tor not ready for retry")
                    }
                    return
                }
                outcome = read(url)
                coroutineContext.ensureActive()
            }
            val tagged = PriceState.Tagged(tag, outcome)
            synchronized(PriceState.lock) {
                // Drop the response if the source, address or currency changed,
                // or if the wallet was restored or wiped meanwhile.
                if (!tagged.tag.isCurrent(prefsUtil)) {
                    if (prefsUtil.hatafuriOnion != saved) HatafuriResponseCache.clearFor(url)
                    return
            }
            if (prefsUtil.selectedCurrency != "USD") return
            if (prefsUtil.testnet == true) {
                markFailed()
                return
            }
            when (val result = tagged.value) {
                is HatafuriPriceParser.Outcome.Fresh -> {
                    val last = prefsUtil.hatafuriPrice ?: 0L
                    if (!HatafuriPriceParser.isContinuous(last, result.priceUsd)) {
                        if (!PriceState.confirmJump(prefsUtil, result.priceUsd, result.blockHash)) {
                            fail("price moved more than 1.5 times from the last good price")
                            return
                        }
                    } else if (!prefsUtil.hatafuriPendingReadings.isNullOrEmpty()) {
                        prefsUtil.hatafuriPendingReadings = ""
                    }
                    if (last <= 0L) {
                        PriceState.rememberCurrent(prefsUtil)
                        val previous = prefsUtil.lastKnownUsdPrice ?: 0L
                        prefsUtil.hatafuriAdvisoryReference =
                            if (PriceState.differsByMoreThan30Percent(previous, result.priceUsd)) previous else 0L
                    } else {
                        val reference = prefsUtil.hatafuriAdvisoryReference ?: 0L
                        if (reference > 1L && !PriceState.differsByMoreThan30Percent(reference, result.priceUsd)) {
                            prefsUtil.hatafuriAdvisoryReference = 0L
                        }
                    }
                    // After a reorganisation, height and data_time may go
                    // backwards. Readings are told apart by block hash only.
                    if (prefsUtil.hatafuriBlockHash != result.blockHash) {
                        prefsUtil.hatafuriBlockHash = result.blockHash
                    }
                    prefsUtil.hatafuriHeight = result.height ?: -1L
                    prefsUtil.hatafuriPrice = result.priceUsd
                    prefsUtil.hatafuriDataTime = result.dataTimeMs
                    prefsUtil.hatafuriLastFetchFailed = false
                    PriceState.record(prefsUtil, "USD", result.priceUsd)
                }
                is HatafuriPriceParser.Outcome.NotFresh -> fail(result.reason)
                is HatafuriPriceParser.Outcome.Invalid -> fail(result.reason)
            }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiService.ApiNotConfigured) {
            synchronized(PriceState.lock) {
                if (current(tag)) fail(e.javaClass.simpleName)
            }
        } catch (e: Exception) {
            // The exception text can carry the host, so log only its type.
            synchronized(PriceState.lock) {
                if (current(tag)) fail(e.javaClass.simpleName)
            }
        }
    }

    private fun current(tag: PriceState.Tag): Boolean = tag.isCurrent(prefsUtil)

    /** One request. A 304 reuses the body saved with its ETag and is parsed again now. */
    private suspend fun read(url: String): HatafuriPriceParser.Outcome {
        if (!com.samourai.sentinel.data.hatafuri.HatafuriForeground.allowed()) {
            throw CancellationException("Hatafuri request stopped in background")
        }
        val cached = HatafuriResponseCache.get(url)
        val builder = Request.Builder().url(url).get()
        if (cached != null) builder.header("If-None-Match", cached.etag)
        builder.removeHeader("Cache-Control")
        val request = builder.build()
        val send = transport
        val response = if (send != null) send(request) else apiService.hatafuriRequest(request)
        return response.use {
            when {
                it.code == 304 -> {
                    if (cached == null) {
                        HatafuriPriceParser.Outcome.Invalid("304 without a saved response")
                    } else {
                        HatafuriPriceParser.parse(200, cached.body, clock())
                    }
                }
                it.code in 300..399 -> HatafuriPriceParser.Outcome.Invalid("redirect")
                else -> {
                    val body = it.body?.string()
                    val outcome = HatafuriPriceParser.parse(it.code, body, clock())
                    if (it.code == 200 && body != null) {
                        val etag = it.header("ETag")
                        if (!etag.isNullOrBlank() && etag.length <= 256 && etag.all { c -> c in ' '..'~' }) {
                            HatafuriResponseCache.put(url, etag, body)
                        } else {
                            HatafuriResponseCache.clear()
                        }
                    }
                    if (it.code == 200 || it.code == 503) HatafuriPriceParser.logRevision(body)
                    outcome
                }
            }
        }
    }

    private fun fail(reason: String) {
        Timber.i("hatafuri price not updated: %s", reason)
        synchronized(PriceState.lock) {
            if (!reason.startsWith(JUMP_REASON) && !prefsUtil.hatafuriPendingReadings.isNullOrEmpty()) {
                // A failed reading breaks a sequence of consistent readings.
                prefsUtil.hatafuriPendingReadings = ""
            }
            markFailed()
        }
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
        private const val JUMP_REASON = "price moved more than 1.5 times"
        const val DEGRADED_RETRY_MS = 3_000L
    }
}
