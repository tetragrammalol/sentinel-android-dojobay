package com.samourai.sentinel.ui.home

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.service.DojoLiveUpdatesController
import com.samourai.sentinel.service.LiveUpdatesCause
import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState
import com.samourai.sentinel.ui.settings.LiveUpdatesRow
import com.samourai.sentinel.ui.settings.LiveUpdatesRowTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The live-updates note on Home and the Live updates row on the Network page share one state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LiveUpdatesNoteTest {

    private val ctx: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `only the states past the grace period show the Home note`() {
        for (phase in LiveUpdatesPhase.values()) {
            val text = liveUpdatesNoteText(ctx, LiveUpdatesState(phase))
            if (phase == LiveUpdatesPhase.CHECKING || phase == LiveUpdatesPhase.WAITING_FOR_TOR) {
                assertTrue(phase.name, text != null)
            } else {
                assertNull(phase.name, text)
            }
        }
    }

    @Test
    fun `the Home note uses the approved wording and opens the Network page`() {
        val text = liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.CHECKING))!!
        assertEquals(
            "Live updates: Checking every 1 to 2 min\n" +
                "Your balance is checked every 1 to 2 min while Sentinel is open. New payments may take longer to appear.\n" +
                "View Network",
            text,
        )
    }

    @Test
    fun `the Home note and the Network row use the same words`() {
        for (phase in listOf(LiveUpdatesPhase.CHECKING, LiveUpdatesPhase.WAITING_FOR_TOR)) {
            val state = LiveUpdatesState(phase)
            val row = liveUpdatesText(ctx, state)
            val note = liveUpdatesNoteText(ctx, state)!!
            assertTrue(note.startsWith("Live updates: " + row.status))
            assertTrue(note.contains(row.detail))
        }
        assertEquals("Waiting for Tor", liveUpdatesText(ctx, LiveUpdatesState(LiveUpdatesPhase.WAITING_FOR_TOR)).status)
    }

    @Test
    fun `a failed check or a failed sign-in changes the detail, not the state`() {
        val failed = LiveUpdatesState(LiveUpdatesPhase.CHECKING, lastCheckFailed = true)
        assertTrue(liveUpdatesText(ctx, failed).detail.startsWith("The last balance check failed."))
        assertTrue(liveUpdatesText(ctx, failed).detail.contains("every 1 to 2 min"))
        val auth = LiveUpdatesState(LiveUpdatesPhase.CHECKING, authFailed = true)
        assertTrue(liveUpdatesText(ctx, auth).detail.contains("could not sign in"))
        assertTrue(liveUpdatesText(ctx, auth).detail.contains("every 1 to 2 min"))
        assertEquals("Checking every 1 to 2 min", liveUpdatesText(ctx, auth).status)
    }

    @Test
    fun `the note stays hidden while balances are masked`() {
        assertNull(liveUpdatesNoteText(ctx, LiveUpdatesState(LiveUpdatesPhase.CHECKING), hidden = true))
    }

    @Test
    fun `notes are plain English without em dashes`() {
        for (phase in LiveUpdatesPhase.values()) {
            for (state in listOf(
                LiveUpdatesState(phase),
                LiveUpdatesState(phase, lastCheckFailed = true),
                LiveUpdatesState(phase, authFailed = true),
            )) {
                val row = liveUpdatesText(ctx, state)
                val note = liveUpdatesNoteText(ctx, state).orEmpty()
                for (text in listOf(row.status, row.detail, note)) {
                    assertFalse(text.contains("\u2014"))
                    assertFalse(text.contains("\u2013"))
                    assertFalse(text.contains("keeps dropping"))
                }
            }
        }
    }

    @Test
    fun `the Network row names every state and colours only lasting problems amber`() {
        val expected = mapOf(
            LiveUpdatesPhase.CONNECTING to ("Connecting" to LiveUpdatesRowTone.QUIET),
            LiveUpdatesPhase.LIVE to ("Live" to LiveUpdatesRowTone.GREEN),
            LiveUpdatesPhase.RECONNECTING to ("Reconnecting" to LiveUpdatesRowTone.QUIET),
            LiveUpdatesPhase.WAITING_FOR_TOR to ("Waiting for Tor" to LiveUpdatesRowTone.AMBER),
            LiveUpdatesPhase.CHECKING to ("Checking every 1 to 2 min" to LiveUpdatesRowTone.AMBER),
            LiveUpdatesPhase.OFF to ("Off" to LiveUpdatesRowTone.QUIET),
        )
        assertEquals(LiveUpdatesPhase.values().size, expected.size)
        for ((phase, want) in expected) {
            val state = LiveUpdatesState(phase)
            assertEquals(phase.name, want.first, liveUpdatesText(ctx, state).status)
            assertEquals(phase.name, want.second, LiveUpdatesRow.present(state).tone)
        }
    }

    @Test
    fun `the note view shows the text and hides again on recovery`() {
        val view = TextView(ctx)
        paintLiveUpdatesNote(view, "Live updates: Checking every 1 to 2 min")
        assertEquals(View.VISIBLE, view.visibility)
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
            )
        }
        runCurrent()
        return view
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the note follows the shared state and hides at once when live updates return`() = runTest {
        val states = MutableStateFlow(LiveUpdatesState(LiveUpdatesPhase.CONNECTING))
        val view = bind(states)
        assertEquals(View.GONE, view.visibility)

        states.value = LiveUpdatesState(LiveUpdatesPhase.RECONNECTING, LiveUpdatesCause.DOJO)
        runCurrent()
        assertEquals(View.GONE, view.visibility)

        val checking = LiveUpdatesState(LiveUpdatesPhase.CHECKING, LiveUpdatesCause.DOJO)
        states.value = checking
        runCurrent()
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(liveUpdatesNoteText(ctx, checking), view.text.toString())

        states.value = LiveUpdatesState(LiveUpdatesPhase.LIVE)
        runCurrent()
        assertEquals(View.GONE, view.visibility)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelling the binding stops updates to the note`() = runTest {
        val controller = DojoLiveUpdatesController(
            scope = backgroundScope,
            refreshWatched = { true },
            syncRoundInFlight = { false },
            causeNow = { LiveUpdatesCause.DOJO },
        )
        val states = MutableStateFlow(controller.state.value)
        val rendered = mutableListOf<String?>()
        val job = backgroundScope.launch {
            bindLiveUpdatesNote(
                states = states,
                textFor = { liveUpdatesNoteText(ctx, it) },
                render = { rendered.add(it) },
            )
        }
        runCurrent()
        job.cancel()
        runCurrent()
        states.value = LiveUpdatesState(LiveUpdatesPhase.CHECKING)
        runCurrent()
        assertTrue(rendered.all { it == null })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun streetModeChangesHideAndRestoreTheNoteImmediately() = runTest {
        val prefs = com.samourai.sentinel.ui.utils.PrefsUtil(ctx)
        prefs.streetMode = false
        val stored = ctx.getSharedPreferences(ctx.packageName + "_preferences", android.content.Context.MODE_PRIVATE)
        val states = MutableStateFlow(LiveUpdatesState(LiveUpdatesPhase.CHECKING, LiveUpdatesCause.DOJO))
        val view = TextView(ctx)
        val job = backgroundScope.launch {
            bindLiveUpdatesNote(
                states = states,
                textFor = { state ->
                    liveUpdatesNoteText(
                        ctx,
                        state,
                        hidden = com.samourai.sentinel.util.StreetModeDisplay.masks(
                            prefs.streetMode == true,
                            com.samourai.sentinel.util.StreetModeDisplay.Surface.BALANCE,
                        ),
                    )
                },
                render = { paintLiveUpdatesNote(view, it) },
                preferences = stored,
            )
        }
        try {
            runCurrent()
            assertEquals(View.VISIBLE, view.visibility)

            prefs.streetMode = true
            assertEquals(View.GONE, view.visibility)
            assertEquals("", view.text.toString())

            prefs.streetMode = false
            assertEquals(View.VISIBLE, view.visibility)

            job.cancel()
            runCurrent()
            prefs.streetMode = true
            // The cancelled binding no longer listens.
            assertEquals(View.VISIBLE, view.visibility)
        } finally {
            job.cancel()
            prefs.streetMode = false
        }
    }
}
