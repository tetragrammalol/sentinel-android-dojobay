package com.samourai.sentinel.data.hatafuri

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class HatafuriPriceParserTest {
    private val now = iso("2027-01-01T20:30:00.000Z")
    private val q = '"'

    private fun iso(text: String): Long {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.parse(text)!!.time
    }

    private fun str(v: String) = "$q$v$q"

    private fun body(
        schema: String = "1",
        currency: String = str("USD"),
        method: String = str("settled"),
        price: String = "49145",
        health: String = str("ok"),
        stale: String = "false",
        dataTime: String = str("2027-01-01T20:19:10.000Z"),
    ) = "{$q" + "schema$q:$schema,$q" + "currency$q:$currency,$q" + "price$q:$price,$q" +
        "method$q:$method,$q" + "block_hash$q:" + str("a".repeat(64)) + ",$q" + "height$q:982662,$q" + "data_time$q:$dataTime,$q" +
        "health$q:$health,$q" + "stale$q:$stale,$q" + "flags$q:[],$q" + "confidence$q:3.11}"

    private fun parse(body: String?, code: Int = 200) = HatafuriPriceParser.parse(code, body, now)

    @Test
    fun `accepts a fresh healthy settled reading`() {
        val r = parse(body())
        assertTrue(r.toString(), r is HatafuriPriceParser.Outcome.Fresh)
        r as HatafuriPriceParser.Outcome.Fresh
        assertEquals(49145L, r.priceUsd)
        assertEquals(iso("2027-01-01T20:19:10.000Z"), r.dataTimeMs)
    }

    @Test
    fun `accepts a whole price written with a decimal point`() {
        assertTrue(parse(body(price = "49145.0")).toString(), parse(body(price = "49145.0")) is HatafuriPriceParser.Outcome.Fresh)
    }

    @Test
    fun `refuses unknown schema, other currency and the anchored method`() {
        assertTrue(parse(body(schema = "2")) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(schema = str("1"))) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(currency = str("EUR"))) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(method = str("anchored"))) is HatafuriPriceParser.Outcome.Invalid)
    }

    @Test
    fun `refuses prices outside sane bounds or not whole`() {
        for (p in listOf("0", "-5", "98", "10100001", "49145.5", str("49145"), "null", "true")) {
            assertTrue(p, parse(body(price = p)) is HatafuriPriceParser.Outcome.Invalid)
        }
    }

    @Test
    fun `respects Hatafuri health and stale fields`() {
        for (h in listOf("syncing", "degraded", "down")) {
            assertTrue(h + " " + parse(body(health = str(h))), parse(body(health = str(h))) is HatafuriPriceParser.Outcome.NotFresh)
        }
        assertTrue(parse(body(health = str("weird"))) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(stale = "true")) is HatafuriPriceParser.Outcome.NotFresh)
        assertTrue(parse(body(stale = str("false"))) is HatafuriPriceParser.Outcome.Invalid)
    }

    @Test
    fun `computes age locally from data_time`() {
        assertTrue(parse(body(dataTime = str("2027-01-01T18:30:00.000Z"))) is HatafuriPriceParser.Outcome.Fresh)
        assertTrue(parse(body(dataTime = str("2027-01-01T18:29:59.000Z"))) is HatafuriPriceParser.Outcome.NotFresh)
        assertTrue(parse(body(dataTime = str("2027-01-01T22:30:01.000Z"))) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(dataTime = "null")) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(body(dataTime = str("yesterday"))) is HatafuriPriceParser.Outcome.Invalid)
    }

    @Test
    fun `handles redirects, errors and malformed bodies`() {
        assertTrue(parse(body(), code = 302) is HatafuriPriceParser.Outcome.Invalid)
        val warming = "{$q" + "schema$q:1,$q" + "error$q:${str("warming up")},$q" + "health$q:${str("syncing")},$q" + "stale$q:true}"
        assertTrue(parse(warming, code = 503) is HatafuriPriceParser.Outcome.NotFresh)
        assertTrue(parse("<html></html>") is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse(null) is HatafuriPriceParser.Outcome.Invalid)
        assertTrue(parse("") is HatafuriPriceParser.Outcome.Invalid)
    }
}
