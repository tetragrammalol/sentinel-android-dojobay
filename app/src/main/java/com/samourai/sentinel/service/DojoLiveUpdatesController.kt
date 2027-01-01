package com.samourai.sentinel.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/** #917: consecutive failed reconnects before polling takes over. */
internal const val LIVE_UPDATES_FAILURES_BEFORE_POLLING = 3

/** #917: reconnects closer together than this share one catch-up refresh. */
internal const val LIVE_UPDATES_CATCH_UP_COALESCE_MS = 2_000L

/** #917: minimum time between the starts of two catch-up refreshes. */
internal const val LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS = 60_000L

/** #917: this many drops within the window degrade the socket, even if it reconnects. */
internal const val LIVE_UPDATES_DROPS_BEFORE_POLLING = 3
internal const val LIVE_UPDATES_DROP_WINDOW_MS = 5 * 60_000L

/** #917: how long a reconnected socket must stay up before polling stops. */
internal const val LIVE_UPDATES_STABLE_MS = 60_000L

/** #917: polling interval bounds while the socket keeps failing, in the foreground. */
internal const val LIVE_UPDATES_POLL_MIN_MS = 60_000L
internal const val LIVE_UPDATES_POLL_MAX_MS = 120_000L

/** #917: how often a waiting refresh looks again at a sync round in flight. */
internal const val LIVE_UPDATES_BUSY_RECHECK_MS = 1_000L

internal enum class LiveUpdatesPhase {
    /** The socket is connected, or has not dropped yet. */
    LIVE,

    /** The socket dropped and is reconnecting, below the polling threshold. */
    RECONNECTING,

    /** Reconnects keep failing. Polling refreshes while the app is in the foreground. */
    DEGRADED_POLLING,
}

/** #917: which side the delayed live updates point at. */
internal enum class LiveUpdatesCause { TOR, DOJO }

internal data class LiveUpdatesState(
    val phase: LiveUpdatesPhase = LiveUpdatesPhase.LIVE,
    /** Set while live updates are delayed, null while [LiveUpdatesPhase.LIVE]. */
    val cause: LiveUpdatesCause? = null,
)

/**
 * #917: keeps the wallet current when the Dojo websocket drops.
 *
 * The websocket speeds updates up but is never what the wallet depends on:
 * - after every reconnect that re-subscribed, one catch-up refresh of the
 *   watched collections runs through the normal refresh path. Reconnects
 *   before that refresh starts share it. A reconnect after it has started
 *   queues exactly one trailing catch-up. Catch-ups start at least
 *   [LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS] apart. The first connect is
 *   skipped while the initial sync round is running;
 * - [LIVE_UPDATES_DROPS_BEFORE_POLLING] drops within
 *   [LIVE_UPDATES_DROP_WINDOW_MS] also start polling;
 * - after [LIVE_UPDATES_FAILURES_BEFORE_POLLING] failed reconnects in a row,
 *   the watched collections refresh every 60 to 120 seconds, with jitter,
 *   while the app is in the foreground. Polling stops once the socket has
 *   stayed connected for [LIVE_UPDATES_STABLE_MS];
 * - [state] tells screens whether live updates are live, reconnecting or
 *   degraded, and whether Tor or the Dojo is the cause.
 *
 * Every refresh goes through one mutex, one cycle at a time, and waits
 * while a sync round (startup, pull to refresh, Retry) is in flight, so it
 * never overlaps a manual refresh.
 *
 * Pure of Android types apart from the injected lambdas, so tests drive it
 * with virtual time.
 */
