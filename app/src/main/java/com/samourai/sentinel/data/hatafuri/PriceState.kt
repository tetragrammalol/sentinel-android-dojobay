package com.samourai.sentinel.data.hatafuri

import com.samourai.sentinel.ui.utils.PrefsUtil
import java.math.BigInteger

/** #921: local price state shared by every price source. Never makes network requests. */
internal object PriceState {
    val lock = Any()
    @Volatile private var generation = 0L
    @Volatile private var cleared = 0L

    data class Tag(
        val source: String,
        val currency: String?,
        val generation: Long,
        val onion: String?,
    ) {
        fun isCurrent(prefs: PrefsUtil): Boolean =
            prefs.exchangeSelection == source &&
                prefs.selectedCurrency == currency &&
                generation == PriceState.generation &&
                (source != HatafuriPriceNote.HATAFURI_KEY || prefs.hatafuriOnion == onion)
    }

    /** A response or parsed result together with the source that requested it. */
    data class Tagged<T>(val tag: Tag, val value: T)

    fun tag(prefs: PrefsUtil, source: String): Tag = synchronized(lock) {
        Tag(
            source = source,
            currency = prefs.selectedCurrency,
            generation = generation,
            onion = if (source == HatafuriPriceNote.HATAFURI_KEY) prefs.hatafuriOnion else null,
        )
    }

    fun invalidate() = synchronized(lock) {
        generation++
    }

    val clearCount: Long get() = cleared

    fun rememberCurrent(prefs: PrefsUtil) = synchronized(lock) {
        val rate = prefs.exchangeRate ?: 0L
        if (rate > 1L && prefs.selectedCurrency == "USD") {
            if (prefs.lastKnownUsdPrice != rate) prefs.lastKnownUsdPrice = rate
        } else if (rate <= 1L && prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY) {
            val hatafuri = prefs.hatafuriPrice ?: 0L
            if (hatafuri > 1L && (prefs.lastKnownUsdPrice ?: 0L) <= 1L) {
                prefs.lastKnownUsdPrice = hatafuri
            }
        }
    }

    fun record(prefs: PrefsUtil, currency: String?, price: Long) = synchronized(lock) {
        prefs.exchangeRate = price
        if (currency == "USD" && price > 1L) prefs.lastKnownUsdPrice = price
    }

    fun clearHatafuri(prefs: PrefsUtil) = synchronized(lock) {
        prefs.hatafuriPrice = 0L
        prefs.hatafuriDataTime = 0L
        prefs.hatafuriBlockHash = ""
        prefs.hatafuriHeight = -1L
        prefs.hatafuriLastFetchFailed = false
        prefs.hatafuriPendingReadings = ""
        prefs.hatafuriAdvisoryReference = 0L
    }

    fun clearDisplayed(prefs: PrefsUtil) = synchronized(lock) {
        rememberCurrent(prefs)
        prefs.exchangeRate = -1L
        cleared++
    }

    /** Called before a changed price setting is written. */
    fun beforeChange(prefs: PrefsUtil, key: String) = synchronized(lock) {
        rememberCurrent(prefs)
        generation++
        when (key) {
            "selectedCurrency" -> {
                clearDisplayed(prefs)
                if (prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY) {
                    clearHatafuri(prefs)
                }
            }
            "hatafuriOnion" -> {
                if (prefs.exchangeSelection == HatafuriPriceNote.HATAFURI_KEY) {
                    clearDisplayed(prefs)
                }
                clearHatafuri(prefs)
                HatafuriResponseCache.clear()
            }
        }
    }

    fun differsByMoreThan30Percent(previous: Long, next: Long): Boolean {
        if (previous <= 1L) return false
        val difference = BigInteger.valueOf(next).subtract(BigInteger.valueOf(previous)).abs()
        return difference.multiply(BigInteger.valueOf(10L)) >
            BigInteger.valueOf(previous).multiply(BigInteger.valueOf(3L))
    }

    private data class Candidate(val hash: String, val price: Long)

    /**
     * Returns true when three consecutive readings from different blocks
     * are each within 1.5 times of the others.
     */
    fun confirmJump(prefs: PrefsUtil, price: Long, hash: String): Boolean = synchronized(lock) {
        var candidates = prefs.hatafuriPendingReadings.orEmpty()
            .split(';')
            .mapNotNull {
                val parts = it.split(':')
                val value = parts.getOrNull(1)?.toLongOrNull()
                if (parts.size == 2 && parts[0].isNotEmpty() && value != null && value > 0L)
                    Candidate(parts[0], value) else null
            }
        if (candidates.any { !HatafuriPriceParser.isContinuous(it.price, price) }) {
            candidates = listOf(Candidate(hash, price))
        } else if (candidates.none { it.hash == hash }) {
            candidates = candidates + Candidate(hash, price)
        }
        if (candidates.size >= 3) {
            prefs.hatafuriPendingReadings = ""
            true
        } else {
            prefs.hatafuriPendingReadings = candidates.joinToString(";") { it.hash + ":" + it.price }
            false
        }
    }
}
