package com.samourai.sentinel.ui.home

import com.samourai.sentinel.core.SyncState

/**
 * The bottom-left circle on the home sync banner.
 *
 * [Spinning] is the indeterminate indicator. [Hidden] is the idle,
 * success, and failed treatments (the circle is not on screen).
 */
internal enum class BannerSpinner {
    Spinning,
    Hidden,
}

/**
 * #820: Tor boot keeps the circle spinning at every bootstrap percent.
 *
 * A determinate arc does not spin. The first percent in 1..99 used to
 * switch this circle into that arc, and later percents never moved it:
 * kmp-tor reports the climb as ON, and the banner only sampled progress
 * while the daemon was still STARTING (always 0) or from one collections
 * emission. The percent stays in [torBootBannerText].
 */
internal fun bannerSpinner(state: SyncState): BannerSpinner = when (state) {
    is SyncState.WaitingForTor, is SyncState.Syncing -> BannerSpinner.Spinning
    is SyncState.Idle, is SyncState.Success, is SyncState.Failed -> BannerSpinner.Hidden
}

/** Banner label while Tor is climbing. Percent only once it is real. */
internal fun torBootBannerText(progress: Int): String =
    if (progress in 1..99) "Connecting via Tor\u2026 $progress%"
    else "Connecting via Tor\u2026"

/**
 * Next percent to write onto a banner that is already waiting for Tor.
 *
 * Null means leave the banner alone: not waiting, already showing this
 * percent, or the climb has finished (100). Callers must not treat a
 * null as "Tor is ready"; readiness is still boot=100 plus the SOCKS
 * listener. Same percent is skipped so a repeated ON emission does not
 * re-render the circle and restart its animator.
 */
internal fun bootstrapBannerProgress(current: SyncState?, reported: Int): Int? {
    if (current !is SyncState.WaitingForTor) return null
    if (reported !in 0..99) return null
    if (current.progress == reported) return null
    return reported
}
