package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessReason
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.accountNumberOf
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import com.samourai.sentinel.ui.collectionDetails.send.freshnessOf
import com.samourai.sentinel.ui.collectionDetails.send.pubIsCrossNetwork
import com.samourai.sentinel.ui.collectionDetails.send.walkAddressMatches
import com.samourai.sentinel.util.receivePathAt
import kotlinx.coroutines.CancellationException

/**
 * #649: the receive address browser, display only.
 *
 * It lists a collection's receive addresses per eligible pub, each with
 * its derivation path, index, address, a used or fresh verdict from the
 * synced history and address labels, and the address label when one is
 * stored. It derives with the same read-only per-index derivation the
 * fresh walk and the receive screen use, and renders paths through the
 * shared derivation-path renderer.
 *
 * Nothing here writes crypto state or stored counters, and nothing here
 * calls Dojo: history is the synced transactions table and labels are
 * the local label table.
 */

/** How many indices one page of the browser derives. */
internal const val BROWSER_PAGE_SIZE = 20

/** How many unused indices past the stored receive counter the first load shows. */
internal const val BROWSER_LOOKAHEAD = 20

/** The largest non-hardened BIP32 child index. */
internal const val BROWSER_MAX_INDEX = Int.MAX_VALUE

/** Swap accounts the receive screen never offers for receiving. */
private const val SWAPS_REFUND_ACCOUNT = 2147483642
private const val SWAPS_ASB_ACCOUNT = 2147483641

/**
 * #649: whether the receive screen would let [pub] receive on the
 * active network: not a key of the other network, and not a Premix,
 * Postmix, Bad Bank or swap account. A standalone address qualifies.
 */
internal fun browserPubEligible(pub: PubKeyModel, testnet: Boolean): Boolean {
    if (pubIsCrossNetwork(pub, testnet)) return false
    if (pub.type == AddressTypes.ADDRESS) return true
    if (pub.type == null) return false
    val account = accountNumberOf(pub.pubKey) ?: return false
    return account != 2147483646 && account != 2147483645 && account != 2147483644 &&
        account != SWAPS_REFUND_ACCOUNT && account != SWAPS_ASB_ACCOUNT
}

/** #649: what the browser says about one address. */
internal enum class BrowserVerdict {
    /** Synced history pays it, an address label marks it handed out, or this app just paid it. */
    USED,

    /** No local evidence of use, and freshness could be verified. */
    FRESH,

    /**
     * No local evidence of use, but freshness could not be verified
     * (offline, unsynced, syncing, failed or incomplete sync). Never
     * shown as fresh.
     */
    NOT_CONFIRMED,

    /** The wallet could not derive this slot. */
    UNAVAILABLE,
}

/** #649: one row of the browser. */
internal data class BrowserRow(
    val index: Int,
    /** Null for a standalone address, which has no chain to name. */
    val path: String?,
    /** Null when the slot could not be derived. */
    val address: String?,
    val verdict: BrowserVerdict,
    /** Why a used row is used, for the row's detail line. */
    val usedReason: FreshnessReason?,
    val label: String?,
    /** True when the index is below the stored receive counter. */
    val belowCounter: Boolean,
)

/** #649: the local evidence one pub's rows are judged against. */
internal class BrowserEvidence(
    val historyAddresses: Set<String>,
    val labelledAddresses: Set<String>,
    val reservedAddresses: Set<String> = emptySet(),
    val isRecentlyPaid: (String) -> Boolean = { false },
    val addrLabels: Map<String, String> = emptyMap(),
)

private fun isBech32Text(address: String): Boolean {
    val lower = address.lowercase()
    return lower.startsWith("bc1") || lower.startsWith("tb1") || lower.startsWith("bcrt1")
}

/** The stored label of [address], matching bech32 in either case. */
internal fun browserLabelOf(address: String, labels: Map<String, String>): String? {
    labels[address]?.let { return it }
    if (!isBech32Text(address)) return null
    return labels.entries.firstOrNull { it.key.equals(address, ignoreCase = true) }?.value
}

/**
 * #649: the verdict for one derived [address]. Local evidence of use
 * (history, a handed-out label, a reservation held by another screen,
 * a payment this app just broadcast) marks it used whatever the sync
 * state, because that evidence is positive. Without such evidence the
 * row is fresh only when [freshness] is CONFIRMED; otherwise it is not
 * confirmed, never fresh.
 */
