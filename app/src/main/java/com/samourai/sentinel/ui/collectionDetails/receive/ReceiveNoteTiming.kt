package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState

/** #872: how long a live payment check may run before its quiet note appears. */
internal const val RECEIVE_PAYMENT_NOTE_GRACE_MS = 1_500L

/** What the Receive note view should show after a timing decision. */
internal data class ReceiveNotePaint(
    val visible: Boolean,
    val text: String?,
    /** Milliseconds until the pending reveal fires, or null when nothing is pending. */
    val revealInMs: Long?,
)

/**
 * #872: decides when the quiet Receive note appears. Presentation only:
 * it never changes which address is shown, whether it is fresh, or
 * whether Copy and Share work.
 *
 * - Opening Receive and routine syncs keep the #868 grace of 300 ms.
 * - A live payment check gets 1,500 ms, counted from its first update.
 *   The payment round, its local preview, follow-up rounds and the
 *   post-sync check form one episode: later updates in it neither
 *   restart the deadline nor push it back, and repeated pushes keep it.
 * - While a payment episode runs, a waiting update that is not marked
 *   as the payment's (the post-sync check) keeps the payment note, so a
 *   visible payment advisory is not swapped for the generic syncing
 *   note.
 * - An advisory that is already visible is never hidden to wait again.
 * - A failure during a live payment episode, and the unavailable
 *   message, show immediately. Opening Receive and routine syncs keep
 *   their 300 ms grace even when they settle as failed or not synced.
 * - While the screen is inactive (stopped, locked or off screen), no
 *   reveal is scheduled. Updates still move the state on, and becoming
 *   active again reconciles with the latest note and the original
 *   deadline.
 * - A different selection starts from a clean, hidden note.
 */
internal class ReceiveNoteTiming(
    private val routineGraceMs: Long = RECEIVE_NOTE_GRACE_MS,
    private val paymentGraceMs: Long = RECEIVE_PAYMENT_NOTE_GRACE_MS,
) {
    private var selection: ReceiveOfferSelection? = null
    private var active = true
    private var visible = false
    private var shownText: String? = null
    private var pendingText: String? = null
    private var deadlineAt: Long? = null
    private var paymentEpisode = false
    private var paymentText: String? = null
    private var latestWaiting = false

    /** The selection the screen is about to paint. A change resets the note. */
    fun onSelection(next: ReceiveOfferSelection?): ReceiveNotePaint {
        if (next != selection) {
            selection = next
            clear()
        }
        return paint(null)
    }

    fun onNote(note: ReceiveNote, text: String, now: Long): ReceiveNotePaint {
        when (note) {
            ReceiveNote.None -> {
                clear()
                return paint(null)
            }
            ReceiveNote.Unavailable -> {
                clear()
                visible = true
                shownText = text
                return paint(null)
            }
            is ReceiveNote.Waiting -> {
                latestWaiting = true
                if (note.paymentChecking) {
                    if (!paymentEpisode) {
                        paymentEpisode = true
                        if (!visible && deadlineAt == null) {
                            deadlineAt = now + paymentGraceMs
                        } else if (!visible) {
                            // A routine note was already waiting: keep
                            // its earlier deadline rather than wait longer.
                            deadlineAt = minOf(deadlineAt!!, now + paymentGraceMs)
                        }
                    }
                    paymentText = text
                }
                val inPaymentEpisode = paymentEpisode
                val keepPaymentText = inPaymentEpisode && !note.paymentChecking &&
                    note.state == FreshnessState.SYNCING && paymentText != null
                val chosen = if (keepPaymentText) paymentText!! else text
                // A failure during a live payment episode shows at once.
                // Opening Receive and routine syncs keep their 300 ms grace,
                // including when they settle as not synced or failed.
                val failure = inPaymentEpisode && note.state != FreshnessState.SYNCING
                pendingText = chosen
                if (visible) {
                    shownText = chosen
                    return paint(null)
                }
                if (failure) {
                    visible = true
                    shownText = chosen
                    deadlineAt = null
                    return paint(null)
                }
                if (deadlineAt == null) {
                    deadlineAt = now + if (inPaymentEpisode) paymentGraceMs else routineGraceMs
                }
                if (now >= deadlineAt!!) {
                    visible = true
                    shownText = chosen
                    deadlineAt = null
                    return paint(null)
                }
                return paint(if (active) deadlineAt!! - now else null)
            }
        }
    }

    /** The scheduled reveal ran. */
    fun onRevealDue(now: Long): ReceiveNotePaint {
        val deadline = deadlineAt
        if (!active || visible || !latestWaiting || deadline == null) return paint(null)
        if (now < deadline) return paint(deadline - now)
        visible = true
        shownText = pendingText
        deadlineAt = null
        return paint(null)
    }

    /** Stop, lock or leaving the page: drop any scheduled reveal, keep the deadline. */
    fun onInactive() {
        active = false
    }

    /** Back on screen: reconcile with the latest note and the original deadline. */
    fun onActive(now: Long): ReceiveNotePaint {
        active = true
        val deadline = deadlineAt
        if (!visible && latestWaiting && deadline != null) {
            if (now >= deadline) {
                visible = true
                shownText = pendingText
                deadlineAt = null
                return paint(null)
            }
            return paint(deadline - now)
        }
        return paint(null)
    }

    private fun clear() {
        visible = false
        shownText = null
        pendingText = null
        deadlineAt = null
        paymentEpisode = false
        paymentText = null
        latestWaiting = false
    }

    private fun paint(revealInMs: Long?) = ReceiveNotePaint(visible, shownText, revealInMs)
}
