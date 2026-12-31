package com.samourai.sentinel.ui.collectionDetails.send

/**
 * #722: pure, JVM-testable state model and rules engine for the batched
 * Send compose screen.
 *
 * Keeps payment rows in compose order (no reordering), implements
 * Sparrow-style Max on any row, enforces the 10-output cap (counting
 * change) with the 10th payment opening with Max on, tracks auto-swap
 * and State 17 re-entry overrides, opt-in duplicate external payment
 * merging with Undo, immediate Remove with Undo, Postmix batch rules,
 * linking-collections advisories, and the balance check.
 */

internal enum class BatchEntrySource {
    TYPED,
    PASTED,
    SCANNED,
    PICKED,
}

internal enum class BatchSwapReason {
    USED,
    DUPLICATE_OWN,
    RESTORED_TAKEN,
}

internal data class BatchRowSwapInfo(
    val originalAddress: String,
    val originalIndex: Int?,
    val originalCollectionId: String?,
    val originalCollectionName: String?,
    val reason: BatchSwapReason,
    val canReenterToKeep: Boolean = true,
    /** Chain of the original address: 0 receive, 1 change, null for a single watched address. */
    val originalChain: Int? = 0,
    /** Whirlpool account the original address belongs to, if any (the fresh one is always Deposit). */
    val originalWhirlpool: WhirlpoolAccount? = null,
    /** Collection holding the fresh address; differs from the original's only for Whirlpool origins. */
    val freshCollectionName: String? = null,
    /** True when the original came from a scanned BIP21 payment request. */
    val fromBip21Request: Boolean = false,
    /** The shared rule's own reason, so a shared but unpaid address still reads "already shared". */
    val detailReason: DestinationSwapReason? = null,
)

internal data class BatchPaymentRow(
    val id: Long,
    val address: String = "",
    /**
     * The fixed/typed amount in sats, or null when empty.
     * Remembered while [isMax] is true so toggling Max off (or moving Max
     * to another row) restores this exact amount (or empty when null).
     */
    val amountSats: Long? = null,
    val label: String = "",
    val isMax: Boolean = false,
    val entrySource: BatchEntrySource = BatchEntrySource.TYPED,
    val ownCollectionId: String? = null,
    val ownCollectionName: String? = null,
    val ownPubKey: String? = null,
    val ownDerivationPath: String? = null,
    val ownReceiveIndex: Int? = null,
    val ownVerified: Boolean = false,
    val sameCollectionAsFrom: Boolean = false,
    /** Non-null when this row was auto-swapped to a fresh own address. */
    val swapInfo: BatchRowSwapInfo? = null,
    /**
     * Non-null when the user explicitly chose to keep a used own address
     * on this row (via "Undo, keep original" or by pasting/scanning the
     * same used address again). Later syncs leave this row untouched for
     * as long as it holds this address during this compose.
     */
    val keptUsedAddress: String? = null,
    /** True when [keptUsedAddress] was set by pasting/scanning the same address again (State 17). */
    val keptViaReentry: Boolean = false,
    /** True when an outside address appears in our own local records (history/labels/broadcasts). */
    val externalUsedInRecords: Boolean = false,
    /** True while the user is editing this row by hand into a partial or invalid address. */
    val handEditPausedAutoSwap: Boolean = false,
    val invalidAddress: Boolean = false,
    val wrongNetwork: Boolean = false,
    val postmixUnsupported: Boolean = false,
    val cannotSwapReason: String? = null,
    val farAheadWarning: Boolean = false,
    val freshnessUnconfirmed: String? = null,
    /** Optional transient note shown after restoring a removed row onto a new fresh address. */
    val restoreNote: String? = null,
    /**
     * Set when this row was restored from a draft that had already been
     * auto-swapped: the very first original address, so a later swap while
     * away still offers "Keep original address" for what the user entered.
     */
    val restoredSwapOrigin: BatchRowSwapInfo? = null,
    /** True when this row's address came from a scanned BIP21 payment request. */
    val fromBip21Request: Boolean = false,
    /** The swap a kept row came from, so "Use fresh address" can show the same card again. */
    val keptSwapInfo: BatchRowSwapInfo? = null,
    /** Warning-only verdict from the shared rule (single address, no Deposit, no fresh address, several collections). */
    val batchWarning: DestinationSwapStatus.WarningOnly? = null,
) {
    /** Display name: user label when non-blank, otherwise "Payment N" by 1-based compose order. */
    fun displayName(oneBasedIndex: Int): String =
        label.trim().ifEmpty { "Payment $oneBasedIndex" }
}

