package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.R

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel

/**
 * Shared auto-swap policy for destination addresses across every Sentinel
 * surface (single send, batched send, drafts, and sweep private key).
 *
 * Pure and advisory: nothing here blocks Compose or Sweep. A used address
 * belonging to one of our own collections is swapped automatically to a
 * fresh verified Deposit address of the same address type, with an amber
 * card explaining the change and offering "Keep original address". Used
 * external addresses, multi-collection ambiguities, single watched
 * addresses, and accounts with no fresh Deposit address only warn.
 */

internal enum class DestinationSwapReason {
    /** The original address already received funds (history or recent broadcast). */
    RECEIVED_FUNDS,

    /** The original address was already shared (labelled or below the receive counter). */
    HANDED_OUT,

    /** Another payment in the same batch already uses this own address. */
    DUPLICATE_OWN,

    /** The address became used during a sync or while the user was away on a draft. */
    USED_SINCE_SELECTED,
}

internal enum class DestinationWarningKind {
    /** An outside address that appears in our own local history, labels, or recent broadcasts. */
    EXTERNAL_USED,

    /** A single watched address: no xpub to derive a fresh address from. */
    SINGLE_ADDRESS,

    /** A Whirlpool account whose collection has no Deposit account of the same address type. */
    NO_DEPOSIT_ACCOUNT,

    /** No unused address was found within the next 100 receive indexes, or verification failed. */
    NO_FRESH_ADDRESS,

    /** The same address belongs to more than one distinct collection; do not guess which one. */
    MULTIPLE_COLLECTIONS,
}

/**
 * The canonical destination advisory state for one payment (single send,
 * a batch row, a draft payment, or sweep preview).
 */
internal sealed interface DestinationSwapStatus {

    /** Address is fresh or unused; no card shown. */
    data object Unchanged : DestinationSwapStatus

    /**
     * Sentinel automatically swapped [originalAddress] to [freshAddress].
     * The user can ignore the card to use [freshAddress], or tap
     * "Keep original address" (or re-enter [originalAddress]) to switch back.
     */
    data class AutoSwapped(
        val originalAddress: String,
        val originalCollectionId: String,
        val originalCollectionLabel: String,
        val originalChain: Int?,
        val originalIndex: Int?,
        val originalWhirlpool: WhirlpoolAccount?,
        val freshAddress: String,
        val freshCollectionId: String,
        val freshCollectionLabel: String,
        val freshPubKey: String,
        val freshIndex: Int,
        val reason: DestinationSwapReason,
        val fromBip21Request: Boolean = false,
        val freshness: FreshnessState = FreshnessState.CONFIRMED,
        val lastGoodSync: Long = 0L,
        val redirectedFromSelectedAccount: Boolean = false,
    ) : DestinationSwapStatus

    /**
     * The user explicitly chose to keep [originalAddress] (either via the
     * card button or by re-entering [originalAddress]). Shows a collapsed
     * reuse warning with "Use fresh address" when a fresh target exists.
     */
    data class KeptOriginal(
        val originalAddress: String,
        val originalCollectionId: String,
        val originalCollectionLabel: String,
        val originalChain: Int?,
        val originalIndex: Int?,
        val originalWhirlpool: WhirlpoolAccount?,
        val target: SwapTarget?,
        val reason: DestinationSwapReason,
        val keptViaReentry: Boolean = false,
        val fromBip21Request: Boolean = false,
    ) : DestinationSwapStatus

    /**
     * No swap was performed; the original [address] stays in place with an
     * amber warning card.
     */
    data class WarningOnly(
        val address: String,
        val kind: DestinationWarningKind,
        val collectionLabels: List<String> = emptyList(),
        val whirlpool: WhirlpoolAccount? = null,
        val reason: ReuseReason? = null,
        val chain: Int? = null,
        val index: Int? = null,
        val accountSelection: Boolean = false,
    ) : DestinationSwapStatus
}

