package com.samourai.sentinel.ui.collectionDetails.send

internal const val STALE_OFFER_RECOMPOSE = "Recompose with fresh address"
internal const val STALE_OFFER_WARNING =
    "This receive address may now be used. The reviewed transaction has not " +
        "changed. Recompose with a fresh address before proceeding."
internal const val OFFER_REVIEW_CHECKING =
    "Payment detected; checking for a fresh address."
internal const val STALE_OFFER_UNAVAILABLE =
    "A fresh address cannot be offered right now. The reviewed transaction " +
        "has not changed."

/** Only automatically offered own addresses enter this state machine. */
internal enum class OfferReviewState {
    NOT_AUTOMATIC_OFFER,
    CHECKING,
    STALE,
    CURRENT,
    UNAVAILABLE,
}

internal data class OfferReviewDecision(
    val warning: String?,
    val recomposeLabel: String?,
    val recomposeEnabled: Boolean,
)

/**
 * Decides presentation only. Nothing replaces, clears or recomposes the
 * reviewed PSBT here; stale artifacts stay byte-for-byte unchanged until
 * the user explicitly requests a new generation.
 */
internal fun offerReviewDecision(
    state: OfferReviewState,
): OfferReviewDecision = when (state) {
    OfferReviewState.NOT_AUTOMATIC_OFFER,
    OfferReviewState.CURRENT,
    -> OfferReviewDecision(null, null, false)

    OfferReviewState.CHECKING -> OfferReviewDecision(
        warning = OFFER_REVIEW_CHECKING,
        recomposeLabel = null,
        recomposeEnabled = false,
    )

    OfferReviewState.STALE -> OfferReviewDecision(
        warning = STALE_OFFER_WARNING,
        recomposeLabel = STALE_OFFER_RECOMPOSE,
        recomposeEnabled = true,
    )

    OfferReviewState.UNAVAILABLE -> OfferReviewDecision(
        warning = STALE_OFFER_UNAVAILABLE,
        recomposeLabel = STALE_OFFER_RECOMPOSE,
        recomposeEnabled = false,
    )
}