internal sealed interface BatchUndoSnapshot {
    data class RemovedRow(
        val row: BatchPaymentRow,
        val index: Int,
    ) : BatchUndoSnapshot

    data class MergedPayments(
        val mergedRowId: Long,
        val originalRows: List<IndexedValue<BatchPaymentRow>>,
    ) : BatchUndoSnapshot
}

internal data class DuplicateAddressGroup(
    val scriptKey: String,
    val address: String,
    val rowIndices: List<Int>,
    val rowIds: List<Long>,
    val isOwn: Boolean,
    val canMerge: Boolean,
    val hasMax: Boolean,
)

internal data class BatchBalanceCheck(
    val inputsSats: Long,
    val paymentsSats: Long,
    val changeSats: Long,
    val feeSats: Long,
    val foldedSmallChangeSats: Long? = null,
    val exactMatch: Boolean = (inputsSats == paymentsSats + changeSats + feeSats) && inputsSats > 0L,
)

internal data class BatchSendState(
    val rows: List<BatchPaymentRow> = listOf(BatchPaymentRow(id = 1L)),
    val nextRowId: Long = 2L,
    /** Non-null after a merge so the user can Undo merge before Compose. */
    val lastMergeUndo: BatchUndoSnapshot.MergedPayments? = null,
    /** One-line note about a recent merge (e.g. "Merged 2 payments."). */
    val lastMergeNote: String? = null,
) {
    val isBatchMode: Boolean get() = rows.size > 1
    val maxRowId: Long? get() = rows.firstOrNull { it.isMax }?.id
    val hasMax: Boolean get() = maxRowId != null
    val canAddPayment: Boolean get() = rows.size < TransactionComposer.MAX_BATCH_OUTPUTS

    /** All non-blank own-collection addresses currently held by rows in this batch. */
    fun heldOwnAddresses(excludingRowId: Long? = null): Set<String> =
        rows.asSequence()
            .filter { it.id != excludingRowId && it.ownCollectionId != null && it.address.isNotBlank() }
            .map { it.address }
            .toSet()

    /** Effective sats for [row], using [computedMaxSats] when [row.isMax] is true. */
    fun effectiveAmountSats(row: BatchPaymentRow, computedMaxSats: Long?): Long? =
        if (row.isMax) computedMaxSats else row.amountSats
}

internal data class BatchValidationSummary(
    val outputCount: Int,
    val includesChange: Boolean,
    val tenPaymentNeedsMax: Boolean,
    val carefulReviewNote: Boolean,
    val duplicateExternalGroups: List<DuplicateAddressGroup>,
    val duplicateOwnGroups: List<DuplicateAddressGroup>,
    val postmixRefusedRowIds: Set<Long>,
    val externalReusedRowIndices: List<Int>,
    val linkingCollectionNames: List<String>,
    val unconfirmedFreshnessCollections: List<String>,
    val farAheadCollections: List<String>,
    val autoSwappedRowIndices: List<Int>,
    val keptUsedRowIndices: List<Int>,
    val hasBlockingIssue: Boolean,
)

internal object BatchReducer {

    const val CAREFUL_REVIEW_RECIPIENT_THRESHOLD = 3
    const val FAR_AHEAD_GAP_THRESHOLD = 20

