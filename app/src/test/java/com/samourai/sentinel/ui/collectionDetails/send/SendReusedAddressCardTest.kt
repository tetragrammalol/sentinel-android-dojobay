package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.ECKey
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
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
 * #729 item 3 on the real [SendFragment] and `fragment_spend.xml`: the
 * used own address card under To (the used and the fresh address side
 * by side, keep or swap), the label the user typed surviving a swap
 * (and only a swap), and the review's amber line for a kept address.
 * With REUSE_SHOTS_DIR set, each state is also saved as a PNG of the
 * real screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SendReusedAddressCardTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var deposit: PubKeyModel
    private var controller: ActivityController<SendHostActivity>? = null
    private val params get() = SentinelState.getNetworkParam()!!

    private fun accountPub(seedByte: Int, purpose: Int, account: Int): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(account, true),
        )
        return XPUB.makeXPUB(XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private fun receiveAt(pub: String, index: Int): String =
        SegwitAddress(HD_Account(params, pub, "", 0).getChain(0).getAddressAt(index).ecKey.pubKey, params).bech32AsString

    private val outside: String
        get() = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x29 }).pubKey, params).bech32AsString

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
        val utxoDao = object : UtxoDao {
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> = emptyList()
            override fun getUTXObyCollectionAndPubKey(collectionId: String, pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(collectionId: String, pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override suspend fun insert(utxo: Utxo) {}
            override suspend fun insertAll(utxos: List<Utxo>) {}
            override suspend fun delete() {}
            override suspend fun delete(txHash: String, outputN: Int) {}
            override suspend fun deleteByPubKey(pubKey: String) {}
            override suspend fun deleteByCollection(collectionId: String) {}
            override suspend fun deleteByCollectionNotIn(collectionId: String, idxs: List<String>) {}
        }
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                }
            )
        }
        PubSyncHealth.clearAll()
        RecentlyPaidOwnAddresses.reset()
        deposit = PubKeyModel(
            pubKey = accountPub(41, 84, 0), label = "Deposit", type = AddressTypes.BIP84,
            account_index = 12, change_index = 3, fingerPrint = "0badf00d", balance = 50_000_000L,
        )
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        PubSyncHealth.clearAll()
        RecentlyPaidOwnAddresses.reset()
        GlobalContext.getOrNull()?.let { stopKoin() }
        if (this::db.isInitialized) db.close()
    }

    private fun desktop() = PubKeyCollection(
        collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(deposit), balance = 50_000_000L,
    ).also { it.lastRefreshed = 1_764_900_000_000L }

    private fun launch(watched: List<PubKeyCollection> = listOf(desktop())): SendFragment {
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SendFragment().apply { mCollection = watched.first() }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        fragment.viewModel.ownOutputCollections = { watched }
        idle()
        return fragment
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun binding(fragment: SendFragment): FragmentSpendBinding = FragmentSpendBinding.bind(fragment.requireView())

    private fun typeTo(b: FragmentSpendBinding, address: String) {
        b.btcAddress.setText(address)
        idle()
    }

    private fun cardShown(b: FragmentSpendBinding) = b.reusedAddressCard.visibility == View.VISIBLE

    // --- screenshots of the real screen ---

    private val shotsDir: File? = System.getenv("REUSE_SHOTS_DIR")?.let { File(it).apply { mkdirs() } }

    /** The screen from the top down to [bottomOf]'s bottom plus a margin; the whole screen when null. */
    private fun shot(fragment: SendFragment, name: String, bottomOf: View? = null) {
        val dir = shotsDir ?: return
        val root = fragment.requireActivity().window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.width, root.height)
        val full = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(full))
        val bmp = if (bottomOf == null) full else {
            val at = IntArray(2)
            bottomOf.getLocationInWindow(at)
            val margin = (24 * root.resources.displayMetrics.density).toInt()
            Bitmap.createBitmap(full, 0, 0, full.width, (at[1] + bottomOf.height + margin).coerceAtMost(full.height))
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // --- the card ---

    @Test
    fun `a pasted used address shows the card with both addresses, and the swap keeps the typed label`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        assertTrue("the card shows for a used own address", cardShown(b))
        assertTrue(b.reusedAddressBody.text.contains("already handed out"))
        assertTrue(b.reusedAddressBody.text.contains("Desktop (receive #7)"))
        assertEquals("Fresh in Desktop (receive #12, never used)", b.reusedAddressFreshCaption.text.toString())
        assertEquals(receiveAt(deposit.pubKey, 12), b.reusedAddressFresh.text.toString())
        assertEquals(used, b.reusedAddressUsed.text.toString())
        assertEquals(View.VISIBLE, b.reusedAddressSwapBtn.visibility)
        assertEquals(View.GONE, b.reusedAddressSyncNote.visibility)

        b.destinationLabelEditText.setText("Rent, December")
        idle()
        shot(fragment, "A-card-before-swap", b.reusedAddressCard)

        b.reusedAddressSwapBtn.performClick()
        waitUntil { b.btcAddress.text.toString() == receiveAt(deposit.pubKey, 12) }
        assertEquals(receiveAt(deposit.pubKey, 12), b.btcAddress.text.toString())
        assertEquals("the label survives a swap", "Rent, December", b.destinationLabelEditText.text.toString())
        waitUntil { !cardShown(b) }
        assertTrue("the card goes after a swap", !cardShown(b))
        assertEquals(12, fragment.viewModel.destinationWalkIndex())
        shot(fragment, "A-card-after-swap", b.destinationLabelLayout)

        // a pick through Send to my wallet is not a swap: it drops the label
        b.destinationLabelEditText.setText("Not for the pick")
        idle()
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { b.destinationLabelEditText.text.toString().isEmpty() }
        assertEquals("", b.destinationLabelEditText.text.toString())
        assertTrue(!fragment.viewModel.lastConfirmedWasSwap())

        // any other To change still drops the label
        b.destinationLabelEditText.setText("Typed again")
        idle()
        typeTo(b, outside)
        assertEquals("", b.destinationLabelEditText.text.toString())
    }

    @Test
    fun `a received-funds address says so, and keep hides the card`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 13)
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptForAddress(used, params)))
        typeTo(b, used)
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("has received funds before"))
        // the walk skips the used index too: 12 is fresh, 13 is the used one
        assertEquals(receiveAt(deposit.pubKey, 12), b.reusedAddressFresh.text.toString())
        b.reusedAddressKeepBtn.performClick()
        idle()
        assertTrue(!cardShown(b))
        assertEquals(used, b.btcAddress.text.toString())
    }

    @Test
    fun `a failed last sync keeps the swap and names the last good sync`() {
        PubSyncHealth.markFailed(deposit.pubKey, SyncFailureKind.TRANSPORT)
        val fragment = launch()
        val b = binding(fragment)
        typeTo(b, receiveAt(deposit.pubKey, 2))
        waitUntil { cardShown(b) }
        assertEquals(View.VISIBLE, b.reusedAddressSyncNote.visibility)
        assertTrue(b.reusedAddressSyncNote.text.startsWith("Couldn't check with your Dojo: the last sync of Desktop failed. Last good sync: "))
        assertTrue(!b.reusedAddressSyncNote.text.contains("never"))
        assertEquals(View.VISIBLE, b.reusedAddressSwapBtn.visibility)
        shot(fragment, "A-card-failed-sync", b.reusedAddressCard)
    }

    @Test
    fun `a used address with no deposit to swap to shows the card without a swap`() {
        val postmix = PubKeyModel(
            pubKey = accountPub(41, 84, 2147483646), label = "my postmix", type = AddressTypes.BIP84,
            account_index = 9,
        )
        val mix = PubKeyCollection(collectionLabel = "Mix watch", id = "mix", pubs = arrayListOf(postmix))
        val fragment = launch(listOf(desktop(), mix))
        val b = binding(fragment)
        typeTo(b, receiveAt(postmix.pubKey, 4))
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("Mix watch (Postmix receive #4)"))
        assertEquals(View.GONE, b.reusedAddressSwapBtn.visibility)
        assertEquals(View.GONE, b.reusedAddressFresh.visibility)
        assertTrue(b.reusedAddressNote.text.contains("has no Deposit account of this address type"))
        shot(fragment, "A-card-no-fresh-address", b.reusedAddressCard)
    }

    @Test
    fun `a used single watched address shows the card without a swap`() {
        val single = receiveAt(accountPub(43, 84, 0), 0)
        val paper = PubKeyCollection(
            collectionLabel = "Paper", id = "paper",
            pubs = arrayListOf(PubKeyModel(pubKey = single, label = "paper", type = AddressTypes.ADDRESS)),
        )
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptForAddress(single, params)))
        val fragment = launch(listOf(desktop(), paper))
        val b = binding(fragment)
        typeTo(b, single)
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("Paper (a single watched address)"))
        assertEquals(View.GONE, b.reusedAddressSwapBtn.visibility)
        assertTrue(b.reusedAddressNote.text.contains("single watched address"))
        shot(fragment, "A-card-single-address", b.reusedAddressCard)
    }

    // --- the review line ---

    @Test
    fun `the review says in amber when the payment still goes to a used own address`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        val usedScript = scriptForAddress(used, params)
        val change = SegwitAddress(
            HD_Account(params, deposit.pubKey, "", 0).getChain(1).getAddressAt(3).ecKey.pubKey, params,
        ).bech32AsString
        val collections = listOf(desktop())
        val own = identifyOwnOutputs(listOf(usedScript), collections, params, false)
        val verdict = reusedOwnAddressFor(
            used, usedScript, own[ownScriptKey(usedScript)]!!, collections, false,
            historyOf = { _, _ -> setOf(used) }, isLabelled = { false }, isRecentlyPaid = { false }, isSyncFailed = { false },
        )!!
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput("ab".repeat(32) + ":0", 1_000_000L)),
            outputs = listOf(
                TxDiagramOutput(usedScript, 250_000L),
                TxDiagramOutput(scriptForAddress(change, params), 749_000L),
            ),
            destinationAddress = used,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            ownOutputs = own,
            reusedOutputs = mapOf(ownScriptKey(usedScript) to verdict),
        )
        assertEquals(listOf(verdict), diagram.reusedAddresses)
        val field = SendViewModel::class.java.getDeclaredField("_txDiagram").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(fragment.viewModel) as MutableLiveData<TxDiagram?>).value = diagram
        idle()
        val sheet = b.fragmentBroadcastTx
        sheet.root.visibility = View.VISIBLE
        idle()
        val footer = sheet.txDiagramFooter
        assertEquals(View.VISIBLE, footer.visibility)
        assertTrue(
            footer.text.toString(),
            footer.text.contains("This pays an address in Desktop that has received funds before (receive #7)."),
        )
        assertEquals(ContextCompat.getColor(fragment.requireContext(), R.color.md_amber_500), footer.currentTextColor)
        assertTrue(sheet.txDiagramCard.contentDescription.contains("has received funds before"))
        shot(fragment, "B-review-line", sheet.txDiagramCard)
    }
}
