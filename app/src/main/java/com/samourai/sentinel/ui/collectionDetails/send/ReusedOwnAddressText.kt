package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import android.view.View
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import java.util.Locale

/**
 * #729 item 3: the words and the card for a used own destination.
 * Every sentence comes from string resources; the verdict itself is
 * pure data ([ReusedOwnAddress]). No amounts are shown, so Street Mode
 * has nothing to mask here; the addresses are the ones in the To field.
 */

/** The collection's name, or "one of your collections" when it has none. */
internal fun reuseCollectionName(ctx: Context, label: String): String =
    label.trim().ifEmpty { ctx.getString(R.string.send_reuse_unnamed_collection) }

/**
 * #873: the collection as the freshness sentences name it, so a short
 * label such as "w" reads as "w collection". A blank label stays "one
 * of your collections", and a label that already ends with the word
 * "collection" or "collections" is kept as it is, never doubled. Only
 * the freshness sentences use this; the reuse card and review lines
 * keep [reuseCollectionName]. Words are split on any run of
 * whitespace, including tabs, line breaks and non-breaking spaces.
 */
private val WHITESPACE_RUN = Regex("[\\s\\p{Z}]+")

internal fun freshnessCollectionName(ctx: Context, label: String): String {
    val trimmed = label.trim()
    if (trimmed.isEmpty()) return ctx.getString(R.string.send_reuse_unnamed_collection)
    val words = trimmed.lowercase(Locale.ROOT).split(WHITESPACE_RUN)
    val last = words.last()
    return if (last == "collection" || last == "collections") trimmed
    else ctx.getString(R.string.send_freshness_named_collection, trimmed)
}

/** Where the used address sits: "receive #12", "Postmix change #3", "a single watched address". */
internal fun reusePositionText(ctx: Context, verdict: ReusedOwnAddress): String {
    val index = verdict.index
    val base = when {
        verdict.chain == null || index == null -> return ctx.getString(R.string.send_reuse_position_single)
        verdict.chain == 1 -> ctx.getString(R.string.send_reuse_position_change, index)
        else -> ctx.getString(R.string.send_reuse_position_receive, index)
    }
    val account = verdict.whirlpool ?: return base
    val name = ctx.getString(
        when (account) {
            WhirlpoolAccount.PREMIX -> R.string.send_tx_diagram_whirlpool_premix
            WhirlpoolAccount.POSTMIX -> R.string.send_tx_diagram_whirlpool_postmix
            WhirlpoolAccount.BAD_BANK -> R.string.send_tx_diagram_whirlpool_badbank
        }
    )
    return ctx.getString(R.string.send_reuse_position_whirlpool, name, base)
}

/** The card's explanation: "received funds before" or "already handed out". */
internal fun reuseBodyText(ctx: Context, verdict: ReusedOwnAddress): String = ctx.getString(
    if (verdict.reason == ReuseReason.RECEIVED_FUNDS) R.string.send_reuse_body_received
    else R.string.send_reuse_body_handed_out,
    reuseCollectionName(ctx, verdict.collectionLabel),
    reusePositionText(ctx, verdict),
)

/** The review's amber line for a payment that still goes to a used own address. */
internal fun reuseReviewLineText(ctx: Context, verdict: ReusedOwnAddress): String = ctx.getString(
    if (verdict.reason == ReuseReason.RECEIVED_FUNDS) R.string.send_tx_diagram_reuse_received
    else R.string.send_tx_diagram_reuse_handed_out,
    reuseCollectionName(ctx, verdict.collectionLabel),
    reusePositionText(ctx, verdict),
)

/** The card's freshness note, or null when the fresh address can be confirmed unused. */
internal fun reuseFreshnessNote(verdict: ReusedOwnAddress): FreshnessNote? =
    freshnessNoteFor(verdict.freshness, verdict.collectionLabel, verdict.lastGoodSync)

/**
 * Paint [card] onto the Send screen's card, or hide it. The used and
 * fresh addresses are zebra-striped like the To field, so they can be
 * read chunk by chunk side by side. The swap button shows only when a
 * fresh address was found; a failed last sync keeps it (the walk skips
 * everything known) and says so.
 */
