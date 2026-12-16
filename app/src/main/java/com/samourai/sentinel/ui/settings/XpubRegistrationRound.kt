package com.samourai.sentinel.ui.settings

import kotlinx.coroutines.CancellationException

/**
 * #780: one pass over a fixed list of derivation paths.
 *
 * The initial burst passes every path. A retry passes only the paths
 * [KeyRegistrationBurst.claimRetry] returned, so a path that already
 * registered is not sent again. Both passes share [KeyRegistrationBurst]
 * and therefore its single-flight gate. The caller supplies [send],
 * which is POST /xpub on the existing Tor client. This function does
 * not touch pairing credentials.
 *
 * A pass always finishes the burst (complete / completeRetry), including
 * when [send] is cancelled. Cancellation still propagates after that.
 */
internal suspend fun registerListedPaths(
    paths: List<DerivationPathRef>,
    retry: Boolean,
    endpointEnabled: () -> Boolean,
    send: suspend (DerivationPathRef) -> RegistrationOutcome,
) {
    var registered = 0
    var failed = 0
    try {
        if (!retry) {
            KeyRegistrationBurst.begin(paths.size)
        }
        paths.forEachIndexed { index, path ->
            if (!endpointEnabled()) {
                KeyRegistrationBurst.noteFailed(path, RegistrationLayer.NOT_SENT, null)
                if (!retry) failed++
                return@forEachIndexed
            }
            KeyRegistrationBurst.onItemStarted(index + 1)
            val outcome = try {
                send(path)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                classifyXpubFailure(t)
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
        }
    } finally {
        if (retry) {
            KeyRegistrationBurst.completeRetry()
        } else {
            KeyRegistrationBurst.complete(registered, failed, paths.size)
        }
    }
}
