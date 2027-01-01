package com.samourai.sentinel.data.hatafuri

import org.junit.Assert.assertEquals
import org.junit.Test

class HatafuriPriceNoteTest {
    private val now = 1_798_000_000_000L
    private val hour = 60 * 60 * 1000L

    private fun note(
        source: String? = "hatafuri",
        currency: String? = "USD",
        hidden: Boolean = false,
        configured: Boolean = true,
        failed: Boolean = false,
        hasPrice: Boolean = true,
        dataTime: Long = now - hour,
    ) = HatafuriPriceNote.decide(source, currency, hidden, configured, failed, hasPrice, dataTime, now)

    @Test
    fun `no note for exchanges or a fresh Hatafuri price`() {
        assertEquals(HatafuriPriceNote.Note.NONE, note(source = "coingecko.com", failed = true))
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun `out of date when the last fetch failed, no price exists, no address is saved, or the price is old`() {
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note(failed = true))
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note(hasPrice = false))
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note(configured = false))
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note(dataTime = now - 3 * hour))
    }

    @Test
    fun `USD only note when the currency is not USD`() {
        assertEquals(HatafuriPriceNote.Note.USD_ONLY, note(currency = "EUR"))
    }

    @Test
    fun `no note while fiat is hidden`() {
        assertEquals(HatafuriPriceNote.Note.NONE, note(hidden = true, failed = true))
        assertEquals(HatafuriPriceNote.Note.NONE, note(hidden = true, currency = "EUR"))
    }
}
