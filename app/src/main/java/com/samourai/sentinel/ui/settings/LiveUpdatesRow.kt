package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.service.LiveUpdatesPhase
import com.samourai.sentinel.service.LiveUpdatesState

internal enum class LiveUpdatesRowTone { GREEN, QUIET, AMBER }

internal data class LiveUpdatesRowPresentation(
    val tone: LiveUpdatesRowTone,
)

/**
 * The Live updates row on the Network page. Its words come from the same
 * shared text as the Home note, so both screens name each state alike.
 * Connecting and Reconnecting are normal and stay quiet. Only a state that
 * has lasted past the grace period is amber.
 */
internal object LiveUpdatesRow {
    fun present(state: LiveUpdatesState): LiveUpdatesRowPresentation = LiveUpdatesRowPresentation(
        tone = when (state.phase) {
            LiveUpdatesPhase.LIVE -> LiveUpdatesRowTone.GREEN
            LiveUpdatesPhase.CONNECTING,
            LiveUpdatesPhase.RECONNECTING,
            LiveUpdatesPhase.OFF,
            -> LiveUpdatesRowTone.QUIET
            LiveUpdatesPhase.WAITING_FOR_TOR,
            LiveUpdatesPhase.CHECKING,
            -> LiveUpdatesRowTone.AMBER
        },
    )
}
