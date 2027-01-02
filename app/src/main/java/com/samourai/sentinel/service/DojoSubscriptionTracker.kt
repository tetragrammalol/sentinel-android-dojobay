package com.samourai.sentinel.service

import android.os.SystemClock
import kotlinx.coroutines.delay

/** Dojo rejects an identical addr string repeated within 60 seconds. */
internal const val DOJO_SUBSCRIPTION_WINDOW_MS = 60_000L
internal const val DOJO_SUBSCRIPTION_MARGIN_MS = 2_000L
internal const val DOJO_RESUBSCRIBE_AFTER_MS = DOJO_SUBSCRIPTION_WINDOW_MS + DOJO_SUBSCRIPTION_MARGIN_MS

internal open class DojoSubscriptionTiming {
    open fun nowMs(): Long = SystemClock.elapsedRealtime()
    open suspend fun waitMs(ms: Long) = delay(ms)
}

/**
 * Remembers each exact subscription string, across sockets, for each Dojo.
 * This record is kept in memory only, so restarting the process within 60 seconds
 * can resend a key once. At most that costs one 1008 close, followed by reconnect
 * backoff, while the REST catch-up refreshes the wallet.
 */
internal class DojoSubscriptionTracker(private val nowMs: () -> Long) {
    private val lastSent = HashMap<Pair<String, String>, Long>()

    @Synchronized
    fun record(server: String, address: String) {
        val now = nowMs()
        lastSent.entries.removeAll { now - it.value >= DOJO_RESUBSCRIBE_AFTER_MS }
        lastSent[Pair(server, address)] = now
    }

    @Synchronized
    fun remainingMs(server: String, address: String): Long {
        val sent = lastSent[Pair(server, address)] ?: return 0L
        return (DOJO_RESUBSCRIBE_AFTER_MS - (nowMs() - sent)).coerceAtLeast(0L)
    }
}
