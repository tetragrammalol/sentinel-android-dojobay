package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import android.view.View
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.utils.ZebraStripedAddress

/**
 * #729 item 3: the words and the card for a used own destination.
 * Every sentence comes from string resources; the verdict itself is
 * pure data ([ReusedOwnAddress]). No amounts are shown, so Street Mode
 * has nothing to mask here; the addresses are the ones in the To field.
 */

/** The collection's name, or "one of your collections" when it has none. */
internal fun reuseCollectionName(ctx: Context, label: String): String =
    label.trim().ifEmpty { ctx.getString(R.string.send_reuse_unnamed_collection) }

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
        root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        root.contentDescription = null
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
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
        // sends TYPE_WINDOW_CONTENT_CHANGED from a live region as soon
        // as the content description changes, so the title and body are
        // spoken once. The live region and description are then dropped
        // (after that event has been dispatched) so the card is a plain
        // container again: a view with a live region is always
        // important for accessibility (View.isImportantForAccessibility),
        // and a non-empty content description both upgrades AUTO to YES
        // (View.setContentDescription) and can replace the subtree a
        // service would otherwise compute. importantForAccessibility=no
        // is not used: that mode returns false immediately and can
        // suppress the announcement. A refresh in place does not set
        // the description again, so it is not spoken twice.
        root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        root.contentDescription =
            ctx.getString(R.string.send_reuse_title) + ". " + binding.reusedAddressBody.text
        root.post {
            root.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            root.contentDescription = null
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
    }
}
