package com.samourai.sentinel.ui.home

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.service.DojoLiveUpdatesController
import com.samourai.sentinel.service.LiveUpdatesCause
import com.samourai.sentinel.ui.collectionDetails.receive.RECEIVE_NOTE_GRACE_MS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #917: the delayed live updates state maps to the right quiet note. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LiveUpdatesNoteTest {

    private val ctx: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `live shows no note`() {
        assertNull(liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.LIVE, null)))
    }

    @Test
    fun `reconnecting names Tor or the Dojo`() {
        val tor = liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.TOR))!!
        val dojo = liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.DOJO))!!
        assertTrue(tor.contains("Tor reconnects"))
        assertTrue(dojo.contains("reconnects to your Dojo"))
    }

    @Test
    fun `polling names Tor or the Dojo and says we keep checking`() {
        val tor = liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.DEGRADED_POLLING, LiveUpdatesCause.TOR))!!
        val dojo = liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.DEGRADED_POLLING, LiveUpdatesCause.DOJO))!!
        assertTrue(tor.contains("Tor is not connected"))
        assertTrue(dojo.contains("Dojo keeps dropping"))
        assertTrue(tor.contains("keeps checking"))
        assertTrue(dojo.contains("keeps checking"))
    }

    @Test
    fun `notes are plain English without em dashes`() {
        for (phase in listOf(LiveUpdatesPhase.RECONNECTING, LiveUpdatesPhase.DEGRADED_POLLING)) {
            for (cause in LiveUpdatesCause.values()) {
                val text = liveUpdatesNoteText(ctx, LiveUpdatesState(phase, cause))!!
                assertFalse(text.contains("\u2014"))
                assertFalse(text.contains("\u2013"))
            }
        }
    }

    @Test
    fun `the note view shows the text and hides again on recovery`() {
        val view = TextView(ctx)
        paintLiveUpdatesNote(view, "Live updates are delayed")
        assertEquals(View.VISIBLE, view.visibility)
        assertFalse(view.isClickable)
        paintLiveUpdatesNote(view, null)
        assertEquals(View.GONE, view.visibility)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.bind(states: MutableStateFlow<LiveUpdatesState>): TextView {
        val view = TextView(ctx)
        view.visibility = View.GONE
        backgroundScope.launch {
            bindLiveUpdatesNote(
                states = states,
                textFor = { liveUpdatesNoteText(ctx, it) },
                render = { paintLiveUpdatesNote(view, it) },
                clock = { testScheduler.currentTime },
            )
        }
        runCurrent()
        return view
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a brief drop that recovers within the Receive grace delay never shows the note`() = runTest {
        val states = MutableStateFlow(LiveUpdatesState())
        val view = bind(states)
        states.value = LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.DOJO)
        runCurrent()
        assertEquals(View.GONE, view.visibility)

        advanceTimeBy(RECEIVE_NOTE_GRACE_MS - 1)
        runCurrent()
        assertEquals(View.GONE, view.visibility)

        states.value = LiveUpdatesState(LiveUpdatesPhase.LIVE, null)
        runCurrent()
        assertEquals(View.GONE, view.visibility)
        advanceTimeBy(RECEIVE_NOTE_GRACE_MS * 3)
        runCurrent()
        assertEquals(View.GONE, view.visibility)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a drop that lasts shows the latest note after the Receive grace delay and recovery hides it at once`() = runTest {
        val states = MutableStateFlow(LiveUpdatesState())
        val view = bind(states)
        states.value = LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.TOR)
        runCurrent()
        advanceTimeBy(RECEIVE_NOTE_GRACE_MS / 2)
        runCurrent()

        // A later update does not restart the grace delay.
        val polling = LiveUpdatesState(LiveUpdatesPhase.DEGRADED_POLLING, LiveUpdatesCause.DOJO)
        states.value = polling
        runCurrent()
        assertEquals(View.GONE, view.visibility)

        advanceTimeBy(RECEIVE_NOTE_GRACE_MS - RECEIVE_NOTE_GRACE_MS / 2)
        runCurrent()
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(liveUpdatesNoteText(ctx, polling), view.text.toString())

        val tor = LiveUpdatesState(LiveUpdatesPhase.DEGRADED_POLLING, LiveUpdatesCause.TOR)
        states.value = tor
        runCurrent()
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(liveUpdatesNoteText(ctx, tor), view.text.toString())

        states.value = LiveUpdatesState(LiveUpdatesPhase.LIVE, null)
        runCurrent()
        assertEquals(View.GONE, view.visibility)

        // The next drop gets its own grace delay.
        states.value = LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.DOJO)
        runCurrent()
        assertEquals(View.GONE, view.visibility)
        advanceTimeBy(RECEIVE_NOTE_GRACE_MS)
        runCurrent()
        assertEquals(View.VISIBLE, view.visibility)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelling the binding cancels a pending note and a new binding applies the grace delay`() = runTest {
        val controller = DojoLiveUpdatesController(
            scope = backgroundScope,
            refreshWatched = {},
            syncRoundInFlight = { false },
            causeNow = { LiveUpdatesCause.DOJO },
        )
        controller.onSocketOpened()
        controller.onSocketDisconnected()
        val states = MutableStateFlow(controller.state.value)
        val rendered = mutableListOf<String?>()
        val job = backgroundScope.launch {
            bindLiveUpdatesNote(
                states = states,
                textFor = { liveUpdatesNoteText(ctx, it) },
                render = { rendered.add(it) },
                clock = { testScheduler.currentTime },
            )
        }
        runCurrent()
        job.cancel()
        runCurrent()
        advanceTimeBy(RECEIVE_NOTE_GRACE_MS * 2)
        runCurrent()
        assertTrue(rendered.all { it == null })

        val view = bind(states)
        assertEquals(View.GONE, view.visibility)
        advanceTimeBy(RECEIVE_NOTE_GRACE_MS)
        runCurrent()
        assertEquals(View.VISIBLE, view.visibility)
    }
}
