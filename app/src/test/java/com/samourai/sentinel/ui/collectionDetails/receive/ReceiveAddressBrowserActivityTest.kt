package com.samourai.sentinel.ui.collectionDetails.receive

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * #649: the receive address browser on the real activity. With
 * BROWSER_SHOTS_DIR set, the confirmed and the unverified screens are
 * also saved as PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiveAddressBrowserActivityTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var deposit: PubKeyModel
    private lateinit var collectionId: String
    private var controller: ActivityController<ReceiveAddressBrowserActivity>? = null
    private val params get() = SentinelState.getNetworkParam()!!

    private fun accountPub(seedByte: Int): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        return XPUB.makeXPUB(XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private fun receiveAt(index: Int): String =
        SegwitAddress(HD_Account(params, deposit.pubKey, "", 0).getChain(0).getAddressAt(index).ecKey.pubKey, params).bech32AsString

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java).allowMainThreadQueries().build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { false },
                            refresh = { CollectionTxSyncResult.Indeterminate() },
                        )
                    }
                },
            )
        }
        PubSyncHealth.clearAll()
        SyncStateBus.syncState.value = SyncState.Idle
        deposit = PubKeyModel(
            pubKey = accountPub(17), label = "Deposit", type = AddressTypes.BIP84, account_index = 4,
        )
        val repository: CollectionRepository = GlobalContext.get().get()
        val collection = PubKeyCollection(
            collectionLabel = "Desktop", pubs = arrayListOf(deposit),
        )
        runBlocking { repository.addNew(collection).await() }
        collectionId = collection.id
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        PubSyncHealth.clearAll()
        GlobalContext.getOrNull()?.let { stopKoin() }
        if (this::db.isInitialized) db.close()
    }

    private fun seedHistory() {
        runBlocking {
            db.txDao().insertAll(
                listOf(0, 2).map { i ->
                    Tx(
                        hash = "paid-$i", time = 1L, associatedPubKey = deposit.pubKey,
                        collectionId = collectionId, version = 1, locktime = 0, result = 1L,
                        inputs = emptyList(), out = listOf(Out(0, 1000L, receiveAt(i), null)),
                        block_height = 1L, confirmations = 1,
                    )
                },
            )
            val labels: LabelRepository = GlobalContext.get().get()
            labels.setAddrLabel(receiveAt(1), "Coffee shop")
            labels.setAddrLabel(receiveAt(5), "Savings")
        }
    }

    private fun launch(): ReceiveAddressBrowserActivity {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ReceiveAddressBrowserActivity::class.java)
            .putExtra(ReceiveAddressBrowserActivity.EXTRA_COLLECTION, collectionId)
        val c = Robolectric.buildActivity(ReceiveAddressBrowserActivity::class.java, intent)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        return c.setup().get()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun rowsOf(a: ReceiveAddressBrowserActivity): List<View> {
        val list = a.findViewById<RecyclerView>(R.id.browserList)
        waitUntil { list.childCount > 0 }
        idle()
        return (0 until list.childCount).map { list.getChildAt(it) }
    }

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun list0(a: ReceiveAddressBrowserActivity): RecyclerView = a.findViewById(R.id.browserList)

    private fun verdicts(rows: List<View>): List<String> =
        rows.mapNotNull { it.findViewById<TextView?>(R.id.browserRowVerdict)?.text?.toString() }

    private fun shot(a: ReceiveAddressBrowserActivity, name: String) {
        val dir = System.getenv("BROWSER_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val root = a.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.width, root.height)
        idle()
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun confirmedSyncShowsUsedAndFreshRowsWithPathsAndLabels() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val a = launch()
        val rows = rowsOf(a)
        val v = verdicts(rows)
        assertTrue("rows are listed", v.size >= 6)
        assertTrue("the first load covers the counter plus the lookahead", (list0(a).adapter?.itemCount ?: 0) >= 24)
        assertEquals("Used", v[0])
        assertEquals("Used", v[1])
        assertEquals("Used", v[2])
        assertEquals("Fresh", v[3])
        assertEquals("m/84'/0'/0'/0/3", rows[3].findViewById<TextView>(R.id.browserRowPath).text.toString())
        assertEquals(receiveAt(3), rows[3].findViewById<TextView>(R.id.browserRowAddress).text.toString())
        assertTrue(rows[1].findViewById<TextView>(R.id.browserRowDetail).text.toString().contains("Coffee shop"))
        assertEquals(View.GONE, a.findViewById<View>(R.id.browserAdvisory).visibility)
        assertEquals("Stored receive index: 4", a.findViewById<TextView>(R.id.browserCounter).text.toString())
        shot(a, "browser-confirmed")
    }

    @Test
    fun unverifiedSyncShowsAdvisoryAndNeverClaimsFreshButRowsStayActionable() {
        seedHistory()
        val a = launch()
        val rows = rowsOf(a)
        val v = verdicts(rows)
        assertTrue("rows are listed", v.size >= 6)
        assertTrue("the first load covers the counter plus the lookahead", (list0(a).adapter?.itemCount ?: 0) >= 24)
        assertEquals("Used", v[0])
        assertFalse("no row claims fresh while unverified", v.contains("Fresh"))
        assertTrue(v.contains("Not confirmed"))
        val advisory = a.findViewById<TextView>(R.id.browserAdvisory)
        assertEquals(View.VISIBLE, advisory.visibility)
        assertTrue(advisory.text.toString().contains("copy or share"))
        assertTrue("displayed rows stay tappable", rows.take(v.size).all { it.isEnabled && it.hasOnClickListeners() })
        shot(a, "browser-unverified")
    }

    // ----- Review follow-ups for PR #888 -----

    private fun vmOf(a: ReceiveAddressBrowserActivity): ReceiveAddressBrowserViewModel =
        androidx.lifecycle.ViewModelProvider(a)[ReceiveAddressBrowserViewModel::class.java]

    private fun screenOf(a: ReceiveAddressBrowserActivity): BrowserScreen {
        waitUntil { vmOf(a).screen.value?.loading == false && vmOf(a).screen.value?.rows?.isNotEmpty() == true }
        idle()
        return vmOf(a).screen.value!!
    }

    private fun indices(s: BrowserScreen) = s.rows.map { it.index }

    @Test
    fun m1DoubleTapOnLoadMoreAddsOnePageWithoutDuplicates() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val a = launch()
        val before = screenOf(a)
        val vm = vmOf(a)
        vm.loadMore()
        vm.loadMore()
        waitUntil { vm.screen.value?.loading == false && (vm.screen.value?.rows?.size ?: 0) > before.rows.size }
        idle()
        val after = vm.screen.value!!
        val idx = indices(after)
        assertEquals("no duplicate indices", idx.size, idx.toSet().size)
        assertEquals(before.rows.size + BROWSER_PAGE_SIZE, after.rows.size)
        assertEquals(idx.sorted(), idx)
    }

    @Test
    fun m1LoadMoreAfterFreshnessDegradesLowersEarlierFreshRows() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val a = launch()
        val before = screenOf(a)
        assertTrue(before.rows.any { it.verdict == BrowserVerdict.FRESH })
        PubSyncHealth.markFailed(deposit.pubKey, SyncFailureKind.entries.first())
        val vm = vmOf(a)
        vm.loadMore()
        waitUntil { vm.screen.value?.loading == false && (vm.screen.value?.rows?.size ?: 0) > before.rows.size }
        idle()
        val after = vm.screen.value!!
        assertTrue("freshness degraded", after.freshness != FreshnessState.CONFIRMED)
        assertFalse("no earlier row keeps Fresh", after.rows.any { it.verdict == BrowserVerdict.FRESH })
        assertTrue(after.rows.filter { it.address != null }.all { browserRowActionable(it) })
    }

    @Test
    fun m2RefreshRequestedDuringALoadIsAppliedWhenTheLoadFinishes() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val a = launch()
        val before = screenOf(a)
        assertEquals(BrowserVerdict.FRESH, before.rows.first { it.index == 3 }.verdict)
        val vm = vmOf(a)
        // Index 3 is paid after the browser loaded its evidence. Paging
        // reuses the cached evidence, so only a refresh re-reads it.
        runBlocking {
            db.txDao().insertAll(
                listOf(
                    Tx(
                        hash = "paid-3", time = 2L, associatedPubKey = deposit.pubKey,
                        collectionId = collectionId, version = 1, locktime = 0, result = 1L,
                        inputs = emptyList(), out = listOf(Out(0, 1000L, receiveAt(3), null)),
                        block_height = 1L, confirmations = 1,
                    ),
                ),
            )
        }
        vm.loadMore()
        assertTrue("page load still running", vm.screen.value?.loading == true)
        vm.refresh()
        waitUntil { vm.screen.value?.loading == false && vm.screen.value?.rows?.first { it.index == 3 }?.verdict == BrowserVerdict.USED }
        idle()
        assertEquals(
            "the refresh requested mid-load ran once the load finished",
            BrowserVerdict.USED,
            vm.screen.value!!.rows.first { it.index == 3 }.verdict,
        )
    }

    @Test
    fun m3LargeStoredCounterLoadsABoundedWindowAroundItAndEarlierPagesReachZero() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        deposit.account_index = 5000
        val repository: CollectionRepository = GlobalContext.get().get()
        runBlocking { repository.update(repository.findById(collectionId)!!)!!.await() }
        val a = launch()
        val s = screenOf(a)
        assertTrue("bounded", s.rows.size <= BROWSER_MAX_DERIVE)
        assertTrue(s.rows.first().index > 0)
        assertTrue(indices(s).contains(5000))
        assertTrue(s.canLoadEarlier)
        val vm = vmOf(a)
        var guard = 0
        while ((vm.screen.value?.rows?.firstOrNull()?.index ?: 0) > 0 && guard < 400) {
            vm.loadEarlier()
            vm.loadEarlier()
            waitUntil { vm.screen.value?.loading == false }
            idle()
            guard++
        }
        val all = vm.screen.value!!
        assertEquals(0, all.rows.first().index)
        assertEquals(indices(all).size, indices(all).toSet().size)
        assertEquals(indices(all).sorted(), indices(all))
        assertFalse(all.canLoadEarlier)
    }

    @Test
    fun l1AddressHeldByTheReceiveScreenIsLabelledAsHeldNotAsHistory() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val held = receiveAt(3)
        val holder = com.samourai.sentinel.ui.collectionDetails.send.OwnAddressReservations.register { held }
        try {
            val a = launch()
            val s = screenOf(a)
            val row = s.rows.first { it.index == 3 }
            assertEquals(BrowserVerdict.USED, row.verdict)
            assertTrue(row.heldByOtherScreen)
            assertNull(row.usedReason)
            val rows = rowsOf(a)
            val detail = rows.mapNotNull { it.findViewById<TextView?>(R.id.browserRowDetail)?.text?.toString() }
            assertTrue(detail.any { it.contains("Held by another screen") })
            assertTrue(browserRowActionable(row))
        } finally {
            com.samourai.sentinel.ui.collectionDetails.send.OwnAddressReservations.unregister(holder)
        }
    }

    @Test
    fun i1RecreationKeepsTheSelectedKeyAndLoadedPages() {
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        seedHistory()
        val a = launch()
        val vm = vmOf(a)
        screenOf(a)
        vm.loadMore()
        waitUntil { vm.screen.value?.loading == false }
        idle()
        val before = vm.screen.value!!.rows.size
        assertTrue(before > 0)
        // A recreated screen calls start again; the kept view model must
        // not reset its loaded pages.
        vm.start(collectionId, null)
        idle()
        assertTrue(vm.isStarted)
        assertEquals(before, vm.screen.value!!.rows.size)
        assertEquals(0, vm.screen.value!!.selectedPub)
    }
}
