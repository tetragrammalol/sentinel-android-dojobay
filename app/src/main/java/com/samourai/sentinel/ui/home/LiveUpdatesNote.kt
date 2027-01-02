package com.samourai.sentinel.ui.home

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.samourai.sentinel.R
import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState
import kotlinx.coroutines.flow.StateFlow

/**
 * The text of the live-updates note, shared by Home and the Network page
 * so both name the same state in the same words.
 */
internal data class LiveUpdatesText(
    /** The state label, for example "Checking every 1 to 2 min". */
    val status: String,
    /** What it means for the balance. */
    val detail: String,
)

/**
 * The shared wording for a live-updates state. Home shows it only for
 * [LiveUpdatesPhase.CHECKING] and [LiveUpdatesPhase.WAITING_FOR_TOR].
 * The Network page shows it for every state.
 */
internal fun liveUpdatesText(ctx: Context, state: LiveUpdatesState): LiveUpdatesText = when (state.phase) {
    LiveUpdatesPhase.CONNECTING -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_connecting),
        ctx.getString(R.string.live_updates_detail_connecting),
    )
    LiveUpdatesPhase.LIVE -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_live),
        ctx.getString(R.string.live_updates_detail_live),
    )
    LiveUpdatesPhase.RECONNECTING -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_reconnecting),
        ctx.getString(R.string.live_updates_detail_reconnecting),
    )
    LiveUpdatesPhase.WAITING_FOR_TOR -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_waiting_for_tor),
        ctx.getString(R.string.live_updates_detail_waiting_for_tor),
    )
    LiveUpdatesPhase.CHECKING -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_checking),
        when {
            state.lastCheckFailed -> ctx.getString(R.string.live_updates_detail_check_failed)
            state.authFailed -> ctx.getString(R.string.live_updates_detail_auth_failed)
            else -> ctx.getString(R.string.live_updates_detail_checking)
        },
    )
    LiveUpdatesPhase.OFF -> LiveUpdatesText(
        ctx.getString(R.string.live_updates_status_off),
        ctx.getString(R.string.live_updates_detail_off),
    )
}

/**
 * The quiet Home note while live updates have been unavailable past the
 * grace period. Null for every other state, so the note is hidden.
 * Presentation only. It never blocks or disables any action.
 *
 * [hidden] is true where Home hides its notes, for example while balances
 * are masked.
 */
internal fun liveUpdatesNoteText(
    ctx: Context,
    state: LiveUpdatesState,
    hidden: Boolean = false,
): String? {
    if (hidden || !state.showsHomeNote) return null
    val text = liveUpdatesText(ctx, state)
    return ctx.getString(
        R.string.live_updates_note,
        text.status,
        text.detail,
        ctx.getString(R.string.live_updates_view_network),
    )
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
 * Renders the note from the shared state. The grace period is decided by
 * the controller, so the note appears exactly when the state says so and
 * hides as soon as live updates are back.
 */
internal suspend fun bindLiveUpdatesNote(
    states: StateFlow<LiveUpdatesState>,
    textFor: (LiveUpdatesState) -> String?,
    render: (String?) -> Unit,
    preferences: SharedPreferences? = null,
) {
    val main = Handler(Looper.getMainLooper())
    var active = true
    val repaint = Runnable {
        if (active) render(textFor(states.value))
    }
    // Android reports the change after the new value is stored.
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "streetMode") {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                repaint.run()
            } else {
                main.post(repaint)
            }
        }
    }
    preferences?.registerOnSharedPreferenceChangeListener(listener)
    try {
        states.collect { state -> render(textFor(state)) }
    } finally {
        active = false
        preferences?.unregisterOnSharedPreferenceChangeListener(listener)
        main.removeCallbacks(repaint)
    }
}
