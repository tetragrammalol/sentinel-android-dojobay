package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessReason
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #649: the receive address browser's pure row, verdict and paging
 * logic. Derivation and path rendering are injected, so no network
 * parameters are needed.
 */
class ReceiveAddressBrowserTest {

    private val pub = PubKeyModel(pubKey = "xpub-test", label = "Deposit", type = AddressTypes.BIP84, account_index = 3)

    private fun rows(
        evidence: BrowserEvidence,
        freshness: FreshnessState,
        from: Int = 0,
        to: Int = 5,
        derive: (Int) -> String? = { "a$it" },
    ) = browserRows(
        pub = pub,
        testnet = false,
        from = from,
        to = to,
        evidence = evidence,
        freshness = freshness,
        derive = derive,
        matches = { _, _ -> true },
        path = { "m/84'/0'/0'/0/$it" },
    )

    @Test
    fun rowsCarryIndexPathAndAddress() {
        val list = rows(BrowserEvidence(emptySet(), emptySet()), FreshnessState.CONFIRMED)
        assertEquals(6, list.size)
        assertEquals(0, list[0].index)
        assertEquals("m/84'/0'/0'/0/0", list[0].path)
        assertEquals("a5", list[5].address)
        assertEquals("m/84'/0'/0'/0/5", list[5].path)
    }

    @Test
    fun historyAndLabelsMarkUsedWhenConfirmed() {
        val list = rows(BrowserEvidence(setOf("a1"), setOf("a2")), FreshnessState.CONFIRMED)
        assertEquals(BrowserVerdict.FRESH, list[0].verdict)
        assertEquals(BrowserVerdict.USED, list[1].verdict)
        assertEquals(FreshnessReason.HISTORY, list[1].usedReason)
        assertEquals(BrowserVerdict.USED, list[2].verdict)
        assertEquals(FreshnessReason.LABEL, list[2].usedReason)
    }

    @Test
    fun recentlyPaidMarksUsed() {
        val list = rows(
            BrowserEvidence(emptySet(), emptySet(), isRecentlyPaid = { it == "a4" }),
            FreshnessState.CONFIRMED,
        )
        assertEquals(BrowserVerdict.USED, list[4].verdict)
        assertEquals(FreshnessReason.RECENTLY_PAID, list[4].usedReason)
    }

    @Test
    fun unverifiedFreshnessNeverClaimsFresh() {
        for (state in listOf(
            FreshnessState.SYNCING,
            FreshnessState.FAILED,
            FreshnessState.INCOMPLETE,
            FreshnessState.NOT_SYNCED,
            FreshnessState.CHANGED,
        )) {
            val list = rows(BrowserEvidence(setOf("a0"), emptySet()), state)
            assertEquals(state.name, BrowserVerdict.USED, list[0].verdict)
            for (row in list.drop(1)) {
                assertEquals(state.name, BrowserVerdict.NOT_CONFIRMED, row.verdict)
            }
        }
    }

    @Test
    fun displayedAddressesStayActionableWhateverTheVerdict() {
        for (state in FreshnessState.values()) {
            val list = rows(BrowserEvidence(setOf("a0"), emptySet()), state)
            assertTrue(list.all { browserRowActionable(it) })
        }
        val broken = rows(BrowserEvidence(emptySet(), emptySet()), FreshnessState.CONFIRMED, derive = { null })
        assertTrue(broken.all { it.verdict == BrowserVerdict.UNAVAILABLE })
        assertFalse(broken.any { browserRowActionable(it) })
    }

    @Test
    fun aMismatchedDerivationIsUnavailable() {
        val list = browserRows(
            pub = pub,
            testnet = false,
            from = 0,
            to = 1,
            evidence = BrowserEvidence(emptySet(), emptySet()),
            freshness = FreshnessState.CONFIRMED,
            derive = { "a$it" },
            matches = { _, index -> index != 1 },
            path = { "p$it" },
        )
        assertEquals(BrowserVerdict.FRESH, list[0].verdict)
        assertEquals(BrowserVerdict.UNAVAILABLE, list[1].verdict)
        assertNull(list[1].address)
    }

