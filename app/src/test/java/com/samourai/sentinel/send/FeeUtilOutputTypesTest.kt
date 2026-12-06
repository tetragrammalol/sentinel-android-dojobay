package com.samourai.sentinel.send

import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.script.ScriptBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger

/**
 * #722: output-type-aware size and fee counting in the app's [FeeUtil], pure
 * JVM. The script vectors are the BIP173 and BIP350 test addresses, one per
 * output type, turned into scripts by the same decoders the composer uses.
 *
 * Serialized output size is 8 (value) + compact-size script length + script:
 * P2WPKH 8+1+22 = 31, P2SH 8+1+23 = 32, P2PKH 8+1+25 = 34, and the two
 * 32-byte witness programs P2WSH and P2TR 8+1+34 = 43. The estimator keeps
 * its flat 33 for the first three (their estimates must not move) and counts
 * the wider ones at 43.
 */
class FeeUtilOutputTypesTest {

    private val params = MainNetParams()
    private val fees = FeeUtil.getInstance()

    private val p2wpkh = bech32Script("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
    private val p2wsh = bech32Script("bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3")
    private val p2tr = bech32Script("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0")
    private val p2sh = base58Script("3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy")
    private val p2pkh = base58Script("1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2")

    @Before
    fun setUp() {
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        fees.suggestedFee = suggested
    }

    private fun bech32Script(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    private fun base58Script(address: String): ByteArray =
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program

    private fun wireSize(script: ByteArray): Int =
        TransactionOutput(params, null, Coin.valueOf(1000L), script).unsafeBitcoinSerialize().size

    @Test
    fun `the serialized output sizes are the BIP141 figures per type`() {
        assertEquals(31, wireSize(p2wpkh))
        assertEquals(32, wireSize(p2sh))
        assertEquals(34, wireSize(p2pkh))
        assertEquals(43, wireSize(p2wsh))
        assertEquals(43, wireSize(p2tr))
    }

    @Test
    fun `the 32-byte witness programs count at their real size, the rest keep the flat 33`() {
        assertEquals(43, FeeUtil.estimatedOutputLen(p2tr))
        assertEquals(43, FeeUtil.estimatedOutputLen(p2wsh))
        assertEquals(33, FeeUtil.estimatedOutputLen(p2wpkh))
        assertEquals(33, FeeUtil.estimatedOutputLen(p2sh))
        assertEquals(33, FeeUtil.estimatedOutputLen(p2pkh))
        // the wide figure is exactly the serialized size
        assertEquals(wireSize(p2tr), FeeUtil.ESTIMATED_OUTPUT_LEN_WITNESS_32)
    }

    @Test
    fun `only a 34-byte version byte plus 32-byte push script is wide`() {
        assertTrue(FeeUtil.isWitness32Script(p2tr))
        assertTrue(FeeUtil.isWitness32Script(p2wsh))
        // a later witness version with a 32-byte program is the same size
        assertTrue(FeeUtil.isWitness32Script(byteArrayOf(0x52, 0x20) + ByteArray(32)))
        assertFalse(FeeUtil.isWitness32Script(p2wpkh))
        assertFalse(FeeUtil.isWitness32Script(p2sh))
        assertFalse(FeeUtil.isWitness32Script(p2pkh))
        assertFalse(FeeUtil.isWitness32Script(ByteArray(0)))
        assertFalse(FeeUtil.isWitness32Script(null))
        // wrong push length, wrong length overall, not a version opcode
        assertFalse(FeeUtil.isWitness32Script(byteArrayOf(0x51, 0x1f) + ByteArray(32)))
        assertFalse(FeeUtil.isWitness32Script(byteArrayOf(0x51, 0x20) + ByteArray(31)))
        assertFalse(FeeUtil.isWitness32Script(byteArrayOf(0x6a, 0x20) + ByteArray(32)))
    }

    @Test
    fun `the old outputs-count overload is unchanged`() {
        // 85 + 1 input, 10 overhead, two flat outputs: the figure every
        // existing estimate rests on.
        assertEquals(162, fees.estimatedSizeSegwit(0, 0, 1, 2))
        assertEquals(129, fees.estimatedSizeSegwit(0, 0, 1, 1))
        assertEquals(235, fees.estimatedSizeSegwit(1, 0, 0, 2))
        assertEquals(185, fees.estimatedSizeSegwit(0, 1, 0, 2))
        assertEquals(162, fees.estimatedSizeByOutputKind(0, 0, 1, 2, 0))
    }

    @Test
    fun `a mix of every type is counted by type, inputs untouched`() {
        // 96 for one P2WPKH input plus overhead.
        val inputs = 96
        assertEquals(inputs + 33 + 33, size(listOf(p2wpkh, p2wpkh)))
        assertEquals(inputs + 43 + 33, size(listOf(p2tr, p2wpkh)))
        assertEquals(inputs + 43 + 43, size(listOf(p2tr, p2wsh)))
        assertEquals(inputs + 33 + 33, size(listOf(p2sh, p2pkh)))
        // a batch: five payments of every type plus a Taproot change
        assertEquals(
            inputs + 33 + 43 + 43 + 33 + 33 + 43,
            size(listOf(p2wpkh, p2tr, p2wsh, p2sh, p2pkh, p2tr))
        )
        // order does not matter
        assertEquals(
            size(listOf(p2wpkh, p2tr, p2wsh, p2sh, p2pkh, p2tr)),
            size(listOf(p2tr, p2pkh, p2tr, p2sh, p2wsh, p2wpkh))
        )
    }

    @Test
    fun `the change output type counts like any other`() {
        // Taproot change is not produced yet (change follows the sending
        // account), but the count must follow the script when it is.
        assertEquals(96 + 33 + 43, size(listOf(p2wpkh, p2tr)))
        assertEquals(96 + 43 + 43, size(listOf(p2tr, p2tr)))
    }

    @Test
    fun `input types still weigh what they did`() {
        // P2PKH 158 + 1, P2SH-P2WPKH 108 + 1, P2WPKH 85 + 1, overhead 10.
        assertEquals(
            (158 + 1) + (108 + 1) + (85 + 1) + 10 + 43 + 33,
            fees.estimatedSizeForOutputs(1, 1, 1, listOf(p2tr, p2wpkh))
        )
    }

    @Test
    fun `an output with no known script counts as a standard output`() {
        assertEquals(96 + 33 + 33, size(listOf(p2wpkh, ByteArray(0))))
        assertEquals(96 + 43 + 33, size(listOf(p2tr, ByteArray(0))))
    }

    @Test
    fun `no outputs is just inputs and overhead`() {
        assertEquals(96, size(emptyList()))
    }

    @Test
    fun `the fee follows the size at the suggested rate`() {
        assertEquals(172L, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2tr, p2wpkh)).toLong())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(10_000L)
        fees.suggestedFee = suggested
        // calculateFee works in doubles and truncates, so a figure can land
        // one sat under the exact size * rate (existing behaviour, not part
        // of #722); compare within that one sat.
        assertEquals(1_620.0, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2wpkh, p2sh)).toDouble(), 1.0)
        assertEquals(1_720.0, fees.estimatedFeeForOutputs(0, 0, 1, listOf(p2wsh, p2wpkh)).toDouble(), 1.0)
    }

    private fun size(outputs: List<ByteArray>): Int =
        fees.estimatedSizeForOutputs(0, 0, 1, outputs)
}