internal class DojoLiveUpdatesController(
    private val scope: CoroutineScope,
    private val refreshWatched: suspend () -> Unit,
    private val syncRoundInFlight: () -> Boolean,
    private val causeNow: () -> LiveUpdatesCause,
    private val coalesceMs: Long = LIVE_UPDATES_CATCH_UP_COALESCE_MS,
    private val failuresBeforePolling: Int = LIVE_UPDATES_FAILURES_BEFORE_POLLING,
    private val stableMs: Long = LIVE_UPDATES_STABLE_MS,
    private val pollMinMs: Long = LIVE_UPDATES_POLL_MIN_MS,
    private val pollMaxMs: Long = LIVE_UPDATES_POLL_MAX_MS,
    private val random: Random = Random.Default,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val refreshMutex = Mutex()

    private val mutableState = MutableStateFlow(LiveUpdatesState())
    val state: StateFlow<LiveUpdatesState> = mutableState.asStateFlow()

    private var everOpened = false
    private var connected = false
    // The transport is open, but wallet subscriptions are waiting for Dojo's
    // duplicate window. Live updates remain delayed until those are sent.
    private var subscriptionsDeferred = false
    private var failures = 0
    private var foreground = false
    private var degraded = false

    private val recentDrops = ArrayDeque<Long>()
    private var lastCatchUpAtMs: Long? = null
    // Set under [lock] and cleared under it when the job decides to end,
    // so a reconnect cannot land between that decision and the job ending.
    private var catchUpActive = false
    private var catchUpStarted = false
    private var catchUpPending = false
    private var catchUpGeneration = 0L

    private var catchUpJob: Job? = null
    private var stableJob: Job? = null
    private var pollJob: Job? = null

    /** The socket opened. [deferred] means wallet subscriptions follow later. */
    fun onSocketOpened(deferred: Boolean = false) {
        synchronized(lock) {
            val first = !everOpened
            everOpened = true
            subscriptionsDeferred = deferred
            connected = !deferred
            if (deferred) {
                stableJob?.cancel()
                stableJob = null
                publishLocked()
                updatePollingLocked()
            } else if (degraded) {
                // Stay degraded until the socket has stayed up.
                stableJob?.cancel()
                stableJob = scope.launch {
                    delay(stableMs)
                    onStable()
                }
                publishLocked()
            } else {
                failures = 0
                publishLocked()
            }
            updatePollingLocked()
            if (first && syncRoundInFlight()) return
            scheduleCatchUpLocked()
        }
    }

    /** The socket closed, failed, or was torn down after having been in use. */
    fun onSocketDisconnected(openedSocket: Boolean = false) {
        synchronized(lock) {
            if (!connected && !subscriptionsDeferred && !openedSocket) {
                // Already down, or never opened: a repeated report is not a new failure.
                return
            }
            // The server can close a socket while it is still subscribing,
            // before onSocketOpened reported it. That is still a drop.
            everOpened = true
            connected = false
            subscriptionsDeferred = false
            stableJob?.cancel()
            stableJob = null
            failures++
            val now = nowMs()
            while (recentDrops.isNotEmpty() && now - recentDrops.first() >= LIVE_UPDATES_DROP_WINDOW_MS) {
                recentDrops.removeFirst()
            }
            recentDrops.addLast(now)
            if (recentDrops.size > LIVE_UPDATES_DROPS_BEFORE_POLLING) recentDrops.removeFirst()
            if (failures >= failuresBeforePolling ||
                recentDrops.size >= LIVE_UPDATES_DROPS_BEFORE_POLLING
            ) {
                degraded = true
            }
            publishLocked()
            updatePollingLocked()
        }
    }

    /**
     * A reconnect attempt failed before a socket existed (for example the
     * Tor gate deferred it). Counts toward polling only once the socket
     * has been in use, so a cold start waiting for Tor is not degraded.
     */
    fun onReconnectAttemptFailed() {
        synchronized(lock) {
            if (!everOpened || connected || subscriptionsDeferred) return
            failures++
            if (failures >= failuresBeforePolling) degraded = true
            publishLocked()
            updatePollingLocked()
        }
    }

    fun onForegroundChanged(isForeground: Boolean) {
        synchronized(lock) {
            foreground = isForeground
            updatePollingLocked()
        }
    }

    /** Re-reads the cause, for example after Tor changes state. */
    fun refreshCause() {
        synchronized(lock) { publishLocked() }
    }

    fun stop() {
        synchronized(lock) {
            catchUpGeneration++
            catchUpActive = false
            catchUpStarted = false
            catchUpPending = false
            catchUpJob?.cancel()
            stableJob?.cancel()
            pollJob?.cancel()
            catchUpJob = null
            stableJob = null
            pollJob = null
        }
    }

    private fun onStable() {
        synchronized(lock) {
            if (!connected || !degraded) return
            degraded = false
            failures = 0
            recentDrops.clear()
            stableJob = null
            publishLocked()
            updatePollingLocked()
        }
    }

    private fun scheduleCatchUpLocked() {
        if (catchUpActive) {
            // A refresh that has not started yet will read the Dojo after
            // this reconnect. One already running may have read it before.
            if (catchUpStarted) catchUpPending = true
            return
        }
        catchUpActive = true
        catchUpStarted = false
        catchUpPending = false
        val generation = ++catchUpGeneration
        catchUpJob = scope.launch {
            var ended = false
            try {
                while (true) {
                    delay(coalesceMs)
                    while (true) {
                        val remaining = synchronized(lock) {
                            val last = lastCatchUpAtMs
                            if (last == null) {
                                0L
                            } else {
                                LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS - (nowMs() - last)
                            }
                        }
                        if (remaining <= 0L) break
                        delay(remaining)
                    }
                    refreshOneCycle {
                        synchronized(lock) {
                            catchUpStarted = true
                            lastCatchUpAtMs = nowMs()
                        }
                    }
                    val again = synchronized(lock) {
                        if (generation == catchUpGeneration && catchUpPending) {
                            catchUpPending = false
                            catchUpStarted = false
                            true
                        } else {
                            ended = true
                            if (generation == catchUpGeneration) {
                                catchUpActive = false
                                catchUpJob = null
                            }
                            false
                        }
                    }
                    if (!again) break
                }
            } finally {
                synchronized(lock) {
                    if (!ended && generation == catchUpGeneration) {
                        catchUpActive = false
                        catchUpStarted = false
                        catchUpPending = false
                        catchUpJob = null
                    }
                }
            }
        }
    }

    private fun updatePollingLocked() {
        val shouldPoll = degraded && !connected && foreground
        if (shouldPoll) {
            if (pollJob?.isActive == true) return
            pollJob = scope.launch {
                while (true) {
                    delay(nextPollDelayMs())
                    refreshOneCycle()
                }
            }
        } else {
            pollJob?.cancel()
            pollJob = null
        }
    }

    private fun nextPollDelayMs(): Long =
        pollMinMs + (random.nextDouble() * (pollMaxMs - pollMinMs)).toLong()

    /** One refresh cycle: never concurrent with another, never over a sync round. */
    private suspend fun refreshOneCycle(onStart: (() -> Unit)? = null) {
        refreshMutex.withLock {
            while (syncRoundInFlight()) {
                delay(LIVE_UPDATES_BUSY_RECHECK_MS)
            }
            onStart?.invoke()
            refreshWatched()
        }
    }

    private fun publishLocked() {
        val phase = when {
            degraded -> LiveUpdatesPhase.DEGRADED_POLLING
            !connected && everOpened -> LiveUpdatesPhase.RECONNECTING
            else -> LiveUpdatesPhase.LIVE
        }
        mutableState.value = LiveUpdatesState(
            phase = phase,
            cause = if (phase == LiveUpdatesPhase.LIVE) null else causeNow(),
        )
    }
}
