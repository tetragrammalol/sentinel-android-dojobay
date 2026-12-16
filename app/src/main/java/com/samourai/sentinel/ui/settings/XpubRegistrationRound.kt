package com.samourai.sentinel.ui.settings

import kotlinx.coroutines.CancellationException

/**
 * #780: one pass over a fixed list of derivation paths.
 *
 * The initial burst passes every distinct xpub and purpose. A retry
 * passes only the paths [KeyRegistrationBurst.claimRetry] returned, so
 * a path that already registered is not sent again. Both passes share
 * [KeyRegistrationBurst] and therefore its single-flight gate. The
 * caller supplies [send], which is POST /xpub on the existing Tor
 * client. This function does not touch pairing credentials.
 *
 * A pass always finishes the burst (complete / completeRetry), including
 * when [send] is cancelled. Paths not yet tried are marked failed so
 * Retry can send them. Cancellation still propagates after that.
 * [readGeneration] is read again at the end. A pairing change in
 * between drops the set instead of confirming reachability.
 */
internal suspend fun registerListedPaths(
    paths: List<DerivationPathRef>,
    retry: Boolean,
    endpointEnabled: () -> Boolean,
    send: suspend (DerivationPathRef) -> RegistrationOutcome,
    pairingGeneration: Long = 0L,
    readGeneration: () -> Long = { pairingGeneration },
) {
    val unique = paths.distinctBy { it.pubKey to it.purpose }
    var registered = 0
    var failed = 0
    var cursor = 0
    try {
        if (!retry) {
            KeyRegistrationBurst.begin(unique.size, pairingGeneration)
        }
        for (index in unique.indices) {
            val path = unique[index]
            cursor = index
            if (!endpointEnabled()) {
                for (rest in index until unique.size) {
                    KeyRegistrationBurst.noteFailed(unique[rest], RegistrationLayer.NOT_SENT, null)
                    if (!retry) failed++
                }
                cursor = unique.size
                break
            }
            KeyRegistrationBurst.onItemStarted(index + 1)
            val outcome = try {
                send(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                classifyXpubFailure(e)
            }
            if (outcome.accepted) {
                if (retry) {
                    KeyRegistrationBurst.noteRetrySuccess(path)
                } else {
                    registered++
                }
            } else {
                KeyRegistrationBurst.noteFailed(
                    path,
                    outcome.layer ?: RegistrationLayer.NOT_SENT,
                    outcome.httpCode,
                )
                if (!retry) failed++
            }
            cursor = index + 1
        }
    } finally {
        if (cursor < unique.size) {
            for (rest in cursor until unique.size) {
                KeyRegistrationBurst.noteFailed(unique[rest], RegistrationLayer.NOT_SENT, null)
                if (!retry) failed++
            }
        }
        val generationNow = readGeneration()
        if (retry) {
            KeyRegistrationBurst.completeRetry(generationNow)
        } else {
            KeyRegistrationBurst.complete(registered, failed, unique.size, generationNow)
        }
    }
}