internal fun renderReuseCard(binding: FragmentSpendBinding, card: SendViewModel.ReuseCard?) {
    val root = binding.reusedAddressCard
    if (card == null) {
        // Drop any in-flight appear announcement so a later show starts clean.
        cancelPendingReuseAnnounceClear(root)
        dropReuseLiveRegion(root)
        root.visibility = View.GONE
        return
    }
    val ctx = root.context
    val appearing = root.visibility != View.VISIBLE
    val verdict = card.verdict
    val collection = reuseCollectionName(ctx, verdict.collectionLabel)
    binding.reusedAddressBody.text = reuseBodyText(ctx, verdict)
    binding.reusedAddressUsedCaption.text =
        ctx.getString(R.string.send_reuse_used_caption, reusePositionText(ctx, verdict))
    binding.reusedAddressUsed.text = ZebraStripedAddress.stripe(ctx, verdict.address)
    val fresh = card.freshAddress
    val freshIndex = card.freshIndex
    val swappable = verdict.target != null && fresh != null && freshIndex != null
    if (swappable) {
        val targetName = reuseCollectionName(ctx, verdict.target!!.collectionLabel)
        // "never used" is only said when the sync can back it up.
        binding.reusedAddressFreshCaption.text = ctx.getString(
            if (verdict.freshness == FreshnessState.CONFIRMED) R.string.send_reuse_fresh_caption
            else R.string.send_reuse_fresh_caption_unconfirmed,
            targetName,
            freshIndex!!,
        )
        binding.reusedAddressFresh.text = ZebraStripedAddress.stripe(ctx, fresh!!)
    }
    binding.reusedAddressFreshCaption.visibility = if (swappable) View.VISIBLE else View.GONE
    binding.reusedAddressFresh.visibility = if (swappable) View.VISIBLE else View.GONE
    binding.reusedAddressSwapBtn.visibility = if (swappable) View.VISIBLE else View.GONE
    val note = when {
        verdict.noSwap == NoSwapReason.SINGLE_ADDRESS -> ctx.getString(R.string.send_reuse_no_swap_single)
        verdict.noSwap == NoSwapReason.NO_DEPOSIT -> ctx.getString(R.string.send_reuse_no_swap_deposit, collection)
        !swappable -> ctx.getString(R.string.send_reuse_no_fresh, collection)
        else -> null
    }
    binding.reusedAddressNote.text = note.orEmpty()
    binding.reusedAddressNote.visibility = if (note == null) View.GONE else View.VISIBLE
    // The freshness note is about the fresh address, so it only shows with one.
    val sync = reuseFreshnessNote(verdict)?.takeIf { swappable }?.let { freshnessNoteText(ctx, it) }
    binding.reusedAddressSyncNote.text = sync.orEmpty()
    binding.reusedAddressSyncNote.visibility = if (sync == null) View.GONE else View.VISIBLE
    root.visibility = View.VISIBLE
    if (appearing) {
        // TalkBack: the card itself is a polite live region only for
        // this appearance. View.notifyViewAccessibilityStateChangedIfNeeded
        // sends TYPE_WINDOW_CONTENT_CHANGED from a live region when the
        // content description changes. ViewRootImpl may delay and merge
        // TYPE_WINDOW_CONTENT_CHANGED by
        // ViewConfiguration.getSendRecurringAccessibilityEventsInterval()
        // (100 ms in AOSP ViewConfiguration; the getter is @hide, so
        // the delay below uses that value plus a margin). A same-loop
        // post {} can clear the live region and description before the
        // event is delivered, and TalkBack may say nothing. The live
        // region and description are dropped after that interval plus a
        // margin so the card is a plain container again: a view with a
        // live region is always important for accessibility
        // (View.isImportantForAccessibility), and a non-empty content
        // description both upgrades AUTO to YES
        // (View.setContentDescription) and can replace the subtree a
        // service would otherwise compute. importantForAccessibility=no
        // is not used: that mode returns false immediately and can
        // suppress the announcement. A refresh in place does not set
        // the description again, so it is not spoken twice. A hide or
        // a later appearance cancels a pending clear so it cannot wipe
        // a new announcement. A detach cancels the callback and drops
        // the live region and description, so a later re-attach is a
        // plain container and the view is not held past its window.
        cancelPendingReuseAnnounceClear(root)
        root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        root.contentDescription =
            ctx.getString(R.string.send_reuse_title) + ". " + binding.reusedAddressBody.text
        scheduleReuseAnnounceClear(root)
    }
}

