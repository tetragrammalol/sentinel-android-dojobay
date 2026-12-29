package com.samourai.sentinel.ui.dojo

import com.samourai.sentinel.data.txfacts.TxFactsResolver
import com.samourai.sentinel.ui.webview.ExplorerBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Community list shows the sibling explorer, not the Dojo pairing onion. */
class CommunityDojoSubtitleTest {

    private val pairingUrl = "http://pairdojo.onion/v2"

    @Test
    fun `explorer line shows the shortened explorer and never the pairing onion`() {
        val explorerUrl = "http://" + TxFactsResolver.MEMPOOL_ONION_HOST + "/testnet"
        val explorerLabel = ExplorerBinding.truncateExplorerLabel(explorerUrl)
        assertEquals("mempool…r6ad.onion", explorerLabel)
        val node = nodeWith("1.29.2", explorerUrl)

        assertEquals("v1.29.2 • Singapore • online", communityDojoSubtitle(node))
        val line = communityDojoExplorerLine(node)!!
        assertEquals("Explorer: mempool.space (mempool…r6ad.onion)", line)
        assertFalse(line.contains("pairdojo"))
        assertFalse(line.contains(pairingUrl))
    }

    private val ownOnion = "rnyttli" + "a".repeat(45) + "xbcd.onion"

    private fun nodeWith(version: String?, explorerUrl: String?, type: String? = "explorer.btc_rpc_explorer") =
        CommunityDojoNode(
            version = version,
            jurisdiction = "Singapore",
            status = "active",
            payload = CommunityDojoPayload(
                pairing = Pairing(url = pairingUrl),
                explorer = explorerUrl?.let { Explorer(type = type, url = it) },
            ),
        )

    @Test
    fun `only versions that pass the strict shape check are shown`() {
        for (valid in listOf("1.29.2", "1", "6.1.0-rc.1+build", "A".repeat(32))) {
            assertEquals(valid, "v$valid • Singapore • online", communityDojoSubtitle(nodeWith(valid, null)))
        }
        val invalid = listOf(
            null, "", " ", "A".repeat(33), "1.29.2 beta", " 1.29.2", "1.29.2 ",
            "1.29.2\n", "1.2\t9", "1.29\u0000", "1.29\u202e2", "1.29\u20662",
            "1\u200b.2", "１.２", "1.2/3", "<b>1</b>",
        )
        for (bad in invalid) {
            assertEquals("version: $bad", "Singapore • online", communityDojoSubtitle(nodeWith(bad, null)))
        }
    }

    @Test
    fun `a specific onion explorer keeps its own shortened address`() {
        val node = nodeWith("1.29.2", "http://$ownOnion/testnet")
        assertEquals("Explorer: rnyttli…xbcd.onion", communityDojoExplorerLine(node))
        assertEquals("v1.29.2 • Singapore • online", communityDojoSubtitle(node))
        assertEquals(
            "Explorer: rnyttli…xbcd.onion",
            communityDojoExplorerLine(nodeWith(null, "https://mempool.$ownOnion:8443/")),
        )
    }

    @Test
    fun `mempool is named only when the parsed host is exactly its onion`() {
        val mempool = TxFactsResolver.MEMPOOL_ONION_HOST
        val named = "Explorer: mempool.space (mempool…r6ad.onion)"
        for (type in listOf(null, "", "explorer.mempool", "explorer.btc_rpc_explorer")) {
            assertEquals(named, communityDojoExplorerLine(nodeWith(null, "http://$mempool", type)))
            assertEquals(
                "Explorer: rnyttli…xbcd.onion",
                communityDojoExplorerLine(nodeWith(null, "http://$ownOnion", type)),
            )
        }
        assertEquals(named, communityDojoExplorerLine(nodeWith(null, "HTTP://${mempool.uppercase()}:80/tx")))
        assertEquals(
            "Explorer: mempool…r6ad.onion",
            communityDojoExplorerLine(nodeWith(null, "http://www.$mempool/")),
        )
        assertEquals(
            "Explorer: rnyttli…xbcd.onion",
            communityDojoExplorerLine(nodeWith(null, "http://$mempool@$ownOnion/$mempool")),
        )
        assertNull(communityDojoExplorerLine(nodeWith(null, "https://mempool.space/", "explorer.mempool")))
    }

    @Test
    fun `there is no explorer line without an onion explorer`() {
        assertNull(communityDojoExplorerLine(CommunityDojoNode()))
        assertNull(communityDojoExplorerLine(CommunityDojoNode(payload = CommunityDojoPayload())))
        for (url in listOf(
            "", "  ", "https://explorer.example/tx", "http://explorer.example/$ownOnion",
            "http://$ownOnion@explorer.example/", "http://$ownOnion.example.com/",
            "http://.onion/", "not a url",
        )) {
            assertNull(url, communityDojoExplorerLine(nodeWith("1.29.2", url)))
        }
    }

    @Test
    fun `a clearnet explorer shows no address`() {
        val clearnetUrl = "https://explorer.example/tx/abc"
        val line = communityDojoSubtitle(
            CommunityDojoNode(
                version = "1.29.2",
                jurisdiction = "Singapore",
                status = "active",
                payload = CommunityDojoPayload(
                    pairing = Pairing(url = pairingUrl),
                    explorer = Explorer(url = clearnetUrl),
                ),
            ),
        )
        assertEquals("v1.29.2 • Singapore • online", line)
        assertFalse(line.contains("explorer.example"))
        assertFalse(line.contains(clearnetUrl))
        assertFalse(line.contains("pairdojo"))
        assertFalse(line.contains(".onion"))
    }

    @Test
    fun `a node with no explorer shows no onion`() {
        val line = communityDojoSubtitle(
            CommunityDojoNode(
                version = "1.2",
                jurisdiction = "Singapore",
                status = "offline",
                payload = CommunityDojoPayload(
                    pairing = Pairing(url = pairingUrl),
                ),
            ),
        )
        assertEquals("v1.2 • Singapore • offline", line)
        assertFalse(line.contains("onion"))
        assertFalse(line.contains("pairdojo"))
    }
}
