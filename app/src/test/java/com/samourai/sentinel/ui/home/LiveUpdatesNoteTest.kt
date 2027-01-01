package com.samourai.sentinel.ui.home

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.service.LiveUpdatesCause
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
}
