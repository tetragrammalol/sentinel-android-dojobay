package com.samourai.sentinel.data.hatafuri

/**
 * #921: the one decision for the quiet price note, shared by Home,
 * collection details and Send so every surface says the same thing.
 *
 * The note never blocks anything and never changes the price shown.
 */
object HatafuriPriceNote {

    const val HATAFURI_KEY = "hatafuri"

    enum class Note {
        /** Nothing to say. */
        NONE,
        /** Hatafuri is unreachable, invalid, stale, or its last good price is old. */
        OUT_OF_DATE,
        /** Hatafuri is selected but the currency is not USD. */
        USD_ONLY,
        /** Hatafuri was selected and the app is now on testnet. */
        MAINNET_ONLY,
        /** The first Hatafuri price differs by more than 30% from the previous local price. */
        DIFFERENT_PRICE,
        DIFFERENT_PRICE_AND_OUT_OF_DATE,
    }

    fun withAdvisory(note: Note, different: Boolean): Note {
        if (!different) return note
        return when (note) {
            Note.NONE -> Note.DIFFERENT_PRICE
            Note.OUT_OF_DATE -> Note.DIFFERENT_PRICE_AND_OUT_OF_DATE
            else -> note
        }
    }

    fun decide(
        sourceKey: String?,
        currency: String?,
        fiatHidden: Boolean,
        configured: Boolean,
        lastFetchFailed: Boolean,
        hasPrice: Boolean,
        dataTimeMs: Long,
        nowMs: Long,
        testnet: Boolean = false,
    ): Note {
        if (sourceKey != HATAFURI_KEY) return Note.NONE
        if (fiatHidden) return Note.NONE
        if (testnet) return Note.MAINNET_ONLY
        if (currency != "USD") return Note.USD_ONLY
        if (!configured) return Note.OUT_OF_DATE
        if (!hasPrice) return Note.OUT_OF_DATE
        if (lastFetchFailed) return Note.OUT_OF_DATE
        if (dataTimeMs <= 0L) return Note.OUT_OF_DATE
        if (nowMs - dataTimeMs > HatafuriPriceParser.STALE_AFTER_MS) return Note.OUT_OF_DATE
        if (dataTimeMs - nowMs > HatafuriPriceParser.FUTURE_TOLERANCE_MS) return Note.OUT_OF_DATE
        return Note.NONE
    }

    /** Milliseconds until a reading becomes stale, matching decide(). */
    fun delayUntilStale(dataTimeMs: Long, nowMs: Long): Long? {
        if (dataTimeMs <= 0L) return null
        val staleAt = dataTimeMs + HatafuriPriceParser.STALE_AFTER_MS + 1L
        return if (staleAt > nowMs) staleAt - nowMs else null
    }
}
