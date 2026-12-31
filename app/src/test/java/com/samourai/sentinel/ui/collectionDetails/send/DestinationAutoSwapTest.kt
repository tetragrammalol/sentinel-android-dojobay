package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application

/**
 * Unit tests for [evaluateDestinationReuse] and [buildDestinationSwapCardModel]
 * covering the agreed auto-swap spec and edge cases with real derived keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DestinationAutoSwapTest {

    private val main: NetworkParameters = MainNetParams.get()

    private val cardText: DestinationSwapCardText
        get() = destinationSwapCardText(androidx.test.core.app.ApplicationProvider.getApplicationContext())

    private fun accountPub(seedByte: Int, purpose: Int, account: Int, magic: Int): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(account, true),
        )
        return XPUB.makeXPUB(magic, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private fun bip84(pub: String, chain: Int, index: Int): String =
        SegwitAddress(HD_Account(main, pub, "", 0).getChain(chain).getAddressAt(index).ecKey.pubKey, main).bech32AsString

    private val depositZpub = accountPub(9, 84, 0, XPUB.MAGIC_ZPUB)
    private val secondDepositZpub = accountPub(17, 84, 0, XPUB.MAGIC_ZPUB)
    private val postmixZpub = accountPub(9, 84, WhirlpoolAccount.POSTMIX.number, XPUB.MAGIC_ZPUB)

    private val depositPub = PubKeyModel(
        pubKey = depositZpub,
        label = "Deposit BIP84",
        type = AddressTypes.BIP84,
        account_index = 5,
    )

    private val postmixPub = PubKeyModel(
        pubKey = postmixZpub,
        label = "Postmix",
        type = AddressTypes.BIP84,
        account_index = 3,
    )

    private val usedDepositAddr = bip84(depositZpub, 0, 2)
    private val handedOutDepositAddr = bip84(depositZpub, 0, 7)
    private val unusedDepositAddr = bip84(depositZpub, 0, 10)
    private val freshDepositAddr = bip84(depositZpub, 0, 12)
    private val usedPostmixAddr = bip84(postmixZpub, 0, 1)
    private val externalAddr = bip84(accountPub(42, 84, 0, XPUB.MAGIC_ZPUB), 0, 0)

    private val savingsCollection = PubKeyCollection(
        id = "col-savings",
        collectionLabel = "Savings",
        pubs = arrayListOf(depositPub, postmixPub),
        isImportFromWallet = true,
    )

    private fun scriptOf(addr: String): ByteArray = scriptForAddress(addr, main)

    @Test
    fun usedOwnReceiveAddressAutoSwapsAndOffersKeepOriginal() {
        val match = OwnOutputMatch(
            collectionId = savingsCollection.id,
            collectionLabel = "Savings",
            pubKey = depositZpub,
            chain = 0,
            index = 2,
            account = 0,
        )
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> FreshWalkOutcome.Found(freshDepositAddr, 12) },
        ) }

        assertTrue(status is DestinationSwapStatus.AutoSwapped)
        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertEquals(usedDepositAddr, swapped.originalAddress)
        assertEquals(freshDepositAddr, swapped.freshAddress)
        assertEquals(12, swapped.freshIndex)
        assertEquals(DestinationSwapReason.RECEIVED_FUNDS, swapped.reason)

        val card = buildDestinationSwapCardModel(cardText, swapped)!!
        assertEquals("Switched to a fresh address", card.title)
        assertEquals("Keep original address", card.actionLabel)
        assertEquals(usedDepositAddr, card.originalAddress)
        assertEquals(freshDepositAddr, card.freshAddress)
        assertFalse(card.body.contains("—"))
    }

    @Test
    fun sharedButUnpaidAddressUsesAlreadySharedWording() {
        val match = OwnOutputMatch(
            collectionId = savingsCollection.id,
            collectionLabel = "Savings",
            pubKey = depositZpub,
            chain = 0,
            index = 7,
            account = 0,
        )
        val status = runBlocking { evaluateDestinationReuse(
            address = handedOutDepositAddr,
            script = scriptOf(handedOutDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> emptySet() },
            isLabelled = { it == handedOutDepositAddr },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> FreshWalkOutcome.Found(freshDepositAddr, 12) },
        ) }

        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertEquals(DestinationSwapReason.HANDED_OUT, swapped.reason)
        val card = buildDestinationSwapCardModel(cardText, swapped)!!
        assertTrue(card.body.contains("This address was already shared."))
    }

    @Test
    fun usedWhirlpoolPostmixAddressSwapsToFreshDepositAndNamesBothAccounts() {
        val match = OwnOutputMatch(
            collectionId = savingsCollection.id,
            collectionLabel = "Savings",
            pubKey = postmixZpub,
            chain = 0,
            index = 1,
            account = WhirlpoolAccount.POSTMIX.number,
        )
        var walkedPub: String? = null
        val status = runBlocking { evaluateDestinationReuse(
            address = usedPostmixAddr,
            script = scriptOf(usedPostmixAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedPostmixAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { target, _ ->
                walkedPub = target.pub.pubKey
                FreshWalkOutcome.Found(freshDepositAddr, 12)
            },
        ) }

        // Must walk Deposit, never Postmix!
        assertEquals(depositZpub, walkedPub)
        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertEquals(WhirlpoolAccount.POSTMIX, swapped.originalWhirlpool)
        assertEquals(depositZpub, swapped.freshPubKey)

        val card = buildDestinationSwapCardModel(cardText, swapped)!!
        assertTrue(card.originalCaption!!.contains("Postmix"))
        assertTrue(card.freshCaption!!.contains("Deposit"))
        assertTrue(card.body.contains("Whirlpool accounts are not for receiving"))
    }

    @Test
    fun whirlpoolWithNoDepositAccountWarnsOnly() {
        val postmixOnly = PubKeyCollection(
            id = "col-pm",
            collectionLabel = "Mix Only",
            pubs = arrayListOf(postmixPub),
            isImportFromWallet = false,
        )
        val match = OwnOutputMatch(
            collectionId = postmixOnly.id,
            collectionLabel = "Mix Only",
            pubKey = postmixZpub,
            chain = 0,
            index = 1,
            account = WhirlpoolAccount.POSTMIX.number,
        )
        val status = runBlocking { evaluateDestinationReuse(
            address = usedPostmixAddr,
            script = scriptOf(usedPostmixAddr),
            matches = listOf(match),
            collections = listOf(postmixOnly),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedPostmixAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> error("must not walk when no Deposit exists") },
        ) }

        val warn = status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.NO_DEPOSIT_ACCOUNT, warn.kind)
        val card = buildDestinationSwapCardModel(cardText, warn)!!
        assertNull(card.actionLabel)
        assertTrue(card.body.contains("no Deposit account"))
    }

    @Test
    fun externalUsedAddressWarnsOnly() {
        val status = runBlocking { evaluateDestinationReuse(
            address = externalAddr,
            script = scriptOf(externalAddr),
            matches = emptyList(),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> emptySet() },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { it == externalAddr },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> error("must not walk external address") },
        ) }

        val warn = status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.EXTERNAL_USED, warn.kind)
        val card = buildDestinationSwapCardModel(cardText, warn)!!
        assertEquals("You paid this address before", card.title)
        assertNull(card.actionLabel)
    }

    @Test
    fun reenteringOriginalAddressOverridesSwapIntoKeptState() {
        val previous = DestinationSwapStatus.AutoSwapped(
            originalAddress = usedDepositAddr,
            originalCollectionId = savingsCollection.id,
            originalCollectionLabel = "Savings",
            originalChain = 0,
            originalIndex = 2,
            originalWhirlpool = null,
            freshAddress = freshDepositAddr,
            freshCollectionId = savingsCollection.id,
            freshCollectionLabel = "Savings",
            freshPubKey = depositZpub,
            freshIndex = 12,
            reason = DestinationSwapReason.RECEIVED_FUNDS,
        )
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = listOf(
                OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 2, 0)
            ),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> FreshWalkOutcome.Found(freshDepositAddr, 12) },
            previousSwap = previous,
            scriptKeyOf = { ownScriptKey(scriptOf(it)) },
        ) }

        val kept = status as DestinationSwapStatus.KeptOriginal
        assertTrue(kept.keptViaReentry)
        assertEquals(usedDepositAddr, kept.originalAddress)
        assertNotNull(kept.target)
        val card = buildDestinationSwapCardModel(cardText, kept)!!
        assertEquals("You're using the original address", card.title)
        assertEquals("Use fresh address", card.actionLabel)
    }

    @Test
    fun bip21OwnAddressSwapsAndAddsPaymentRequestNote() {
        val match = OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 2, 0)
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> FreshWalkOutcome.Found(freshDepositAddr, 12) },
            fromBip21Request = true,
        ) }

        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertTrue(swapped.fromBip21Request)
        val card = buildDestinationSwapCardModel(cardText, swapped)!!
        assertEquals("This payment request asked for the original address.", card.extraNote)
    }

    @Test
    fun multipleDistinctCollectionsKeepAddressAndWarn() {
        val otherCol = PubKeyCollection(
            id = "col-other",
            collectionLabel = "Vault",
            pubs = arrayListOf(
                PubKeyModel(pubKey = secondDepositZpub, label = "Deposit", type = AddressTypes.BIP84, account_index = 2)
            ),
            isImportFromWallet = false,
        )
        val matches = listOf(
            OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 2, 0),
            OwnOutputMatch(otherCol.id, "Vault", secondDepositZpub, 0, 2, 0),
        )
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = matches,
            collections = listOf(savingsCollection, otherCol),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> error("must not guess across distinct collections") },
        ) }

        val warn = status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.MULTIPLE_COLLECTIONS, warn.kind)
        assertEquals(listOf("Savings", "Vault"), warn.collectionLabels)
        val card = buildDestinationSwapCardModel(cardText, warn)!!
        assertTrue(card.body.contains("Savings, Vault"))
    }

    @Test
    fun offlineOrSyncingSwapsImmediatelyAndCarriesNonBlockingFreshness() {
        val match = OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 2, 0)
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.SYNCING },
            lastSyncOf = { 1_700_000_000_000L },
            walkFresh = { _, _ -> FreshWalkOutcome.Found(freshDepositAddr, 12) },
        ) }

        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertEquals(FreshnessState.SYNCING, swapped.freshness)
        val card = buildDestinationSwapCardModel(cardText, swapped, syncNoteText = "Savings is syncing now.")!!
        assertEquals("Savings is syncing now.", card.syncNote)
    }

    @Test
    fun singleWatchedAddressWarnsOnly() {
        val singleCol = PubKeyCollection(
            id = "col-single",
            collectionLabel = "Cold Addr",
            pubs = arrayListOf(PubKeyModel(pubKey = externalAddr, label = "Addr", type = AddressTypes.ADDRESS)),
            isImportFromWallet = false,
        )
        val match = OwnOutputMatch(singleCol.id, "Cold Addr", externalAddr, null, null, null)
        val status = runBlocking { evaluateDestinationReuse(
            address = externalAddr,
            script = scriptOf(externalAddr),
            matches = listOf(match),
            collections = listOf(singleCol),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(externalAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> error("cannot walk single address") },
        ) }

        val warn = status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.SINGLE_ADDRESS, warn.kind)
    }

    @Test
    fun exhaustedWalkWarnsOnlyInsteadOfBlocking() {
        val match = OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 2, 0)
        val status = runBlocking { evaluateDestinationReuse(
            address = usedDepositAddr,
            script = scriptOf(usedDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> setOf(usedDepositAddr) },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, _ -> FreshWalkOutcome.Unavailable },
        ) }

        val warn = status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.NO_FRESH_ADDRESS, warn.kind)
    }

    @Test
    fun duplicateOwnBatchPaymentSwapsEvenWhenAddressItselfIsUnused() {
        val match = OwnOutputMatch(savingsCollection.id, "Savings", depositZpub, 0, 10, 0)
        val status = runBlocking { evaluateDestinationReuse(
            address = unusedDepositAddr,
            script = scriptOf(unusedDepositAddr),
            matches = listOf(match),
            collections = listOf(savingsCollection),
            activeIsTestnet = false,
            historyOf = { _, _ -> emptySet() },
            isLabelled = { false },
            isRecentlyPaid = { false },
            isExternalUsed = { false },
            syncStateOf = { FreshnessState.CONFIRMED },
            walkFresh = { _, excluded ->
                assertTrue(unusedDepositAddr in excluded)
                FreshWalkOutcome.Found(freshDepositAddr, 12)
            },
            duplicateOfOtherPayment = true,
        ) }

        val swapped = status as DestinationSwapStatus.AutoSwapped
        assertEquals(DestinationSwapReason.DUPLICATE_OWN, swapped.reason)
        assertEquals(freshDepositAddr, swapped.freshAddress)
    }
}
