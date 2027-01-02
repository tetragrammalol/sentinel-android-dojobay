package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.entity.LabelEntry
import com.samourai.sentinel.data.db.entity.LabelType
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.XPUB
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.net.InetAddress

/**
 * #729 item 3, end to end on the device's own code paths: a typed or
 * pasted destination that is one of our used addresses raises the card
 * with the fresh address previewed by the same walk the swap runs
 * ([SendViewModel.swapToFreshOwnAddress] reuses the picker's walk and
 * its verification); the swap lands on exactly the previewed address,
 * past history, handed-out labels, the counter and the recently-paid
 * list; a kept address shows on the review; nothing ever blocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReusedAddressSwapTest {

    private lateinit var params: NetworkParameters
    private lateinit var spending: Account
    private lateinit var labels: LabelRepository
    private val db: SentinelRoomDb get() = roomDb!!

    /**
     * Every ViewModel here is cleared after its test: SendViewModel
     * observes the process-wide sync bus until onCleared, so an
     * uncleared one (and everything it holds) outlives the test.
     */
    private var viewModels = ViewModelStore()
    private var viewModelCount = 0

    private fun sendViewModel(): SendViewModel =
        ViewModelProvider(
            viewModels,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SendViewModel() as T
            },
        )["send-${viewModelCount++}", SendViewModel::class.java]

    @Before
    fun setUp() {
        ensureRuntime(server.url("/").toString())
        PendingDestinationLabel.reset()
        RecentlyPaidOwnAddresses.reset()
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        params = SentinelState.getNetworkParam()!!
        spending = Account(params, seedByte = 31, receive = 2, change = 3)
        labels = KoinJavaComponent.get(LabelRepository::class.java)
        runBlocking { db.labelEntryDao().deleteAll(labels.currentNetwork()) }
        // every test seeds its own history for the same key
        runBlocking { db.txDao().delete() }
        PubSyncHealth.clearAll()
        // by default the key has synced in this process and no round runs;
        // the freshness tests undo that one thing at a time
        PubSyncHealth.markSynced(spending.pub.pubKey, 1_764_000_000_000L, incompleteHistory = false)
        SyncStateBus.syncState.value = SyncState.Idle
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        PendingDestinationLabel.reset()
        RecentlyPaidOwnAddresses.reset()
    }

    private val outside: String
        get() = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x29 }).pubKey, params).bech32AsString

    // --- the store, as a test sees it ---

    private fun storeRows(): List<LabelEntry> = runBlocking {
        db.labelEntryDao().getAll(labels.currentNetwork())
    }

    private fun rowFor(address: String): LabelEntry? = runBlocking {
        db.labelEntryDao().find(labels.currentNetwork(), LabelType.ADDR.wire, address)
    }

    /** The scripts a broadcast of the reviewed (then signed) transaction would pay. */
    private fun broadcastScripts(vm: SendViewModel): List<ByteArray> {
        val psbt = PSBT.fromBytes(vm.getPsbtBytes()!!, params)
        return psbt.transaction!!.outputs.map { it.scriptBytes }
    }

    /** What the Broadcast screen does after the node accepted [scripts]; waits for the write. */
    private fun broadcastAccepted(scripts: List<ByteArray>): Boolean {
        RecentlyPaidOwnAddresses.recordBroadcast(scripts)
        val scope = CoroutineScope(Dispatchers.IO)
        val job = PendingDestinationLabel.commitOnBroadcast(scripts, scope, labels) ?: return false
        runBlocking { job.join() }
        return true
    }

    // --- the review, composed for real ---

    /** Pick [account]'s receive chain through the own-collection door and wait for the verified walk. */
    private fun pickOwn(vm: SendViewModel, account: Account): String {
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", account.pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertNotNull("the walk must verify a fresh address", vm.destinationWalkIndex())
        return vm.destinationAddress()!!
    }

    /** Compose a real spend paying [destination] on [vm] and take its review snapshot. */
    private fun compose(vm: SendViewModel, destination: String, labelText: String, expectReview: Boolean = true): Boolean {
        val coin = spending.funded(1_000_000L, 0)
        val composer = TransactionComposer().apply { setPubKey(listOf(spending.pub)) }
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                assertTrue(
                    composer.compose(
                        inputUtxos = arrayListOf(coin),
                        inputAddress = destination,
                        inputFee = 1000L,
                        inputAmountSats = 50_000L,
                        explicitSelection = true,
                    )
                )
                fee.await()
            }
        }
        vm.setField("transactionComposer", composer)
        @Suppress("UNCHECKED_CAST")
        (vm.getField("_validSpend") as MutableLiveData<Boolean>).value = true
        vm.setField("address", destination)
        vm.setDestinationLabel(labelText)
        val opened = vm.makeTx()
        assertEquals(expectReview, opened)
        return opened
    }

    private fun externalReview(vm: SendViewModel, labelText: String): String {
        val address = outside
        vm.ownOutputCollections = { emptyList() }
        vm.setField("destination", Destination.External(address))
        compose(vm, address, labelText)
        return address
    }

    private fun build(vm: SendViewModel): TxDiagram {
        vm.buildTxDiagram()
        var diagram: TxDiagram? = null
        waitUntil {
            diagram = vm.txDiagram.value
            diagram != null
        }
        assertNotNull("the diagram must land", diagram)
        return diagram!!
    }

