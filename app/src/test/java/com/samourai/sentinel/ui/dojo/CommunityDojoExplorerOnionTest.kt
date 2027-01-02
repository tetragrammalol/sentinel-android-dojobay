package com.samourai.sentinel.ui.dojo

import com.samourai.sentinel.data.txfacts.TxFactsResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #733: the community list's explorer line shows only a valid v3 onion
 * service, taken from the parsed host. Throwaway labels only.
 */
class CommunityDojoExplorerOnionTest {

    // A valid v3 label (version 3, correct checksum) built from a fixed key.
    private val good = "aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead"
    private val goodShort = "Explorer: aeaqcai\u20267ead.onion"
    private val mempool = TxFactsResolver.MEMPOOL_ONION_HOST
    private val mempoolNamed = "Explorer: mempool.space (mempool\u2026r6ad.onion)"

    private fun line(url: String?): String? = communityDojoExplorerLine(
        CommunityDojoNode(
            jurisdiction = "Singapore",
            status = "active",
            payload = CommunityDojoPayload(
                pairing = Pairing(url = "http://pairdojo.onion/v2"),
                explorer = url?.let { Explorer(type = "explorer.btc_rpc_explorer", url = it) },
            ),
        ),
    )

    private fun assertShown(url: String, expected: String = goodShort) =
        assertEquals(url.replace(good, "<onion>"), expected, line(url))

    private fun assertHidden(url: String) =
        assertNull(url.replace(good, "<onion>"), line(url))

    @Test
    fun `a valid v3 onion explorer is shown`() {
        assertShown("http://$good.onion")
        assertShown("https://$good.onion/")
        assertShown("http://${good.uppercase()}.onion:80/testnet")
        assertShown("  http://$good.onion/tx?a=1#b  ")
    }

    @Test
    fun `v2 and wrong-length labels are not shown`() {
        assertHidden("http://abcdefghijklmnop.onion/")
        assertHidden("http://${good.dropLast(1)}.onion/")
        assertHidden("http://${good}a.onion/")
    }

    @Test
    fun `labels with characters outside base32 are not shown`() {
        for (c in listOf('0', '1', '8', '9')) {
            assertHidden("http://${good.substring(0, 20)}$c${good.substring(21)}.onion/")
        }
    }

    @Test
    fun `a bad checksum or a wrong version byte is not shown`() {
        assertHidden("http://aeaqcaibaebqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/")
        // Version byte 2, with a checksum that is valid for that version.
        assertHidden("http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea2mwyc.onion/")
    }

    @Test
    fun `one trailing dot keeps the line and the mempool name, two do not`() {
        assertShown("http://$good.onion./")
        assertEquals(mempoolNamed, line("http://$mempool./"))
        assertEquals(mempoolNamed, line("http://$mempool/"))
        assertHidden("http://$good.onion../")
    }

    @Test
    fun `control and invisible characters never produce another host`() {
        // Tab, CR and LF are removed by the URL parser, as in browsers.
        assertShown("http://${good.substring(0, 10)}\t${good.substring(10)}.onion/")
        assertShown("http://${good.substring(0, 10)}\n${good.substring(10)}.onion/")
        assertShown("http://${good.substring(0, 10)}\r${good.substring(10)}.onion/")
        for (c in listOf("\u0000", "\u202e", "\u2066", "\u200b", "\u00a0")) {
            val result = line("http://${good.substring(0, 10)}$c${good.substring(10)}.onion/")
            assertEquals("U+%04x".format(c[0].code) + " -> " + result, true, result == null || result == goodShort)
        }
        assertHidden("http://$good.onion\u0000/")
    }

    @Test
    fun `Unicode and punycode lookalikes are not shown as another onion`() {
        // Full-width forms and Unicode dots map to the same ASCII host.
        val fullWidth = good.map { (it.code + 0xfee0).toChar() }.joinToString("")
        assertShown("http://$fullWidth\uff0e\uff4f\uff4e\uff49\uff4f\uff4e/")
        assertShown("http://$good\u3002onion/")
        assertShown("http://$good.onion\u3002")
        // A Cyrillic o in onion is a different name.
        assertHidden("http://$good.\u043fnion/")
        // A punycode label is not a v3 onion label.
        assertHidden("http://xn--${good.drop(4)}.onion/")
    }

    @Test
    fun `onions outside the host are not shown`() {
        for (url in listOf(
            "http://$good.evil.com/",
            "http://$good.onion.evil.com/",
            "http://$good.onion.evil/",
            "http://evil.example/?u=$good.onion",
            "http://evil.example/#$good.onion",
            "http://evil.example/$good.onion",
            "http://$good.onion@evil.example/",
            "http://evil.example\\\\@$good.onion/",
        )) {
            assertHidden(url)
        }
    }

    @Test
    fun `non-http, scheme-relative and scheme-less URLs are not shown`() {
        for (url in listOf(
            "ftp://$good.onion/",
            "javascript://$good.onion/",
            "ws://$good.onion/",
            "//$good.onion/",
            "$good.onion",
            "$good.onion/testnet",
        )) {
            assertHidden(url)
        }
    }

    @Test
    fun `subdomains do not change the shortened service label`() {
        assertShown("http://mempool.$good.onion/")
        assertShown("https://a.b.c.$good.onion:8443/")
        assertShown("http://$mempool.$good.onion/")
        assertEquals("Explorer: mempool\u2026r6ad.onion", line("http://www.$mempool/"))
    }
}
