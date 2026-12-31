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

/**
 * Dojo's receive look-ahead (gap limit). Dojo derives and watches the
 * receive chain from index 0 through the highest used index plus its
 * gap, so with the stored receive counter (Dojo's next unused index,
 * highest used plus one) it has checked every index below
 * counter + gap. The gap is set by the Dojo operator: Dojo's example
 * configuration uses 20, and the Docker defaults ship 100 or more.
 * This app cannot read the operator's value, so the browser assumes
 * the smallest of these, 20, the same as [AddressFactory.LOOKAHEAD_GAP].
 */
internal const val DOJO_RECEIVE_GAP = 20

/**
 * The most indices one derivation call handles, and the most rows the
 * first load derives. Keeps a large or corrupt stored counter from
 * deriving the whole chain in one batch.
 */
internal const val BROWSER_MAX_DERIVE = 200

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
    /** True when another screen holds this address right now (see [BrowserVerdict.USED]). */
    val heldByOtherScreen: Boolean = false,
)

/**
 * #649: whether Dojo's own scan covers [index]: it lies below the
 * stored receive counter plus [DOJO_RECEIVE_GAP]. Computed in Long so a
 * counter near Int.MAX_VALUE cannot overflow.
 */
internal fun browserInsideDojoWindow(index: Int, storedCounter: Int): Boolean =
    index.toLong() < storedCounter.coerceAtLeast(0).toLong() + DOJO_RECEIVE_GAP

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
 * #649: the verdict for one derived [address] at [index]. Local
 * evidence of use (history, a handed-out label, a reservation held by
 * another screen, a payment this app just broadcast) marks it used
 * whatever the sync state, because that evidence is positive. Without
 * such evidence the row is fresh only when [freshness] is CONFIRMED
 * and, unless [standalone], the index is inside the window Dojo's scan
 * covers ([browserInsideDojoWindow]); otherwise it is not confirmed,
 * never fresh. A standalone address has no chain, so no window applies.
 *
 * A reservation is kept apart from synced history: when the address is
 * held by another screen and has no history, label or recent payment
 * of its own, [heldByOtherScreen] is true so the row does not claim it
 * was seen in synced history.
 */
internal data class BrowserJudgement(
    val verdict: BrowserVerdict,
    val reason: FreshnessReason?,
    val heldByOtherScreen: Boolean = false,
)

internal fun browserVerdictOf(
    address: String,
    evidence: BrowserEvidence,
    freshness: FreshnessState,
    index: Int = 0,
    storedCounter: Int = 0,
    standalone: Boolean = false,
): BrowserJudgement {
    val reason = freshnessOf(
        address,
        evidence.historyAddresses,
        isLabelled = { it in evidence.labelledAddresses },
        isRecentlyPaid = evidence.isRecentlyPaid,
    )
    if (reason != null) return BrowserJudgement(BrowserVerdict.USED, reason)
    val reserved = address in evidence.reservedAddresses ||
        (isBech32Text(address) && evidence.reservedAddresses.any { it.equals(address, ignoreCase = true) })
    if (reserved) return BrowserJudgement(BrowserVerdict.USED, null, heldByOtherScreen = true)
    val verified = freshness == FreshnessState.CONFIRMED &&
        (standalone || browserInsideDojoWindow(index, storedCounter))
    return if (verified) {
        BrowserJudgement(BrowserVerdict.FRESH, null)
    } else {
        BrowserJudgement(BrowserVerdict.NOT_CONFIRMED, null)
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
    // Sizes in Long: to - from + 1 overflows Int at the top of the range.
    // One call derives at most BROWSER_MAX_DERIVE indices; callers page.
    val count = (to.toLong() - from.toLong() + 1).coerceAtMost(BROWSER_MAX_DERIVE.toLong()).toInt()
    val last = from + count - 1
    val rows = ArrayList<BrowserRow>(count)
    for (index in from..last) {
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
        val judged = browserVerdictOf(derived, evidence, freshness, index, storedCounter)
        rows += BrowserRow(
            index = index,
            path = pathText,
            address = derived,
            verdict = judged.verdict,
            usedReason = judged.reason,
            label = browserLabelOf(derived, evidence.addrLabels),
            belowCounter = index < storedCounter,
            heldByOtherScreen = judged.heldByOtherScreen,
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
    val judged = browserVerdictOf(address, evidence, freshness, standalone = true)
    return BrowserRow(
        0, null, address, judged.verdict, judged.reason, browserLabelOf(address, evidence.addrLabels), false,
        heldByOtherScreen = judged.heldByOtherScreen,
    )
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

/**
 * #649: the first index the first load derives. Normally 0. When the
 * stored counter is large, the window ends at [browserInitialEnd] and
 * keeps at most [BROWSER_MAX_DERIVE] rows, so the first load stays
 * bounded and still shows the stored counter and the look-ahead past
 * it. Earlier indices are reached with Load earlier addresses.
 */
internal fun browserInitialStart(storedCounter: Int): Int {
    val end = browserInitialEnd(storedCounter).toLong()
    return (end - BROWSER_MAX_DERIVE + 1).coerceAtLeast(0L).toInt()
}

/** #649: the first index of the page before [loadedStart], or null at index 0. */
internal fun browserPreviousPageStart(loadedStart: Int): Int? {
    if (loadedStart <= 0) return null
    return (loadedStart.toLong() - BROWSER_PAGE_SIZE).coerceAtLeast(0L).toInt()
}

/**
 * #649: rows already shown, with every Fresh verdict lowered to Not
 * confirmed. Used when freshness is no longer confirmed, so no row
 * keeps claiming Fresh next to the advisory.
 */
internal fun browserDowngradeFresh(rows: List<BrowserRow>): List<BrowserRow> =
    if (rows.none { it.verdict == BrowserVerdict.FRESH }) {
        rows
    } else {
        rows.map { if (it.verdict == BrowserVerdict.FRESH) it.copy(verdict = BrowserVerdict.NOT_CONFIRMED) else it }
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
