package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.send.FeeUtil as AppFeeUtil
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.bipFormat.BipFormat
import com.samourai.wallet.util.FeeUtil
import org.bitcoinj.core.NetworkParameters

/**
 * #722: the sweep's miner fee. A sweep pays one output, so its size is the
 * swept inputs (the shared estimator's input sizes, as before) plus that
 * output counted by its own script: a sweep into a P2TR or P2WSH address is
 * 43 vB, not the flat 34 it was sized at, and P2WPKH, P2SH and P2PKH are
 * their serialized 31, 32 and 34.
 *
 * Kept pure (no fragment, no Android) so the same arithmetic is exercised
 * against transactions the sweep path really builds and signs.
 */
internal object SweepFee {

    /**
     * The script the sweep pays for [address], built by the same format
     * provider the transaction itself uses, or null when it cannot be
     * built (the output is then sized as before, at the old flat figure).
     */
    fun destinationScript(address: String?, params: NetworkParameters? = SentinelState.getNetworkParam()): ByteArray? {
        if (params == null) return null
        if (address.isNullOrEmpty()) return null
        return try {
            BIP_FORMAT.PROVIDER.getTransactionOutput(address, PROBE_SATS, params).scriptBytes
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Estimated size in vB of a sweep of [inputCount] coins of [bipFormat] to
     * [destinationScript]. [uncompressedKey] is true for a legacy key that
     * was entered uncompressed: its P2PKH inputs carry a 65 byte public key
     * instead of 33, 32 vB more each.
     */
    fun sizeVb(
        bipFormat: BipFormat,
        inputCount: Int,
        destinationScript: ByteArray?,
        uncompressedKey: Boolean = false,
    ): Int {
        var inputsP2PKH = 0
        var inputsP2SHP2WPKH = 0
        var inputsP2WPKH = 0
        when {
            bipFormat === BIP_FORMAT.SEGWIT_COMPAT -> inputsP2SHP2WPKH = inputCount
            bipFormat === BIP_FORMAT.SEGWIT_NATIVE -> inputsP2WPKH = inputCount
            // Taproot key-path inputs are smaller than a P2WPKH input; counted as one.
            bipFormat === BIP_FORMAT.TAPROOT -> inputsP2WPKH = inputCount
            else -> inputsP2PKH = inputCount
        }
        val shared = FeeUtil.getInstance()
        // The shared estimator with no outputs is the inputs plus overhead.
        val inputsAndOverhead = shared.estimatedSizeSegwit(inputsP2PKH, inputsP2SHP2WPKH, inputsP2WPKH, 0, 0, 0)
        val output = if (destinationScript == null) UNKNOWN_DESTINATION_VB else AppFeeUtil.estimatedOutputLen(destinationScript)
        val uncompressedExtra =
            if (uncompressedKey && bipFormat === BIP_FORMAT.LEGACY) inputCount * UNCOMPRESSED_PUBKEY_EXTRA_VB else 0
        return inputsAndOverhead + uncompressedExtra + output
    }

    /** The fee in sats for a sweep at [feePerB] sat/vB. */
    fun fee(
        bipFormat: BipFormat,
        inputCount: Int,
        destinationScript: ByteArray?,
        feePerB: Long,
        uncompressedKey: Boolean = false,
    ): Long = FeeUtil.getInstance().calculateFee(
        sizeVb(bipFormat, inputCount, destinationScript, uncompressedKey),
        feePerB
    )

    /** A 65 byte uncompressed public key against a 33 byte compressed one. */
    private const val UNCOMPRESSED_PUBKEY_EXTRA_VB = 32

    /** Any positive amount: only the script of the built output is read. */
    private const val PROBE_SATS = 1_000L

    /** The shared estimator's flat output size, kept when the destination cannot be read. */
    private const val UNKNOWN_DESTINATION_VB = 34
}
