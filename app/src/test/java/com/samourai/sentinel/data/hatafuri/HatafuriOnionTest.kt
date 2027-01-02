package com.samourai.sentinel.data.hatafuri

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HatafuriOnionTest {
    // A synthetic v3 label built from a fixed public key and a correct checksum.
    private val v3 = "aaaqeayeaudaocajbifqydiob4ibceqtcqkrmfyydenbwha5dyp3kead"

    private fun valid(input: String): String {
        val r = HatafuriOnion.validate(input)
        assertTrue("expected valid: $input -> $r", r is HatafuriOnion.Result.Valid)
        return (r as HatafuriOnion.Result.Valid).baseUrl
    }

    private fun invalid(input: String?): HatafuriOnion.Reason {
        val r = HatafuriOnion.validate(input)
        assertTrue("expected invalid: $input -> $r", r is HatafuriOnion.Result.Invalid)
        return (r as HatafuriOnion.Result.Invalid).reason
    }

    @Test
    fun `accepts a bare v3 onion and normalizes it`() {
        assertEquals("http://$v3.onion", valid(v3 + ".onion"))
        assertEquals("http://$v3.onion", valid("  " + v3.uppercase() + ".ONION/  "))
        assertEquals("http://$v3.onion", valid("http://$v3.onion/price.json"))
    }

    @Test
    fun `uses port 80 only`() {
        assertEquals(HatafuriOnion.Reason.MALFORMED, invalid("http://$v3.onion:8080"))
        assertEquals("http://$v3.onion", valid("http://$v3.onion:80"))
    }

    @Test
    fun `price url asks for the settled price`() {
        assertEquals("http://$v3.onion/price.json?method=settled", HatafuriOnion.priceUrl(valid("$v3.onion")))
    }

    @Test
    fun `refuses clearnet hosts even when the text mentions onion`() {
        assertEquals(HatafuriOnion.Reason.NOT_HTTP, invalid("https://example.com/onion"))
        assertEquals(HatafuriOnion.Reason.NOT_ONION, invalid("http://example.com/onion"))
        assertEquals(HatafuriOnion.Reason.NOT_ONION, invalid("http://$v3.onion.example.com"))
        assertEquals(HatafuriOnion.Reason.NOT_ONION, invalid("hatafuri.github.io"))
    }

    @Test
    fun `refuses https, user info, queries, fragments and other paths`() {
        assertEquals(HatafuriOnion.Reason.NOT_HTTP, invalid("https://$v3.onion"))
        assertEquals(HatafuriOnion.Reason.HAS_EXTRAS, invalid("http://user@$v3.onion"))
        assertEquals(HatafuriOnion.Reason.HAS_EXTRAS, invalid("http://$v3.onion/?x=1"))
        assertEquals(HatafuriOnion.Reason.HAS_EXTRAS, invalid("http://$v3.onion/#a"))
        assertEquals(HatafuriOnion.Reason.BAD_PATH, invalid("http://$v3.onion/latest.json"))
    }

    @Test
    fun `refuses v2 onions, bad checksums, subdomains and empty input`() {
        assertEquals(HatafuriOnion.Reason.NOT_V3, invalid("abcdefghij234567.onion"))
        val badChecksum = v3.dropLast(1) + (if (v3.last() == 'a') 'b' else 'a')
        assertEquals(HatafuriOnion.Reason.NOT_V3, invalid("$badChecksum.onion"))
        assertEquals(HatafuriOnion.Reason.NOT_V3, invalid("sub.$v3.onion"))
        assertEquals(HatafuriOnion.Reason.EMPTY, invalid("   "))
        assertEquals(HatafuriOnion.Reason.EMPTY, invalid(null))
        assertEquals(HatafuriOnion.Reason.MALFORMED, invalid("$v3 .onion"))
    }
}