/**
 * Result of walking a [SwapTarget] for the next verified fresh address.
 */
internal sealed interface FreshWalkOutcome {
    data class Found(val address: String, val index: Int) : FreshWalkOutcome
    data object Unavailable : FreshWalkOutcome
}

/**
 * Evaluates the shared auto-swap rule for one entered, restored, or
 * re-checked destination [address] (with output script [script]).
 *
 * - Never picks a fresh address inside a Whirlpool account (Premix,
 *   Postmix, Bad Bank); [depositFor] always targets a plain Deposit
 *   account of the same script type.
 * - Never guesses when an address matches more than one distinct
 *   collection (distinct collections holding different keys, or distinct
 *   collection IDs whose labels differ). Duplicate imports of the exact
 *   same public key do not count as ambiguous.
 * - Swaps offline or while syncing when a locally verified fresh address
 *   is found, carrying [FreshnessState] so the card shows a non-blocking
 *   sync note.
 * - Never returns a blocking error.
 */
internal suspend fun evaluateDestinationReuse(
    address: String,
    script: ByteArray,
    matches: List<OwnOutputMatch>,
    collections: List<PubKeyCollection>,
    activeIsTestnet: Boolean,
    historyOf: (collectionId: String, pubKey: String) -> Set<String>,
    isLabelled: (String) -> Boolean,
    isRecentlyPaid: (String) -> Boolean,
    isExternalUsed: (String) -> Boolean,
    syncStateOf: (pubKeys: Collection<String>) -> FreshnessState,
    lastSyncOf: (pubKeys: Collection<String>) -> Long = { 0L },
    walkFresh: suspend (target: SwapTarget, exclude: Set<String>) -> FreshWalkOutcome,
    excludedAddresses: Set<String> = emptySet(),
    duplicateOfOtherPayment: Boolean = false,
    usedSinceSelected: Boolean = false,
    fromBip21Request: Boolean = false,
    previousSwap: DestinationSwapStatus.AutoSwapped? = null,
    keptScriptKey: String? = null,
    scriptKeyOf: (String) -> String? = { it.trim().lowercase() },
): DestinationSwapStatus {
    val trimmed = address.trim()
    if (trimmed.isEmpty()) return DestinationSwapStatus.Unchanged

    val currentScriptKey = ownScriptKey(script)

    // Re-entry override (any entry method): if the user enters the exact
    // original address that was just auto-swapped away, keep it with a warning.
    if (previousSwap != null) {
        val prevOrigKey = scriptKeyOf(previousSwap.originalAddress)
        if (prevOrigKey != null && prevOrigKey == currentScriptKey) {
            val target = resolveSwapTargetFor(
                collectionId = previousSwap.originalCollectionId,
                pubKey = matches.firstOrNull { it.collectionId == previousSwap.originalCollectionId }?.pubKey
                    ?: previousSwap.freshPubKey,
                script = script,
                collections = collections,
                activeIsTestnet = activeIsTestnet,
            )
            return DestinationSwapStatus.KeptOriginal(
                originalAddress = previousSwap.originalAddress,
                originalCollectionId = previousSwap.originalCollectionId,
                originalCollectionLabel = previousSwap.originalCollectionLabel,
                originalChain = previousSwap.originalChain,
                originalIndex = previousSwap.originalIndex,
                originalWhirlpool = previousSwap.originalWhirlpool,
                target = target,
                reason = previousSwap.reason,
                keptViaReentry = true,
                fromBip21Request = previousSwap.fromBip21Request || fromBip21Request,
            )
        }
    }

    // External address (not belonging to any imported collection).
    if (matches.isEmpty()) {
        return if (isExternalUsed(trimmed)) {
            DestinationSwapStatus.WarningOnly(
                address = trimmed,
                kind = DestinationWarningKind.EXTERNAL_USED,
            )
        } else {
            DestinationSwapStatus.Unchanged
        }
    }

    // Own-collection match: check whether it is used (or duplicated by another row).
    val verdict = reusedOwnAddressFor(
        address = trimmed,
        script = script,
        matches = matches,
        collections = collections,
        activeIsTestnet = activeIsTestnet,
        historyOf = historyOf,
        isLabelled = isLabelled,
        isRecentlyPaid = isRecentlyPaid,
        syncStateOf = syncStateOf,
        lastSyncOf = lastSyncOf,
    )

    // Ambiguity check: if more than one distinct collection owns this address
    // via different collection entries (excluding identical pubKey re-imports
    // only when they share the same collectionId), do not guess where to send.
    val distinctCollections = matches.distinctBy { it.collectionId }
    val distinctPubKeys = matches.map { it.pubKey }.distinct()
    val isAmbiguous = distinctCollections.size > 1 && distinctPubKeys.size > 1

    if (verdict == null && !duplicateOfOtherPayment) {
        return DestinationSwapStatus.Unchanged
    }

    val swapReason = when {
        usedSinceSelected -> DestinationSwapReason.USED_SINCE_SELECTED
        duplicateOfOtherPayment && verdict == null -> DestinationSwapReason.DUPLICATE_OWN
        verdict?.reason == ReuseReason.RECEIVED_FUNDS -> DestinationSwapReason.RECEIVED_FUNDS
        else -> DestinationSwapReason.HANDED_OUT
    }

    if (isAmbiguous) {
        val labels = distinctCollections.map { it.collectionLabel.trim().ifEmpty { it.collectionId } }
        return DestinationSwapStatus.WarningOnly(
            address = trimmed,
            kind = DestinationWarningKind.MULTIPLE_COLLECTIONS,
            collectionLabels = labels,
            whirlpool = verdict?.whirlpool,
            reason = verdict?.reason,
            chain = verdict?.chain,
            index = verdict?.index,
        )
    }

    // Resolve the single collection & swap target (even for duplicateOfOtherPayment
    // when verdict is null because the address itself was otherwise unused).
    val primary = matches.first()
    val primaryCollection = collections.firstOrNull { it.id == primary.collectionId }
    val collectionId = verdict?.collectionId ?: primary.collectionId
    val collectionLabel = verdict?.collectionLabel
        ?: primaryCollection?.collectionLabel
        ?: primary.collectionLabel
    val chain = verdict?.chain ?: primary.chain
    val index = verdict?.index ?: primary.index
    val whirlpool = verdict?.whirlpool ?: WhirlpoolAccount.of(primary.account)

    val target: SwapTarget?
    val noSwap: NoSwapReason?
    if (verdict != null) {
        target = verdict.target
        noSwap = verdict.noSwap
    } else if (chain == null) {
        target = null
        noSwap = NoSwapReason.SINGLE_ADDRESS
    } else {
        val resolved = resolveSwapTargetFor(
            collectionId = collectionId,
            pubKey = primary.pubKey,
            script = script,
            collections = collections,
            activeIsTestnet = activeIsTestnet,
        )
        target = resolved
        noSwap = if (resolved == null) NoSwapReason.NO_DEPOSIT else null
    }

    // If the user already explicitly kept this exact script, keep showing the
    // collapsed warning rather than swapping it out from under them again.
    if (keptScriptKey != null && keptScriptKey == currentScriptKey) {
        return DestinationSwapStatus.KeptOriginal(
            originalAddress = trimmed,
            originalCollectionId = collectionId,
            originalCollectionLabel = collectionLabel,
            originalChain = chain,
            originalIndex = index,
            originalWhirlpool = whirlpool,
            target = target,
            reason = swapReason,
            keptViaReentry = false,
            fromBip21Request = fromBip21Request,
        )
    }

    if (target == null) {
        val kind = when (noSwap) {
            NoSwapReason.SINGLE_ADDRESS -> DestinationWarningKind.SINGLE_ADDRESS
            else -> DestinationWarningKind.NO_DEPOSIT_ACCOUNT
        }
        return DestinationSwapStatus.WarningOnly(
            address = trimmed,
            kind = kind,
            collectionLabels = listOf(collectionLabel),
            whirlpool = whirlpool,
            reason = verdict?.reason,
            chain = chain,
            index = index,
        )
    }

    // Never walk a Whirlpool account (defense in depth on top of depositFor).
    if (!isPlainAccount(accountNumberOf(target.pub.pubKey)) || target.pub.type == AddressTypes.ADDRESS) {
        return DestinationSwapStatus.WarningOnly(
            address = trimmed,
            kind = DestinationWarningKind.NO_DEPOSIT_ACCOUNT,
            collectionLabels = listOf(collectionLabel),
            whirlpool = whirlpool,
            reason = verdict?.reason,
            chain = chain,
            index = index,
        )
    }

    // Walk for a fresh address, excluding the current address and any held by other rows/screens.
    val walk = walkFresh(target, excludedAddresses + trimmed)
    return when (walk) {
        is FreshWalkOutcome.Found -> {
            // Preserve the very first original address if a previously swapped
            // address was swapped again after a later sync.
            val origAddr = previousSwap?.originalAddress ?: trimmed
            val origColId = previousSwap?.originalCollectionId ?: collectionId
            val origColLabel = previousSwap?.originalCollectionLabel ?: collectionLabel
            val origChain = previousSwap?.originalChain ?: chain
            val origIndex = previousSwap?.originalIndex ?: index
            val origWhirlpool = previousSwap?.originalWhirlpool ?: whirlpool
            val bip21 = previousSwap?.fromBip21Request == true || fromBip21Request

            val pubKeys = listOfNotNull(primary.pubKey, target.pub.pubKey).distinct()
            val freshness = verdict?.freshness ?: syncStateOf(pubKeys)
            val lastGoodSync = verdict?.lastGoodSync ?: lastSyncOf(pubKeys)

            DestinationSwapStatus.AutoSwapped(
                originalAddress = origAddr,
                originalCollectionId = origColId,
                originalCollectionLabel = origColLabel,
                originalChain = origChain,
                originalIndex = origIndex,
                originalWhirlpool = origWhirlpool,
                freshAddress = walk.address,
                freshCollectionId = target.collectionId,
                freshCollectionLabel = target.collectionLabel,
                freshPubKey = target.pub.pubKey,
                freshIndex = walk.index,
                reason = swapReason,
                fromBip21Request = bip21,
                freshness = freshness,
                lastGoodSync = lastGoodSync,
            )
        }
        FreshWalkOutcome.Unavailable -> DestinationSwapStatus.WarningOnly(
            address = trimmed,
            kind = DestinationWarningKind.NO_FRESH_ADDRESS,
            collectionLabels = listOf(collectionLabel),
            whirlpool = whirlpool,
            reason = verdict?.reason,
            chain = chain,
            index = index,
        )
    }
}

