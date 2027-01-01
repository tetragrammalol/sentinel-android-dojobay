package com.samourai.sentinel.ui.home

import android.content.Context
import android.view.View
import android.widget.TextView
import com.samourai.sentinel.R
import com.samourai.sentinel.service.LiveUpdatesCause
import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState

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