    /**
     * Add a new empty payment row at the end (no reordering).
     * When adding the 10th payment (9 -> 10), it opens with Max on,
     * turning Max off on any earlier row (which restores that row's
     * remembered pre-Max amount).
     */
    fun addPayment(state: BatchSendState): BatchSendState {
        if (!state.canAddPayment) return state
        val willBeTenth = state.rows.size + 1 == TransactionComposer.MAX_BATCH_OUTPUTS
        val existing = if (willBeTenth) {
            state.rows.map { if (it.isMax) it.copy(isMax = false) else it }
        } else {
            state.rows
        }
        val newRow = BatchPaymentRow(
            id = state.nextRowId,
            isMax = willBeTenth,
        )
        return state.copy(
            rows = existing + newRow,
            nextRowId = state.nextRowId + 1L,
            lastMergeUndo = null,
            lastMergeNote = null,
        )
    }

    /**
     * Remove a payment row immediately, returning the new state and an
     * Undo snapshot. If only one row remains, the screen returns to
     * single-payment mode with that row intact.
     */
    fun removePayment(
        state: BatchSendState,
        rowId: Long,
    ): Pair<BatchSendState, BatchUndoSnapshot.RemovedRow?> {
        if (state.rows.size <= 1) return state to null
        val index = state.rows.indexOfFirst { it.id == rowId }
        if (index < 0) return state to null
        val removed = state.rows[index]
        val nextRows = state.rows.filterNot { it.id == rowId }
        val nextState = state.copy(
            rows = nextRows,
            lastMergeUndo = null,
            lastMergeNote = null,
        )
        return nextState to BatchUndoSnapshot.RemovedRow(removed, index)
    }

    /**
     * Undo a removal, putting the row back in its original place with its
     * address, amount, label and Max state. If another row took its fresh
     * own address meanwhile, [resolveNextFresh] supplies the next fresh
     * address and sets a restore note.
     */
    fun undoRemove(
        state: BatchSendState,
        snapshot: BatchUndoSnapshot.RemovedRow,
        resolveNextFresh: ((BatchPaymentRow, Set<String>) -> FreshReplacement?)? = null,
    ): BatchSendState {
        if (state.rows.size >= TransactionComposer.MAX_BATCH_OUTPUTS) return state
        val heldByCurrent = state.heldOwnAddresses()
        var restored = snapshot.row.copy(restoreNote = null)
        val insertIndex = snapshot.index.coerceIn(0, state.rows.size)
        if (restored.ownCollectionId != null &&
            restored.address.isNotBlank() &&
            restored.address in heldByCurrent &&
            resolveNextFresh != null
        ) {
            val replacement = resolveNextFresh(restored, heldByCurrent)
            if (replacement != null) {
                val paymentNum = insertIndex + 1
                val collectionLabel = restored.ownCollectionName ?: "your collection"
                restored = restored.copy(
                    address = replacement.address,
                    ownReceiveIndex = replacement.index,
                    ownDerivationPath = replacement.derivationPath,
                    ownVerified = replacement.verified,
                    restoreNote = "Payment $paymentNum was restored with the next fresh address in $collectionLabel.",
                )
            }
        }
        val baseRows = if (restored.isMax) {
            state.rows.map { if (it.isMax) it.copy(isMax = false) else it }
        } else {
            state.rows
        }
        val mutable = baseRows.toMutableList()
        mutable.add(insertIndex, restored)
        return state.copy(
            rows = mutable,
            lastMergeUndo = null,
            lastMergeNote = null,
        )
    }

    data class FreshReplacement(
        val address: String,
        val index: Int,
        val derivationPath: String?,
        val verified: Boolean,
    )

