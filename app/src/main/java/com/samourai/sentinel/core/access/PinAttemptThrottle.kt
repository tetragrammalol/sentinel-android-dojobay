package com.samourai.sentinel.core.access

import com.samourai.sentinel.ui.utils.PrefsUtil

/**
 * #791: storage for the wrong-PIN attempt counter.
 *
 * One string value, so the count and the lockout deadline are written
 * together and cannot disagree after a force-stop. Production uses
 * [PrefsPinAttemptStore] (durable, device-local); tests use
 * [MemoryPinAttemptStore].
 */
interface PinAttemptStore {
    var pinAttemptState: String
}

class PrefsPinAttemptStore(private val prefs: PrefsUtil) : PinAttemptStore {
    override var pinAttemptState: String
        get() = prefs.pinAttemptState ?: ""
        set(value) {
            prefs.pinAttemptState = value
        }
}

class MemoryPinAttemptStore(initial: String = "") : PinAttemptStore {
    override var pinAttemptState: String = initial
}

/**
 * #791: counts wrong PINs and imposes a growing wait.
 *
 * The first [FREE_ATTEMPTS] wrong PINs are free. From the next one the
 * wait is 5, 10, 20, 40, 80, 160 seconds, then [MAX_DELAY_MS]. The wait
 * is stored as an absolute wall-clock deadline, so force-stop, process
 * death and restart keep it. Moving the device clock forward shortens the
 * wait; moving it back lengthens it, and the counter is never reset by
 * the clock.
 *
 * [now] is injectable for tests. Production uses wall-clock time.
 */
class PinAttemptThrottle(
    private val store: PinAttemptStore,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    /** Remaining wait in milliseconds, 0 when an attempt may run now. */
    fun remainingLockoutMs(): Long {
        val until = lockedUntil()
        if (until <= 0L) return 0L
        val left = until - now()
        if (left <= 0L) return 0L
        return minOf(left, MAX_DELAY_MS)
    }

    fun isLocked(): Boolean = remainingLockoutMs() > 0L

    /**
     * Records one wrong PIN and returns the wait that now applies, 0 when
     * the attempt was still free. Does not run while already locked: the
     * vault refuses a locked attempt before calling this.
     */
    fun recordFailure(): Long {
        val attempts = attempts() + 1
        val delay = delayAfter(attempts)
        val until = if (delay > 0L) now() + delay else 0L
        store.pinAttemptState = "$attempts:$until"
        return delay
    }

    /** A correct PIN (or a new PIN) clears both the count and the wait. */
    fun reset() {
        if (store.pinAttemptState != CLEAR) {
            store.pinAttemptState = CLEAR
        }
    }

    private fun attempts(): Int {
        val raw = store.pinAttemptState
        val sep = raw.indexOf(':')
        if (sep <= 0) return 0
        return raw.substring(0, sep).toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    private fun lockedUntil(): Long {
        val raw = store.pinAttemptState
        val sep = raw.indexOf(':')
        if (sep <= 0) return 0L
        return raw.substring(sep + 1).toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    companion object {
        const val FREE_ATTEMPTS = 3
        const val MAX_DELAY_MS = 300_000L
        private const val CLEAR = "0:0"
        private val DELAYS_MS = longArrayOf(
            5_000L,
            10_000L,
            20_000L,
            40_000L,
            80_000L,
            160_000L,
            MAX_DELAY_MS,
        )

        /** Wait after [attempts] wrong PINs, in milliseconds. */
        fun delayAfter(attempts: Int): Long {
            if (attempts <= FREE_ATTEMPTS) return 0L
            val index = attempts - FREE_ATTEMPTS - 1
            return DELAYS_MS[minOf(index, DELAYS_MS.size - 1)]
        }
    }
}

/**
 * #791: the user-facing wait copy. Same words as `R.string.pin_throttled`;
 * the vault has no Context, so it builds the sentence here.
 */
internal fun pinThrottledMessage(seconds: Long): String =
    "Too many wrong attempts. Try again in $seconds s."