/**
 * ViewConfiguration.getSendRecurringAccessibilityEventsInterval() is
 * 100 ms (AOSP SEND_RECURRING_ACCESSIBILITY_EVENTS_INTERVAL_MILLIS)
 * but is @hide, so the public SDK cannot call it. 500 ms is that
 * interval plus a safe margin, covering ViewRootImpl's delay and
 * merge of TYPE_WINDOW_CONTENT_CHANGED.
 */
internal const val REUSE_ANNOUNCE_CLEAR_DELAY_MS = 500L

private fun dropReuseLiveRegion(root: View) {
    root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
    root.contentDescription = null
    root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
}

private fun cancelPendingReuseAnnounceClear(root: View) {
    val pending = root.getTag(R.id.reuse_announce_clear) as? Runnable ?: return
    root.removeCallbacks(pending)
    root.setTag(R.id.reuse_announce_clear, null)
}

private fun scheduleReuseAnnounceClear(root: View) {
    cancelPendingReuseAnnounceClear(root)
    ensureReuseAnnounceDetachCancel(root)
    val clear = Runnable {
        root.setTag(R.id.reuse_announce_clear, null)
        dropReuseLiveRegion(root)
    }
    root.setTag(R.id.reuse_announce_clear, clear)
    root.postDelayed(clear, REUSE_ANNOUNCE_CLEAR_DELAY_MS)
}

private fun ensureReuseAnnounceDetachCancel(root: View) {
    if (root.getTag(R.id.reuse_announce_detach_listener) != null) return
    val listener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            cancelPendingReuseAnnounceClear(v)
            dropReuseLiveRegion(v)
        }
    }
    root.addOnAttachStateChangeListener(listener)
    root.setTag(R.id.reuse_announce_detach_listener, listener)
}


/**
 * Binds [DestinationSwapStatus] onto the shared amber card in Send
 * (reusing the existing reusedAddressCard views with one right-aligned
 * action button: "Keep original address" or "Use fresh address").
 */
internal fun renderDestinationSwapCard(
    binding: FragmentSpendBinding,
    status: DestinationSwapStatus,
    syncNoteText: String? = null,
) {
    val root = binding.reusedAddressCard
    val model = buildDestinationSwapCardModel(destinationSwapCardText(root.context), status, syncNoteText)
    if (model == null) {
        cancelPendingReuseAnnounceClear(root)
        dropReuseLiveRegion(root)
        root.visibility = View.GONE
        return
    }
    val ctx = root.context
    val appearing = root.visibility != View.VISIBLE
    if (!appearing && root.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE) {
        // A refresh in place (for example the sync note changing) must not be
        // spoken again: the appearance was already announced, so the card
        // stops being a live region before its children change.
        cancelPendingReuseAnnounceClear(root)
        dropReuseLiveRegion(root)
    }
    binding.reusedAddressTitle.text = model.title
    binding.reusedAddressBody.text = model.body

    val hasOrig = model.originalCaption != null && model.originalAddress != null
    binding.reusedAddressUsedCaption.visibility = if (hasOrig) View.VISIBLE else View.GONE
    binding.reusedAddressUsed.visibility = if (hasOrig) View.VISIBLE else View.GONE
    if (hasOrig) {
        binding.reusedAddressUsedCaption.text = model.originalCaption
        binding.reusedAddressUsed.text = ZebraStripedAddress.stripe(ctx, model.originalAddress!!)
    }

    val hasFresh = model.freshCaption != null && model.freshAddress != null
    binding.reusedAddressFreshCaption.visibility = if (hasFresh) View.VISIBLE else View.GONE
    binding.reusedAddressFresh.visibility = if (hasFresh) View.VISIBLE else View.GONE
    if (hasFresh) {
        binding.reusedAddressFreshCaption.text = model.freshCaption
        binding.reusedAddressFresh.text = ZebraStripedAddress.stripe(ctx, model.freshAddress!!)
    }

    binding.reusedAddressNote.text = model.extraNote.orEmpty()
    binding.reusedAddressNote.visibility = if (model.extraNote.isNullOrBlank()) View.GONE else View.VISIBLE

    binding.reusedAddressSyncNote.text = model.syncNote.orEmpty()
    binding.reusedAddressSyncNote.visibility = if (model.syncNote.isNullOrBlank()) View.GONE else View.VISIBLE

    // One right-aligned action button ("Keep original address" or "Use fresh address").
    binding.reusedAddressKeepBtn.visibility = View.GONE
    if (model.actionLabel != null) {
        binding.reusedAddressSwapBtn.text = model.actionLabel
        binding.reusedAddressSwapBtn.visibility = View.VISIBLE
    } else {
        binding.reusedAddressSwapBtn.visibility = View.GONE
    }

    root.visibility = View.VISIBLE
    if (appearing) {
        cancelPendingReuseAnnounceClear(root)
        root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        root.contentDescription = model.title + ". " + model.body
        scheduleReuseAnnounceClear(root)
    }
}