    @Test
    fun labelsAreShownAndBech32MatchesEitherCase() {
        val labels = mapOf("BC1QABC" to "Savings", "1abc" to "Legacy")
        assertEquals("Savings", browserLabelOf("bc1qabc", labels))
        assertEquals("Legacy", browserLabelOf("1abc", labels))
        assertNull(browserLabelOf("1ABC", labels))
        val list = rows(
            BrowserEvidence(emptySet(), emptySet(), addrLabels = mapOf("a3" to "Rent")),
            FreshnessState.CONFIRMED,
        )
        assertEquals("Rent", list[3].label)
        assertNull(list[2].label)
    }

    @Test
    fun rowsBelowTheStoredCounterAreMarked() {
        val list = rows(BrowserEvidence(emptySet(), emptySet()), FreshnessState.CONFIRMED)
        assertTrue(list[2].belowCounter)
        assertFalse(list[3].belowCounter)
    }

    @Test
    fun firstLoadCoversTheCounterPlusLookaheadAndPagesOn() {
        assertEquals(BROWSER_LOOKAHEAD, browserInitialEnd(0))
        assertEquals(3 + BROWSER_LOOKAHEAD, browserInitialEnd(3))
        assertEquals(Int.MAX_VALUE, browserInitialEnd(Int.MAX_VALUE))
        assertEquals(BROWSER_PAGE_SIZE - 1 + BROWSER_PAGE_SIZE, browserNextPageEnd(BROWSER_PAGE_SIZE - 1))
        assertEquals(Int.MAX_VALUE, browserNextPageEnd(Int.MAX_VALUE - 1))
        assertNull(browserNextPageEnd(Int.MAX_VALUE))
    }

    @Test
    fun standaloneRowHasNoPath() {
        val row = browserStandaloneRow("1abc", BrowserEvidence(emptySet(), emptySet()), FreshnessState.NOT_SYNCED)
        assertNull(row.path)
        assertEquals(BrowserVerdict.NOT_CONFIRMED, row.verdict)
        assertTrue(browserRowActionable(row))
    }

    @Test
    fun standaloneAddressPubIsEligible() {
        val standalone = PubKeyModel(pubKey = "1abc", label = "One", type = AddressTypes.ADDRESS)
        assertTrue(browserPubEligible(standalone, testnet = false))
    }

    // ----- Review follow-ups for PR #888 -----

    private fun judged(
        index: Int,
        counter: Int,
        evidence: BrowserEvidence = BrowserEvidence(emptySet(), emptySet()),
        freshness: FreshnessState = FreshnessState.CONFIRMED,
    ): BrowserRow = browserRows(
                pub = pub,
                testnet = false,
                from = index,
                to = index,
                evidence = evidence,
                freshness = freshness,
                storedCounter = counter,
                derive = { i -> "a$i" },
                matches = { _, _ -> true },
                path = { i -> "p$i" },
            ).single()

    @Test
    fun h1IndicesBeyondDojoLookaheadAreNotConfirmed() {
        // Counter 0: Dojo with a gap of 20 checked indices 0..19 only.
        for (i in 0..19) assertEquals("index $i", BrowserVerdict.FRESH, judged(i, 0).verdict)
        for (i in listOf(20, 21, 40, 59, 100, 1000)) {
            assertEquals("index $i", BrowserVerdict.NOT_CONFIRMED, judged(i, 0).verdict)
        }
        // Counter 3: window ends before 23.
        assertEquals(BrowserVerdict.FRESH, judged(22, 3).verdict)
        assertEquals(BrowserVerdict.NOT_CONFIRMED, judged(23, 3).verdict)
    }

    @Test
    fun h1FirstLoadDoesNotClaimFreshForTheIndexPastTheWindow() {
        val list = browserRows(
            pub = pub, testnet = false, from = 0, to = browserInitialEnd(0),
            evidence = BrowserEvidence(emptySet(), emptySet()), freshness = FreshnessState.CONFIRMED,
            storedCounter = 0, derive = { "a$it" }, matches = { _, _ -> true }, path = { "p$it" },
        )
        assertEquals(BrowserVerdict.NOT_CONFIRMED, list.last().verdict)
        assertEquals(20, list.last().index)
        assertTrue(list.dropLast(1).all { it.verdict == BrowserVerdict.FRESH })
        assertTrue(list.all { browserRowActionable(it) })
    }

    @Test
    fun h1LocalEvidenceBeyondTheWindowStillMarksUsed() {
        val row = judged(40, 0, BrowserEvidence(setOf("a40"), emptySet()))
        assertEquals(BrowserVerdict.USED, row.verdict)
        assertEquals(FreshnessReason.HISTORY, row.usedReason)
        assertTrue(browserRowActionable(row))
    }