    /**
     * Sparrow-style Max toggle: active on at most one row at a time.
     * - Tapping Max on the active Max row turns it off and restores its
     *   remembered [BatchPaymentRow.amountSats] (or empty if null).
     * - Tapping Max on another row turns Max off on the old row (restoring
     *   its remembered amount) and turns Max on for the tapped row.
     */
    fun toggleMax(state: BatchSendState, rowId: Long): BatchSendState {
        val target = state.rows.firstOrNull { it.id == rowId } ?: return state
        val turningOn = !target.isMax
        val nextRows = state.rows.map { row ->
            when {
                row.id == rowId -> row.copy(isMax = turningOn)
                turningOn && row.isMax -> row.copy(isMax = false)
                else -> row
            }
        }
        return state.copy(rows = nextRows)
    }

    /**
     * Typing an amount into a row updates its fixed amount and turns Max
     * off on that row if Max was active. On a 10-payment batch, the edit
     * is kept (nothing is deleted); Compose is held until the user removes
     * a payment or turns Max back on.
     */
    fun setRowAmount(
        state: BatchSendState,
        rowId: Long,
        amountSats: Long?,
    ): BatchSendState {
        val nextRows = state.rows.map { row ->
            if (row.id == rowId) {
                row.copy(amountSats = amountSats, isMax = false)
            } else {
                row
            }
        }
        return state.copy(rows = nextRows)
    }

    /** Update the optional label on a row. Labels survive every auto-swap. */
    fun setRowLabel(
        state: BatchSendState,
        rowId: Long,
        label: String,
    ): BatchSendState {
        val nextRows = state.rows.map { row ->
            if (row.id == rowId) row.copy(label = label) else row
        }
        return state.copy(rows = nextRows)
    }

    /**
     * Enter an address on [rowId] from [source].
     *
     * Handles State 17 re-entry override: if this row was previously
     * auto-swapped from an own used address, and the user pastes or scans
     * that same used address into this row again (compared by output script
     * when [sameScript] is provided), Sentinel keeps it, sets
     * [BatchPaymentRow.keptUsedAddress] and [BatchPaymentRow.keptViaReentry],
     * clears [BatchPaymentRow.swapInfo], and releases the fresh address it
     * had been given.
     *
     * Typing a partial or invalid address by hand turns auto-swap off for
     * this row only until a valid address is entered.
     */
    fun setRowAddress(
        state: BatchSendState,
        rowId: Long,
        rawAddress: String,
        source: BatchEntrySource,
        isValidAddress: Boolean,
        isWrongNetwork: Boolean,
        sameScript: (String, String) -> Boolean = { a, b -> a.equals(b, ignoreCase = true) },
    ): BatchSendState {
        val trimmed = rawAddress.trim()
        val nextRows = state.rows.map { row ->
            if (row.id != rowId) return@map row

            val swap = row.swapInfo
            val isReentry = swap != null &&
                swap.canReenterToKeep &&
                source != BatchEntrySource.PICKED &&
                trimmed.isNotEmpty() &&
                sameScript(trimmed, swap.originalAddress)

            if (isReentry) {
                return@map row.copy(
                    address = swap!!.originalAddress,
                    entrySource = source,
                    ownCollectionId = swap.originalCollectionId ?: row.ownCollectionId,
                    ownCollectionName = swap.originalCollectionName ?: row.ownCollectionName,
                    ownReceiveIndex = swap.originalIndex,
                    ownVerified = true,
                    swapInfo = null,
                    keptUsedAddress = swap.originalAddress,
                    keptSwapInfo = swap,
                    keptViaReentry = true,
                    handEditPausedAutoSwap = false,
                    invalidAddress = false,
                    wrongNetwork = false,
                    restoreNote = null,
                )
            }

            // If user hand-edited into a partial or invalid address, pause
            // auto-swap for this row only.
            if (source == BatchEntrySource.TYPED && (trimmed.isEmpty() || !isValidAddress)) {
                return@map row.copy(
                    address = trimmed,
                    entrySource = source,
                    ownCollectionId = null,
                    ownCollectionName = null,
                    ownPubKey = null,
                    ownDerivationPath = null,
                    ownReceiveIndex = null,
                    ownVerified = false,
                    sameCollectionAsFrom = false,
                    swapInfo = null,
                    keptUsedAddress = null,
                    keptViaReentry = false,
                    externalUsedInRecords = false,
                    handEditPausedAutoSwap = trimmed.isNotEmpty(),
                    invalidAddress = trimmed.isNotEmpty() && !isValidAddress,
                    wrongNetwork = isWrongNetwork,
                    cannotSwapReason = null,
                    farAheadWarning = false,
                    freshnessUnconfirmed = null,
                    restoreNote = null,
                )
            }

            // Entering a different address clears any prior kept-used override.
            val sameAsKept = row.keptUsedAddress != null &&
                trimmed.isNotEmpty() &&
                sameScript(trimmed, row.keptUsedAddress)
            row.copy(
                address = trimmed,
                entrySource = source,
                ownCollectionId = if (sameAsKept) row.ownCollectionId else null,
                ownCollectionName = if (sameAsKept) row.ownCollectionName else null,
                ownPubKey = if (sameAsKept) row.ownPubKey else null,
                ownDerivationPath = if (sameAsKept) row.ownDerivationPath else null,
                ownReceiveIndex = if (sameAsKept) row.ownReceiveIndex else null,
                ownVerified = if (sameAsKept) row.ownVerified else false,
                sameCollectionAsFrom = if (sameAsKept) row.sameCollectionAsFrom else false,
                swapInfo = null,
                keptUsedAddress = if (sameAsKept) row.keptUsedAddress else null,
                keptViaReentry = if (sameAsKept) row.keptViaReentry else false,
                externalUsedInRecords = false,
                handEditPausedAutoSwap = false,
                invalidAddress = trimmed.isNotEmpty() && !isValidAddress,
                wrongNetwork = isWrongNetwork,
                cannotSwapReason = null,
                farAheadWarning = false,
                freshnessUnconfirmed = null,
                restoreNote = null,
            )
        }
        return state.copy(rows = nextRows, lastMergeUndo = null, lastMergeNote = null)
    }

