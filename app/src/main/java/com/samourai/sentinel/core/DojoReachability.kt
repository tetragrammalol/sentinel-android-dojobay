package com.samourai.sentinel.core

import com.samourai.sentinel.tor.TorLiveness
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Last contact with the paired Dojo, for the whole process.
 *
 * Written from the Dojo call path. Any HTTP response means the host
 * answered: a 2xx without an error envelope is [DojoContact.Reachable],
 * and a non-2xx, an error envelope, or an auth failure is
 * [DojoContact.DojoError]. An [IOException] (including SOCKS "TTL
 * expired" and a timeout) is [DojoContact.Unreachable]. Pairing
 * changes and Tor stopping reset this to [DojoContact.Unknown].
 *
 * #779: a finished registration burst that registered at least one
 * path also confirms reachability ([confirmReachable]). That replaces
 * a mid-burst [DojoContact.DojoError] or [DojoContact.Unreachable],
 * and [generation] drops late failures from calls that started before
 * the confirmation, so a racy in-flight probe cannot put the stale
 * error back.
 *
 * The transport label is a short kind. The exception message is not
 * stored: it can carry the request, and the request can carry the onion.
 */
internal sealed class DojoContact {
    data object Unknown : DojoContact()
    data class Reachable(val atMillis: Long) : DojoContact()
    data class DojoError(val atMillis: Long, val code: Int?, val kind: String) : DojoContact()
    data class Unreachable(val atMillis: Long, val transport: String) : DojoContact()
}

internal object DojoReachability {
    @Volatile
    var current: DojoContact = DojoContact.Unknown
        private set

    private val listeners = CopyOnWriteArrayList<(DojoContact) -> Unit>()

    fun subscribe(listener: (DojoContact) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun unsubscribe(listener: (DojoContact) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Bumped by [reset] and [confirmReachable]. A failure from a call
     * that captured an older value is dropped, the same way
     * [startedEpoch] drops a failure from before a Tor liveness check.
     */
    @Volatile
    var generation: Int = 0
        private set

    fun reset() {
        generation++
        publish(DojoContact.Unknown)
    }

    /**
     * #779: a registration burst that registered at least one path is
     * itself a successful contact. Replaces a mid-burst error and
     * bumps [generation] so a late failure from a call that started
     * during the burst cannot overwrite it. Pairing can kick a Home
     * /wallet sync in parallel with the burst; those replies may
     * arrive after the burst has already finished.
     */
    fun confirmReachable(now: Long = System.currentTimeMillis()) {
        generation++
        publish(DojoContact.Reachable(now))
    }

    /**
     * [startedEpoch] is [TorLiveness.gate]'s epoch when the call began. A
     * success is always recorded: the Dojo answered. A failure from a call
     * that began before a liveness check or a Tor restart (#648) is dropped,
     * so a probe that raced a dead SOCKS port cannot paint red over state
     * that is about to be re-verified. [startedGeneration] is [generation]
     * at send time: a failure from before [confirmReachable] or [reset]
     * is dropped the same way. Null skips either check (callers that
     * cannot capture the value, such as tests).
     */
    fun recordHttp(
        code: Int,
        errorEnvelope: Boolean,
        now: Long = System.currentTimeMillis(),
        startedEpoch: Int? = null,
        startedGeneration: Int? = null,
    ) {
        val authFailure = code == 401 || code == 403
        val contact = if (code in 200..299 && !errorEnvelope && !authFailure) {
            DojoContact.Reachable(now)
        } else {
            if (dropStaleFailure(startedEpoch, startedGeneration)) return
            val kind = when {
                authFailure -> "auth"
                errorEnvelope -> "envelope"
                else -> "http"
            }
            DojoContact.DojoError(now, code, kind)
        }
        publish(contact)
    }

    fun recordTransport(
        error: IOException,
        now: Long = System.currentTimeMillis(),
        startedEpoch: Int? = null,
        startedGeneration: Int? = null,
    ) {
        if (isCanceledTransport(error)) return
        if (dropStaleFailure(startedEpoch, startedGeneration)) return
        publish(DojoContact.Unreachable(now, transportKind(error)))
    }

    private fun dropStaleFailure(startedEpoch: Int?, startedGeneration: Int?): Boolean {
        if (startedEpoch != null && !TorLiveness.gate.acceptsFailure(startedEpoch)) return true
        if (startedGeneration != null && startedGeneration < generation) return true
        return false
    }

    private fun publish(next: DojoContact) {
        current = next
        listeners.forEach { listener -> listener(next) }
    }
}

/**
 * True when the first bytes of a Dojo body are an error envelope.
 * Only the head is inspected, so a later field cannot flip a real wallet.
 */
internal fun dojoErrorEnvelope(bodyPrefix: String): Boolean {
    val head = bodyPrefix.trimStart().take(80)
    if (!head.startsWith("{")) return false
    return head.contains("\"status\":\"error\"") || head.contains("\"status\": \"error\"")
}

internal fun transportKind(error: IOException): String = when {
    error is SocketTimeoutException -> "timeout"
    error is SocketException && isSocksFailure(error) -> "socks"
    else -> "io"
}

internal fun isCanceledTransport(error: IOException): Boolean =
    error.message == "Canceled"

private fun isSocksFailure(error: SocketException): Boolean {
    val message = error.message ?: return false
    return message.contains("SOCKS") || message.contains("TTL expired")
}
