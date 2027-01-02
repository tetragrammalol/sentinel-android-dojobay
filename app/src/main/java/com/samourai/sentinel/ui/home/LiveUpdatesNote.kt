package com.samourai.sentinel.ui.home

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import com.samourai.sentinel.R
import com.samourai.sentinel.service.LiveUpdatesCause
import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState
import com.samourai.sentinel.ui.collectionDetails.receive.ReceiveNote
import com.samourai.sentinel.ui.collectionDetails.receive.ReceiveNotePaint
import com.samourai.sentinel.ui.collectionDetails.receive.ReceiveNoteTiming
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * #917: the quiet note shown while live updates from the Dojo websocket
 * are delayed. Presentation only, the same style as the Receive advisory
 * note. It never blocks or disables any action.
 *
 * Null while live updates are live, so the note is hidden.
 */
internal fun liveUpdatesNoteText(ctx: Context, state: LiveUpdatesState): String? {
    if (state.phase == LiveUpdatesPhase.LIVE) return null
    val tor = state.cause == LiveUpdatesCause.TOR
    val res = when (state.phase) {
        LiveUpdatesPhase.RECONNECTING ->
            if (tor) R.string.live_updates_reconnecting_tor else R.string.live_updates_reconnecting_dojo
        LiveUpdatesPhase.DEGRADED_POLLING ->
            if (tor) R.string.live_updates_polling_tor else R.string.live_updates_polling_dojo
        LiveUpdatesPhase.LIVE -> return null
    }
    return ctx.getString(res)
}

/** Paints [text] on the note view, or hides the view when there is no note. */
internal fun paintLiveUpdatesNote(view: TextView, text: String?) {
    if (text == null) {
        view.visibility = View.GONE
        view.text = ""
    } else {
        view.text = text
        view.visibility = View.VISIBLE
    }
}

/**
 * Renders the note with the same grace delay as the Receive advisory.
 * A brief drop that recovers within the delay never shows the note.
 * Further updates while waiting keep the original deadline, and the
 * note hides as soon as live updates recover.
 */
internal suspend fun bindLiveUpdatesNote(
    states: StateFlow<LiveUpdatesState>,
    textFor: (LiveUpdatesState) -> String?,
    render: (String?) -> Unit,
    clock: () -> Long = { SystemClock.uptimeMillis() },
): Unit = coroutineScope {
    val timing = ReceiveNoteTiming()
    var reveal: Job? = null

    fun decide(state: LiveUpdatesState): ReceiveNotePaint {
        val text = textFor(state)
        return if (text == null) {
            timing.onNote(ReceiveNote.None, "", clock())
        } else {
            timing.onNote(
                ReceiveNote.Waiting(
                    state = FreshnessState.SYNCING,
                    lastGoodSync = 0L,
                    paymentChecking = false,
                ),
                text,
                clock(),
            )
        }
    }

    fun apply(paint: ReceiveNotePaint) {
        render(if (paint.visible) paint.text else null)
        val wait = paint.revealInMs ?: return
        reveal = launch {
            delay(wait)
            reveal = null
            // Use the latest state, in case it changed before this
            // collector received the update.
            apply(decide(states.value))
        }
    }

    try {
        states.collect { state ->
            reveal?.cancel()
            reveal = null
            apply(decide(state))
        }
    } finally {
        reveal?.cancel()
    }
}