    @Test
    fun h1WindowBoundDoesNotOverflowNearIntMax() {
        assertTrue(browserInsideDojoWindow(Int.MAX_VALUE, Int.MAX_VALUE))
        assertTrue(browserInsideDojoWindow(Int.MAX_VALUE, Int.MAX_VALUE - 5))
        assertFalse(browserInsideDojoWindow(20, 0))
        assertTrue(browserInsideDojoWindow(19, 0))
        assertTrue(browserInsideDojoWindow(0, -5))
    }

    @Test
    fun h1StandaloneAddressHasNoLookaheadWindow() {
        val row = browserStandaloneRow("1abc", BrowserEvidence(emptySet(), emptySet()), FreshnessState.CONFIRMED)
        assertEquals(BrowserVerdict.FRESH, row.verdict)
    }

    @Test
    fun m3HugeRangesDoNotOverflowAndStayBounded() {
        var derived = 0
        val list = browserRows(
            pub = pub, testnet = false, from = 0, to = browserInitialEnd(Int.MAX_VALUE),
            evidence = BrowserEvidence(emptySet(), emptySet()), freshness = FreshnessState.CONFIRMED,
            storedCounter = Int.MAX_VALUE, derive = { derived++; "a$it" }, matches = { _, _ -> true }, path = { "p$it" },
        )
        assertEquals(BROWSER_MAX_DERIVE, list.size)
        assertEquals(BROWSER_MAX_DERIVE, derived)
        val tail = browserRows(
            pub = pub, testnet = false, from = Int.MAX_VALUE - 3, to = Int.MAX_VALUE,
            evidence = BrowserEvidence(emptySet(), emptySet()), freshness = FreshnessState.CONFIRMED,
            storedCounter = Int.MAX_VALUE, derive = { "a$it" }, matches = { _, _ -> true }, path = { "p$it" },
        )
        assertEquals(4, tail.size)
        assertEquals(Int.MAX_VALUE, tail.last().index)
    }

    @Test
    fun m3InitialWindowIsBoundedAndKeepsTheCounterVisible() {
        assertEquals(0, browserInitialStart(0))
        assertEquals(0, browserInitialStart(3))
        val start = browserInitialStart(Int.MAX_VALUE)
        val end = browserInitialEnd(Int.MAX_VALUE)
        assertEquals(BROWSER_MAX_DERIVE.toLong(), end.toLong() - start.toLong() + 1)
        val big = 100_000
        assertTrue(browserInitialStart(big) <= big && big <= browserInitialEnd(big))
        assertEquals(BROWSER_MAX_DERIVE.toLong(), browserInitialEnd(big).toLong() - browserInitialStart(big).toLong() + 1)
        assertNull(browserPreviousPageStart(0))
        assertEquals(0, browserPreviousPageStart(5))
        assertEquals(180, browserPreviousPageStart(200))
    }

    @Test
    fun m1DowngradeLowersOnlyFreshRows() {
        val list = rows(BrowserEvidence(setOf("a1"), emptySet()), FreshnessState.CONFIRMED)
        val down = browserDowngradeFresh(list)
        assertEquals(BrowserVerdict.USED, down[1].verdict)
        assertTrue(down.none { it.verdict == BrowserVerdict.FRESH })
        assertEquals(BrowserVerdict.NOT_CONFIRMED, down[0].verdict)
        assertTrue(down.all { browserRowActionable(it) })
    }

    @Test
    fun l1ReservedAddressIsNotReportedAsSyncedHistory() {
        val reserved = BrowserEvidence(emptySet(), emptySet(), reservedAddresses = setOf("a3"))
        val row = rows(reserved, FreshnessState.CONFIRMED)[3]
        assertEquals(BrowserVerdict.USED, row.verdict)
        assertTrue(row.heldByOtherScreen)
        assertNull(row.usedReason)
        val both = rows(BrowserEvidence(setOf("a3"), emptySet(), reservedAddresses = setOf("a3")), FreshnessState.CONFIRMED)[3]
        assertEquals(FreshnessReason.HISTORY, both.usedReason)
        assertFalse(both.heldByOtherScreen)
        val standalone = browserStandaloneRow("1abc", BrowserEvidence(emptySet(), emptySet(), reservedAddresses = setOf("1abc")), FreshnessState.CONFIRMED)
        assertTrue(standalone.heldByOtherScreen)
        assertEquals(BrowserVerdict.USED, standalone.verdict)
    }
}