    /**
     * Auto-swap [rowId] from a used or duplicate own-collection address to
     * a distinct verified fresh address. Preserves the row's label, amount,
     * and Max state. Never swaps a row where the user chose to keep that
     * address or paused auto-swap via a hand edit.
     */
    fun applyAutoSwap(
        state: BatchSendState,
        rowId: Long,
        freshAddress: String,
        freshIndex: Int,
        freshDerivationPath: String?,
        collectionId: String,
        collectionName: String?,
        pubKey: String,
        originalIndex: Int?,
        reason: BatchSwapReason,
        sameCollectionAsFrom: Boolean = false,
        farAheadWarning: Boolean = false,
        originalChain: Int? = 0,
        originalWhirlpool: WhirlpoolAccount? = null,
        originalCollectionId: String? = null,
        originalCollectionName: String? = null,
        detailReason: DestinationSwapReason? = null,
    ): BatchSendState {
        val nextRows = state.rows.map { row ->
            if (row.id != rowId) return@map row
            if (row.handEditPausedAutoSwap) return@map row
            if (row.keptUsedAddress != null && row.keptUsedAddress.equals(row.address, ignoreCase = true)) {
                return@map row
            }
            val origin = row.restoredSwapOrigin
            val original = origin?.originalAddress ?: row.address
            row.copy(
                address = freshAddress,
                ownCollectionId = collectionId,
                ownCollectionName = collectionName,
                ownPubKey = pubKey,
                ownDerivationPath = freshDerivationPath,
                ownReceiveIndex = freshIndex,
                ownVerified = true,
                sameCollectionAsFrom = sameCollectionAsFrom,
                swapInfo = BatchRowSwapInfo(
                    originalAddress = original,
                    originalIndex = origin?.originalIndex ?: originalIndex,
                    originalCollectionId = origin?.originalCollectionId ?: originalCollectionId ?: collectionId,
                    originalCollectionName = origin?.originalCollectionName ?: originalCollectionName ?: collectionName,
                    reason = if (origin != null && reason == BatchSwapReason.RESTORED_TAKEN) origin.reason else reason,
                    canReenterToKeep = reason == BatchSwapReason.USED || reason == BatchSwapReason.RESTORED_TAKEN,
                    originalChain = origin?.originalChain ?: originalChain,
                    originalWhirlpool = origin?.originalWhirlpool ?: originalWhirlpool,
                    freshCollectionName = collectionName,
                    fromBip21Request = origin?.fromBip21Request ?: row.fromBip21Request,
                    detailReason = origin?.detailReason ?: detailReason,
                ),
                restoredSwapOrigin = null,
                keptSwapInfo = null,
                keptUsedAddress = null,
                keptViaReentry = false,
                invalidAddress = false,
                wrongNetwork = false,
                farAheadWarning = farAheadWarning,
                restoreNote = null,
            )
        }
        return state.copy(rows = nextRows)
    }