// --- the card ---

    private fun scriptOf(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    /** The collection the matcher and the walk see: [spending]'s key as "Desktop". */
    private fun desktop(lastRefreshed: Long = 0L) =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(spending.pub)).also {
            it.lastRefreshed = lastRefreshed
        }

    private fun seedHistory(vararg addresses: String) = runBlocking {
        db.txDao().insertAll(
            addresses.mapIndexed { i, addr ->
                Tx(
                    hash = "h-$i-$addr", time = 1L, associatedPubKey = spending.pub.pubKey,
                    collectionId = "desktop", version = 1, locktime = 0, result = 1L,
                    inputs = emptyList(), out = listOf(Out(0, 1000L, addr, null)),
                    block_height = 1L, confirmations = 1,
                )
            }
        )
    }

    /** Type [address] into To the way the screen does, and wait for the auto-swap or warning status. */
    private fun pasteStatus(vm: SendViewModel, address: String, expectStatus: Boolean = true): DestinationSwapStatus {
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(address)
        if (expectStatus) waitUntil { vm.destinationSwapStatus.value != DestinationSwapStatus.Unchanged } else waitFor(600)
        return vm.destinationSwapStatus.value ?: DestinationSwapStatus.Unchanged
    }

    /** Pick [spending] as "Desktop" through the picker's door, with its stored last refresh. */
    private fun pickDesktop(vm: SendViewModel): String {
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setOwnDestination("desktop", spending.pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertNotNull("the walk must verify a fresh address", vm.destinationWalkIndex())
        return vm.destinationAddress()!!
    }

    /** What a sync round does to Send: starts, applies the key's answer, ends. */
    private fun syncRound(start: Boolean = true, finish: Boolean = true, apply: () -> Unit = {
        PubSyncHealth.markSynced(spending.pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
    }) {
        if (start) {
            SyncStateBus.syncState.value = SyncState.Syncing(done = 0, total = 1)
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (finish) {
            apply()
            SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
            waitFor(400)
        }
    }

    private fun waitFor(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
    }

    @Test
    fun `a pasted address with history auto-swaps directly to the next fresh address`() {
        val used = spending.receiveAt(0)
        seedHistory(used, spending.receiveAt(2))
        runBlocking { labels.setAddrLabel(spending.receiveAt(3), "Given to Bob") }
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(spending.receiveAt(4))))
        val vm = sendViewModel()
        val swapped = pasteStatus(vm, used) as DestinationSwapStatus.AutoSwapped
        assertEquals(DestinationSwapReason.RECEIVED_FUNDS, swapped.reason)
        assertEquals(0, swapped.originalChain)
        assertEquals(0, swapped.originalIndex)
        assertEquals("Desktop", swapped.originalCollectionLabel)
        assertEquals(spending.receiveAt(5), swapped.freshAddress)
        assertEquals(5, swapped.freshIndex)
        assertEquals(FreshnessState.CONFIRMED, swapped.freshness)
        assertEquals(5, vm.destinationWalkIndex())
        assertEquals(swapped.freshAddress, vm.destinationAddress())
        assertTrue(vm.lastConfirmedWasSwap())
    }

    @Test
    fun `below the counter with no history auto-swaps as already shared`() {
        val vm = sendViewModel()
        val swapped = pasteStatus(vm, spending.receiveAt(1)) as DestinationSwapStatus.AutoSwapped
        assertEquals(DestinationSwapReason.HANDED_OUT, swapped.reason)
        assertEquals(spending.receiveAt(2), swapped.freshAddress)
    }

    @Test
    fun `a fresh own address or an outside address leaves status unchanged`() {
        val vm = sendViewModel()
        assertEquals(DestinationSwapStatus.Unchanged, pasteStatus(vm, spending.receiveAt(2), expectStatus = false))
        assertEquals(DestinationSwapStatus.Unchanged, pasteStatus(vm, outside, expectStatus = false))
    }

    @Test
    fun `a failed last sync still auto-swaps immediately and records last good sync`() {
        PubSyncHealth.markFailed(spending.pub.pubKey, SyncFailureKind.TRANSPORT)
        try {
            val vm = sendViewModel()
            val swapped = pasteStatus(vm, spending.receiveAt(0)) as DestinationSwapStatus.AutoSwapped
            assertEquals(FreshnessState.FAILED, swapped.freshness)
            assertEquals(1_764_000_000_000L, swapped.lastGoodSync)
            assertEquals(spending.receiveAt(2), swapped.freshAddress)
            assertEquals(2, vm.destinationWalkIndex())
        } finally {
            PubSyncHealth.clear(spending.pub.pubKey)
        }
    }

    @Test
    fun `keeping the original address switches back and the review says it pays a used address`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        assertTrue(pasteStatus(vm, used) is DestinationSwapStatus.AutoSwapped)
        vm.keepOriginalDestination()
        assertTrue(vm.destinationSwapStatus.value is DestinationSwapStatus.KeptOriginal)
        assertEquals(used, vm.destinationAddress())
        assertTrue(pasteStatus(vm, used) is DestinationSwapStatus.KeptOriginal)
        compose(vm, used, "")
        val diagram = build(vm)
        val line = diagram.reusedAddresses.single()
        assertEquals(used, line.address)
        assertEquals(ReuseReason.RECEIVED_FUNDS, line.reason)
        assertEquals("Desktop", line.collectionLabel)
    }

    @Test
    fun `a picked own destination raises no card and no review line`() {
        val vm = sendViewModel()
        val picked = pickOwn(vm, spending)
        vm.ownOutputCollections = { listOf(desktop()) }
        waitFor(400)
        assertNull(vm.reusedAddress.value)
        compose(vm, picked, "")
        assertTrue(build(vm).reusedAddresses.isEmpty())
    }

    @Test
    fun `an outside destination has no review line`() {
        val vm = sendViewModel()
        externalReview(vm, "")
        assertTrue(build(vm).reusedAddresses.isEmpty())
    }

    // --- #729: when Sentinel cannot confirm an address is unused ---

    @Test
    fun `a pick before any sync in this process says it could not be confirmed, and walks anyway`() {
        // the process-death gap: the recently-paid list is empty again and the
        // key has not synced since launch
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(spending.receiveAt(2), picked)
        val note = vm.destinationFreshness.value!!
        assertEquals(FreshnessState.NOT_SYNCED, note.state)
        assertEquals("Desktop", note.collectionLabel)
        assertEquals("nothing was proven in this process, so the time is never", 0L, note.lastGoodSync)
    }

    @Test
    fun `a confirmed pick has no note and no review line`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertNull(vm.destinationFreshness.value)
        compose(vm, picked, "")
        assertTrue(build(vm).unconfirmedFreshness.isEmpty())
    }

    @Test
    fun `a pick while a sync runs says syncing, and the note clears once the finished sync confirms the same address`() {
        syncRound(finish = false)
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value!!.state)
        // the round ends with this key applied and nothing new seen
        syncRound(start = false)
        waitUntil { vm.destinationFreshness.value == null }
        assertNull("the same address came out again: confirmed", vm.destinationFreshness.value)
        assertEquals(picked, vm.destinationAddress())
    }

    @Test
    fun `a sync that finishes and shows the picked address was used swaps To to the next fresh address before compose`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(FreshnessState.NOT_SYNCED, vm.destinationFreshness.value!!.state)
        // the first sync of the session shows the picked index already received funds
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitUntil { vm.autoSwapAdvisory.value != null }
        assertNotEquals("To moves to the next fresh address", picked, vm.destinationAddress())
        assertEquals(spending.receiveAt(3), vm.destinationAddress())
        assertEquals("Desktop", vm.autoSwapAdvisory.value)
        assertEquals(R.string.send_freshness_autoswapped, vm.destinationNotice.value)
        assertNull("no stale-address note beside the swapped address", vm.destinationFreshness.value)
        // a later round confirms the swapped address: no second swap, no loop
        val swapped = vm.destinationAddress()
        syncRound()
        assertEquals(swapped, vm.destinationAddress())
        assertEquals("Desktop", vm.autoSwapAdvisory.value)
        // typing another destination drops the advisory
        vm.setDestinationAddress(outside)
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `before compose, a used picked address with no verified fresh address keeps To and says it may have been used since`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        // the re-walk finds a next address, but it cannot be re-derived
        vm.walkAddressVerified = { _, _, _ -> false }
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitUntil { vm.destinationFreshness.value?.state == FreshnessState.CHANGED }
        assertEquals(FreshnessState.CHANGED, vm.destinationFreshness.value!!.state)
        assertEquals("no verified fresh address: To stays", picked, vm.destinationAddress())
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `after compose, a full sync that finds the reviewed address used warns on the review and never swaps`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        val reviewed = vm.getPsbtBytes()!!.copyOf()
        assertNotEquals("no warning before the payment is seen", OfferReviewState.STALE, vm.offerReview.value)
        seedHistory(picked)
        syncRound()
        waitUntil { vm.offerReview.value == OfferReviewState.STALE }
        assertEquals(OfferReviewState.STALE, vm.offerReview.value)
        assertEquals("the reviewed destination stays", picked, vm.destinationAddress())
        assertTrue("the composed PSBT is untouched", reviewed.contentEquals(vm.getPsbtBytes()))
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `a sync that fails refreshes the note to failed rather than clearing it`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        pickDesktop(vm)
        syncRound(finish = false)
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value!!.state)
        syncRound(start = false) {
            PubSyncHealth.markFailed(spending.pub.pubKey, SyncFailureKind.TRANSPORT)
        }
        assertEquals(FreshnessState.FAILED, vm.destinationFreshness.value!!.state)
    }

    @Test
    fun `typing another destination or picking again drops the note`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        pickDesktop(vm)
        assertNotNull(vm.destinationFreshness.value)
        vm.setDestinationAddress(outside)
        assertNull(vm.destinationFreshness.value)
        // (the walked index of the first pick still stands, so wait on the note itself)
        vm.setOwnDestination("desktop", spending.pub)
        waitUntil { vm.destinationFreshness.value != null }
        assertNotNull(vm.destinationFreshness.value)
        PubSyncHealth.markSynced(spending.pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        vm.setOwnDestination("desktop", spending.pub)
        assertNull("a new pick drops the old note at once", vm.destinationFreshness.value)
        waitFor(500)
        assertNull("a fresh walk against a synced key has nothing to say", vm.destinationFreshness.value)
    }

    @Test
    fun `an unconfirmed pick says so on the review`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        val line = build(vm).unconfirmedFreshness.single()
        assertEquals(FreshnessState.NOT_SYNCED, line.state)
        assertEquals("Desktop", line.collectionLabel)
    }

    @Test
    fun `an unconfirmed swap says so, and a history page lost in the last sync counts too`() {
        PubSyncHealth.markSynced(spending.pub.pubKey, 1L, incompleteHistory = true)
        val vm = sendViewModel()
        val swapped = pasteStatus(vm, spending.receiveAt(0)) as DestinationSwapStatus.AutoSwapped
        assertEquals(FreshnessState.INCOMPLETE, swapped.freshness)
        assertEquals(FreshnessState.INCOMPLETE, vm.destinationFreshness.value!!.state)
    }

    @Test
    fun `the swap status refreshes in place when a sync starts and when it finishes`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val swapped = pasteStatus(vm, spending.receiveAt(0)) as DestinationSwapStatus.AutoSwapped
        assertEquals(FreshnessState.NOT_SYNCED, swapped.freshness)
        syncRound(finish = false)
        waitUntil { (vm.destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped)?.freshness == FreshnessState.SYNCING }
        assertEquals(FreshnessState.SYNCING, (vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped).freshness)
        syncRound(start = false)
        waitUntil { (vm.destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped)?.freshness == FreshnessState.CONFIRMED }
        val after = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(FreshnessState.CONFIRMED, after.freshness)
        assertEquals(spending.receiveAt(2), after.freshAddress)
    }

    @Test
    fun `a kept address stays kept after a sync`() {
        val vm = sendViewModel()
        assertTrue(pasteStatus(vm, spending.receiveAt(0)) is DestinationSwapStatus.AutoSwapped)
        vm.keepOriginalDestination()
        syncRound()
        assertTrue(vm.destinationSwapStatus.value is DestinationSwapStatus.KeptOriginal)
    }

    @Test
    fun `Use fresh address after Keep original walks to the latest fresh address`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val first = pasteStatus(vm, used) as DestinationSwapStatus.AutoSwapped
        assertEquals(2, first.freshIndex)
        vm.keepOriginalDestination()
        assertEquals(used, vm.destinationAddress())
        runBlocking { labels.setAddrLabel(spending.receiveAt(2), "Given to Bob") }
        vm.useFreshAfterKeepDestination()
        waitUntil { (vm.destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped)?.freshIndex == 3 }
        assertEquals(3, vm.destinationWalkIndex())
        assertEquals(spending.receiveAt(3), vm.destinationAddress())
    }

    // --- L2: stale-card guard, pre-walk freshness ---

    @Test
    fun `a card computed for an address that left To is dropped on the main thread`() {
        // X2: the scan finishes while To changes, before its card is posted
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(used)
        // the main looper stays paused: the card's post is queued, not run
        Thread.sleep(700)
        vm.setField("destination", Destination.External(outside))
        shadowOf(Looper.getMainLooper()).idle()
        waitFor(300)
        assertNull("a card for a destination that is gone must not show", vm.reusedAddress.value)
    }

    @Test
    fun `an account switch while the card is being worked out leaves no card on the empty To`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(used)
        Thread.sleep(700)
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        }
        vm.setPublicKey(spending.pub, owner, desktop())
        shadowOf(Looper.getMainLooper()).idle()
        waitFor(300)
        assertNull(vm.reusedAddress.value)
        assertEquals(Destination.External(""), vm.getField("destination"))
    }

    @Test
    fun `a round that was running when the walk began still counts after it ended`() {
        // X5: before = syncing, after = confirmed (the round ended mid-walk)
        var reads = 0
        val vm = sendViewModel()
        vm.walkFreshnessState = { if (reads++ == 0) FreshnessState.SYNCING else FreshnessState.CONFIRMED }
        pickDesktop(vm)
        waitUntil { vm.destinationFreshness.value != null }
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value?.state)
    }

    @Test
    fun `a round that started during the walk counts too`() {
        var reads = 0
        val vm = sendViewModel()
        vm.walkFreshnessState = { if (reads++ == 0) FreshnessState.CONFIRMED else FreshnessState.SYNCING }
        pickDesktop(vm)
        waitUntil { vm.destinationFreshness.value != null }
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value?.state)
    }

    @Test
    fun `the note's last synced time is the last proven sync, not a stored time an unproven round moved`() {
        // the round applied the key (lastRefreshed moved) but could not prove it
        PubSyncHealth.markUnconfirmed(spending.pub.pubKey)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_765_500_000_000L)) }
        vm.setDestinationAddress(spending.receiveAt(0))
        waitUntil { vm.destinationSwapStatus.value is DestinationSwapStatus.AutoSwapped }
        val card = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(FreshnessState.INCOMPLETE, card.freshness)
        assertEquals(1_764_000_000_000L, card.lastGoodSync)
    }

    // --- I7: two Send screens do not land on one fresh address ---

    @Test
    fun `a second screen's pick walks past the address the first screen holds`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        val first = pickDesktop(vm1)
        assertEquals(spending.receiveAt(2), first)
        val second = pickDesktop(vm2)
        assertEquals("the held address is skipped", spending.receiveAt(3), second)
        assertEquals(3, vm2.destinationWalkIndex())
    }

    @Test
    fun `two picks at the same moment do not land on one address`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        vm1.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm2.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm1.setOwnDestination("desktop", spending.pub)
        vm2.setOwnDestination("desktop", spending.pub)
        waitUntil { vm1.destinationWalkIndex() != null && vm2.destinationWalkIndex() != null }
        assertNotNull(vm1.destinationAddress())
        assertNotNull(vm2.destinationAddress())
        assertNotEquals(vm1.destinationAddress(), vm2.destinationAddress())
    }

    @Test
    fun `a screen that leaves the address lets the next screen have it`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        assertEquals(spending.receiveAt(2), pickDesktop(vm1))
        vm1.setField("destination", Destination.External(outside))
        assertEquals(spending.receiveAt(2), pickDesktop(vm2))
    }

    @Test
    fun `a screen's own re-pick is not blocked by its own hold`() {
        val vm = sendViewModel()
        assertEquals(spending.receiveAt(2), pickDesktop(vm))
        vm.setOwnDestination("desktop", spending.pub)
        waitFor(500)
        assertEquals(spending.receiveAt(2), vm.destinationAddress())
    }

    @Test
    fun `a holder that is unregistered or has nothing in To holds nothing`() {
        var held: String? = "addr-1"
        val a = OwnAddressReservations.register { held }
        val b = OwnAddressReservations.register { null }
        assertEquals(setOf("addr-1"), OwnAddressReservations.heldByOthers(b))
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(a))
        held = null
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(b))
        held = "addr-2"
        OwnAddressReservations.unregister(a)
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(b))
    }


    // --- L3: a swap that cannot land leaves the typed address alone ---

    @Test
    fun `when walk cannot verify or finds no fresh address, To keeps the typed address with WarningOnly`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.walkAddressVerified = { _, _, _ -> false }
        val status = pasteStatus(vm, used)
        assertTrue(status is DestinationSwapStatus.WarningOnly)
        assertEquals(DestinationWarningKind.NO_FRESH_ADDRESS, (status as DestinationSwapStatus.WarningOnly).kind)
        assertEquals(Destination.External(used), vm.getField("destination"))
        assertNull(vm.destinationWalkIndex())
    }

    @Test
    fun `freshness sentences name a collection as name collection, without doubling it`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("w collection", freshnessCollectionName(ctx, "w"))
        assertEquals("Desktop collection", freshnessCollectionName(ctx, " Desktop "))
        assertEquals("Savings Collection", freshnessCollectionName(ctx, "Savings Collection"))
        assertEquals("my collections", freshnessCollectionName(ctx, "my collections"))
        assertEquals("collection", freshnessCollectionName(ctx, "collection"))
        assertEquals("one of your collections", freshnessCollectionName(ctx, "  "))
        assertEquals("the reuse card keeps the plain label", "w", reuseCollectionName(ctx, "w"))
        val changed = freshnessNoteText(ctx, FreshnessNote(FreshnessState.CHANGED, "w", 0L)) { "never" }
        assertTrue(changed, changed.startsWith("A sync of w collection finished after this address was picked"))
        val blank = freshnessNoteText(ctx, FreshnessNote(FreshnessState.SYNCING, "", 0L)) { "never" }
        assertTrue(blank, blank.contains("one of your collections is syncing now"))
    }

    @Test
    fun `a partial manual edit disarms the picked own destination, so a later sync does not swap it`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        // the screen reports To was edited into a non-empty partial address
        vm.disarmOwnFreshnessForPartialEdit()
        assertNull("the walk record is disarmed", vm.getField("ownWalkRecord"))
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitFor(600)
        assertEquals("no swap after the partial edit", picked, vm.destinationAddress())
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `a full sync finishing while a recompose is in flight leaves the review checking`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        seedHistory(picked)
        syncRound()
        waitUntil { vm.offerReview.value == OfferReviewState.STALE }
        assertEquals(OfferReviewState.STALE, vm.offerReview.value)

        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        vm.recomposeStaleOffer()
        waitUntil { entered.count == 0L }
        assertEquals(OfferReviewState.CHECKING, vm.offerReview.value)
        // a full sync round ends while the recompose walk is held
        syncRound()
        waitFor(600)
        assertEquals("the recompose keeps CHECKING until it finishes", OfferReviewState.CHECKING, vm.offerReview.value)
        release.countDown()
        waitUntil { vm.offerReview.value != OfferReviewState.CHECKING }
        assertNotEquals(OfferReviewState.CHECKING, vm.offerReview.value)
    }

    @Test
    fun `a collection word after a tab, line break or non-breaking space is not doubled`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("Savings\tCollection", freshnessCollectionName(ctx, "Savings\tCollection"))
        assertEquals("Savings\ncollections", freshnessCollectionName(ctx, "Savings\ncollections"))
        assertEquals("Savings\u00A0Collection", freshnessCollectionName(ctx, "Savings\u00A0Collection"))
        assertEquals("my  collections", freshnessCollectionName(ctx, "my  collections"))
        assertEquals("w collection", freshnessCollectionName(ctx, "w"))
    }

    // --- harness ---

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun SendViewModel.setField(name: String, value: Any?) {
        val field = SendViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }

    private fun SendViewModel.getField(name: String): Any? {
        val field = SendViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(this)
    }

    /** A BIP84 account built from a seed, with the app's own derivation for its addresses. */
    private class Account(
        val params: NetworkParameters,
        seedByte: Int,
        receive: Int,
        change: Int,
        account: Int = 0,
    ) {
        val pub: PubKeyModel

        init {
            val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
            val key = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(0, true),
                ),
                ChildNumber(account, true),
            )
            val zpub = XPUB.makeXPUB(
                XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint,
                key.childNumber.i(), key.chainCode, key.pubKey,
            )
            pub = PubKeyModel(
                pubKey = zpub,
                label = "Deposit",
                type = AddressTypes.BIP84,
                account_index = receive,
                change_index = change,
                fingerPrint = "0badf00d",
            )
        }

        private fun at(chain: Int, index: Int): String {
            val key = HD_Account(params, pub.pubKey, "", 0).getChain(chain).getAddressAt(index).ecKey
            return SegwitAddress(key.pubKey, params).bech32AsString
        }

        fun receiveAt(index: Int) = at(0, index)

        fun changeAt(index: Int) = at(1, index)

        fun funded(value: Long, index: Int): Utxo {
            val address = receiveAt(index)
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            val funding = Transaction(params)
            // One dummy OP_TRUE input keeps the legacy serialization unambiguous.
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val txid = funding.hash.toString()
            served[txid] = Hex.toHexString(funding.bitcoinSerialize())
            return Utxo(
                idx = txid,
                addr = address,
                confirmations = 1,
                script = Hex.toHexString(script),
                txHash = txid,
                txOutputN = 0,
                value = value,
                path = "m/0/$index",
                pubKey = pub.pubKey,
            )
        }
    }

    // --- restored drafts ---

    private fun seedRepositoryCollections() {
        val repo = GlobalContext.get().get<CollectionRepository>()
        val field = CollectionRepository::class.java.getDeclaredField("pubKeyCollections")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(repo) as ArrayList<PubKeyCollection>
        synchronized(list) {
            list.clear()
            list.add(desktop(lastRefreshed = 1_764_000_000_000L))
        }
    }

    private fun capture(vm: SendViewModel, label: String = "Studio rent"): SendDraft =
        vm.captureDraft("desktop", "Desktop", label, DraftFeeChoice.Preset(DraftFeePreset.NORMAL))

    @Test
    fun `a restored single draft brings back the swap card for an earlier swap`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        seedRepositoryCollections()
        val vm = sendViewModel()
        val swapped = pasteStatus(vm, used) as DestinationSwapStatus.AutoSwapped
        assertEquals(spending.receiveAt(2), swapped.freshAddress)
        val draft = capture(vm)
        assertEquals(used, draft.payments.single().swappedFromAddress)

        // Leaving the Send screen releases the addresses it held.
        viewModels.clear()
        val restored = sendViewModel()
        restored.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        restored.restoreDraft(draft)
        waitUntil { restored.destinationSwapStatus.value is DestinationSwapStatus.AutoSwapped }
        val card = restored.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(used, card.originalAddress)
        assertEquals(spending.receiveAt(2), card.freshAddress)
        assertEquals(spending.receiveAt(2), restored.destinationAddress())
    }

    @Test
    fun `a restored single draft whose fresh address was used while away swaps again and keeps the first original`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        seedRepositoryCollections()
        val vm = sendViewModel()
        pasteStatus(vm, used) as DestinationSwapStatus.AutoSwapped
        val draft = capture(vm)

        // index 2, the fresh address saved with the draft, is used while away
        seedHistory(spending.receiveAt(2))
        // Leaving the Send screen releases the addresses it held.
        viewModels.clear()
        val restored = sendViewModel()
        restored.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        restored.restoreDraft(draft)
        waitUntil {
            val st = restored.destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped
            st != null && st.freshAddress == spending.receiveAt(3)
        }
        val card = restored.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals("the first original stays on the card", used, card.originalAddress)
        assertEquals(spending.receiveAt(3), restored.destinationAddress())
    }

    @Test
    fun `a restored single draft keeps a kept original address and shows the kept card`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        seedRepositoryCollections()
        val vm = sendViewModel()
        pasteStatus(vm, used) as DestinationSwapStatus.AutoSwapped
        vm.keepOriginalDestination()
        val draft = capture(vm)
        assertEquals(used, draft.payments.single().keptUsedAddress)

        // Leaving the Send screen releases the addresses it held.
        viewModels.clear()
        val restored = sendViewModel()
        restored.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        restored.restoreDraft(draft)
        waitUntil { restored.destinationSwapStatus.value is DestinationSwapStatus.KeptOriginal }
        assertEquals(used, restored.destinationAddress())
    }

    private fun batchDraft(vararg payments: DraftPayment): SendDraft = SendDraft(
        sourceCollectionId = "desktop",
        sourceCollectionName = "Desktop",
        fromPubKey = spending.pub.pubKey,
        fromPubLabel = "Desktop",
        isBatchMode = true,
        payments = payments.toList(),
        feeChoice = DraftFeeChoice.Preset(DraftFeePreset.NORMAL),
    )

    @Test
    fun `a restored batch draft swaps a row whose own address was used while away and keeps its label`() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val draft = batchDraft(
            DraftPayment(address = used, amountSats = 20_000L, label = "Studio rent"),
            DraftPayment(address = spending.receiveAt(5), amountSats = 30_000L, label = "Savings"),
        )
        // Leaving the Send screen releases the addresses it held.
        viewModels.clear()
        val restored = sendViewModel()
        restored.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        restored.restoreDraft(draft)
        waitUntil { restored.batchState.value?.rows?.firstOrNull()?.swapInfo != null }
        val rows = restored.batchState.value!!.rows
        val first = rows[0]
        assertNotNull("the used row must swap", first.swapInfo)
        assertEquals(used, first.swapInfo!!.originalAddress)
        assertTrue("fresh address differs", first.address != used)
        assertEquals("Studio rent", first.label)
        assertEquals(20_000L, first.amountSats)
        assertEquals("Savings", rows[1].label)
        val status = batchRowSwapStatus(first) as DestinationSwapStatus.AutoSwapped
        assertEquals(used, status.originalAddress)
    }

    @Test
    fun `a restored batch draft brings back the swap card of a row swapped before it was saved`() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        val ids = vm.batchState.value!!.rows.map { it.id }
        vm.setBatchRowAddress(ids[0], used, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].swapInfo != null }
        val fresh = vm.batchState.value!!.rows[0].address
        assertTrue(fresh != used)
        val draft = capture(vm)
        assertTrue(draft.isBatchMode)
        assertEquals(used, draft.payments[0].swappedFromAddress)

        // Leaving the Send screen releases the addresses it held.
        viewModels.clear()
        val restored = sendViewModel()
        restored.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        restored.restoreDraft(draft)
        waitUntil { restored.batchState.value?.rows?.firstOrNull()?.swapInfo != null }
        val row = restored.batchState.value!!.rows[0]
        assertEquals(fresh, row.address)
        assertEquals(used, row.swapInfo?.originalAddress)
    }

    @Test
    fun `a shared but unpaid batch row says it was already shared`() {
        seedRepositoryCollections()
        val shared = spending.receiveAt(1)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        val ids = vm.batchState.value!!.rows.map { it.id }
        vm.setBatchRowAddress(ids[0], shared, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].swapInfo != null }
        val status = batchRowSwapStatus(vm.batchState.value!!.rows[0]) as DestinationSwapStatus.AutoSwapped
        assertEquals(DestinationSwapReason.HANDED_OUT, status.reason)
    }

    // --- whirlpool, watched addresses, row removal ---

    private lateinit var postmix: Account

    private fun whirlpoolCollection(withDeposit: Boolean = true): PubKeyCollection {
        postmix = Account(params, seedByte = 31, receive = 3, change = 0, account = WhirlpoolAccount.POSTMIX.number)
        val pubs = arrayListOf<PubKeyModel>()
        if (withDeposit) pubs.add(spending.pub)
        pubs.add(postmix.pub.copy(label = "Postmix"))
        return PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = pubs, isImportFromWallet = true).also {
            it.lastRefreshed = 1_764_000_000_000L
        }
    }

    private fun seedCollections(col: PubKeyCollection) {
        val repo = GlobalContext.get().get<CollectionRepository>()
        val field = CollectionRepository::class.java.getDeclaredField("pubKeyCollections")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(repo) as ArrayList<PubKeyCollection>
        synchronized(list) {
            list.clear()
            list.add(col)
        }
    }

    @Test
    fun `a used Postmix address in a batch row swaps to a fresh Deposit address, never inside Postmix`() {
        val col = whirlpoolCollection()
        seedCollections(col)
        val used = postmix.receiveAt(1)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        vm.enterBatchMode()
        val id = vm.batchState.value!!.rows[0].id
        vm.setBatchRowAddress(id, used, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].swapInfo != null || vm.batchState.value!!.rows[0].batchWarning != null }
        val row = vm.batchState.value!!.rows[0]
        assertNotNull("Postmix row swaps", row.swapInfo)
        assertEquals(spending.pub.pubKey, row.ownPubKey)
        assertTrue("fresh address is a Deposit address", (0..10).any { spending.receiveAt(it) == row.address })
        assertTrue("never a Postmix address", (0..10).none { postmix.receiveAt(it) == row.address })
        val status = batchRowSwapStatus(row) as DestinationSwapStatus.AutoSwapped
        assertEquals(WhirlpoolAccount.POSTMIX, status.originalWhirlpool)
    }

    @Test
    fun `a used Postmix address on single send swaps to a fresh Deposit address`() {
        val col = whirlpoolCollection()
        seedCollections(col)
        val used = postmix.receiveAt(1)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        vm.setDestinationAddress(used)
        waitUntil { vm.destinationSwapStatus.value != DestinationSwapStatus.Unchanged }
        val status = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(spending.pub.pubKey, status.freshPubKey)
        assertEquals(WhirlpoolAccount.POSTMIX, status.originalWhirlpool)
    }

    @Test
    fun `a used Postmix address with no Deposit account warns only on a batch row`() {
        val col = whirlpoolCollection(withDeposit = false)
        seedCollections(col)
        val used = postmix.receiveAt(1)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        vm.enterBatchMode()
        val id = vm.batchState.value!!.rows[0].id
        vm.setBatchRowAddress(id, used, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].batchWarning != null }
        val row = vm.batchState.value!!.rows[0]
        assertEquals(used, row.address)
        assertEquals(DestinationWarningKind.NO_DEPOSIT_ACCOUNT, row.batchWarning?.kind)
    }

    @Test
    fun `a used single watched address on a batch row keeps it and warns only`() {
        val watched = Account(params, seedByte = 55, receive = 0, change = 0).receiveAt(0)
        val col = PubKeyCollection(
            collectionLabel = "Watched",
            id = "watched",
            pubs = arrayListOf(PubKeyModel(pubKey = watched, label = "Watched", type = AddressTypes.ADDRESS)),
        )
        seedCollections(col)
        runBlocking {
            db.txDao().insertAll(listOf(Tx(
                hash = "h-watched", time = 1L, associatedPubKey = watched,
                collectionId = "watched", version = 1, locktime = 0, result = 1L,
                inputs = emptyList(), out = listOf(Out(0, 1000L, watched, null)),
                block_height = 1L, confirmations = 1,
            )))
        }
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        vm.enterBatchMode()
        val id = vm.batchState.value!!.rows[0].id
        vm.setBatchRowAddress(id, watched, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].batchWarning != null }
        val row = vm.batchState.value!!.rows[0]
        assertEquals(watched, row.address)
        assertEquals(DestinationWarningKind.SINGLE_ADDRESS, row.batchWarning?.kind)
    }

    @Test
    fun `removing a swapped batch row and undoing it brings back the same swap card`() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        vm.addBatchPayment()
        val ids = vm.batchState.value!!.rows.map { it.id }
        vm.setBatchRowAddress(ids[0], used, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].swapInfo != null }
        vm.setBatchRowLabel(ids[0], "Studio rent")
        val fresh = vm.batchState.value!!.rows[0].address
        val undo = vm.removeBatchPayment(ids[0])
        assertNotNull(undo)
        assertTrue(vm.batchState.value!!.rows.none { it.id == ids[0] })
        vm.undoRemoveBatchPayment(undo!!)
        waitFor(400)
        val row = vm.batchState.value!!.rows.first { it.id == ids[0] }
        assertEquals(fresh, row.address)
        assertEquals("Studio rent", row.label)
        val status = batchRowSwapStatus(row) as DestinationSwapStatus.AutoSwapped
        assertEquals(used, status.originalAddress)
        assertEquals(fresh, status.freshAddress)
    }

    @Test
    fun `removing a batch row down to one payment carries its swap card to single send`() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        val ids = vm.batchState.value!!.rows.map { it.id }
        vm.setBatchRowAddress(ids[0], used, BatchEntrySource.PASTED)
        waitUntil { vm.batchState.value!!.rows[0].swapInfo != null }
        val fresh = vm.batchState.value!!.rows[0].address
        vm.removeBatchPayment(ids[1])
        waitFor(300)
        assertFalse(vm.isBatchMode())
        val status = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(used, status.originalAddress)
        assertEquals(fresh, status.freshAddress)
        assertEquals(fresh, vm.destinationAddress())
    }

    @Test
    fun `composing while a destination check runs freezes the address and a later reuse finding marks the review stale`() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        vm.setDestinationAddress(used)
        assertTrue("the check reaches the fresh walk", entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        compose(vm, used, "Studio rent")
        val reviewed = vm.getPsbtBytes()!!.copyOf()
        release.countDown()
        waitUntil { vm.offerReview.value == OfferReviewState.STALE }
        assertEquals(OfferReviewState.STALE, vm.offerReview.value)
        assertEquals("the composed destination stays as shown", used, vm.destinationAddress())
        assertTrue("the composed PSBT is untouched", reviewed.contentEquals(vm.getPsbtBytes()))
        val decision = offerReviewDecision(vm.offerReview.value!!)
        assertEquals("Recompose with fresh address", decision.recomposeLabel)
        assertTrue(decision.recomposeEnabled)
    }

    @Suppress("UNCHECKED_CAST")
    private fun fundForRecompose(vm: SendViewModel) {
        vm.dojoPaired = { true }
        (vm.getField("utxos") as ArrayList<Utxo>).apply {
            clear()
            add(spending.funded(1_000_000L, 0))
        }
        vm.setField("enteredAmountSats", 50_000L)
        vm.setField("selectedFee", 1000L)
        val composer = vm.getField("transactionComposer") as TransactionComposer
        vm.viewModelScope.launch { for (ignored in composer.getMinerFee()) Unit }
    }

    @Suppress("UNCHECKED_CAST")
    private fun composeBatchReview(vm: SendViewModel) {
        val coin = spending.funded(1_000_000L, 0)
        val composer = TransactionComposer().apply { setPubKey(listOf(spending.pub)) }
        val payments = vm.batchState.value!!.rows.map {
            TransactionComposer.Payment(
                address = it.address,
                amountSats = it.amountSats ?: 0L,
                spendAll = it.isMax,
            )
        }
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                assertTrue(
                    composer.composePayments(
                        inputUtxos = arrayListOf(coin),
                        payments = payments,
                        inputFee = 1000L,
                        explicitSelection = true,
                    )
                )
                fee.await()
            }
        }
        vm.setField("transactionComposer", composer)
        (vm.getField("_validSpend") as MutableLiveData<Boolean>).value = true
        assertTrue(vm.makeTx())
    }

    private fun pays(vm: SendViewModel, address: String): Boolean =
        broadcastScripts(vm).any { it.contentEquals(scriptOf(address)) }

    private fun lateSingleReview(): SendViewModel {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        try {
            vm.setDestinationAddress(used)
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            compose(vm, used, "Studio rent")
            fundForRecompose(vm)
            val reviewed = vm.getPsbtBytes()!!.copyOf()
            release.countDown()
            waitUntil { vm.offerReview.value == OfferReviewState.STALE }
            assertEquals(OfferReviewState.STALE, vm.offerReview.value)
            assertTrue(reviewed.contentEquals(vm.getPsbtBytes()))
        } finally {
            release.countDown()
        }
        return vm
    }

    private fun lateBatchReview(rows: Int = 1): SendViewModel {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        val usedTwo = spending.receiveAt(1)
        seedHistory(used, usedTwo)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        if (rows > 1) vm.addBatchPayment()
        val ids = vm.batchState.value!!.rows.map { it.id }
        ids.forEach { vm.setBatchRowAmount(it, 30_000L) }
        vm.setBatchRowAddress(ids.last(), outside, BatchEntrySource.TYPED)
        waitFor(200)
        val entered = java.util.concurrent.CountDownLatch(rows)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        try {
            vm.setBatchRowAddress(ids[0], used, BatchEntrySource.PASTED)
            if (rows > 1) vm.setBatchRowAddress(ids[1], usedTwo, BatchEntrySource.TYPED)
            assertTrue("batch checks reach the fresh walk", entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            composeBatchReview(vm)
            fundForRecompose(vm)
            val reviewed = vm.getPsbtBytes()!!.copyOf()
            release.countDown()
            waitUntil {
                vm.offerReview.value == OfferReviewState.STALE &&
                    vm.batchStaleAdvisory.value?.affectedRows?.size == rows
            }
            assertEquals(OfferReviewState.STALE, vm.offerReview.value)
            assertEquals(used, vm.batchState.value!!.rows[0].address)
            assertTrue("the composed batch is untouched", reviewed.contentEquals(vm.getPsbtBytes()))
        } finally {
            release.countDown()
        }
        return vm
    }

    @Test
    fun tappingRecomposeAfterLateSingleFindingPaysFreshAddress() {
        val vm = lateSingleReview()
        val used = spending.receiveAt(0)
        val fresh = spending.receiveAt(2)
        assertTrue(offerReviewDecision(vm.offerReview.value!!).recomposeEnabled)

        vm.recomposeStaleOffer()
        waitUntil { vm.offerReview.value != OfferReviewState.CHECKING && vm.offerReview.value != OfferReviewState.STALE }

        assertEquals("blocker: " + vm.spendBlocker.value, OfferReviewState.CURRENT, vm.offerReview.value)
        assertEquals(fresh, vm.destinationAddress())
        assertTrue(pays(vm, fresh))
        assertFalse(pays(vm, used))
        val swap = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
        assertEquals(used, swap.originalAddress)
        assertEquals(fresh, swap.freshAddress)

        vm.keepOriginalDestination()
        assertEquals(used, vm.destinationAddress())
        assertTrue(vm.destinationSwapStatus.value is DestinationSwapStatus.KeptOriginal)
    }

    @Test
    fun tappingRecomposeAfterLateBatchFindingsPaysDistinctFreshAddresses() {
        val vm = lateBatchReview(rows = 2)
        val rowsBefore = vm.batchState.value!!.rows
        assertEquals(rowsBefore.take(2).map { it.id }, vm.batchStaleAdvisory.value!!.affectedRows.map { it.rowId })
        assertTrue(offerReviewDecision(vm.offerReview.value!!).recomposeEnabled)

        vm.recomposeStaleOffer()
        waitUntil { vm.offerReview.value != OfferReviewState.CHECKING && vm.offerReview.value != OfferReviewState.STALE }

        assertEquals("blocker: " + vm.spendBlocker.value, OfferReviewState.CURRENT, vm.offerReview.value)
        val rowsNow = vm.batchState.value!!.rows
        assertEquals(
            setOf(spending.receiveAt(2), spending.receiveAt(3)),
            rowsNow.take(2).map { it.address }.toSet(),
        )
        assertEquals(outside, rowsNow.last().address)
        assertTrue(pays(vm, spending.receiveAt(2)))
        assertTrue(pays(vm, spending.receiveAt(3)))
        assertTrue(pays(vm, outside))
        assertFalse(pays(vm, spending.receiveAt(0)))
        assertFalse(pays(vm, spending.receiveAt(1)))
        assertNull(vm.batchStaleAdvisory.value)

        vm.undoBatchRowSwap(rowsNow[0].id)
        assertEquals(spending.receiveAt(0), vm.batchState.value!!.rows[0].address)
    }

    @Test
    fun batchReviewActionAlsoRecomposesLateFinding() {
        val vm = lateBatchReview()
        vm.recomposeBatchWithFreshAddresses()
        waitUntil { vm.offerReview.value != OfferReviewState.CHECKING && vm.offerReview.value != OfferReviewState.STALE }
        assertEquals("blocker: " + vm.spendBlocker.value, OfferReviewState.CURRENT, vm.offerReview.value)
        assertEquals(spending.receiveAt(2), vm.batchState.value!!.rows[0].address)
        assertTrue(pays(vm, spending.receiveAt(2)))
    }

    @Test
    fun lateFindingWithoutDepositDisablesRecomposeAndKeepsOriginalReview() {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val col = desktop(lastRefreshed = 1_764_000_000_000L)
        vm.ownOutputCollections = { listOf(col) }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        try {
            vm.setDestinationAddress(used)
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            compose(vm, used, "")
            val reviewed = vm.getPsbtBytes()!!.copyOf()
            vm.ownOutputCollections = { emptyList() }
            release.countDown()
            waitUntil { vm.offerReview.value == OfferReviewState.UNAVAILABLE }
            assertEquals(OfferReviewState.UNAVAILABLE, vm.offerReview.value)
            val decision = offerReviewDecision(vm.offerReview.value!!)
            assertFalse(decision.recomposeEnabled)
            assertNotNull(decision.warning)
            vm.recomposeStaleOffer()
            assertTrue(reviewed.contentEquals(vm.getPsbtBytes()))
            assertEquals(used, vm.destinationAddress())
        } finally {
            release.countDown()
        }
    }

    private fun concurrentBatchRows(picked: Boolean) {
        seedRepositoryCollections()
        val used = spending.receiveAt(0)
        val usedTwo = spending.receiveAt(1)
        seedHistory(used, usedTwo)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.enterBatchMode()
        val ids = vm.batchState.value!!.rows.map { it.id }
        assertEquals(2, ids.size)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val entered = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        val firstAddresses = java.util.Collections.synchronizedList(mutableListOf<String>())
        vm.walkAddressVerified = { address, pub, index ->
            if (calls.incrementAndGet() <= 2) {
                firstAddresses.add(address)
                entered.countDown()
                release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            }
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        try {
            if (picked) {
                vm.setBatchRowOwnDestination(ids[0], "desktop", spending.pub)
                vm.setBatchRowOwnDestination(ids[1], "desktop", spending.pub)
            } else {
                vm.setBatchRowAddress(ids[0], used, BatchEntrySource.TYPED)
                vm.setBatchRowAddress(ids[1], usedTwo, BatchEntrySource.PASTED)
            }
            assertTrue("both rows chose an address before either applied it",
                entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf(spending.receiveAt(2), spending.receiveAt(2)), firstAddresses.toList())
            release.countDown()
            waitUntil {
                val rows = vm.batchState.value!!.rows
                rows.all { it.ownVerified && (it.address == spending.receiveAt(2) || it.address == spending.receiveAt(3)) }
            }
            assertEquals(
                setOf(spending.receiveAt(2), spending.receiveAt(3)),
                vm.batchState.value!!.rows.map { it.address }.toSet(),
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun concurrentPickedBatchRowsReserveDistinctFreshAddresses() {
        concurrentBatchRows(picked = true)
    }

    @Test
    fun concurrentEnteredBatchRowsReserveDistinctFreshAddresses() {
        concurrentBatchRows(picked = false)
    }

    private fun mixedCollection(kind: WhirlpoolAccount, withDeposit: Boolean): Pair<Account, PubKeyCollection> {
        val mixed = Account(params, seedByte = 31, receive = 3, change = 0, account = kind.number)
        val pubs = arrayListOf(mixed.pub.copy(label = "Mixed"))
        if (withDeposit) pubs.add(spending.pub)
        val col = PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = pubs, isImportFromWallet = true)
        col.lastRefreshed = 1_764_000_000_000L
        seedCollections(col)
        return mixed to col
    }

    private fun ownDestinationDraft(vm: SendViewModel, pub: PubKeyModel, savedAddress: String): SendDraft {
        val draft = capture(vm)
        return draft.copy(
            payments = listOf(
                DraftPayment(
                    address = savedAddress,
                    amountSats = 50_000L,
                    entrySource = BatchEntrySource.PICKED,
                    ownTarget = DraftOwnTarget("desktop", "Desktop", pub.pubKey, savedAddress),
                ),
            ),
        )
    }

    private fun recordWalks(vm: SendViewModel): MutableList<String> {
        val walked = java.util.Collections.synchronizedList(mutableListOf<String>())
        vm.walkAddressVerified = { address, pub, index ->
            walked += pub.pubKey
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        return walked
    }

    @Test
    fun `picking a Whirlpool account on single send uses a fresh Deposit address`() {
        for (kind in WhirlpoolAccount.values()) {
            viewModels.clear()
            val (mixed, col) = mixedCollection(kind, withDeposit = true)
            val vm = sendViewModel()
            vm.ownOutputCollections = { listOf(col) }
            val walked = recordWalks(vm)
            vm.setOwnDestination("desktop", col.pubs.first())
            waitUntil { vm.destinationWalkIndex() != null }
            assertEquals(kind.name, spending.receiveAt(2), vm.destinationAddress())
            assertEquals(listOf(spending.pub.pubKey), walked.toList())
            assertNotEquals(mixed.receiveAt(3), vm.destinationAddress())
        }
    }

    @Test
    fun `picking a Whirlpool account or watched address on single send without Deposit warns only`() {
        for (kind in WhirlpoolAccount.values()) {
            viewModels.clear()
            val (_, col) = mixedCollection(kind, withDeposit = false)
            // A Whirlpool account renamed "Deposit" is still not a Deposit account.
            col.pubs[0] = col.pubs[0].copy(label = "Deposit")
            seedCollections(col)
            val vm = sendViewModel()
            vm.ownOutputCollections = { listOf(col) }
            val walked = recordWalks(vm)
            vm.setOwnDestination("desktop", col.pubs.first())
            waitFor(100)
            val warning = vm.destinationSwapStatus.value as DestinationSwapStatus.WarningOnly
            assertEquals(DestinationWarningKind.NO_DEPOSIT_ACCOUNT, warning.kind)
            assertEquals(kind, warning.whirlpool)
            assertNull(vm.destinationAddress())
            assertTrue(walked.isEmpty())
            assertNull(buildDestinationSwapCardModel(
                destinationSwapCardText(ApplicationProvider.getApplicationContext<Application>()), warning,
            )!!.actionLabel)
        }

        viewModels.clear()
        val watched = outside
        val watchedPub = PubKeyModel(pubKey = watched, label = "Watched", type = AddressTypes.ADDRESS)
        val col = PubKeyCollection(collectionLabel = "Watched", id = "watched", pubs = arrayListOf(watchedPub))
        seedCollections(col)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        val walked = recordWalks(vm)
        vm.setOwnDestination("watched", watchedPub)
        waitFor(100)
        val warning = vm.destinationSwapStatus.value as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.SINGLE_ADDRESS, warning.kind)
        assertEquals(watched, vm.destinationAddress())
        assertTrue(walked.isEmpty())
    }

    @Test
    fun `a restored single draft on a Whirlpool account swaps to a fresh Deposit address`() {
        for (kind in WhirlpoolAccount.values()) {
            viewModels.clear()
            val (mixed, col) = mixedCollection(kind, withDeposit = true)
            val saved = mixed.receiveAt(3)
            val vm = sendViewModel()
            vm.ownOutputCollections = { listOf(col) }
            val walked = recordWalks(vm)
            val draft = ownDestinationDraft(vm, col.pubs.first(), saved).copy(psbtExportedOrShared = true)
            vm.restoreDraft(draft)
            waitUntil { vm.destinationSwapStatus.value is DestinationSwapStatus.AutoSwapped }
            val status = vm.destinationSwapStatus.value as DestinationSwapStatus.AutoSwapped
            assertEquals(saved, status.originalAddress)
            assertEquals(kind, status.originalWhirlpool)
            assertEquals(spending.pub.pubKey, status.freshPubKey)
            assertEquals(spending.receiveAt(2), vm.destinationAddress())
            assertEquals(listOf(spending.pub.pubKey), walked.toList())
            assertTrue(vm.draftRestoreChanges.value.orEmpty().contains(DraftRestoreChange.AlreadyPreparedForSigning))
        }
    }

    @Test
    fun `a restored single draft on a Whirlpool account without Deposit keeps its address and warns`() {
        val (mixed, col) = mixedCollection(WhirlpoolAccount.POSTMIX, withDeposit = false)
        val saved = mixed.receiveAt(3)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        val walked = recordWalks(vm)
        vm.restoreDraft(ownDestinationDraft(vm, col.pubs.first(), saved))
        waitFor(200)
        val warning = vm.destinationSwapStatus.value as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.NO_DEPOSIT_ACCOUNT, warning.kind)
        assertEquals(saved, vm.destinationAddress())
        assertTrue(walked.isEmpty())
    }

    @Test
    fun `a redirected single send whose Deposit address cannot be verified warns only`() {
        val (mixed, col) = mixedCollection(WhirlpoolAccount.POSTMIX, withDeposit = true)
        val saved = mixed.receiveAt(3)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(col) }
        vm.walkAddressVerified = { _, _, _ -> false }
        vm.restoreDraft(ownDestinationDraft(vm, col.pubs.first(), saved))
        waitUntil { vm.destinationSwapStatus.value is DestinationSwapStatus.WarningOnly }
        val warning = vm.destinationSwapStatus.value as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.NO_FRESH_ADDRESS, warning.kind)
        assertEquals(saved, vm.destinationAddress())
    }

    // --- sweep ---

    private fun sweepCheck(original: String, history: Set<String>, kept: Boolean = false) = runBlocking {
        com.samourai.sentinel.ui.tools.sweep.checkSweepDestination(
            originalAddress = original,
            selectedPub = spending.pub,
            collections = listOf(desktop(lastRefreshed = 1_764_000_000_000L)),
            params = params,
            activeIsTestnet = false,
            historyOf = { _, _ -> history },
            labelled = emptySet(),
            isRecentlyPaid = { false },
            keptOriginal = kept,
            syncStateOf = { FreshnessState.CONFIRMED },
            lastSyncOf = { 1_764_000_000_000L },
        )
    }

    @Test
    fun `a sweep to a used own address swaps to a fresh address of the same account`() {
        val used = spending.receiveAt(0)
        val result = sweepCheck(used, setOf(used))
        val status = result.status as DestinationSwapStatus.AutoSwapped
        assertEquals(used, status.originalAddress)
        assertEquals(spending.receiveAt(2), result.destinationAddress)
        assertEquals(spending.receiveAt(2), status.freshAddress)
    }

    @Test
    fun `a sweep to a fresh own address stays unchanged`() {
        val fresh = spending.receiveAt(2)
        val result = sweepCheck(fresh, setOf(spending.receiveAt(0)))
        assertEquals(DestinationSwapStatus.Unchanged, result.status)
        assertEquals(fresh, result.destinationAddress)
    }

    private fun sweepCheckWith(
        original: String,
        selected: PubKeyModel,
        collections: List<PubKeyCollection>,
        history: Set<String>,
    ) = runBlocking {
        com.samourai.sentinel.ui.tools.sweep.checkSweepDestination(
            originalAddress = original,
            selectedPub = selected,
            collections = collections,
            params = params,
            activeIsTestnet = false,
            historyOf = { _, _ -> history },
            labelled = emptySet(),
            isRecentlyPaid = { false },
            keptOriginal = false,
            syncStateOf = { FreshnessState.CONFIRMED },
            lastSyncOf = { 1_764_000_000_000L },
        )
    }

    @Test
    fun `a sweep does not claim an address the chosen account does not derive when the scan misses it`() {
        // An address of another account, which the scan of Desktop cannot find.
        val foreign = Account(params, seedByte = 77, receive = 2, change = 1).receiveAt(0)
        val result = sweepCheckWith(foreign, spending.pub, listOf(desktop(lastRefreshed = 1_764_000_000_000L)), setOf(foreign))
        assertEquals(DestinationSwapStatus.Unchanged, result.status)
        assertEquals(foreign, result.destinationAddress)
    }

    @Test
    fun `a sweep still recognises the chosen account current address when it is used`() {
        val current = spending.receiveAt(2)
        seedHistory(current)
        val result = sweepCheckWith(current, spending.pub, listOf(desktop(lastRefreshed = 1_764_000_000_000L)), setOf(current))
        val status = result.status as DestinationSwapStatus.AutoSwapped
        assertEquals(current, status.originalAddress)
        assertEquals(spending.receiveAt(3), result.destinationAddress)
    }

    @Test
    fun `a sweep to a used single watched address keeps it and warns only`() {
        val watched = spending.receiveAt(0)
        val watchedPub = PubKeyModel(pubKey = watched, label = "Watched", type = AddressTypes.ADDRESS)
        val col = PubKeyCollection(collectionLabel = "Watched", id = "watched", pubs = arrayListOf(watchedPub))
        seedHistory(watched)
        val result = sweepCheckWith(watched, watchedPub, listOf(col), setOf(watched))
        val status = result.status as DestinationSwapStatus.WarningOnly
        assertEquals(DestinationWarningKind.SINGLE_ADDRESS, status.kind)
        assertEquals(watched, result.destinationAddress)
    }

    @Test
    fun `a sweep whose scan misses the chosen address still swaps on Dojo history reuse`() {
        // The chosen account's counter is ahead of the collection snapshot, so
        // the scan misses the address and only the verified fallback finds it.
        val ahead = spending.pub.copy(account_index = 200)
        val current = spending.receiveAt(200)
        val col = desktop(lastRefreshed = 1_764_000_000_000L)
        val scanned = identifyOwnOutputs(listOf(scriptOf(current)), listOf(col), params, false)
        assertTrue("the scan must miss this address", scanned[ownScriptKey(scriptOf(current))].orEmpty().isEmpty())

        val fresh = sweepCheckWith(current, ahead, listOf(col), emptySet())
        assertEquals(DestinationSwapStatus.Unchanged, fresh.status)
        assertEquals(current, fresh.destinationAddress)

        val requested = mutableListOf<Pair<String, String>>()
        val result = runBlocking {
            com.samourai.sentinel.ui.tools.sweep.checkSweepDestination(
                originalAddress = current,
                selectedPub = ahead,
                collections = listOf(col),
                params = params,
                activeIsTestnet = false,
                historyOf = { c, p ->
                    requested += c to p
                    if (c == "desktop" && p == spending.pub.pubKey) setOf(current) else emptySet()
                },
                labelled = emptySet(),
                isRecentlyPaid = { false },
                keptOriginal = false,
                syncStateOf = { FreshnessState.CONFIRMED },
                lastSyncOf = { 1_764_000_000_000L },
            )
        }
        assertTrue(requested.contains("desktop" to spending.pub.pubKey))
        assertTrue("Dojo history must swap the used address, got " + result.status, result.status is DestinationSwapStatus.AutoSwapped)
        val status = result.status as DestinationSwapStatus.AutoSwapped
        assertEquals(current, status.originalAddress)
        assertEquals(DestinationSwapReason.RECEIVED_FUNDS, status.reason)
        assertEquals(spending.receiveAt(2), result.destinationAddress)
    }

    @Test
    fun `a sweep keeps the original used address when the user chose to keep it`() {
        val used = spending.receiveAt(0)
        val result = sweepCheck(used, setOf(used), kept = true)
        assertTrue("kept original shows the kept card, got " + result.status, result.status is DestinationSwapStatus.KeptOriginal)
        assertEquals(used, result.destinationAddress)
    }

    companion object {
        private lateinit var server: MockWebServer
        private val served = HashMap<String, String>()
        private var roomDb: SentinelRoomDb? = null

        private fun ensureRuntime(baseUrl: String) {
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            val db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
                .allowMainThreadQueries()
                .build()
            roomDb = db
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { prefs }
                        single { db }
                        single { db.txDao() }
                        single { db.utxoDao() }
                        single { db.utxoLabelDao() }
                        single { db.labelEntryDao() }
                        single { db.txEntropyDao() }
                        single { LabelRepository() }
                        single { CollectionRepository() }
                        single { ApiService() }
                        single {
                            InboundCollectionRefreshCoordinator(
                                scope = CoroutineScope(Dispatchers.Unconfined),
                                awaitReady = { false },
                                refresh = { CollectionTxSyncResult.Indeterminate() },
                            )
                        }
                        single { SentinelCollectionStore() }
                        single { DojoUtility() }
                    }
                )
            }
            check(!SentinelState.isTestNet()) { "fixture is mainnet" }
            shadowOf(Looper.getMainLooper()).idle()
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/hex")
                    val hex = served[txid]
                        ?: return MockResponse().setResponseCode(404).setBody("""{"status":"error"}""")
                    return MockResponse().setBody("""{"status":"ok","data":"$hex"}""")
                }
            }
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            GlobalContext.getOrNull()?.let { stopKoin() }
            roomDb?.close()
            server.shutdown()
            served.clear()
        }
    }
}
