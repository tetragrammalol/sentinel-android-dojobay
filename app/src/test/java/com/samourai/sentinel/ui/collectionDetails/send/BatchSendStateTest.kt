package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #722: unit tests for the batched Send compose screen state model:
 * order preservation, Remove + Undo, Sparrow-style Max, 10-output cap,
 * careful-review note, auto-swap edge cases, State 17 re-entry override,
 * duplicate external merge + Undo, Postmix batch rules, linking collections,
 * and cross-screen address reservations.
 */
class BatchSendStateTest {

    private val addrA = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val addrB = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
    private val addrC = "bc1q9vza2e8x573nczrlzms0wvx3gsqjx7vavgkx0l"
    private val addrLegacy = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
    private val addrNested = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"

    private fun twoRowState(): BatchSendState {
        val s1 = BatchSendState(
            rows = listOf(BatchPaymentRow(id = 1L, address = addrA, amountSats = 40_000L, label = "Rent")),
            nextRowId = 2L,
        )
        return BatchReducer.addPayment(s1)
    }

    @Test
    fun sparrowMaxRemembersAndRestoresPreviousAmountOrEmpty() {
        var state = twoRowState()
        // Row 1 has 40,000 sats; Row 2 is empty (null).
        assertEquals(40_000L, state.rows[0].amountSats)
        assertNull(state.rows[1].amountSats)

        // Toggle Max on Row 1 -> remembers 40,000.
        state = BatchReducer.toggleMax(state, 1L)
        assertTrue(state.rows[0].isMax)
        assertFalse(state.rows[1].isMax)
        assertEquals(40_000L, state.rows[0].amountSats)

        // Toggle Max on Row 1 again -> turns off, restores 40,000.
        state = BatchReducer.toggleMax(state, 1L)
        assertFalse(state.rows[0].isMax)
        assertEquals(40_000L, state.rows[0].amountSats)

        // Toggle Max on Row 2 (empty) -> Row 2 is Max; toggle off -> stays empty (null).
        state = BatchReducer.toggleMax(state, 2L)
        assertTrue(state.rows[1].isMax)
        state = BatchReducer.toggleMax(state, 2L)
        assertFalse(state.rows[1].isMax)
        assertNull(state.rows[1].amountSats)

        // Active on one row at a time: moving Max from Row 1 to Row 2 restores Row 1.
        state = BatchReducer.toggleMax(state, 1L)
        assertTrue(state.rows[0].isMax)
        state = BatchReducer.toggleMax(state, 2L)
        assertFalse(state.rows[0].isMax)
        assertEquals(40_000L, state.rows[0].amountSats)
        assertTrue(state.rows[1].isMax)

        // Typing into a Max row turns Max off and keeps the typed amount.
        state = BatchReducer.setRowAmount(state, 2L, 35_000L)
        assertFalse(state.rows[1].isMax)
        assertEquals(35_000L, state.rows[1].amountSats)
    }

    @Test
    fun tenOutputCapTenthOpensWithMaxAndLosingMaxKeepsEditButHoldsCompose() {
        var state = BatchSendState(
            rows = listOf(BatchPaymentRow(id = 1L, address = addrA, amountSats = 10_000L, isMax = true)),
            nextRowId = 2L,
        )
        // Add up to 9 rows
        repeat(8) { state = BatchReducer.addPayment(state) }
        assertEquals(9, state.rows.size)
        assertTrue(state.canAddPayment)
        assertTrue(state.rows[0].isMax)

        // Adding the 10th payment opens it with Max on and turns off earlier Max (restoring Row 1's amount).
        state = BatchReducer.addPayment(state)
        assertEquals(10, state.rows.size)
        assertFalse(state.canAddPayment)
        assertFalse(state.rows[0].isMax)
        assertEquals(10_000L, state.rows[0].amountSats)
        assertTrue(state.rows[9].isMax)

        // Cannot add an 11th payment.
        val afterEleventh = BatchReducer.addPayment(state)
        assertEquals(10, afterEleventh.rows.size)

        // Turning Max off on the 10th row keeps all 10 rows (never deletes) but holds Compose.
        val noMax = BatchReducer.setRowAmount(state, state.rows[9].id, 12_000L)
        assertEquals(10, noMax.rows.size)
        assertFalse(noMax.hasMax)
        assertEquals(12_000L, noMax.rows[9].amountSats)

        val summary = BatchReducer.validate(
            state = noMax,
            isPostmixSource = false,
            isPostmixIncompatibleAddress = { false },
            scriptKeyOf = { it.lowercase() },
            hasChangeOutput = true,
        )
        assertTrue(summary.tenPaymentNeedsMax)
        assertTrue(summary.hasBlockingIssue)
    }

