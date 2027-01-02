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

/** #917: reconnects closer together than this share one catch-up refresh. */
internal const val LIVE_UPDATES_CATCH_UP_COALESCE_MS = 2_000L

/** #917: minimum time between the starts of two catch-up refreshes. */
internal const val LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS = 60_000L

/** This many real drops within the window keep the unavailable time across brief recoveries. */
internal const val LIVE_UPDATES_DROPS_BEFORE_POLLING = 3
internal const val LIVE_UPDATES_DROP_WINDOW_MS = 5 * 60_000L

/** How long a resubscribed socket must stay up before a flapping history is forgotten. */
internal const val LIVE_UPDATES_STABLE_MS = 60_000L

/** Polling interval bounds while live updates are unavailable, in the foreground. */
internal const val LIVE_UPDATES_POLL_INTERVAL_MS = 60_000L
internal const val LIVE_UPDATES_POLL_MAX_MS = 120_000L

/** How often a waiting refresh looks again at a sync round in flight. */
internal const val LIVE_UPDATES_BUSY_RECHECK_MS = 1_000L

/** After a cold start, live updates may be unavailable this long before the Home note appears. */
internal const val LIVE_UPDATES_STARTUP_GRACE_MS = 3 * 60_000L

/** After live updates were established, they may be unavailable this long before the Home note appears. */
internal const val LIVE_UPDATES_INTERRUPTION_GRACE_MS = 2 * 60_000L

/**
 * A planned wait for Dojo's duplicate-subscription window is not counted
 * toward the grace period, up to this long per outage.
 */
internal const val LIVE_UPDATES_PLANNED_WAIT_MAX_MS = 65_000L

/**
 * The one live-updates state shown on Home and on the Network page.
 */
internal enum class LiveUpdatesPhase {
    /** Live updates have not been established yet since the process started. */
    CONNECTING,

    /** The socket is open and the wallet subscriptions are sent. */
    LIVE,

    /** Live updates are interrupted and Sentinel is reconnecting or resubscribing. */
    RECONNECTING,

    /** Live updates have been unavailable past the grace period, and Tor is not connected. */
    WAITING_FOR_TOR,

    /** Live updates have been unavailable past the grace period. Balances are checked every 1 to 2 minutes. */
    CHECKING,

    /** No Dojo is paired. */
    OFF,
}

/** Which side the unavailable live updates point at. */
internal enum class LiveUpdatesCause { TOR, DOJO }

internal data class LiveUpdatesState(
    val phase: LiveUpdatesPhase = LiveUpdatesPhase.CONNECTING,
    /** Set unless live updates are [LiveUpdatesPhase.LIVE] or [LiveUpdatesPhase.OFF]. */
    val cause: LiveUpdatesCause? = null,
    /** The latest balance check while live updates were unavailable failed. */
    val lastCheckFailed: Boolean = false,
    /** Dojo rejected the sign-in for live updates and renewing it failed. */
    val authFailed: Boolean = false,
) {
    /** True for the states that show the Home note. */
    val showsHomeNote: Boolean
        get() = phase == LiveUpdatesPhase.CHECKING || phase == LiveUpdatesPhase.WAITING_FOR_TOR
}

/**
 * Why a socket that had opened ended. Only [SERVER_CLOSED] and
 * [TRANSPORT_FAILED] are real drops. The others are Sentinel's own doing
 * or are resolved by renewing the sign-in, and are not counted.
 */
internal enum class SocketEndReason {
    /** Dojo closed the socket (onClosing or onClosed). */
    SERVER_CLOSED,

    /** The transport failed after the wallet subscriptions were sent. */
    TRANSPORT_FAILED,

    /** The transport failed before the wallet subscriptions were sent. */
    TRANSPORT_FAILED_BEFORE_SUBSCRIBE,

    /** Sentinel cancelled the socket itself: Tor ready, reset, stop, dispose. */
    LOCAL_RESET,

    /** Dojo rejected the sign-in. Counted only if renewing it fails. */
    AUTH_REJECTED,
}

