package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.ui.collectionDetails.send.DestinationSwapStatus
import com.samourai.sentinel.ui.collectionDetails.send.FreshWalk
import com.samourai.sentinel.ui.collectionDetails.send.FreshWalkOutcome
import com.samourai.sentinel.ui.collectionDetails.send.OwnOutputMatch
import com.samourai.sentinel.ui.collectionDetails.send.RECEIVE_WALK_CEILING
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import com.samourai.sentinel.ui.collectionDetails.send.evaluateDestinationReuse
import com.samourai.sentinel.ui.collectionDetails.send.firstFresh
import com.samourai.sentinel.ui.collectionDetails.send.identifyOwnOutputs
import com.samourai.sentinel.ui.collectionDetails.send.accountNumberOf
import com.samourai.sentinel.ui.collectionDetails.send.ownScriptKey
import com.samourai.sentinel.ui.collectionDetails.send.scriptForAddress
import org.bitcoinj.core.NetworkParameters

/** Outcome of checking the sweep destination with the shared auto-swap rule. */
internal data class SweepDestinationCheck(
    val originalAddress: String,
    val destinationAddress: String,
    val status: DestinationSwapStatus,
)

/**
 * Checks the address a sweep would pay ([originalAddress], the chosen
 * account's current receive address) with the same rule Send uses.
 * A used own address is swapped to a fresh verified Deposit address of
 * the same type; anything that cannot be swapped keeps the original and
 * only warns. Never blocks the sweep.
 */
internal suspend fun checkSweepDestination(
    originalAddress: String,
    selectedPub: PubKeyModel,
    collections: List<PubKeyCollection>,
    params: NetworkParameters,
    activeIsTestnet: Boolean,
    historyOf: suspend (collectionId: String, pubKey: String) -> Set<String>,
    labelled: Set<String>,
    isRecentlyPaid: (String) -> Boolean,
    keptOriginal: Boolean,
    syncStateOf: (Collection<String>) -> com.samourai.sentinel.ui.collectionDetails.send.FreshnessState,
    lastSyncOf: (Collection<String>) -> Long,
): SweepDestinationCheck {
    val script = try {
        scriptForAddress(originalAddress, params)
    } catch (_: Exception) {
        return SweepDestinationCheck(originalAddress, originalAddress, DestinationSwapStatus.Unchanged)
    }
    val matches: List<OwnOutputMatch> = try {
        identifyOwnOutputs(listOf(script), collections, params, activeIsTestnet)[ownScriptKey(script)].orEmpty()
    } catch (_: Exception) {
        emptyList()
    }
    // When the scan did not find the address, claim it for the chosen account
    // only if that account really derives it: a single watched address must be
    // that very address, and an HD account must derive it on its receive chain
    // at its stored counter (the address Sweep pays). Anything else is not
    // assumed to be ours, so it is left unchanged.
    val effectiveMatches = matches.ifEmpty {
        verifiedSelectedMatch(originalAddress, selectedPub, collections, params)
    }
    // Include the verified fallback so its Dojo history is checked too.
    val histories = HashMap<Pair<String, String>, Set<String>>()
    for (m in effectiveMatches) {
        val key = m.collectionId to m.pubKey
        if (key !in histories) histories[key] = historyOf(m.collectionId, m.pubKey)
    }
    val keptKey = if (keptOriginal) ownScriptKey(script) else null
    val status = evaluateDestinationReuse(
        address = originalAddress,
        script = script,
        matches = effectiveMatches,
        collections = collections,
        activeIsTestnet = activeIsTestnet,
        historyOf = { c, p -> histories[c to p].orEmpty() },
        isLabelled = { it in labelled },
        isRecentlyPaid = isRecentlyPaid,
        isExternalUsed = { false },
        syncStateOf = syncStateOf,
        lastSyncOf = lastSyncOf,
        walkFresh = { target, exclude ->
            val history = HashSet<String>()
            for ((c, p) in target.historyKeys.distinct()) history += historyOf(c, p)
            val walk = firstFresh(
                start = target.start,
                ceiling = RECEIVE_WALK_CEILING,
                usedAddresses = history + exclude,
                isLabelled = { it in labelled },
                isRecentlyPaid = isRecentlyPaid,
                derive = { index -> derivedReceiveAddress(target.pub.pubKey, target.pub.type, index) },
            )
            val found = walk as? FreshWalk.Found
            if (found != null && derivedReceiveAddress(target.pub.pubKey, target.pub.type, found.index) == found.address) {
                FreshWalkOutcome.Found(found.address, found.index)
            } else {
                FreshWalkOutcome.Unavailable
            }
        },
        keptScriptKey = keptKey,
        scriptKeyOf = { addr ->
            try {
                ownScriptKey(scriptForAddress(addr, params))
            } catch (_: Exception) {
                null
            }
        },
    )
    val destination = (status as? DestinationSwapStatus.AutoSwapped)?.freshAddress ?: originalAddress
    return SweepDestinationCheck(originalAddress, destination, status)
}

/**
 * The chosen sweep account as an own match for [originalAddress], or an
 * empty list when the account does not derive that address.
 */
private fun verifiedSelectedMatch(
    originalAddress: String,
    selectedPub: PubKeyModel,
    collections: List<PubKeyCollection>,
    params: NetworkParameters,
): List<OwnOutputMatch> {
    val holders = collections.flatMap { c ->
        c.pubs.filter { it.pubKey == selectedPub.pubKey }.map { c to it }
    }
    if (holders.isEmpty()) return emptyList()
    if (selectedPub.type == AddressTypes.ADDRESS) {
        if (selectedPub.pubKey.trim() != originalAddress.trim()) return emptyList()
        return holders.map { (c, p) -> OwnOutputMatch(c.id, c.collectionLabel, p.pubKey, null, null, null) }
    }
    val index = selectedPub.account_index
    val derived = derivedReceiveAddress(selectedPub.pubKey, selectedPub.type, index) ?: return emptyList()
    if (derived != originalAddress.trim()) return emptyList()
    val account = accountNumberOf(selectedPub.pubKey)
    return holders.map { (c, p) -> OwnOutputMatch(c.id, c.collectionLabel, p.pubKey, 0, index, account) }
}