private fun resolveSwapTargetFor(
    collectionId: String,
    pubKey: String,
    script: ByteArray,
    collections: List<PubKeyCollection>,
    activeIsTestnet: Boolean,
): SwapTarget? {
    val collection = collections.firstOrNull { it.id == collectionId } ?: return null
    val matchedPub = collection.pubs.firstOrNull { it.pubKey == pubKey } ?: return null
    val deposit = depositFor(collection, matchedPub, ownScriptFormOf(script), activeIsTestnet)
        ?: return null
    val holders = collections.flatMap { c ->
        c.pubs.filter { it.pubKey == deposit.pubKey }.map { c to it }
    }
    return SwapTarget(
        collectionId = collection.id,
        collectionLabel = collection.collectionLabel,
        pub = deposit,
        start = holders.maxOfOrNull { it.second.account_index }?.coerceAtLeast(deposit.account_index)
            ?: deposit.account_index,
        historyKeys = holders.map { it.first.id to it.second.pubKey }.distinct(),
    )
}

/**
 * Pure display model for the shared amber card across single send,
 * batch rows, and sweep preview. Plain English, no em dashes.
 */
internal data class DestinationSwapCardModel(
    val title: String,
    val body: String,
    val originalCaption: String? = null,
    val originalAddress: String? = null,
    val freshCaption: String? = null,
    val freshAddress: String? = null,
    val extraNote: String? = null,
    val syncNote: String? = null,
    val actionLabel: String? = null,
)

