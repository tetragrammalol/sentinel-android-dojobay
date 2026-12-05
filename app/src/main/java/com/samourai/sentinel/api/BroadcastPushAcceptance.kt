package com.samourai.sentinel.api

/**
 * A pushtx error that means the node already has this transaction
 * (in the mempool or in a block). Recording its outputs on the
 * recently-paid list is always safe: the worst case is skipping an
 * address the chain already shows as used.
 */
internal fun isAlreadyKnownBroadcastMessage(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val m = message.lowercase()
    return ALREADY_KNOWN_PHRASES.any { it in m }
}

private val ALREADY_KNOWN_PHRASES = listOf(
    "already in block chain",
    "already in the block chain",
    "already in blockchain",
    "already in the blockchain",
    "txn-already-in-mempool",
    "already in the mempool",
    "already in mempool",
    "already known",
)