    @Test
    fun removeIsImmediateWithUndoAndReassignsFreshIfTaken() {
        val initial = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = addrA, amountSats = 20_000L, label = "First"),
                BatchPaymentRow(
                    id = 2L,
                    address = "bc1qfresh12",
                    amountSats = 30_000L,
                    label = "Savings",
                    isMax = true,
                    ownCollectionId = "sav",
                    ownCollectionName = "Savings collection",
                    ownReceiveIndex = 12,
                    ownVerified = true,
                ),
                BatchPaymentRow(id = 3L, address = addrB, amountSats = 10_000L, label = "Third"),
            ),
            nextRowId = 4L,
        )

        val (afterRemove, undo) = BatchReducer.removePayment(initial, 2L)
        assertNotNull(undo)
        assertEquals(2, afterRemove.rows.size)
        assertEquals(listOf(1L, 3L), afterRemove.rows.map { it.id })

        // Suppose another row now took bc1qfresh12 before Undo.
        val takenState = afterRemove.copy(
            rows = afterRemove.rows.map {
                if (it.id == 3L) it.copy(address = "bc1qfresh12", ownCollectionId = "sav") else it
            }
        )

        val restored = BatchReducer.undoRemove(takenState, undo!!) { _, held ->
            assertTrue("bc1qfresh12" in held)
            BatchReducer.FreshReplacement(
                address = "bc1qfresh13",
                index = 13,
                derivationPath = "m/84'/0'/0'/0/13",
                verified = true,
            )
        }
        assertEquals(3, restored.rows.size)
        assertEquals(2L, restored.rows[1].id)
        assertEquals("bc1qfresh13", restored.rows[1].address)
        assertEquals("Savings", restored.rows[1].label)
        assertTrue(restored.rows[1].isMax)
        assertNotNull(restored.rows[1].restoreNote)
        assertTrue(restored.rows[1].restoreNote!!.contains("Payment 2"))
    }

    @Test
    fun autoSwapPreservesLabelAndState17ReentryOverrideKeepsUsedAddress() {
        var state = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = "bc1qused3", amountSats = 40_000L, label = "Demo rent"),
                BatchPaymentRow(id = 2L, address = addrB, amountSats = 25_000L),
            ),
            nextRowId = 3L,
        )

        // Auto-swap row 1 to fresh #12; label survives.
        state = BatchReducer.applyAutoSwap(
            state = state,
            rowId = 1L,
            freshAddress = "bc1qfresh12",
            freshIndex = 12,
            freshDerivationPath = "m/84'/0'/0'/0/12",
            collectionId = "sav",
            collectionName = "Savings collection",
            pubKey = "zpub...",
            originalIndex = 3,
            reason = BatchSwapReason.USED,
        )
        assertEquals("bc1qfresh12", state.rows[0].address)
        assertEquals("Demo rent", state.rows[0].label)
        assertNotNull(state.rows[0].swapInfo)
        assertEquals("bc1qused3", state.rows[0].swapInfo!!.originalAddress)

        // State 17: user pastes the same used address again -> keeps it, releases fresh #12.
        state = BatchReducer.setRowAddress(
            state = state,
            rowId = 1L,
            rawAddress = "BC1QUSED3", // case-insensitive / script match
            source = BatchEntrySource.PASTED,
            isValidAddress = true,
            isWrongNetwork = false,
            sameScript = { a, b -> a.equals(b, ignoreCase = true) },
        )
        assertEquals("bc1qused3", state.rows[0].address)
        assertNull(state.rows[0].swapInfo)
        assertEquals("bc1qused3", state.rows[0].keptUsedAddress)
        assertTrue(state.rows[0].keptViaReentry)
        assertFalse("bc1qfresh12" in state.heldOwnAddresses())

        // Later sync attempting to auto-swap row 1 again leaves it untouched!
        val afterSync = BatchReducer.applyAutoSwap(
            state = state,
            rowId = 1L,
            freshAddress = "bc1qfresh15",
            freshIndex = 15,
            freshDerivationPath = "m/84'/0'/0'/0/15",
            collectionId = "sav",
            collectionName = "Savings collection",
            pubKey = "zpub...",
            originalIndex = 3,
            reason = BatchSwapReason.USED,
        )
        assertEquals("bc1qused3", afterSync.rows[0].address)
        assertEquals("bc1qused3", afterSync.rows[0].keptUsedAddress)
    }

    @Test
    fun undoSwapKeepsOriginalAndHandEditPausesAutoSwap() {
        var state = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = "bc1qused3", amountSats = 10_000L, label = "Rent"),
                BatchPaymentRow(id = 2L, address = addrB, amountSats = 20_000L),
            ),
            nextRowId = 3L,
        )
        state = BatchReducer.applyAutoSwap(
            state = state,
            rowId = 1L,
            freshAddress = "bc1qfresh12",
            freshIndex = 12,
            freshDerivationPath = "m/84'/0'/0'/0/12",
            collectionId = "sav",
            collectionName = "Savings collection",
            pubKey = "zpub...",
            originalIndex = 3,
            reason = BatchSwapReason.USED,
        )
        state = BatchReducer.undoRowSwap(state, 1L)
        assertEquals("bc1qused3", state.rows[0].address)
        assertEquals("bc1qused3", state.rows[0].keptUsedAddress)
        assertFalse(state.rows[0].keptViaReentry)

        // Partial/invalid hand edit pauses auto-swap on that row only.
        state = BatchReducer.setRowAddress(
            state = state,
            rowId = 2L,
            rawAddress = "bc1qpartial",
            source = BatchEntrySource.TYPED,
            isValidAddress = false,
            isWrongNetwork = false,
        )
        assertTrue(state.rows[1].handEditPausedAutoSwap)
        assertTrue(state.rows[1].invalidAddress)
        val afterSwapAttempt = BatchReducer.applyAutoSwap(
            state = state,
            rowId = 2L,
            freshAddress = "bc1qfresh20",
            freshIndex = 20,
            freshDerivationPath = null,
            collectionId = "sav",
            collectionName = "Savings collection",
            pubKey = "zpub...",
            originalIndex = 5,
            reason = BatchSwapReason.USED,
        )
        assertEquals("bc1qpartial", afterSwapAttempt.rows[1].address)
    }

    @Test
    fun duplicateExternalMergeCombinesAmountsLabelsAndMaxWithUndo() {
        val state = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = addrA, amountSats = 40_000L, label = "Demo rent"),
                BatchPaymentRow(id = 2L, address = addrB, amountSats = 15_000L, label = "Other"),
                BatchPaymentRow(id = 3L, address = addrA.uppercase(), amountSats = 10_000L, label = "Demo coffee", isMax = true),
            ),
            nextRowId = 4L,
        )

        val summaryBefore = BatchReducer.validate(
            state = state,
            isPostmixSource = false,
            isPostmixIncompatibleAddress = { false },
            scriptKeyOf = { it.lowercase() },
            hasChangeOutput = false,
        )
        assertEquals(1, summaryBefore.duplicateExternalGroups.size)
        assertTrue(summaryBefore.duplicateExternalGroups[0].canMerge)
        assertTrue(summaryBefore.duplicateExternalGroups[0].hasMax)
        // Duplicate external destinations warn and offer optional merge; they never block Compose.
        assertFalse(summaryBefore.hasBlockingIssue)

        val (merged, undo) = BatchReducer.mergeExternalDuplicates(state, addrA.lowercase()) { it.lowercase() }
        assertNotNull(undo)
        assertEquals(2, merged.rows.size)
        assertEquals(1L, merged.rows[0].id)
        assertEquals(2L, merged.rows[1].id)
        assertEquals("Demo rent; Demo coffee", merged.rows[0].label)
        assertTrue(merged.rows[0].isMax)
        assertEquals(50_000L, merged.rows[0].amountSats)

        // Undo restores all original rows in their exact original places.
        val restored = BatchReducer.undoMerge(merged, undo!!)
        assertEquals(3, restored.rows.size)
        assertEquals(listOf(1L, 2L, 3L), restored.rows.map { it.id })
        assertEquals("Demo rent", restored.rows[0].label)
        assertFalse(restored.rows[0].isMax)
        assertEquals("Demo coffee", restored.rows[2].label)
        assertTrue(restored.rows[2].isMax)
    }

    @Test
    fun postmixBatchRefusesLegacyAndNestedAndCarefulReviewFiresAboveThree() {
        val state = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = addrA, amountSats = 10_000L),
                BatchPaymentRow(id = 2L, address = addrLegacy, amountSats = 10_000L),
                BatchPaymentRow(id = 3L, address = addrNested, amountSats = 10_000L),
                BatchPaymentRow(id = 4L, address = addrC, amountSats = 10_000L),
            ),
            nextRowId = 5L,
        )
        val summary = BatchReducer.validate(
            state = state,
            isPostmixSource = true,
            isPostmixIncompatibleAddress = { !it.lowercase().startsWith("bc1") },
            scriptKeyOf = { it.lowercase() },
            hasChangeOutput = true,
        )
        assertTrue(summary.carefulReviewNote)
        assertEquals(setOf(2L, 3L), summary.postmixRefusedRowIds)
        assertTrue(summary.hasBlockingIssue)
    }

    @Test
    fun linkingCollectionsWarnsOnlyWhenTwoOrMoreOwnCollectionsPaid() {
        val singleOwn = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = addrA, amountSats = 10_000L, ownCollectionId = "ev", ownCollectionName = "Everyday", ownVerified = true, sameCollectionAsFrom = true),
                BatchPaymentRow(id = 2L, address = addrB, amountSats = 10_000L),
            ),
        )
        val s1 = BatchReducer.validate(singleOwn, false, { false }, { it.lowercase() }, true)
        assertTrue(s1.linkingCollectionNames.isEmpty())

        val twoOwn = BatchSendState(
            rows = listOf(
                BatchPaymentRow(id = 1L, address = addrA, amountSats = 10_000L, ownCollectionId = "ev", ownCollectionName = "Everyday", ownVerified = true, sameCollectionAsFrom = true),
                BatchPaymentRow(id = 2L, address = addrB, amountSats = 10_000L, ownCollectionId = "sav", ownCollectionName = "Savings", ownVerified = true),
            ),
        )
        val s2 = BatchReducer.validate(twoOwn, false, { false }, { it.lowercase() }, true)
        assertEquals(listOf("Everyday", "Savings"), s2.linkingCollectionNames)
        assertFalse(s2.hasBlockingIssue)
    }

    @Test
    fun ownAddressReservationsMultiHolderSharesAcrossScreens() {
        var batchAddrs = setOf("bc1qfresh12", "bc1qfresh13")
        val batchHolder = OwnAddressReservations.registerMany { batchAddrs }
        val otherScreen = OwnAddressReservations.register { "bc1qother5" }
        try {
            val seenByOther = OwnAddressReservations.heldByOthers(self = otherScreen)
            assertTrue("bc1qfresh12" in seenByOther)
            assertTrue("bc1qfresh13" in seenByOther)
            assertFalse("bc1qother5" in seenByOther)

            // Releasing one address from batch updates immediately.
            batchAddrs = setOf("bc1qfresh12")
            val afterRelease = OwnAddressReservations.heldByOthers(self = otherScreen)
            assertTrue("bc1qfresh12" in afterRelease)
            assertFalse("bc1qfresh13" in afterRelease)
        } finally {
            OwnAddressReservations.unregister(batchHolder)
            OwnAddressReservations.unregister(otherScreen)
        }
    }
}