internal fun browserVerdictOf(
    address: String,
    evidence: BrowserEvidence,
    freshness: FreshnessState,
): Pair<BrowserVerdict, FreshnessReason?> {
    val reason = freshnessOf(
        address,
        evidence.historyAddresses + evidence.reservedAddresses,
        isLabelled = { it in evidence.labelledAddresses },
        isRecentlyPaid = evidence.isRecentlyPaid,
    )
    return when {
        reason != null -> BrowserVerdict.USED to reason
        freshness == FreshnessState.CONFIRMED -> BrowserVerdict.FRESH to null
        else -> BrowserVerdict.NOT_CONFIRMED to null
    }
}

/**
 * #649: derives the rows for indices [from]..[to] inclusive of one pub.
 * [derive] is the wallet's read-only per-index derivation and [path]
 * the shared path renderer; both are injectable for tests. A slot the
 * wallet cannot derive, or whose address does not match an independent
 * derivation ([matches]), is listed as unavailable rather than shown
 * with an address we cannot vouch for.
 */
internal fun browserRows(
    pub: PubKeyModel,
    testnet: Boolean,
    from: Int,
    to: Int,
    evidence: BrowserEvidence,
    freshness: FreshnessState,
    storedCounter: Int = pub.account_index,
    derive: (Int) -> String? = { derivedReceiveAddress(pub.pubKey, pub.type, it) },
    matches: (String, Int) -> Boolean = { address, index ->
        walkAddressMatches(address, pub.pubKey, pub.type, index)
    },
    path: (Int) -> String? = { receivePathAt(pub, testnet, it) },
): List<BrowserRow> {
    if (from < 0 || to < from) return emptyList()
    val rows = ArrayList<BrowserRow>(to - from + 1)
    for (index in from..to) {
        val derived = try {
            derive(index)?.takeIf { matches(it, index) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val pathText = try {
            path(index)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (derived == null) {
            rows += BrowserRow(index, pathText, null, BrowserVerdict.UNAVAILABLE, null, null, index < storedCounter)
            continue
        }
        val (verdict, reason) = browserVerdictOf(derived, evidence, freshness)
        rows += BrowserRow(
            index = index,
            path = pathText,
            address = derived,
            verdict = verdict,
            usedReason = reason,
            label = browserLabelOf(derived, evidence.addrLabels),
            belowCounter = index < storedCounter,
        )
    }
    return rows
}

/**
 * #649: the single row of a standalone-address pub, which has no chain
 * and no derivation path.
 */
internal fun browserStandaloneRow(
    address: String,
    evidence: BrowserEvidence,
    freshness: FreshnessState,
): BrowserRow {
    val (verdict, reason) = browserVerdictOf(address, evidence, freshness)
    return BrowserRow(0, null, address, verdict, reason, browserLabelOf(address, evidence.addrLabels), false)
}

/**
 * #649: the last index the first load covers: the stored counter plus
 * [BROWSER_LOOKAHEAD], and at least one full page, clamped so the
 * arithmetic cannot overflow.
 */
internal fun browserInitialEnd(storedCounter: Int): Int {
    val counter = storedCounter.coerceAtLeast(0).toLong()
    val end = maxOf(counter + BROWSER_LOOKAHEAD, (BROWSER_PAGE_SIZE - 1).toLong())
    return end.coerceAtMost(BROWSER_MAX_INDEX.toLong()).toInt()
}

/** #649: the last index of the next page after [loadedEnd], or null at the end of the chain. */
internal fun browserNextPageEnd(loadedEnd: Int): Int? {
    if (loadedEnd >= BROWSER_MAX_INDEX) return null
    return (loadedEnd.toLong() + BROWSER_PAGE_SIZE).coerceAtMost(BROWSER_MAX_INDEX.toLong()).toInt()
}

/**
 * #649: whether Copy and Share are offered for [row]. A displayed
 * address is always copyable and shareable, whatever its verdict and
 * whatever the sync state; only a row with no address has nothing to
 * copy.
 */
internal fun browserRowActionable(row: BrowserRow): Boolean = !row.address.isNullOrEmpty()
