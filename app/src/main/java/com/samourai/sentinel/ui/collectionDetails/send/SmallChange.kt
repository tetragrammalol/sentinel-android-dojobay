package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import kotlin.math.max

/**
 * #722: opt-in small-change suggestion and threshold math.
 *
 * When a transaction leaves a change output smaller than
 * max(1,000 sats, estimated cost to spend that change coin later at the
 * current fee rate), Sentinel offers to fold that change into the miner
 * fee instead of creating an uneconomical change coin.
 *
 * Never automatic: the user explicitly opts in, and any edit to inputs,
 * amounts, payments or fee rate resets acceptance.
 */
internal object SmallChange {

    /** Minimum small-change threshold floor in sats. */
    const val MIN_THRESHOLD_SATS: Long = 1_000L

    /** Dust threshold below which a change output cannot be created. */
    const val DUST_LIMIT_SATS: Long = 546L

    /** Estimated input weight in vbytes to spend a change output later. */
    const val VBYTES_NATIVE_SEGWIT: Long = 68L
    const val VBYTES_NESTED_SEGWIT: Long = 91L
    const val VBYTES_LEGACY: Long = 148L

    /** Convert FeeUtil's sat/kB rate (defaultPerKB) to sat/vB. */
    fun satPerVbFromPerKb(feePerKb: Long): Long = (feePerKb / 1000L).coerceAtLeast(1L)

    /** Estimated vbytes to spend a change coin of [changeType] later. */
    fun spendCostVbytes(changeType: AddressTypes?): Long = when (changeType) {
        AddressTypes.BIP84 -> VBYTES_NATIVE_SEGWIT
        AddressTypes.BIP49 -> VBYTES_NESTED_SEGWIT
        AddressTypes.BIP44 -> VBYTES_LEGACY
        else -> VBYTES_NATIVE_SEGWIT
    }

    /**
     * Threshold below which change is considered small:
     * max(1,000 sats, spendCostVbytes(changeType) * feeRateSatPerVb).
     * Uncapped by design.
     */
    fun thresholdSats(changeType: AddressTypes?, feeRateSatPerVb: Long): Long {
        val rate = feeRateSatPerVb.coerceAtLeast(0L)
        val spendLaterCost = spendCostVbytes(changeType) * rate
        return max(MIN_THRESHOLD_SATS, spendLaterCost)
    }

    /**
     * Evaluate whether the opt-in small-change offer applies.
     *
     * Returns null when:
     * - any payment uses Max (no change output exists),
     * - change is <= 0 or >= threshold,
     * - or folding would exceed the 1,000 sat/vB fee ceiling.
     */
    fun evaluate(
        changeSats: Long,
        changeType: AddressTypes?,
        feeRateSatPerVb: Long,
        inputsTotalSats: Long,
        paymentsTotalSats: Long,
        feeNoChangeSats: Long,
        maxAllowedFeeNoChangeSats: Long,
        hasMaxPayment: Boolean,
        accepted: Boolean,
    ): SmallChangeOffer? {
        if (hasMaxPayment) return null
        if (changeSats <= 0L) return null
        val threshold = thresholdSats(changeType, feeRateSatPerVb)
        if (changeSats >= threshold) return null
        val foldedFee = inputsTotalSats - paymentsTotalSats
        if (foldedFee < feeNoChangeSats) return null
        val extraOverNoChange = foldedFee - feeNoChangeSats
        val exceedsCap = foldedFee > maxAllowedFeeNoChangeSats
        if (exceedsCap) return null
        return SmallChangeOffer(
            changeSats = changeSats,
            thresholdSats = threshold,
            isDust = changeSats < DUST_LIMIT_SATS,
            foldedFeeSats = foldedFee,
            extraFeeOverNoChangeSats = extraOverNoChange,
            accepted = accepted,
        )
    }
}

/**
 * Current opt-in small-change suggestion for the compose screen.
 *
 * [changeSats] is the change coin that would be created if not folded.
 * [foldedFeeSats] is the total miner fee (selected inputs minus payments)
 * if the user accepts folding.
 * [extraFeeOverNoChangeSats] is foldedFeeSats minus the no-change rate fee,
 * checked for exact equality by TransactionComposer's value-balance guard.
 */
internal data class SmallChangeOffer(
    val changeSats: Long,
    val thresholdSats: Long,
    val isDust: Boolean,
    val foldedFeeSats: Long,
    val extraFeeOverNoChangeSats: Long,
    val accepted: Boolean = false,
)
