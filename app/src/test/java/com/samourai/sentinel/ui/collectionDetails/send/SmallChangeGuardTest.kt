package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #722: unit tests for opt-in small-change threshold & offer evaluation.
 */
class SmallChangeGuardTest {

    @Test
    fun thresholdUsesMaxOf1000AndSpendLaterCostWithNoCap() {
        // Native SegWit (68 vB)
        assertEquals(1_000L, SmallChange.thresholdSats(AddressTypes.BIP84, 1L))
        assertEquals(1_000L, SmallChange.thresholdSats(AddressTypes.BIP84, 5L))
        assertEquals(1_000L, SmallChange.thresholdSats(AddressTypes.BIP84, 14L))
        assertEquals(1_020L, SmallChange.thresholdSats(AddressTypes.BIP84, 15L))
        assertEquals(3_400L, SmallChange.thresholdSats(AddressTypes.BIP84, 50L))
        assertEquals(6_800L, SmallChange.thresholdSats(AddressTypes.BIP84, 100L)) // uncapped!

        // Nested SegWit (91 vB)
        assertEquals(1_000L, SmallChange.thresholdSats(AddressTypes.BIP49, 10L))
        assertEquals(1_820L, SmallChange.thresholdSats(AddressTypes.BIP49, 20L))

        // Legacy (148 vB)
        assertEquals(1_000L, SmallChange.thresholdSats(AddressTypes.BIP44, 5L))
        assertEquals(1_480L, SmallChange.thresholdSats(AddressTypes.BIP44, 10L))
        assertEquals(7_400L, SmallChange.thresholdSats(AddressTypes.BIP44, 50L))
    }

    @Test
    fun offerAppearsBelowThresholdAndNeverWithMaxOrOverFeeCap() {
        // Mockup State 18: inputs=72000, payments=70000, baseFee=1200, change=800 at 5 sat/vB
        val offer = SmallChange.evaluate(
            changeSats = 800L,
            changeType = AddressTypes.BIP84,
            feeRateSatPerVb = 5L,
            inputsTotalSats = 72_000L,
            paymentsTotalSats = 70_000L,
            feeNoChangeSats = 1_045L,
            maxAllowedFeeNoChangeSats = 200_000L,
            hasMaxPayment = false,
            accepted = false,
        )
        assertNotNull(offer)
        assertEquals(800L, offer!!.changeSats)
        assertEquals(2_000L, offer.foldedFeeSats)
        assertEquals(955L, offer.extraFeeOverNoChangeSats)
        assertFalse(offer.isDust)
        assertFalse(offer.accepted)

        // Sub-546 dust change is flagged as dust and still offers opt-in fold.
        val dustOffer = SmallChange.evaluate(
            changeSats = 300L,
            changeType = AddressTypes.BIP84,
            feeRateSatPerVb = 5L,
            inputsTotalSats = 71_500L,
            paymentsTotalSats = 70_000L,
            feeNoChangeSats = 1_045L,
            maxAllowedFeeNoChangeSats = 200_000L,
            hasMaxPayment = false,
            accepted = false,
        )
        assertNotNull(dustOffer)
        assertTrue(dustOffer!!.isDust)

        // Never offered when a payment uses Max.
        assertNull(
            SmallChange.evaluate(
                changeSats = 800L,
                changeType = AddressTypes.BIP84,
                feeRateSatPerVb = 5L,
                inputsTotalSats = 72_000L,
                paymentsTotalSats = 70_000L,
                feeNoChangeSats = 1_045L,
                maxAllowedFeeNoChangeSats = 200_000L,
                hasMaxPayment = true,
                accepted = false,
            )
        )

        // Never offered at or above threshold.
        assertNull(
            SmallChange.evaluate(
                changeSats = 1_000L,
                changeType = AddressTypes.BIP84,
                feeRateSatPerVb = 5L,
                inputsTotalSats = 72_200L,
                paymentsTotalSats = 70_000L,
                feeNoChangeSats = 1_045L,
                maxAllowedFeeNoChangeSats = 200_000L,
                hasMaxPayment = false,
                accepted = false,
            )
        )

        // Refused when folding would exceed 1,000 sat/vB ceiling.
        assertNull(
            SmallChange.evaluate(
                changeSats = 800L,
                changeType = AddressTypes.BIP84,
                feeRateSatPerVb = 999L,
                inputsTotalSats = 220_000L,
                paymentsTotalSats = 70_000L,
                feeNoChangeSats = 149_000L,
                maxAllowedFeeNoChangeSats = 149_500L,
                hasMaxPayment = false,
                accepted = false,
            )
        )
    }
}
