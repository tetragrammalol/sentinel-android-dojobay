package com.samourai.sentinel.ui.broadcast

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.isAlreadyKnownBroadcastMessage
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import kotlinx.coroutines.CancellationException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * What the Broadcast screen does after a pushtx job finishes: whether
 * to remember the paid outputs, and whether to treat the push as a
 * visible success (compose-label commit and the success sheet).
 *
 * A job with no error is a confirmed accept. An "already known" reply
 * (the node already has the transaction) and a timeout after the
 * request was sent can also mean the node accepted it, so the outputs
 * are recorded (over-skipping an address is always safe). Those two
 * still surface as a failure: a compose label is not committed and
 * the success sheet is not shown. Any other error, and a genuine
 * cancellation, leave the list alone.
 */
internal data class BroadcastCompletionOutcome(
    val recordRecentlyPaid: Boolean,
    val commitLabelAndShowSuccess: Boolean,
)

internal object BroadcastCompletion {

    fun outcomeFor(error: Throwable?): BroadcastCompletionOutcome {
        if (error == null) {
            return BroadcastCompletionOutcome(
                recordRecentlyPaid = true,
                commitLabelAndShowSuccess = true,
            )
        }
        if (error is CancellationException) {
            return BroadcastCompletionOutcome(
                recordRecentlyPaid = false,
                commitLabelAndShowSuccess = false,
            )
        }
        val record = isAlreadyKnownBroadcastError(error) || isPossiblyAcceptedTimeout(error)
        return BroadcastCompletionOutcome(
            recordRecentlyPaid = record,
            commitLabelAndShowSuccess = false,
        )
    }

    /**
     * Applies the recently-paid list update the Broadcast screen uses
     * after [error] finishes the pushtx job. The only production door
     * that fills the list.
     */
    fun onFinished(error: Throwable?, outputScripts: Collection<ByteArray>): BroadcastCompletionOutcome {
        val outcome = outcomeFor(error)
        if (outcome.recordRecentlyPaid) {
            RecentlyPaidOwnAddresses.recordBroadcast(outputScripts)
        }
        return outcome
    }
}

internal fun isAlreadyKnownBroadcastError(error: Throwable): Boolean {
    var t: Throwable? = error
    val seen = HashSet<Throwable>()
    while (t != null && seen.add(t)) {
        if (t is ApiService.TransactionAlreadyKnown) return true
        if (isAlreadyKnownBroadcastMessage(t.message)) return true
        t = t.cause
    }
    return false
}

/**
 * A connect or read timeout can mean the node accepted the
 * transaction and the reply never arrived. Over-skip is safe.
 * A generic I/O failure (connection refused, unknown host) is not
 * treated as a possible accept.
 */
internal fun isPossiblyAcceptedTimeout(error: Throwable): Boolean {
    var t: Throwable? = error
    val seen = HashSet<Throwable>()
    while (t != null && seen.add(t)) {
        if (t is SocketTimeoutException) return true
        if (t is InterruptedIOException) {
            val msg = t.message
            if (msg != null && msg.contains("timeout", ignoreCase = true)) return true
        }
        t = t.cause
    }
    return false
}
