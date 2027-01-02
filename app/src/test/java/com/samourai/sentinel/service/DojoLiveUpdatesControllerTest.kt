package com.samourai.sentinel.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Catch-up after reconnect, the balance checks while live updates are unavailable, and the shared state. */
@OptIn(ExperimentalCoroutinesApi::class)
class DojoLiveUpdatesControllerTest {

    private var refreshes = 0
    private var refreshResult = true
    private var syncBusy = false
    private var cause = LiveUpdatesCause.DOJO
    private var dojoOn = true

    private class FixedRandom(private val values: List<Double>) : kotlin.random.Random() {
        private var index = 0
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextDouble(): Double = values[index++ % values.size]
    }

    private var pollRandom: kotlin.random.Random = FixedRandom(listOf(0.0))

    private fun kotlinx.coroutines.test.TestScope.controller(
        refresh: (suspend () -> Unit)? = null,
    ) = DojoLiveUpdatesController(
        scope = backgroundScope,
        refreshWatched = {
            refreshes++
            refresh?.invoke()
            refreshResult
        },
        syncRoundInFlight = { syncBusy },
        causeNow = { cause },
        dojoEnabled = { dojoOn },
        nowMs = { testScheduler.currentTime },
        random = pollRandom,
    )

    private fun kotlinx.coroutines.test.TestScope.moveTo(timeMs: Long) {
        advanceTimeBy(timeMs - testScheduler.currentTime)
        runCurrent()
    }

    private fun drops(c: DojoLiveUpdatesController): Int {
        val lock = DojoLiveUpdatesController::class.java.getDeclaredField("lock")
            .apply { isAccessible = true }.get(c)!!
        return synchronized(lock) {
            (DojoLiveUpdatesController::class.java.getDeclaredField("recentDrops")
                .apply { isAccessible = true }.get(c) as Collection<*>).size
        }
    }

    private fun field(c: DojoLiveUpdatesController, name: String): Any? {
        val lock = DojoLiveUpdatesController::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(c)!!
        return synchronized(lock) { DojoLiveUpdatesController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(c) }
    }

    private fun phase(c: DojoLiveUpdatesController) = c.state.value.phase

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
        advanceTimeBy(2 * LIVE_UPDATES_POLL_INTERVAL_MS)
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

    @Test
    fun `reconnects during a running catch-up queue exactly one more`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var first = true
        val c = controller(refresh = {
            if (first) {
                first = false
                gate.await()
            }
        })
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        assertEquals(1, refreshes)
        repeat(3) {
            c.onSocketDisconnected()
            c.onSocketOpened()
        }
        gate.complete(Unit)
        runCurrent()
        moveTo(testScheduler.currentTime + LIVE_UPDATES_CATCH_UP_MIN_SPACING_MS + LIVE_UPDATES_CATCH_UP_COALESCE_MS)
        assertEquals(2, refreshes)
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
        c.onSocketOpened()
        advanceTimeBy(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        runCurrent()
        assertEquals(1, refreshes)

        c.onSocketDisconnected()
        advanceTimeBy(3 * LIVE_UPDATES_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(1, refreshes)
        assertEquals(1, maxConcurrent)
        gate.complete(Unit)
        runCurrent()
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

    // Counting rules

    @Test
    fun `Sentinel's own resets are not counted as drops`() = runTest {
        val c = controller()
        c.onSocketOpened()
        repeat(4) {
            c.onSocketEnded(SocketEndReason.LOCAL_RESET)
            assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
            c.onSocketOpened()
        }
        assertEquals(0, drops(c))
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS - 1)
        assertEquals(LiveUpdatesPhase.LIVE, phase(c))
    }

    @Test
    fun `failed attempts and transport failures before subscribing are not counted`() = runTest {
        val c = controller()
        repeat(5) { c.onReconnectAttemptFailed() }
        assertEquals(LiveUpdatesPhase.CONNECTING, phase(c))
        c.onSocketOpened()
        c.onSocketEnded(SocketEndReason.TRANSPORT_FAILED_BEFORE_SUBSCRIBE)
        repeat(3) { c.onReconnectAttemptFailed() }
        assertEquals(0, drops(c))
    }

    @Test
    fun `a rejected sign-in that is renewed is not counted, a failed renewal is`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onAuthRejected()
        c.onSocketEnded(SocketEndReason.AUTH_REJECTED)
        c.onSocketEnded(SocketEndReason.SERVER_CLOSED)
        assertEquals(0, drops(c))
        assertFalse(c.state.value.authFailed)
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.LIVE, phase(c))