/** Looks up the amber card's text. Production reads string resources. */
internal fun interface DestinationSwapCardText {
    fun get(id: Int, vararg args: Any): String
}

internal fun destinationSwapCardText(context: android.content.Context): DestinationSwapCardText =
    DestinationSwapCardText { id, args ->
        if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    }

internal fun whirlpoolDisplayName(text: DestinationSwapCardText, account: WhirlpoolAccount): String = when (account) {
    WhirlpoolAccount.PREMIX -> text.get(R.string.swap_card_whirlpool_premix)
    WhirlpoolAccount.POSTMIX -> text.get(R.string.swap_card_whirlpool_postmix)
    WhirlpoolAccount.BAD_BANK -> text.get(R.string.swap_card_whirlpool_bad_bank)
}

internal fun buildDestinationSwapCardModel(
    text: DestinationSwapCardText,
    status: DestinationSwapStatus,
    syncNoteText: String? = null,
): DestinationSwapCardModel? = when (status) {
    DestinationSwapStatus.Unchanged -> null

    is DestinationSwapStatus.AutoSwapped -> {
        val origCollection = status.originalCollectionLabel.trim().ifEmpty { text.get(R.string.swap_card_your_collection) }
        val freshCollection = status.freshCollectionLabel.trim().ifEmpty { text.get(R.string.swap_card_your_collection) }
        val origPosition = formatOriginalPosition(
            text = text,
            collection = origCollection,
            whirlpool = status.originalWhirlpool,
            chain = status.originalChain,
            index = status.originalIndex,
        )
        val freshCaption = if (status.originalWhirlpool != null) {
            text.get(R.string.swap_card_fresh_caption_deposit, freshCollection, status.freshIndex)
        } else {
            text.get(R.string.swap_card_fresh_caption, freshCollection, status.freshIndex)
        }
        val body = when {
            status.redirectedFromSelectedAccount && status.originalWhirlpool != null ->
                text.get(
                    R.string.swap_card_body_selected_whirlpool,
                    origCollection,
                    whirlpoolDisplayName(text, status.originalWhirlpool),
                    freshCollection,
                )
            status.redirectedFromSelectedAccount ->
                text.get(R.string.swap_card_body_selected_redirect, freshCollection)
            status.originalWhirlpool != null -> {
                val wpName = whirlpoolDisplayName(text, status.originalWhirlpool)
                text.get(R.string.swap_card_body_whirlpool, origCollection, wpName, freshCollection)
            }
            status.reason == DestinationSwapReason.DUPLICATE_OWN ->
                text.get(R.string.swap_card_body_duplicate, origCollection)
            status.reason == DestinationSwapReason.HANDED_OUT ->
                text.get(R.string.swap_card_body_shared)
            status.reason == DestinationSwapReason.USED_SINCE_SELECTED ->
                text.get(R.string.swap_card_body_used_while_away, origCollection)
            else ->
                text.get(R.string.swap_card_body_used, origCollection)
        }
        DestinationSwapCardModel(
            title = text.get(R.string.swap_card_title_switched),
            body = body,
            originalCaption = text.get(R.string.swap_card_original_caption, origPosition),
            originalAddress = status.originalAddress,
            freshCaption = freshCaption,
            freshAddress = status.freshAddress,
            extraNote = bip21Note(text, status.fromBip21Request),
            syncNote = syncNoteText?.takeIf { it.isNotBlank() },
            actionLabel = text.get(R.string.swap_card_keep_original),
        )
    }

    is DestinationSwapStatus.KeptOriginal -> {
        val body = when {
            status.originalWhirlpool != null ->
                text.get(R.string.swap_card_kept_whirlpool, whirlpoolDisplayName(text, status.originalWhirlpool))
            status.reason == DestinationSwapReason.HANDED_OUT ->
                text.get(R.string.swap_card_kept_shared)
            else ->
                text.get(R.string.swap_card_kept_reuse)
        }
        DestinationSwapCardModel(
            title = text.get(R.string.swap_card_title_kept),
            body = body,
            extraNote = bip21Note(text, status.fromBip21Request),
            actionLabel = if (status.target != null) text.get(R.string.swap_card_use_fresh) else null,
        )
    }

    is DestinationSwapStatus.WarningOnly -> {
        if (status.accountSelection) {
            val col = status.collectionLabels.firstOrNull()?.ifBlank { null }
                ?: text.get(R.string.swap_card_this_collection)
            val body = when (status.kind) {
                DestinationWarningKind.SINGLE_ADDRESS ->
                    text.get(R.string.swap_card_single_body)
                DestinationWarningKind.NO_FRESH_ADDRESS ->
                    text.get(R.string.swap_card_selected_no_fresh_body, col)
                else -> text.get(R.string.swap_card_selected_no_deposit_body, col)
            }
            DestinationSwapCardModel(
                title = text.get(R.string.swap_card_selected_warning_title),
                body = body,
            )
        } else {
        val usedTitle = if (status.reason == ReuseReason.HANDED_OUT) {
            text.get(R.string.swap_card_already_shared)
        } else {
            text.get(R.string.swap_card_already_used)
        }
        when (status.kind) {
            DestinationWarningKind.EXTERNAL_USED -> DestinationSwapCardModel(
                title = text.get(R.string.swap_card_external_title),
                body = text.get(R.string.swap_card_external_body),
            )
            DestinationWarningKind.SINGLE_ADDRESS -> DestinationSwapCardModel(
                title = usedTitle,
                body = text.get(R.string.swap_card_single_body),
            )
            DestinationWarningKind.NO_DEPOSIT_ACCOUNT -> {
                val col = status.collectionLabels.firstOrNull()?.ifBlank { null }
                    ?: text.get(R.string.swap_card_this_collection)
                DestinationSwapCardModel(
                    title = text.get(R.string.swap_card_already_used),
                    body = text.get(R.string.swap_card_no_deposit_body, col),
                )
            }
            DestinationWarningKind.NO_FRESH_ADDRESS -> {
                val col = status.collectionLabels.firstOrNull()?.ifBlank { null }
                    ?: text.get(R.string.swap_card_your_collection)
                DestinationSwapCardModel(
                    title = usedTitle,
                    body = text.get(R.string.swap_card_no_fresh_body, col),
                )
            }
            DestinationWarningKind.MULTIPLE_COLLECTIONS -> {
                val names = status.collectionLabels.joinToString(", ")
                DestinationSwapCardModel(
                    title = usedTitle,
                    body = text.get(R.string.swap_card_multiple_body, names),
                )
            }
        }
        }
    }
}

private fun bip21Note(text: DestinationSwapCardText, fromBip21: Boolean): String? =
    if (fromBip21) text.get(R.string.swap_card_bip21_note) else null

private fun formatOriginalPosition(
    text: DestinationSwapCardText,
    collection: String,
    whirlpool: WhirlpoolAccount?,
    chain: Int?,
    index: Int?,
): String {
    val chainPart = when {
        chain == null || index == null -> text.get(R.string.swap_card_position_single)
        chain == 1 -> text.get(R.string.swap_card_position_change, index)
        else -> text.get(R.string.swap_card_position_receive, index)
    }
    return if (whirlpool != null) {
        text.get(R.string.swap_card_position_whirlpool, collection, whirlpoolDisplayName(text, whirlpool), chainPart)
    } else {
        text.get(R.string.swap_card_position_collection, collection, chainPart)
    }
}
