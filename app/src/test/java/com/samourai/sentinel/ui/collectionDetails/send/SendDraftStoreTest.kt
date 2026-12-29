package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.Utxo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #763: pure JVM unit tests for [SendDraftStore], [SendDraft], and [DraftCoinRevalidation].
 */
class SendDraftStoreTest {

    @Before
    fun setUp() {
        SendDraftStore.resetForTest()
    }

    @After
    fun tearDown() {
        SendDraftStore.resetForTest()
    }

    private fun sampleDraft(
        collectionId: String = "col-everyday",
        collectionName: String = "Everyday collection",
        address: String = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
        amountSats: Long? = 125_000L,
        isMax: Boolean = false,
        label: String = "Coffee",
        feeChoice: DraftFeeChoice = DraftFeeChoice.Preset(DraftFeePreset.NORMAL),
        pinnedOutpoints: Set<String> = emptySet(),
    ): SendDraft = SendDraft(
        sourceCollectionId = collectionId,
        sourceCollectionName = collectionName,
        fromPubKey = "zpub-everyday",
        fromPubLabel = "Deposit",
        isBatchMode = false,
        payments = listOf(
            DraftPayment(
                address = address,
                amountSats = amountSats,
                isMax = isMax,
                label = label,
            ),
        ),
        feeChoice = feeChoice,
        pinnedOutpoints = pinnedOutpoints,
    )

    @Test
    fun singleDraftSavedAndEmptyFormNeverOverwrites() {
        val gen = SendDraftStore.currentGeneration()
        val first = sampleDraft()
        assertTrue(SendDraftStore.save(first, gen))
        assertEquals(first, SendDraftStore.current())

        val emptyOther = SendDraft(
            sourceCollectionId = "col-savings",
            sourceCollectionName = "Savings",
            fromPubKey = "zpub-savings",
            fromPubLabel = "Deposit",
            isBatchMode = false,
            payments = listOf(DraftPayment()),
        )
        assertFalse(emptyOther.hasMeaningfulContent())
        assertFalse(SendDraftStore.save(emptyOther, gen))
        assertEquals("col-everyday", SendDraftStore.current()?.sourceCollectionId)
    }

    @Test
    fun fillingOtherCollectionReplacesSingleDraft() {
        val gen = SendDraftStore.currentGeneration()
        assertTrue(SendDraftStore.save(sampleDraft("col-a", "Everyday"), gen))
        val second = sampleDraft("col-b", "Savings", label = "Rent")
        assertTrue(SendDraftStore.save(second, gen))
        assertEquals("col-b", SendDraftStore.current()?.sourceCollectionId)
        assertEquals("Rent", SendDraftStore.current()?.payments?.first()?.label)
    }

    @Test
    fun wipeOnLockClearsDraftNotifiesListenersAndBlocksStaleTeardownResave() {
        val oldGen = SendDraftStore.currentGeneration()
        assertTrue(SendDraftStore.save(sampleDraft(), oldGen))

        var notifiedReason: SendDraftStore.WipeReason? = null
        var notifiedGen = -1L
        val listener = SendDraftStore.registerWipeListener { reason, gen ->
            notifiedReason = reason
            notifiedGen = gen
        }
        try {
            SendDraftStore.wipeOnLock()
            assertNull(SendDraftStore.current())
            assertEquals(SendDraftStore.WipeReason.LOCK, notifiedReason)
            assertEquals(oldGen + 1L, notifiedGen)
            assertEquals(oldGen + 1L, SendDraftStore.currentGeneration())

            // A live Send screen tearing down after the lock holds oldGen and must not re-save.
            assertFalse(SendDraftStore.save(sampleDraft(), oldGen))
            assertNull(SendDraftStore.current())
        } finally {
            SendDraftStore.unregisterWipeListener(listener)
        }
    }

    @Test
    fun clearOnBroadcastAndWipeAndResetClearDraftAndAdvanceGeneration() {
        val g0 = SendDraftStore.currentGeneration()
        assertTrue(SendDraftStore.save(sampleDraft(), g0))
        SendDraftStore.clearOnBroadcast()
        assertNull(SendDraftStore.current())
        val g1 = SendDraftStore.currentGeneration()
        assertTrue(g1 > g0)
        assertFalse(SendDraftStore.save(sampleDraft(), g0))

        assertTrue(SendDraftStore.save(sampleDraft(), g1))
        SendDraftStore.wipeAndReset()
        assertNull(SendDraftStore.current())
        assertTrue(SendDraftStore.currentGeneration() > g1)
    }

    @Test
    fun clearForCollectionOnlyClearsMatchingCollection() {
        val gen = SendDraftStore.currentGeneration()
        assertTrue(SendDraftStore.save(sampleDraft("col-a", "Everyday"), gen))

        SendDraftStore.clearForCollection("col-b")
        assertNotNull(SendDraftStore.current())

        SendDraftStore.clearForCollection("col-a")
        assertNull(SendDraftStore.current())
    }

    @Test
    fun coinRevalidationDetectsAllSomeAndNoneAvailableIncludingBlocked() {
        val u1 = Utxo(txHash = "aa".repeat(32), txOutputN = 0, value = 100_000L)
        val u2 = Utxo(txHash = "bb".repeat(32), txOutputN = 1, value = 200_000L)
        val k1 = CoinSelection.keyOf(u1)
        val k2 = CoinSelection.keyOf(u2)

        assertEquals(
            DraftCoinRevalidation.Outcome.NONE_PINNED,
            DraftCoinRevalidation.evaluate(emptySet(), listOf(u1, u2)) { false },
        )
        assertEquals(
            DraftCoinRevalidation.Outcome.ALL_AVAILABLE,
            DraftCoinRevalidation.evaluate(setOf(k1, k2), listOf(u1, u2)) { false },
        )
        assertEquals(
            DraftCoinRevalidation.Outcome.SOME_UNAVAILABLE,
            DraftCoinRevalidation.evaluate(setOf(k1, k2), listOf(u1)) { false },
        )
        // Blocked coin counts as unavailable
        assertEquals(
            DraftCoinRevalidation.Outcome.SOME_UNAVAILABLE,
            DraftCoinRevalidation.evaluate(setOf(k1, k2), listOf(u1, u2)) { it === u2 },
        )
        assertEquals(
            DraftCoinRevalidation.Outcome.ALL_UNAVAILABLE,
            DraftCoinRevalidation.evaluate(setOf(k1, k2), emptyList()) { false },
        )
        assertEquals(
            DraftCoinRevalidation.Outcome.ALL_UNAVAILABLE,
            DraftCoinRevalidation.evaluate(setOf(k1), listOf(u1)) { true },
        )
    }

    @Test
    fun meaningfulContentRecognizesCustomFeeAndPinnedCoinsAndMax() {
        val customFeeOnly = sampleDraft(
            address = "",
            amountSats = null,
            label = "",
            feeChoice = DraftFeeChoice.Custom("12.5", 12.5),
        )
        assertTrue(customFeeOnly.hasMeaningfulContent())

        val pinnedOnly = sampleDraft(
            address = "",
            amountSats = null,
            label = "",
            pinnedOutpoints = setOf("aa:0"),
        )
        assertTrue(pinnedOnly.hasMeaningfulContent())

        val maxOnly = sampleDraft(
            address = "",
            amountSats = 50_000L,
            isMax = true,
            label = "",
        )
        assertTrue(maxOnly.hasMeaningfulContent())
    }
}