/**
 * Keeps the wallet current when the Dojo websocket drops, and publishes
 * the one live-updates state that Home and the Network page show.
 *
 * The websocket speeds updates up but is never what the wallet depends on:
 * - after every reconnect that re-subscribed, one catch-up refresh of the
 *   watched collections runs through the normal refresh path. Reconnects
 *   before that refresh starts share it. A reconnect after it has started
 *   queues exactly one trailing catch-up. Catch-ups start at least
 *   [LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS] apart. The first connect is
 *   skipped while the initial sync round is running;
 * - while live updates are unavailable in the foreground, the watched
 *   collections are checked every 60 to 120 seconds, with jitter. Checks
 *   stop as soon as the wallet subscriptions are sent again;
 * - only real drops are counted: a close from Dojo, or a transport failure
 *   after the wallet subscriptions were sent. Sentinel's own resets,
 *   reconnect attempts that fail before a socket opens, and a rejected
 *   sign-in that is renewed are not counted. After an interruption,
 *   unavailable time is kept across brief recoveries until the socket has
 *   stayed subscribed for [LIVE_UPDATES_STABLE_MS];
 * - [state] is the shared display state. It shows the Home note only when
 *   live updates have been unavailable for [LIVE_UPDATES_STARTUP_GRACE_MS]
 *   after a cold start, or [LIVE_UPDATES_INTERRUPTION_GRACE_MS] after a
 *   later interruption, counted in foreground time. It returns to
 *   [LiveUpdatesPhase.LIVE] as soon as the wallet subscriptions are sent.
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
    private val refreshWatched: suspend () -> Boolean,
    private val syncRoundInFlight: () -> Boolean,
    private val causeNow: () -> LiveUpdatesCause,
    private val dojoEnabled: () -> Boolean = { true },
    private val coalesceMs: Long = LIVE_UPDATES_CATCH_UP_COALESCE_MS,
    private val stableMs: Long = LIVE_UPDATES_STABLE_MS,
    private val pollIntervalMs: Long = LIVE_UPDATES_POLL_INTERVAL_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val pollMaxMs: Long = LIVE_UPDATES_POLL_MAX_MS,
    private val random: Random = Random.Default,
) {
    private val lock = Any()
    private val refreshMutex = Mutex()

    private val mutableState = MutableStateFlow(LiveUpdatesState())
    val state: StateFlow<LiveUpdatesState> = mutableState.asStateFlow()

    private var everOpened = false
    /** Wallet subscriptions have been sent at least once in this process. */
    private var everSubscribed = false
    /** The socket is open and the wallet subscriptions are sent. */
    private var connected = false
    // The transport is open, but wallet subscriptions are waiting for Dojo's
    // duplicate window.
    private var subscriptionsDeferred = false
    // Assumed until the process lifecycle reports otherwise, so a controller
    // created after the app came to the foreground still counts startup time.
    private var foreground = true
    /** Set when Dojo rejected the sign-in, until a later socket subscribes. */
    private var authRejected = false
    /** Renewing the rejected sign-in failed. */
    private var authFailed = false
    private var lastCheckFailed = false

    private val recentDrops = ArrayDeque<Long>()
    /**
     * The socket was subscribed and then interrupted, and has not stayed
     * subscribed for [stableMs] since. Unavailable time is kept across brief
     * recoveries until then.
     */
    private var interrupted = false

    // Foreground time without live updates in the current outage, and in the
    // current planned wait. Accumulated while running, plus the running stretch.
    private var unavailableMs = 0L
    private var unavailableSinceMs: Long? = null
    private var plannedWaitMs = 0L
    private var plannedWaitSinceMs: Long? = null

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
    private var graceJob: Job? = null

    init {
        synchronized(lock) {
            updateClocksLocked()
            publishLocked()
        }
    }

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
            } else {
                onSubscribedLocked()
            }
            updateClocksLocked()
            publishLocked()
            updatePollingLocked()
            if (first && syncRoundInFlight()) return
            scheduleCatchUpLocked()
        }
    }

    /**
     * A socket that had opened ended. [reason] says why. Only a close from
     * Dojo, or a transport failure after the wallet subscriptions were
     * sent, counts as a drop.
     */
    fun onSocketEnded(reason: SocketEndReason) {
        synchronized(lock) {
            val wasUp = connected || subscriptionsDeferred
            if (!wasUp && (reason != SocketEndReason.SERVER_CLOSED || everOpened)) {
                // Already down, or never opened: a repeated report is not a new event.
                return
            }
            // The server can close a socket while it is still subscribing,
            // before onSocketOpened reported it. That is still a drop.
            everOpened = true
            val wasSubscribed = connected
            connected = false
            subscriptionsDeferred = false
            stableJob?.cancel()
            stableJob = null
            val counts = when (reason) {
                SocketEndReason.SERVER_CLOSED -> !authRejected
                SocketEndReason.TRANSPORT_FAILED -> wasSubscribed && !authRejected
                SocketEndReason.TRANSPORT_FAILED_BEFORE_SUBSCRIBE,
                SocketEndReason.LOCAL_RESET,
                SocketEndReason.AUTH_REJECTED,
                -> false
            }
            if (reason == SocketEndReason.AUTH_REJECTED) authRejected = true
            if (counts) countDropLocked()
            updateClocksLocked()
            publishLocked()
            updatePollingLocked()
        }
    }

    /** A close from Dojo ended a socket that had opened. */
    fun onSocketDisconnected() {
        onSocketEnded(SocketEndReason.SERVER_CLOSED)
    }

    /**
     * A reconnect attempt failed before a socket existed (for example the
     * Tor gate deferred it). Never counted as a drop. The grace period
     * decides when the Home note appears.
     */
    fun onReconnectAttemptFailed() {
        synchronized(lock) {
            updateClocksLocked()
            publishLocked()
            updatePollingLocked()
        }
    }

    /** Dojo rejected the sign-in for live updates on the current socket. */
    fun onAuthRejected() {
        synchronized(lock) {
            authRejected = true
            publishLocked()
        }
    }

    /** Renewing the rejected sign-in failed. Counts as one real drop. */
    fun onAuthRenewalFailed() {
        synchronized(lock) {
            if (!authRejected) return
            authRejected = false
            authFailed = true
            countDropLocked()
            publishLocked()
            updatePollingLocked()
        }
    }

    fun onForegroundChanged(isForeground: Boolean) {
        synchronized(lock) {
            foreground = isForeground
            updateClocksLocked()
            publishLocked()
            updatePollingLocked()
        }
    }

    /** The Dojo pairing was turned on or off, or changed. */
    fun onDojoChanged() {
        synchronized(lock) {
            updateClocksLocked()
            publishLocked()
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
            graceJob?.cancel()
            catchUpJob = null
            stableJob = null
            pollJob = null
            graceJob = null
        }
    }

    private fun countDropLocked() {
        val now = nowMs()
        while (recentDrops.isNotEmpty() && now - recentDrops.first() >= LIVE_UPDATES_DROP_WINDOW_MS) {
            recentDrops.removeFirst()
        }
        recentDrops.addLast(now)
        if (recentDrops.size > LIVE_UPDATES_DROPS_BEFORE_POLLING) recentDrops.removeFirst()
        if (everSubscribed) interrupted = true
    }

    /** Wallet subscriptions are sent. Live updates are back at once. */
    private fun onSubscribedLocked() {
        everSubscribed = true
        authRejected = false
        authFailed = false
        lastCheckFailed = false
        // Keep the unavailable time until the socket has stayed up.
        stableJob?.cancel()
        stableJob = null
        if (interrupted) {
            stableJob = scope.launch {
                delay(stableMs)
                onStable()
            }
        } else {
            unavailableMs = 0L
            plannedWaitMs = 0L
        }
    }

    private fun onStable() {
        synchronized(lock) {
            stableJob = null
            if (!connected) return
            interrupted = false
            recentDrops.clear()
            unavailableMs = 0L
            plannedWaitMs = 0L
            updateClocksLocked()
            publishLocked()
        }
    }

    private fun unavailableNowLocked(): Boolean =
        dojoEnabled() && !connected

    /** Starts or pauses the foreground clocks for unavailable time and planned waits. */
    private fun updateClocksLocked() {
        val now = nowMs()
        val unavailable = unavailableNowLocked()
        // A planned wait is excused only up to its bound. Past it, the wait
        // counts as unavailable time.
        var plannedSoFar = plannedWaitMs
        plannedWaitSinceMs?.let { plannedSoFar += now - it }
        val planned = unavailable && subscriptionsDeferred &&
            plannedSoFar < LIVE_UPDATES_PLANNED_WAIT_MAX_MS
        val countUnavailable = unavailable && foreground && !planned

        if (countUnavailable) {
            if (unavailableSinceMs == null) unavailableSinceMs = now
        } else if (unavailableSinceMs != null) {
            unavailableMs += now - unavailableSinceMs!!
            unavailableSinceMs = null
        }
        if (planned && foreground) {
            if (plannedWaitSinceMs == null) plannedWaitSinceMs = now
        } else if (plannedWaitSinceMs != null) {
            plannedWaitMs += now - plannedWaitSinceMs!!
            plannedWaitSinceMs = null
        }
        if (!unavailable && !interrupted) {
            unavailableMs = 0L
            plannedWaitMs = 0L
        }
        scheduleGraceLocked(now)
    }

    private fun countedUnavailableLocked(now: Long): Long {
        var total = unavailableMs
        unavailableSinceMs?.let { total += now - it }
        var planned = plannedWaitMs
        plannedWaitSinceMs?.let { planned += now - it }
        // A planned wait is excused only up to its bound.
        total += (planned - LIVE_UPDATES_PLANNED_WAIT_MAX_MS).coerceAtLeast(0L)
        return total
    }

    private fun graceMsLocked(): Long =
        if (everSubscribed) LIVE_UPDATES_INTERRUPTION_GRACE_MS else LIVE_UPDATES_STARTUP_GRACE_MS

    private fun scheduleGraceLocked(now: Long) {
        graceJob?.cancel()
        graceJob = null
        if (!unavailableNowLocked() || !foreground) return
        val remaining = graceMsLocked() - countedUnavailableLocked(now)
        val plannedRemaining = if (subscriptionsDeferred && plannedWaitSinceMs != null) {
            var planned = plannedWaitMs + (now - plannedWaitSinceMs!!)
            if (planned < LIVE_UPDATES_PLANNED_WAIT_MAX_MS) LIVE_UPDATES_PLANNED_WAIT_MAX_MS - planned else null
        } else {
            null
        }
        val wait = when {
            remaining > 0L && unavailableSinceMs != null -> remaining
            plannedRemaining != null -> plannedRemaining
            else -> return
        }
        graceJob = scope.launch {
            delay(wait)
            synchronized(lock) {
                graceJob = null
                updateClocksLocked()
                publishLocked()
                updatePollingLocked()
            }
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

    /**
     * Checks run while live updates are unavailable in the foreground: after
     * a real drop, or once the grace period has passed. They stop as soon
     * as the wallet subscriptions are sent.
     */
    private fun updatePollingLocked() {
        val unavailable = unavailableNowLocked()
        val pastGrace = unavailable && countedUnavailableLocked(nowMs()) >= graceMsLocked()
        val shouldPoll = unavailable && foreground && (interrupted || pastGrace)
        if (shouldPoll) {
            if (pollJob?.isActive == true) return
            pollJob = scope.launch {
                while (true) {
                    delay(pollIntervalMs + (random.nextDouble() * (pollMaxMs - pollIntervalMs)).toLong())
                    val ok = refreshOneCycle()
                    synchronized(lock) {
                        if (ok != null && unavailableNowLocked()) {
                            lastCheckFailed = !ok
                            publishLocked()
                        }
                    }
                }
            }
        } else {
            pollJob?.cancel()
            pollJob = null
        }
    }

    /** One refresh cycle: never concurrent with another, never over a sync round. */
    private suspend fun refreshOneCycle(onStart: (() -> Unit)? = null): Boolean? {
        var result: Boolean? = null
        refreshMutex.withLock {
            while (syncRoundInFlight()) {
                delay(LIVE_UPDATES_BUSY_RECHECK_MS)
            }
            onStart?.invoke()
            result = refreshWatched()
        }
        return result
    }

    private fun publishLocked() {
        val now = nowMs()
        val enabled = dojoEnabled()
        val pastGrace = countedUnavailableLocked(now) >= graceMsLocked()
        val cause = if (!enabled || connected) null else causeNow()
        val phase = when {
            !enabled -> LiveUpdatesPhase.OFF
            connected -> LiveUpdatesPhase.LIVE
            pastGrace && cause == LiveUpdatesCause.TOR -> LiveUpdatesPhase.WAITING_FOR_TOR
            pastGrace -> LiveUpdatesPhase.CHECKING
            !everSubscribed -> LiveUpdatesPhase.CONNECTING
            else -> LiveUpdatesPhase.RECONNECTING
        }
        mutableState.value = LiveUpdatesState(
            phase = phase,
            cause = cause,
            lastCheckFailed = phase != LiveUpdatesPhase.LIVE && phase != LiveUpdatesPhase.OFF && lastCheckFailed,
            authFailed = phase != LiveUpdatesPhase.LIVE && phase != LiveUpdatesPhase.OFF && authFailed,
        )
    }
}