        c.onAuthRejected()
        c.onSocketEnded(SocketEndReason.SERVER_CLOSED)
        c.onAuthRenewalFailed()
        assertEquals(1, drops(c))
        assertTrue(c.state.value.authFailed)
    }

    @Test
    fun `three real drops are counted and keep the unavailable time across brief recoveries`() = runTest {
        val c = controller()
        c.onSocketOpened()
        repeat(3) {
            c.onSocketDisconnected()
            moveTo(testScheduler.currentTime + 20_000L)
            c.onSocketOpened()
            moveTo(testScheduler.currentTime + 10_000L)
        }
        assertEquals(3, drops(c))
        // 60 s unavailable in total, spread over three short outages.
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        moveTo(testScheduler.currentTime + 59_999L)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        moveTo(testScheduler.currentTime + 1L)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))

        // Before live updates were established, short outages during startup
        // do not carry unavailable time across recoveries.
        val plain = controller()
        plain.onSocketOpened()
        repeat(3) {
            plain.onSocketEnded(SocketEndReason.LOCAL_RESET)
            moveTo(testScheduler.currentTime + 20_000L)
            plain.onSocketOpened()
            moveTo(testScheduler.currentTime + 10_000L)
        }
        plain.onSocketEnded(SocketEndReason.LOCAL_RESET)
        moveTo(testScheduler.currentTime + 60_000L)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(plain))
    }

    @Test
    fun `a transport failure after subscribing is a real drop`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketEnded(SocketEndReason.TRANSPORT_FAILED)
        assertEquals(1, drops(c))
    }

    @Test
    fun `a repeated end report is not counted again`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        repeat(3) { c.onSocketDisconnected() }
        assertEquals(1, drops(c))
    }

    // Grace periods and clearing

    @Test
    fun `a cold start shows Connecting and reaches Checking only after 3 minutes`() = runTest {
        val c = controller()
        assertEquals(LiveUpdatesPhase.CONNECTING, phase(c))
        moveTo(LIVE_UPDATES_STARTUP_GRACE_MS - 1)
        assertEquals(LiveUpdatesPhase.CONNECTING, phase(c))
        moveTo(LIVE_UPDATES_STARTUP_GRACE_MS)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
        assertTrue(c.state.value.showsHomeNote)
    }

    @Test
    fun `a later interruption reaches Checking only after 2 minutes`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        assertFalse(c.state.value.showsHomeNote)
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS - 1)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
    }

    @Test
    fun `the state returns to Live as soon as subscriptions resume, with no linger`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS + 30_000L)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.LIVE, phase(c))
        assertFalse(c.state.value.showsHomeNote)
        assertNull(c.state.value.cause)
    }

    @Test
    fun `a deferred subscription clears the note only once the subscriptions are sent`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
        c.onSocketOpened(deferred = true)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.LIVE, phase(c))
    }

    @Test
    fun `a planned wait for the duplicate window is not counted toward the grace period`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        moveTo(30_000L)
        c.onSocketOpened(deferred = true)
        // 62 s of planned wait, then subscribed again: never past the grace period.
        moveTo(30_000L + 62_000L)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        c.onSocketOpened()
        assertEquals(LiveUpdatesPhase.LIVE, phase(c))
    }

    @Test
    fun `background time does not count toward the grace period`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        moveTo(60_000L)
        c.onForegroundChanged(false)
        moveTo(60_000L + 10 * 60_000L)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        c.onForegroundChanged(true)
        moveTo(60_000L + 10 * 60_000L + 59_000L)
        assertEquals(LiveUpdatesPhase.RECONNECTING, phase(c))
        moveTo(60_000L + 10 * 60_000L + 60_000L)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
    }

    @Test
    fun `past the grace period the state names Tor when Tor is not connected`() = runTest {
        val c = controller()
        c.onSocketOpened()
        cause = LiveUpdatesCause.TOR
        c.onSocketDisconnected()
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS)
        assertEquals(LiveUpdatesPhase.WAITING_FOR_TOR, phase(c))
        assertEquals(LiveUpdatesCause.TOR, c.state.value.cause)
        cause = LiveUpdatesCause.DOJO
        c.refreshCause()
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
    }

    @Test
    fun `no paired Dojo shows Off`() = runTest {
        dojoOn = false
        val c = controller()
        c.onDojoChanged()
        assertEquals(LiveUpdatesPhase.OFF, phase(c))
        moveTo(2 * LIVE_UPDATES_STARTUP_GRACE_MS)
        assertEquals(LiveUpdatesPhase.OFF, phase(c))
        assertFalse(c.state.value.showsHomeNote)
    }

    // Balance checks while unavailable

    @Test
    fun `after a real drop, checks run every minute in the foreground and stop when live again`() = runTest {
        val c = controller()
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        val base = refreshes
        c.onSocketDisconnected()
        moveTo(testScheduler.currentTime + LIVE_UPDATES_POLL_INTERVAL_MS - 1)
        assertEquals(base, refreshes)
        moveTo(testScheduler.currentTime + 1)
        assertEquals(base + 1, refreshes)
        moveTo(testScheduler.currentTime + LIVE_UPDATES_POLL_INTERVAL_MS)
        assertEquals(base + 2, refreshes)

        c.onSocketOpened()
        val live = refreshes
        moveTo(testScheduler.currentTime + 5 * LIVE_UPDATES_POLL_INTERVAL_MS)
        // Only the catch-up after the reconnect.
        assertTrue(refreshes - live <= 1)
    }

    @Test
    fun `checks run only in the foreground`() = runTest {
        val c = controller()
        c.onSocketOpened()
        c.onSocketDisconnected()
        c.onForegroundChanged(false)
        moveTo(5 * LIVE_UPDATES_POLL_INTERVAL_MS)
        val background = refreshes
        c.onForegroundChanged(true)
        moveTo(testScheduler.currentTime + LIVE_UPDATES_POLL_INTERVAL_MS)
        assertTrue(refreshes > background)
    }

    @Test
    fun `a failed check is reported while unavailable and cleared when live`() = runTest {
        val c = controller()
        c.onSocketOpened()
        refreshResult = false
        c.onSocketDisconnected()
        moveTo(LIVE_UPDATES_INTERRUPTION_GRACE_MS)
        moveTo(testScheduler.currentTime + LIVE_UPDATES_POLL_INTERVAL_MS)
        assertEquals(LiveUpdatesPhase.CHECKING, phase(c))
        assertTrue(c.state.value.lastCheckFailed)
        c.onSocketOpened()
        assertFalse(c.state.value.lastCheckFailed)
    }

    @Test
    fun foregroundChecksAreJitteredBetweenOneAndTwoMinutes() = runTest {
        pollRandom = FixedRandom(listOf(0.0, 0.5, 0.999999))
        val c = controller()
        c.onSocketOpened()
        moveTo(LIVE_UPDATES_CATCH_UP_COALESCE_MS + 1)
        val base = refreshes
        c.onSocketDisconnected()

        listOf(60_000L, 90_000L, 119_999L).forEachIndexed { i, interval ->
            moveTo(testScheduler.currentTime + interval - 1)
            assertEquals(base + i, refreshes)
            moveTo(testScheduler.currentTime + 1)
            assertEquals(base + i + 1, refreshes)
        }
    }
}