/** Views of one shared amber card, whether it sits under To or inside a batch row. */
internal class DestinationSwapCardViews(
    val root: View,
    val title: android.widget.TextView,
    val body: android.widget.TextView,
    val originalCaption: android.widget.TextView,
    val original: android.widget.TextView,
    val freshCaption: android.widget.TextView,
    val fresh: android.widget.TextView,
    val note: android.widget.TextView,
    val syncNote: android.widget.TextView,
    val keepBtn: View,
    val actionBtn: android.widget.TextView,
)

internal fun FragmentSpendBinding.destinationSwapCardViews() = DestinationSwapCardViews(
    root = reusedAddressCard,
    title = reusedAddressTitle,
    body = reusedAddressBody,
    originalCaption = reusedAddressUsedCaption,
    original = reusedAddressUsed,
    freshCaption = reusedAddressFreshCaption,
    fresh = reusedAddressFresh,
    note = reusedAddressNote,
    syncNote = reusedAddressSyncNote,
    keepBtn = reusedAddressKeepBtn,
    actionBtn = reusedAddressSwapBtn,
)

internal fun batchRowSwapCardViews(itemView: View) = DestinationSwapCardViews(
    root = itemView.findViewById(R.id.batchRowSwapCard),
    title = itemView.findViewById(R.id.batchRowSwapTitle),
    body = itemView.findViewById(R.id.batchRowSwapBody),
    originalCaption = itemView.findViewById(R.id.batchRowSwapOriginalCaption),
    original = itemView.findViewById(R.id.batchRowSwapOriginal),
    freshCaption = itemView.findViewById(R.id.batchRowSwapFreshCaption),
    fresh = itemView.findViewById(R.id.batchRowSwapFresh),
    note = itemView.findViewById(R.id.batchRowSwapNote),
    syncNote = itemView.findViewById(R.id.batchRowSwapSyncNote),
    keepBtn = itemView.findViewById(R.id.batchRowSwapKeepBtn),
    actionBtn = itemView.findViewById(R.id.batchRowSwapActionBtn),
)

/** Paints [status] onto any copy of the shared amber card. */
/** The same nonblocking freshness note for every destination swap card. */
internal fun destinationSwapCardSyncText(ctx: Context, status: DestinationSwapStatus?): String? {
    val swapped = status as? DestinationSwapStatus.AutoSwapped ?: return null
    val note = freshnessNoteFor(swapped.freshness, swapped.freshCollectionLabel, swapped.lastGoodSync)
        ?: return null
    return freshnessNoteText(ctx, note)
}

/** The current freshness note of an existing swap; only describes the address, never changes it. */
internal fun liveDestinationSwapCardSyncText(ctx: Context, status: DestinationSwapStatus?): String? {
    val swapped = status as? DestinationSwapStatus.AutoSwapped ?: return null
    val keys = listOf(swapped.freshPubKey)
    return destinationSwapCardSyncText(
        ctx,
        swapped.copy(freshness = currentFreshnessState(keys), lastGoodSync = lastGoodSyncOf(keys)),
    )
}

