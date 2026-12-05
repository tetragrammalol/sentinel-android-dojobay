package com.samourai.sentinel.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phrases the pushtx path treats as "the node already has this
 * transaction". Pure: the HTTP door is covered by [BroadcastPushTest].
 */
class BroadcastPushAcceptanceTest {

    @Test
    fun `bitcoin core already-in-chain and mempool replies are recognised`() {
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction already in block chain"))
        assertTrue(isAlreadyKnownBroadcastMessage("txn-already-in-mempool"))
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction already known"))
        assertTrue(isAlreadyKnownBroadcastMessage("already in the mempool"))
        assertTrue(isAlreadyKnownBroadcastMessage("ALREADY KNOWN"))
    }

    @Test
    fun `ordinary pushtx failures are not treated as already known`() {
        assertFalse(isAlreadyKnownBroadcastMessage(null))
        assertFalse(isAlreadyKnownBroadcastMessage(""))
        assertFalse(isAlreadyKnownBroadcastMessage("min relay fee not met"))
        assertFalse(isAlreadyKnownBroadcastMessage("Missing inputs"))
        assertFalse(isAlreadyKnownBroadcastMessage("txn-mempool-conflict"))
        assertFalse(isAlreadyKnownBroadcastMessage("insufficient fee"))
        // "already" alone is not enough (e.g. already spent inputs).
        assertFalse(isAlreadyKnownBroadcastMessage("inputs already spent"))
        assertFalse(isAlreadyKnownBroadcastMessage("transaction already finalized"))
    }
}