    /**
     * User tapped "Undo, keep original" on an auto-swapped row: restores
     * the original address, releases the fresh address, and marks the row
     * as kept so later syncs will not swap it again.
     */
    fun undoRowSwap(state: BatchSendState, rowId: Long): BatchSendState {
        val nextRows = state.rows.map { row ->
            if (row.id != rowId) return@map row
            val swap = row.swapInfo ?: return@map row
            row.copy(
                address = swap.originalAddress,
                ownCollectionId = swap.originalCollectionId ?: row.ownCollectionId,
                ownCollectionName = swap.originalCollectionName ?: row.ownCollectionName,
                ownReceiveIndex = swap.originalIndex,
                ownVerified = true,
                swapInfo = null,
                keptUsedAddress = swap.originalAddress,
                keptSwapInfo = swap,
                keptViaReentry = false,
                farAheadWarning = false,
                restoreNote = null,
            )
        }
        return state.copy(rows = nextRows)
    }

    /**
     * User tapped "Use fresh address" on a row where they previously kept
     * the original used address.
     */
    fun useFreshAfterKeep(
        state: BatchSendState,
        rowId: Long,
        freshAddress: String,
        freshIndex: Int,
        freshDerivationPath: String?,
        farAheadWarning: Boolean = false,
    ): BatchSendState {
        val nextRows = state.rows.map { row ->
            if (row.id != rowId) return@map row
            row.copy(
                address = freshAddress,
                ownReceiveIndex = freshIndex,
                ownDerivationPath = freshDerivationPath,
                ownVerified = true,
                swapInfo = row.keptSwapInfo ?: row.swapInfo,
                keptUsedAddress = null,
                keptSwapInfo = null,
                keptViaReentry = false,
                farAheadWarning = farAheadWarning,
                restoreNote = null,
            )
        }
        return state.copy(rows = nextRows)
    }

    /**
     * Detect groups of 2+ rows paying the same output script (so upper and
     * lower case bech32 count as the same address).
     */
    fun detectDuplicateGroups(
        rows: List<BatchPaymentRow>,
        scriptKeyOf: (String) -> String?,
    ): List<DuplicateAddressGroup> {
        val byKey = LinkedHashMap<String, MutableList<Pair<Int, BatchPaymentRow>>>()
        rows.forEachIndexed { index, row ->
            val addr = row.address.trim()
            if (addr.isEmpty() || row.invalidAddress || row.wrongNetwork) return@forEachIndexed
            val key = scriptKeyOf(addr) ?: return@forEachIndexed
            byKey.getOrPut(key) { mutableListOf() }.add(index to row)
        }
        return byKey.entries
            .filter { it.value.size >= 2 }
            .map { (key, entries) ->
                val isOwn = entries.any { it.second.ownCollectionId != null }
                val hasMax = entries.any { it.second.isMax }
                val allHaveValidAmount = entries.all { (_, r) ->
                    r.isMax || (r.amountSats != null && r.amountSats > 0L)
                }
                DuplicateAddressGroup(
                    scriptKey = key,
                    address = entries.first().second.address,
                    rowIndices = entries.map { it.first },
                    rowIds = entries.map { it.second.id },
                    isOwn = isOwn,
                    canMerge = !isOwn && allHaveValidAmount,
                    hasMax = hasMax,
                )
            }
    }