internal fun renderDestinationSwapCardViews(
    views: DestinationSwapCardViews,
    status: DestinationSwapStatus,
    syncNoteText: String? = null,
) {
    val root = views.root
    val model = buildDestinationSwapCardModel(destinationSwapCardText(root.context), status, syncNoteText)
    if (model == null) {
        root.visibility = View.GONE
        return
    }
    val ctx = root.context
    views.title.text = model.title
    views.body.text = model.body

    val hasOrig = model.originalCaption != null && model.originalAddress != null
    views.originalCaption.visibility = if (hasOrig) View.VISIBLE else View.GONE
    views.original.visibility = if (hasOrig) View.VISIBLE else View.GONE
    if (hasOrig) {
        views.originalCaption.text = model.originalCaption
        views.original.text = ZebraStripedAddress.stripe(ctx, model.originalAddress!!)
    }

    val hasFresh = model.freshCaption != null && model.freshAddress != null
    views.freshCaption.visibility = if (hasFresh) View.VISIBLE else View.GONE
    views.fresh.visibility = if (hasFresh) View.VISIBLE else View.GONE
    if (hasFresh) {
        views.freshCaption.text = model.freshCaption
        views.fresh.text = ZebraStripedAddress.stripe(ctx, model.freshAddress!!)
    }

    views.note.text = model.extraNote.orEmpty()
    views.note.visibility = if (model.extraNote.isNullOrBlank()) View.GONE else View.VISIBLE

    views.syncNote.text = model.syncNote.orEmpty()
    views.syncNote.visibility = if (model.syncNote.isNullOrBlank()) View.GONE else View.VISIBLE

    views.keepBtn.visibility = View.GONE
    if (model.actionLabel != null) {
        views.actionBtn.text = model.actionLabel
        views.actionBtn.visibility = View.VISIBLE
    } else {
        views.actionBtn.visibility = View.GONE
    }
    root.visibility = View.VISIBLE
}

/**
 * The shared card state a batch row is in, derived from the row's own
 * swap, kept and warning fields.
 */
internal fun batchRowSwapStatus(row: BatchPaymentRow): DestinationSwapStatus {
    val swap = row.swapInfo
    if (swap != null) {
        val reason = swap.detailReason ?: when (swap.reason) {
            BatchSwapReason.DUPLICATE_OWN -> DestinationSwapReason.DUPLICATE_OWN
            BatchSwapReason.RESTORED_TAKEN -> DestinationSwapReason.USED_SINCE_SELECTED
            BatchSwapReason.USED -> DestinationSwapReason.RECEIVED_FUNDS
        }
        return DestinationSwapStatus.AutoSwapped(
            originalAddress = swap.originalAddress,
            originalCollectionId = swap.originalCollectionId.orEmpty(),
            originalCollectionLabel = swap.originalCollectionName.orEmpty(),
            originalChain = swap.originalChain,
            originalIndex = swap.originalIndex,
            originalWhirlpool = swap.originalWhirlpool,
            freshAddress = row.address,
            freshCollectionId = row.ownCollectionId.orEmpty(),
            freshCollectionLabel = swap.freshCollectionName ?: row.ownCollectionName.orEmpty(),
            freshPubKey = row.ownPubKey.orEmpty(),
            freshIndex = row.ownReceiveIndex ?: 0,
            reason = reason,
            fromBip21Request = swap.fromBip21Request || row.fromBip21Request,
        )
    }
    val kept = row.keptUsedAddress
    if (kept != null) {
        val info = row.keptSwapInfo
        return DestinationSwapStatus.KeptOriginal(
            originalAddress = kept,
            originalCollectionId = info?.originalCollectionId ?: row.ownCollectionId.orEmpty(),
            originalCollectionLabel = info?.originalCollectionName ?: row.ownCollectionName.orEmpty(),
            originalChain = info?.originalChain,
            originalIndex = info?.originalIndex ?: row.ownReceiveIndex,
            originalWhirlpool = info?.originalWhirlpool,
            target = SwapTarget(
                collectionId = row.ownCollectionId.orEmpty(),
                collectionLabel = row.ownCollectionName.orEmpty(),
                pub = com.samourai.sentinel.data.PubKeyModel(pubKey = row.ownPubKey.orEmpty(), label = "", type = null),
                start = 0,
                historyKeys = emptyList(),
            ).takeIf { row.ownPubKey != null },
            reason = info?.detailReason
                ?: if (info?.reason == BatchSwapReason.DUPLICATE_OWN) DestinationSwapReason.DUPLICATE_OWN else DestinationSwapReason.RECEIVED_FUNDS,
            keptViaReentry = row.keptViaReentry,
            fromBip21Request = row.fromBip21Request,
        )
    }
    row.batchWarning?.let { return it }
    if (row.externalUsedInRecords) {
        return DestinationSwapStatus.WarningOnly(
            address = row.address,
            kind = DestinationWarningKind.EXTERNAL_USED,
        )
    }
    return DestinationSwapStatus.Unchanged
}
