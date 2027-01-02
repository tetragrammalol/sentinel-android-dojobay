package com.samourai.sentinel.ui.collectionDetails.send

import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #722: unit tests for the per-payment batch review diagram:
 * shuffled output order preservation, 1-based compose ordinals and labels,
 * multi-payment totals, feeIsHigh / feeExceedsPayments, spendsEntirely,
 * 10-output batch display without truncation, folded small-change fee,
 * and large PSBT QR warning threshold.
 */
class BatchTxDiagramTest {

    private val params = MainNetParams.get()
    private val addr1 = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val addr2 = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
    private val addr3 = "bc1q9vza2e8x573nczrlzms0wvx3gsqjx7vavgkx0l"
    private val changeAddr = "bc1q0000000000000000000000000000000000000000"

    private fun out(addr: String, sats: Long): TxDiagramOutput =
        TxDiagramOutput(scriptForAddress(addr, params), sats)

    @Test
    fun shuffledBatchOutputsKeepRealOrderWithComposeOrdinalsAndLabels() {
        val inputs = listOf(TxDiagramInput("a".repeat(64) + ":0", 100_000L))
        // Outputs are shuffled: Payment 3, Payment 1, Payment 2
        val outputs = listOf(
            out(addr3, 30_000L),
            out(addr1, 40_000L),
            out(addr2, 28_500L),
        )
        val batchInfo = listOf(
            BatchPaymentDiagramInfo(ordinal = 1, address = addr1, label = "Demo rent"),
            BatchPaymentDiagramInfo(ordinal = 2, address = addr2, label = null),
            BatchPaymentDiagramInfo(ordinal = 3, address = addr3, label = "Demo savings"),
        )

        val diagram = diagramFor(
            inputs = inputs,
            outputs = outputs,
            destinationAddress = addr1,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = batchInfo,
            foldedSmallChangeSats = 800L,
        )

        assertTrue(diagram.isBatch)
        assertTrue(diagram.spendsEntirely)
        assertEquals(98_500L, diagram.paymentSats)
        assertEquals(1_500L, diagram.feeSats)
        assertEquals(800L, diagram.foldedSmallChangeSats)

        val destRows = diagram.rows.filter { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals(3, destRows.size)
        // Exact shuffled order preserved!
        assertEquals(3, destRows[0].ordinal)
        assertEquals("Demo savings", destRows[0].label)
        assertEquals(30_000L, destRows[0].sats)

        assertEquals(1, destRows[1].ordinal)
        assertEquals("Demo rent", destRows[1].label)
        assertEquals(40_000L, destRows[1].sats)

        assertEquals(2, destRows[2].ordinal)
        assertEquals(null, destRows[2].label) // renders as "Payment 2"
        assertEquals(28_500L, destRows[2].sats)

        val page = paginateTxDiagram(diagram)
        assertEquals(3, page.outputs.rows.size)
        assertEquals(0, page.outputs.moreCount)
        assertEquals(800L, page.foldedSmallChangeSats)
        assertFalse(page.feeIsHigh)
        assertFalse(page.feeExceedsPayments)
    }

    @Test
    fun shuffledPaymentsToTheSameAddressKeepTheirOwnLabelsByAmount() {
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput("a".repeat(64) + ":0", 100_000L)),
            outputs = listOf(out(addr1, 60_000L), out(addr1, 30_000L)),
            destinationAddress = addr1,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = listOf(
                BatchPaymentDiagramInfo(ordinal = 1, address = addr1, label = "Demo rent", amountSats = 30_000L),
                BatchPaymentDiagramInfo(ordinal = 2, address = addr1, label = "Demo savings", amountSats = 60_000L),
            ),
        )
        val rows = diagram.rows.filter { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals(listOf(2, 1), rows.map { it.ordinal })
        assertEquals(listOf("Demo savings", "Demo rent"), rows.map { it.label })
        assertEquals(listOf(60_000L, 30_000L), rows.map { it.sats })
        assertEquals(90_000L, diagram.paymentSats)
        assertEquals(10_000L, diagram.feeSats)
    }
    @Test
    fun tenBatchOutputsAreAllDrawnIndividuallyAsDestinations() {
        val inputs = listOf(TxDiagramInput("b".repeat(64) + ":0", 500_000L))
        // Generate 10 distinct mainnet P2WPKH addresses deterministically
        val addrs = (1..10).map { i ->
            val key = org.bitcoinj.core.ECKey.fromPrivate(java.math.BigInteger.valueOf(1000L + i))
            com.samourai.wallet.segwit.SegwitAddress(key.pubKey, params).bech32AsString
        }
        val outputs = addrs.reversed().map { out(it, 49_000L) }
        val batchInfo = addrs.mapIndexed { idx, a ->
            BatchPaymentDiagramInfo(ordinal = idx + 1, address = a, label = null)
        }
        val diagram = diagramFor(
            inputs = inputs,
            outputs = outputs,
            destinationAddress = addrs.first(),
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = batchInfo,
        )
        val page = paginateTxDiagram(diagram)
        assertEquals(10, page.outputs.rows.size)
        assertEquals(0, page.outputs.moreCount)
        assertTrue(page.spendsEntirely)
        // Reversed order means first output is compose ordinal 10
        assertEquals(10, page.outputs.rows.first().ordinal)
        assertEquals(1, page.outputs.rows.last().ordinal)
    }

    @Test
    fun batchHighFeeAndFeeExceedsPaymentsWarnings() {
        val inputs = listOf(TxDiagramInput("c".repeat(64) + ":0", 50_000L))
        val outputs = listOf(out(addr1, 10_000L), out(addr2, 10_000L))
        val batchInfo = listOf(
            BatchPaymentDiagramInfo(1, addr1),
            BatchPaymentDiagramInfo(2, addr2),
        )
        val diagram = diagramFor(
            inputs = inputs,
            outputs = outputs,
            destinationAddress = addr1,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = batchInfo,
        )
        val page = paginateTxDiagram(diagram)
        assertEquals(20_000L, diagram.paymentSats)
        assertEquals(30_000L, diagram.feeSats)
        assertTrue(page.feeIsHigh)
        assertTrue(page.feeExceedsPayments)
        assertEquals(
            com.samourai.sentinel.R.string.send_tx_diagram_fee_exceeds_payments,
            highFeeWarningRes(page),
        )
    }

    @Test
    fun largePsbtQrWarningThresholdIsTenKilobytes() {
        assertEquals(10_000, SendFragment.LARGE_PSBT_QR_WARNING_BYTES)
    }
}
