package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState

internal const val RECEIVE_CHECKING =
    "Checking that the next receive address is unused."
internal const val RECEIVE_PAYMENT_CHECKING =
    "Payment detected; checking for a fresh address."
internal const val RECEIVE_UNAVAILABLE =
    "No verified receive address is available."

/** #868: how long a pending check may run before its quiet note appears. */
internal const val RECEIVE_NOTE_GRACE_MS = 300L

/**
 * #868: what the Receive screen paints, Sparrow style. The address and
 * its QR stay visible at all times: on open, during background syncs,
 * on a flaky connection, and while a payment moves the screen on to the
 * next fresh address. A pending or failed check is said quietly in the
 * note under the address, never by blanking it.
 *
 * [offer] is the address on screen, or null only when no address of
 * this selection can be shown at all. [actionable] is true only when
 * [offer] is a verified offer that may be copied or shared, at
 * [generation]. [note] is the quiet advisory under the address.
 */
internal data class ReceiveScreenState(
    val offer: VerifiedReceiveOffer?,
    val actionable: Boolean,
    val generation: Int,
    val note: ReceiveNote,
)

internal sealed interface ReceiveNote {
    data object None : ReceiveNote
    /** The unused-address check has not confirmed yet. */
    data class Waiting(
        val state: FreshnessState,
        val lastGoodSync: Long,
        val paymentChecking: Boolean,
    ) : ReceiveNote
    /** No verified address can be offered for this selection. */
    data object Unavailable : ReceiveNote
}

/**
 * Decides the screen for [update] on [selected].
 *
 * [painted] is what the screen shows now for [paintedSelection].
 *
 * - A Ready result paints its verified offer, actionable.
 * - A routine re-check (Waiting, not a payment) keeps a verified offer
 *   of the same selection on screen and actionable: it was verified,
 *   and nothing says it was used. With nothing verified yet, the local
 *   preview is painted, not actionable.
 * - A payment check keeps the address on screen but never actionable.
 *   When the preview already moved past the shown address (the shown
 *   one is known paid or reserved), the preview replaces it directly.
 * - NoneFresh or Unverified keeps the shown address visible, not
 *   actionable, with the unavailable note.
 * - A result for another selection never paints; the screen keeps what
 *   it shows only if that belongs to [selected].
 * - A different selection never inherits the previous one's address.
 */
internal fun receiveScreenState(
    update: ReceiveOfferUpdate?,
    selected: ReceiveOfferSelection?,
    painted: ReceiveScreenState?,
    paintedSelection: ReceiveOfferSelection?,
): ReceiveScreenState {
    val kept = painted?.takeIf {
        selected != null && paintedSelection == selected &&
            it.offer != null &&
            it.offer.collectionId == selected.collectionId &&
            it.offer.pubKey == selected.pubKey
    }
    if (selected == null) {
        return ReceiveScreenState(null, false, 0, ReceiveNote.Unavailable)
    }
    if (update == null || update.selection != selected) {
        return kept ?: ReceiveScreenState(null, false, 0, ReceiveNote.None)
    }
    val generation = update.generation
    when (val resolution = update.resolution) {
        is ReceiveOfferResolution.Ready -> return ReceiveScreenState(
            resolution.offer,
            actionable = true,
            generation = generation,
            note = ReceiveNote.None,
        )
        is ReceiveOfferResolution.Waiting -> {
            val note = ReceiveNote.Waiting(
                resolution.state,
                resolution.lastGoodSync,
                update.paymentChecking,
            )
            val current = kept?.offer ?: update.retained
            if (!update.paymentChecking && update.retained != null) {
                return ReceiveScreenState(update.retained, true, generation, note)
            }
            if (update.paymentChecking) {
                val advanced = update.preview?.takeIf { preview ->
                    current != null && preview.address != current.address &&
                        preview.index > current.index
                }
                val shown = advanced ?: current ?: update.preview
                return ReceiveScreenState(shown, false, generation, note)
            }
            val shown = current ?: update.preview
            val actionable = kept?.actionable == true && shown == kept.offer
            return ReceiveScreenState(shown, actionable, generation, note)
        }
        else -> {
            val shown = kept?.offer ?: update.retained ?: update.preview
            return ReceiveScreenState(shown, false, generation, ReceiveNote.Unavailable)
        }
    }
}

/** A dialog action must revalidate its captured generation before use. */
internal fun receiveOfferForAction(
    display: ReceiveOfferDisplay.Ready?,
    generation: Int,
): VerifiedReceiveOffer? = display?.offer?.takeIf {
    display.generation == generation
}

/** Only Ready can paint, copy or share, and only at this generation. */
internal sealed interface ReceiveOfferDisplay {
    data object Checking : ReceiveOfferDisplay
    data object PaymentChecking : ReceiveOfferDisplay
    data object Unavailable : ReceiveOfferDisplay
    data class Ready(
        val generation: Int,
        val offer: VerifiedReceiveOffer,
    ) : ReceiveOfferDisplay
}
