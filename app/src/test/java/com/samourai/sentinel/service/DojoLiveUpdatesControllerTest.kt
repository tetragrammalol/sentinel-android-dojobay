package com.samourai.sentinel.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** #917: catch-up after reconnect, polling fallback, and the delayed-updates state. */
@OptIn(ExperimentalCoroutinesApi::class)
class DojoLiveUpdatesControllerTest {

    private var refreshes = 0
    private var syncBusy = false
    private var cause = LiveUpdatesCause.DOJO

    private fun kotlinx.coroutines.test.TestScope.controller(
        refresh: (suspend () -> Unit)? = null,
    ) = DojoLiveUpdatesController(
        scope = backgroundScope,
        refreshWatched = {
            refreshes++
            refresh?.invoke()
        },
        syncRoundInFlight = { syncBusy },
        causeNow = { cause },
        random = Random(1),
    )

    @Test
    fun `a reconnect triggers exactly one catch-up`() = runTest {
        val c = controller()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)

        c.onSocketDisconnected()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(2, refreshes)
    }

    @Test
    fun `a burst of reconnects is coalesced into one catch-up`() = runTest {
        val c = controller()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)

        repeat(4) {
            c.onSocketDisconnected()
            c.onSocketOpened()
            advanceTimeBy(300)
        }
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(2, refreshes)
    }

    @Test
    fun `the first connect is skipped while the initial sync runs`() = runTest {
        syncBusy = true
        val c = controller()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(0, refreshes)

        syncBusy = false
        c.onSocketDisconnected()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)
    }

    /** Poll delay with Random(1) is at least the minimum; step one poll at a time. */
    private val onePoll = LIVE_UPDATES_POLL_MIN_MS

    @Test
    fun `failed reconnects switch to polling and a stable socket stops it`() = runTest {
        val c = controller()
        c.onForegroundChanged(true)
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        val base = refreshes

        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onReconnectAttemptFailed()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onReconnectAttemptFailed()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)

        advanceTimeBy(LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        val afterPolls = refreshes
        assertTrue("polling refreshes", afterPolls > base)
        advanceTimeBy(LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertTrue(refreshes > afterPolls)

        // Reconnect: polling stops while connected, state stays degraded until stable.
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        val afterCatchUp = refreshes
        advanceTimeBy(LIVE_UPDATES_STABLE_MS)
        runCurrent()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        advanceTimeBy(3 * LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertEquals(afterCatchUp, refreshes)
        assertTrue(afterCatchUp >= base)
    }

    @Test
    fun `a socket that drops again before it is stable keeps polling`() = runTest {
        val c = controller()
        c.onForegroundChanged(true)
        c.onSocketOpened()
        c.onSocketDisconnected()
        c.onReconnectAttemptFailed()
        c.onReconnectAttemptFailed()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_STABLE_MS / 2)
        c.onSocketDisconnected()
        advanceTimeBy(LIVE_UPDATES_STABLE_MS)
        runCurrent()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
    }

    @Test
    fun `polling runs only in the foreground`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        c.onReconnectAttemptFailed()
        c.onReconnectAttemptFailed()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        val base = refreshes
        advanceTimeBy(3 * LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertEquals(base, refreshes)

        c.onForegroundChanged(true)
        advanceTimeBy(LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertTrue(refreshes > base)

        c.onForegroundChanged(false)
        val beforeBackground = refreshes
        advanceTimeBy(3 * LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertEquals(beforeBackground, refreshes)
    }

    @Test
    fun `a refresh waits while a manual sync round is in flight`() = runTest {
        val c = controller()
        c.onSocketOpened()
        syncBusy = true
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 5_000)
        runCurrent()
        assertEquals(0, refreshes)
        syncBusy = false
        advanceTimeBy(LIVE_UPDATES_BUSY_RECHECK_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)
    }

    @Test
    fun `refresh cycles never overlap`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var concurrent = 0
        var maxConcurrent = 0
        val c = controller(refresh = {
            concurrent++
            maxConcurrent = maxOf(maxConcurrent, concurrent)
            gate.await()
            concurrent--
        })
        c.onForegroundChanged(true)
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)

        // Degrade and let polling ticks fire while the catch-up is still running.
        c.onSocketDisconnected()
        c.onReconnectAttemptFailed()
        c.onReconnectAttemptFailed()
        advanceTimeBy(3 * LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertEquals(1, refreshes)
        assertEquals(1, maxConcurrent)
        gate.complete(Unit)
        runCurrent()
        assertTrue(refreshes >= 2)
        assertEquals(1, maxConcurrent)
    }

    @Test
    fun `the state names Tor or the Dojo and clears on recovery`() = runTest {
        val c = controller()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        assertNull(c.state.value.cause)

        cause = LiveUpdatesCause.TOR
        c.onSocketOpened()
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.TOR), c.state.value)

        cause = LiveUpdatesCause.DOJO
        c.refreshCause()
        assertEquals(LiveUpdatesCause.DOJO, c.state.value.cause)

        c.onReconnectAttemptFailed()
        c.onReconnectAttemptFailed()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)

        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_STABLE_MS + 1)
        runCurrent()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        assertNull(c.state.value.cause)
    }

    @Test
    fun `failed attempts before the first open do not degrade a cold start`() = runTest {
        val c = controller()
        repeat(5) { c.onReconnectAttemptFailed() }
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
    }
}
