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
        nowMs = { testScheduler.currentTime },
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
        assertEquals(1, refreshes)
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 59_999L)
        assertEquals(1, refreshes)
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 60_000L)
        assertEquals(2, refreshes)
        advanceTimeBy(2 * LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertEquals(2, refreshes)
    }

    @Test
    fun `a burst of reconnects is coalesced into one catch-up`() = runTest {
        val c = controller()
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS)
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
        val beforeReconnect = refreshes
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
        advanceTimeBy(LIVE_UPDATES_STABLE_MS + 1)
        runCurrent()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        val afterCatchUp = refreshes
        assertEquals(beforeReconnect + 1, afterCatchUp)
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

    private fun kotlinx.coroutines.test.TestScope.moveTo(timeMs: Long) {
        advanceTimeBy(timeMs - testScheduler.currentTime)
        runCurrent()
    }

    @Test
    fun `reconnects during a running catch-up queue exactly one more`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val c = controller(refresh = {
            if (refreshes == 1) gate.await()
        })
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        assertEquals(1, refreshes)

        repeat(2) {
            c.onSocketDisconnected()
            c.onSocketOpened()
        }
        moveTo(10_000L)
        assertEquals(1, refreshes)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, refreshes)

        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS - 1)
        assertEquals(1, refreshes)
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS)
        assertEquals(2, refreshes)
        moveTo(300_000L)
        assertEquals(2, refreshes)
    }

    @Test
    fun `a reconnect during a long catch-up refreshes again when it finishes`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val c = controller(refresh = {
            if (refreshes == 1) gate.await()
        })
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        c.onSocketDisconnected()
        c.onSocketOpened()
        moveTo(90_000L)
        assertEquals(1, refreshes)
        gate.complete(Unit)
        runCurrent()
        moveTo(90_000L + LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        assertEquals(2, refreshes)
        moveTo(300_000L)
        assertEquals(2, refreshes)
    }

    @Test
    fun `ten minutes of flapping keeps catch-ups and polls bounded`() = runTest {
        val times = mutableListOf<Long>()
        val c = controller(refresh = { times.add(testScheduler.currentTime) })
        c.onForegroundChanged(true)
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS)

        // The same flap as the report: 3 s down and 3 s up.
        repeat(100) { i ->
            c.onSocketDisconnected()
            if (i >= 2) {
                assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
            }
            moveTo(testScheduler.currentTime + 3_000L)
            c.onSocketOpened()
            moveTo(testScheduler.currentTime + 3_000L)
            if (i >= 2) {
                assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
            }
        }
        assertTrue("refreshes during flap: ${times.size}", times.size <= 11)
        assertTrue("catch-ups still run: ${times.size}", times.size >= 10)

        // The final reconnect still gets one trailing catch-up.
        val during = times.size
        moveTo(testScheduler.currentTime + LIVE_UPDATES_STABLE_MS + 1)
        assertTrue(times.size - during <= 1)
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        for (i in 1 until times.size) {
            assertTrue(
                "refresh gap ${times[i] - times[i - 1]}",
                times[i] - times[i - 1] >= 60_000L,
            )
        }
        val settled = times.size
        moveTo(testScheduler.currentTime + 300_000L)
        assertEquals(settled, times.size)
    }

    @Test
    fun `only drops inside the sliding window count toward degraded`() = runTest {
        val c = controller()
        c.onForegroundChanged(true)
        c.onSocketOpened()

        // Two drops, then a third exactly one window after the first.
        c.onSocketDisconnected()
        c.onSocketOpened()
        moveTo(60_000L)
        c.onSocketDisconnected()
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        moveTo(LIVE_UPDATES_DROP_WINDOW_MS)
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onSocketOpened()

        // Three drops now fall inside the window, all with successful reconnects.
        moveTo(LIVE_UPDATES_DROP_WINDOW_MS + 1_000L)
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
        advanceTimeBy(LIVE_UPDATES_POLL_MAX_MS)
        runCurrent()
        assertTrue(refreshes >= 2)

        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_STABLE_MS + 1)
        runCurrent()
        assertEquals(LiveUpdatesPhase.LIVE, c.state.value.phase)
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
    }

    @Test
    fun `polling is jittered and stays between 60 and 120 seconds`() = runTest {
        for (seed in 1..10) {
            val times = mutableListOf<Long>()
            val first = DojoLiveUpdatesController(
                scope = backgroundScope,
                refreshWatched = { times.add(testScheduler.currentTime) },
                syncRoundInFlight = { syncBusy },
                causeNow = { cause },
                random = Random(seed),
                nowMs = { testScheduler.currentTime },
            )
            first.onForegroundChanged(true)
            first.onSocketOpened()
            moveTo(testScheduler.currentTime + LIVE_UPDATES_CATCH_UP_COALESCE_MS)
            assertEquals(1, times.size)
            times.clear()
            first.onSocketDisconnected()
            first.onReconnectAttemptFailed()
            first.onReconnectAttemptFailed()
            val started = testScheduler.currentTime
            moveTo(started + 1_200_000L)
            first.stop()

            assertTrue("several polls: ${times.size}", times.size >= 10)
            val gaps = times.mapIndexed { i, time -> time - (if (i == 0) started else times[i - 1]) }
            for (gap in gaps) {
                assertTrue("poll gap $gap", gap >= 60_000L && gap <= 120_000L)
            }
            assertTrue("jitter varies the gaps: $gaps", gaps.distinct().size > 1)
        }
    }

    @Test
    fun `a repeated disconnect report is not counted again`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        repeat(3) { c.onSocketDisconnected() }
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onReconnectAttemptFailed()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onSocketOpened()

        // Two drops so far. Repeated reports must not make it three.
        c.onSocketDisconnected()
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, c.state.value.phase)
        c.onSocketOpened()

        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.DEGRADED_POLLING, c.state.value.phase)
    }

    @Test
    fun `stopping cancels a pending catch-up`() = runTest {
        val c = controller()
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        c.onSocketDisconnected()
        c.onSocketOpened()
        c.stop()
        moveTo(300_000L)
        assertEquals(1, refreshes)
    }
}
