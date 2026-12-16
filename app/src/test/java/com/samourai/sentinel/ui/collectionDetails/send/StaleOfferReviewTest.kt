package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleOfferReviewTest {

    @Test
    fun `other destinations and current offers get no new warning`() {
        listOf(
            OfferReviewState.NOT_AUTOMATIC_OFFER,
            OfferReviewState.CURRENT,
        ).forEach { state ->
            val decision = offerReviewDecision(state)
            assertNull(decision.warning)
            assertNull(decision.recomposeLabel)
            assertFalse(decision.recomposeEnabled)
        }
    }

    @Test
    fun `payment check suspends replacement without clearing the review`() {
        val decision = offerReviewDecision(OfferReviewState.CHECKING)
        assertEquals(
            "Payment detected; checking for a fresh address.",
            decision.warning,
        )
        assertNull(decision.recomposeLabel)
        assertFalse(decision.recomposeEnabled)
    }

    @Test
    fun `stale offer keeps snapshot and requires explicit recomposition`() {
        val decision = offerReviewDecision(OfferReviewState.STALE)
        assertEquals("Recompose with fresh address", decision.recomposeLabel)
        assertTrue(decision.recomposeEnabled)
        assertTrue(decision.warning.orEmpty().contains("has not changed"))
    }

    @Test
    fun `unavailable replacement cannot silently reuse the reviewed address`() {
        val decision = offerReviewDecision(OfferReviewState.UNAVAILABLE)
        assertEquals(STALE_OFFER_UNAVAILABLE, decision.warning)
        assertFalse(decision.recomposeEnabled)
    }
}