    /**
     * Opt-in merge of all rows paying the same external output script.
     * Places the merged row at the first matching row's index, preserves
     * order of all other rows, sums fixed amounts, joins non-blank labels
     * with "; " in original order, and sets Max if any merged row was Max.
     */
    fun mergeExternalDuplicates(
        state: BatchSendState,
        scriptKey: String,
        scriptKeyOf: (String) -> String?,
    ): Pair<BatchSendState, BatchUndoSnapshot.MergedPayments?> {
        val matching = state.rows.withIndex().filter { (_, row) ->
            row.ownCollectionId == null &&
                row.address.isNotBlank() &&
                scriptKeyOf(row.address.trim()) == scriptKey
        }
        if (matching.size < 2) return state to null
        val allValid = matching.all { (_, r) ->
            r.isMax || (r.amountSats != null && r.amountSats > 0L)
        }
        if (!allValid) return state to null

        val first = matching.first()
        val anyMax = matching.any { it.value.isMax }
        val fixedSum = matching.sumOf { it.value.amountSats ?: 0L }
        val mergedLabel = matching
            .map { it.value.label.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
        val anyExternalUsed = matching.any { it.value.externalUsedInRecords }

        val mergedRow = first.value.copy(
            amountSats = if (anyMax) fixedSum.takeIf { it > 0L } else fixedSum,
            label = mergedLabel,
            isMax = anyMax,
            externalUsedInRecords = anyExternalUsed,
            restoreNote = null,
        )

        val matchedIds = matching.map { it.value.id }.toSet()
        val nextRows = mutableListOf<BatchPaymentRow>()
        for (row in state.rows) {
            if (row.id == first.value.id) {
                nextRows.add(mergedRow)
            } else if (row.id !in matchedIds) {
                nextRows.add(row)
            }
        }

        val undo = BatchUndoSnapshot.MergedPayments(
            mergedRowId = mergedRow.id,
            originalRows = matching,
        )
        val countWord = if (matching.size == 2) "two" else matching.size.toString()
        val nextState = state.copy(
            rows = nextRows,
            lastMergeUndo = undo,
            lastMergeNote = "Merged $countWord payments.",
        )
        return nextState to undo
    }

    /**
     * Undo a merge before Compose, restoring every original row to its
     * exact original index, address, amount, label, and Max state.
     */
    fun undoMerge(
        state: BatchSendState,
        snapshot: BatchUndoSnapshot.MergedPayments,
    ): BatchSendState {
        val withoutMerged = state.rows.filterNot { it.id == snapshot.mergedRowId }.toMutableList()
        val restoredHasMax = snapshot.originalRows.any { it.value.isMax }
        if (restoredHasMax) {
            for (i in withoutMerged.indices) {
                if (withoutMerged[i].isMax) {
                    withoutMerged[i] = withoutMerged[i].copy(isMax = false)
                }
            }
        }
        val sorted = snapshot.originalRows.sortedBy { it.index }
        for ((index, row) in sorted) {
            val clamped = index.coerceIn(0, withoutMerged.size)
            withoutMerged.add(clamped, row)
        }
        return state.copy(
            rows = withoutMerged,
            lastMergeUndo = null,
            lastMergeNote = null,
        )
    }

    /**
     * Compute the full validation and advisory summary for the current batch.
     */
    fun validate(
        state: BatchSendState,
        isPostmixSource: Boolean,
        isPostmixIncompatibleAddress: (String) -> Boolean,
        scriptKeyOf: (String) -> String?,
        hasChangeOutput: Boolean,
        smallChangeFolded: Boolean = false,
    ): BatchValidationSummary {
        val rows = state.rows
        val includesChange = !state.hasMax && !smallChangeFolded && hasChangeOutput
        val outputCount = rows.size + if (includesChange) 1 else 0
        val tenPaymentNeedsMax = rows.size == TransactionComposer.MAX_BATCH_OUTPUTS &&
            !state.hasMax &&
            !smallChangeFolded &&
            hasChangeOutput

        val duplicateGroups = detectDuplicateGroups(rows, scriptKeyOf)
        val dupExternal = duplicateGroups.filter { !it.isOwn }
        val dupOwn = duplicateGroups.filter { it.isOwn }

        val postmixRefused = if (isPostmixSource && rows.size > 1) {
            rows.filter { r ->
                val a = r.address.trim()
                a.isNotEmpty() && !r.invalidAddress && !r.wrongNetwork && isPostmixIncompatibleAddress(a)
            }.map { it.id }.toSet()
        } else {
            emptySet()
        }

        val externalReused = rows.mapIndexedNotNull { idx, r ->
            if (r.ownCollectionId == null && r.externalUsedInRecords) idx + 1 else null
        }

        // Linking collections note: warn when 2+ distinct own collections are
        // paid together. A self-transfer to the From collection counts only
        // if another own collection is also paid.
        val distinctOwnNames = rows
            .filter { it.ownCollectionId != null }
            .map { it.ownCollectionName?.takeIf { n -> n.isNotBlank() } ?: it.ownCollectionId!! }
            .distinct()
        val linkingNames = if (distinctOwnNames.size >= 2) distinctOwnNames else emptyList()

        val unconfirmedFreshness = rows
            .mapNotNull { it.freshnessUnconfirmed?.takeIf { s -> s.isNotBlank() } }
            .distinct()

        val farAhead = rows
            .filter { it.farAheadWarning }
            .mapNotNull { it.ownCollectionName?.takeIf { s -> s.isNotBlank() } }
            .distinct()

        val autoSwapped = rows.mapIndexedNotNull { idx, r ->
            if (r.swapInfo != null) idx + 1 else null
        }

        val keptUsed = rows.mapIndexedNotNull { idx, r ->
            if (r.keptUsedAddress != null) idx + 1 else null
        }

        val anyRowInvalid = rows.any { r ->
            r.address.isBlank() ||
                r.invalidAddress ||
                r.wrongNetwork ||
                (!r.isMax && (r.amountSats == null || r.amountSats <= 0L)) ||
                (r.ownCollectionId != null && !r.ownVerified)
        }

        val hasBlocking = anyRowInvalid ||
            tenPaymentNeedsMax ||
            postmixRefused.isNotEmpty() ||
            outputCount > TransactionComposer.MAX_BATCH_OUTPUTS

        return BatchValidationSummary(
            outputCount = outputCount,
            includesChange = includesChange,
            tenPaymentNeedsMax = tenPaymentNeedsMax,
            carefulReviewNote = rows.size > CAREFUL_REVIEW_RECIPIENT_THRESHOLD,
            duplicateExternalGroups = dupExternal,
            duplicateOwnGroups = dupOwn,
            postmixRefusedRowIds = postmixRefused,
            externalReusedRowIndices = externalReused,
            linkingCollectionNames = linkingNames,
            unconfirmedFreshnessCollections = unconfirmedFreshness,
            farAheadCollections = farAhead,
            autoSwappedRowIndices = autoSwapped,
            keptUsedRowIndices = keptUsed,
            hasBlockingIssue = hasBlocking,
        )
    }
}
