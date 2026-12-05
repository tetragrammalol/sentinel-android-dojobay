package com.samourai.sentinel.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phrases and reject-reason tokens the pushtx path treats as "the
 * node already has this transaction". Pure: the HTTP door is covered
 * by [BroadcastPushTest].
 */
class BroadcastPushAcceptanceTest {

    @Test
    fun `bitcoin core already-in-chain and mempool replies are recognised`() {
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction already in block chain"))
        assertTrue(isAlreadyKnownBroadcastMessage("txn-already-in-mempool"))
        assertTrue(isAlreadyKnownBroadcastMessage("txn-already-known"))
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction already known"))
        assertTrue(isAlreadyKnownBroadcastMessage("already in the mempool"))
        // Core 28+ sendrawtransaction RPC -27 (was "already in block chain").
        assertTrue(isAlreadyKnownBroadcastMessage("Transaction outputs already in utxo set"))
        assertTrue(isAlreadyKnownBroadcastMessage("TXN-ALREADY-IN-MEMPOOL"))
        assertTrue(isAlreadyKnownBroadcastMessage("error: txn-already-known"))
    }

    @Test
    fun `ordinary pushtx failures are not treated as already known`() {
        assertFalse(isAlreadyKnownBroadcastMessage(null))
        assertFalse(isAlreadyKnownBroadcastMessage(""))
        assertFalse(isAlreadyKnownBroadcastMessage("min relay fee not met"))
        assertFalse(isAlreadyKnownBroadcastMessage("Missing inputs"))
        assertFalse(isAlreadyKnownBroadcastMessage("txn-mempool-conflict"))
        assertFalse(isAlreadyKnownBroadcastMessage("bad-txns-inputs-missingorspent"))
        assertFalse(isAlreadyKnownBroadcastMessage("non-final"))
        assertFalse(isAlreadyKnownBroadcastMessage("insufficient fee"))
        // "already" or "already known" alone is not enough.
        assertFalse(isAlreadyKnownBroadcastMessage("inputs already spent"))
        assertFalse(isAlreadyKnownBroadcastMessage("transaction already finalized"))
        assertFalse(isAlreadyKnownBroadcastMessage("the input was already known to be spent"))
        assertFalse(
            isAlreadyKnownBroadcastMessage(
                "insufficient fee, rejecting replacement of unconfirmed transaction; new feerate is already known"
            )
        )
    }
}
