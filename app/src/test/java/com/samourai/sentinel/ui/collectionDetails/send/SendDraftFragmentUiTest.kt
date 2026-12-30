package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.lockIdleSecrets
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bouncycastle.util.encoders.Hex
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * #763: UI, lifecycle, privacy, Street Mode and screenshot tests for the cached
 * draft transaction on the real [SendFragment].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SendDraftFragmentUiTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var zpubA: String
    private lateinit var zpubB: String
    private val utxosLive = MutableLiveData<List<Utxo>>(emptyList())
    private lateinit var dojoUtility: DojoUtility
    private var controller: ActivityController<SendHostActivity>? = null

    @Before
    fun setUp() {
        SendDraftStore.resetForTest()
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.fiatDisabled = false
        prefs.selectedCurrency = "USD"
        prefs.exchangeRate = 99_900L
        prefs.streetMode = false

        access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()

        zpubA = deriveZpub(11)
        zpubB = deriveZpub(29)
        utxosLive.value = emptyList()

        val utxoDao = object : UtxoDao {
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> = utxosLive
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> = utxosLive.value.orEmpty()
            override fun getUTXObyCollectionAndPubKey(collectionId: String, pubKey: String): LiveData<List<Utxo>> = utxosLive
            override fun getUTXObyCollectionAndPubKeys(collectionId: String, pubKeys: List<String>): LiveData<List<Utxo>> = utxosLive
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> = utxosLive
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> = utxosLive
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
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility().also { dojoUtility = it } }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                },
            )
        }
    }

    @After
    fun tearDown() {
        destroyController()
        SendDraftStore.resetForTest()
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    private fun destroyController() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        idle()
    }

    private fun deriveZpub(seedOffset: Int): String {
        val seed = ByteArray(32) { (it + seedOffset).toByte() }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val accountKey = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        return XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB,
            accountKey.depth.toByte(),
            accountKey.parentFingerprint,
            accountKey.childNumber.i(),
            accountKey.chainCode,
            accountKey.pubKey,
        )
    }

    private fun makeCollection(id: String, label: String, zpub: String): PubKeyCollection {
        val pub = PubKeyModel(
            pubKey = zpub,
            label = "Deposit",
            type = AddressTypes.BIP84,
            change_index = 0,
            fingerPrint = "0badf00d",
            balance = 50_000_000L,
        )
        return PubKeyCollection(
            id = id,
            collectionLabel = label,
            pubs = arrayListOf(pub),
            balance = 50_000_000L,
        )
    }

    private fun launchFragment(
        collection: PubKeyCollection,
        onBeforeStart: ((SendFragment) -> Unit)? = null,
    ): SendFragment {
        destroyController()
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.create().get()
        val fragment = SendFragment().apply { mCollection = collection }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        onBeforeStart?.invoke(fragment)
        c.start().postCreate(null).resume().visible()
        settle()
        return fragment
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() {
        repeat(6) {
            idle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        }
    }

    private fun shot(fragment: SendFragment, name: String) {
        val dir = System.getenv("DRAFT_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val root = fragment.requireActivity().window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.width, root.height)
        idle()
        val bmp = Bitmap.createBitmap(
            root.width.coerceAtLeast(1),
            root.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        root.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun allSendTextFieldsDisableAndroidViewStateSaving() {
        val colA = makeCollection("col-a", "Everyday", zpubA)
        val fragment = launchFragment(colA)
        val root = fragment.requireView()

        assertFalse(root.findViewById<EditText>(R.id.btcAddress).isSaveEnabled)
        assertFalse(root.findViewById<EditText>(R.id.destinationLabelEditText).isSaveEnabled)
        assertFalse(root.findViewById<EditText>(R.id.btcEditText).isSaveEnabled)
        assertFalse(root.findViewById<EditText>(R.id.fiatEditText).isSaveEnabled)
        assertFalse(root.findViewById<AutoCompleteTextView>(R.id.pubKeySelector).isSaveEnabled)
        assertFalse(root.findViewById<EditText>(R.id.customFeeInput).isSaveEnabled)

        // Runtime batch row fields must also have saveEnabled = false
        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        val list = root.findViewById<ViewGroup>(R.id.batchPaymentsList)
        assertTrue(list.childCount >= 2)
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            assertFalse(row.findViewById<EditText>(R.id.batchRowAddress).isSaveEnabled)
            assertFalse(row.findViewById<EditText>(R.id.batchRowAmount).isSaveEnabled)
            assertFalse(row.findViewById<EditText>(R.id.batchRowFiat).isSaveEnabled)
            assertFalse(row.findViewById<EditText>(R.id.batchRowLabel).isSaveEnabled)
        }
    }

    @Test
    fun autoRestoresBatchDraftWithMaxRememberedAmountAndCoinRevalidationSummary() {
        val colA = makeCollection("col-a", "Everyday", zpubA)
        // Pair a fake Dojo serving prev-tx hex so compose runs on restore and recomputes Max.
        val params = SentinelState.getNetworkParam()!!
        val served = HashMap<String, String>()
        fun makeFunded(value: Long, index: Int): Utxo {
            val account = HD_Account(params, zpubA, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            val address = SegwitAddress(key.pubKey, params).bech32AsString
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            val funding = Transaction(params)
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val hex = Hex.toHexString(funding.bitcoinSerialize())
            val txid = funding.hash.toString()
            served[txid] = hex
            return Utxo(
                idx = txid,
                addr = address,
                confirmations = 6,
                script = Hex.toHexString(script),
                txHash = txid,
                txOutputN = 0,
                value = value,
                path = "m/0/$index",
                pubKey = zpubA,
            )
        }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val txid = request.path.orEmpty().substringAfter("/tx/").substringBefore("/hex")
                val hex = served[txid]
                return if (hex != null) {
                    MockResponse().setBody("""{"status":"ok","data":"$hex"}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
        prefs.enableTor = false
        val baseUrl = server.url("/").toString()
        prefs.apiEndPoint = baseUrl
        prefs.apiEndPointTor = baseUrl
        prefs.authorization = "test-jwt"
        prefs.refreshToken = "test-refresh"
        val u1 = makeFunded(200_000L, 0)
        val u2 = makeFunded(300_000L, 1)
        utxosLive.value = listOf(u1, u2)

        val draft = SendDraft(
            sourceCollectionId = colA.id,
            sourceCollectionName = colA.collectionLabel,
            fromPubKey = zpubA,
            fromPubLabel = "Deposit",
            isBatchMode = true,
            payments = listOf(
                DraftPayment(
                    address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
                    amountSats = 100_000L,
                    isMax = false,
                    label = "Hardware order",
                ),
                DraftPayment(
                    address = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3",
                    amountSats = 75_000L, // pre-Max remembered amount
                    isMax = true,
                    label = "Savings top-up",
                ),
            ),
            feeChoice = DraftFeeChoice.Custom("14", 14.0),
            pinnedOutpoints = setOf(CoinSelection.keyOf(u1), "33".repeat(32) + ":0"),
            acceptedFoldedFeeSats = null,
            psbtExportedOrShared = true,
        )
        assertTrue(SendDraftStore.save(draft, SendDraftStore.currentGeneration()))

        val fragment = launchFragment(colA) { it.viewModel.dojoPaired = { true } }
        val root = fragment.requireView()

        // Batch mode restored with both payments and pre-Max remembered amount
        assertTrue(fragment.viewModel.isBatchMode())
        val rows = fragment.viewModel.batchState.value!!.rows
        assertEquals(2, rows.size)
        assertEquals("Hardware order", rows[0].label)
        assertEquals(100_000L, rows[0].amountSats)
        assertFalse(rows[0].isMax)
        assertEquals("Savings top-up", rows[1].label)
        assertEquals(75_000L, rows[1].amountSats) // remembered pre-Max amount preserved!
        assertTrue(rows[1].isMax)

        // Wait for async batch compose on Dispatchers.Default to recompute Max
        val deadline = System.currentTimeMillis() + 5_000L
        while (fragment.viewModel.batchMaxComputedSats.value == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
            idle()
        }
        settle()

        // Max row recomputed and displayed both BTC and USD
        val computedMax = fragment.viewModel.batchMaxComputedSats.value
        assertNotNull(
            "Expected Max row to recompute on restore (blocker=${fragment.viewModel.spendBlocker.value}, utxos=${fragment.viewModel.utxoPool.value?.size})",
            computedMax,
        )
        assertTrue("Expected positive Max amount, got $computedMax", computedMax!! > 0L)
        val batchList = root.findViewById<ViewGroup>(R.id.batchPaymentsList)
        val maxRowView = batchList.getChildAt(1)
        val maxBtcText = maxRowView.findViewById<EditText>(R.id.batchRowAmount).text.toString()
        val maxFiatText = maxRowView.findViewById<EditText>(R.id.batchRowFiat).text.toString()
        assertTrue("Expected non-empty BTC on restored Max row, got '$maxBtcText'", maxBtcText.isNotBlank())
        assertTrue("Expected non-empty USD on restored Max row, got '$maxFiatText'", maxFiatText.isNotBlank())

        // Custom fee restored
        assertEquals("14", root.findViewById<EditText>(R.id.customFeeInput).text.toString())

        // Missing pinned coin fell back to auto and showed non-blocking dismissible summary
        assertTrue(fragment.viewModel.pinnedOutpoints.value.orEmpty().isEmpty())
        val summaryBar = root.findViewById<View>(R.id.draftRestoreSummaryBar)
        assertEquals(View.VISIBLE, summaryBar.visibility)
        val summaryText = root.findViewById<TextView>(R.id.draftRestoreSummaryText).text.toString()
        assertTrue(summaryText.contains("Some coins you chose are no longer available"))

        // Clear action visible at top
        val toolbar = root.findViewById<MaterialToolbar>(R.id.sendAppBar)
        assertTrue(toolbar.menu.findItem(R.id.action_clear_draft).isVisible)

        shot(fragment, "01-restored-draft-form")

        // Dismiss summary
        root.findViewById<View>(R.id.draftRestoreDismissBtn).performClick()
        idle()
        assertEquals(View.GONE, summaryBar.visibility)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun otherCollectionShowsQuietBannerWithoutAmountAndLeavingEmptyKeepsOldDraft() {
        val colA = makeCollection("col-a", "Everyday", zpubA)
        val colB = makeCollection("col-b", "Cold storage", zpubB)

        val draft = SendDraft(
            sourceCollectionId = colA.id,
            sourceCollectionName = colA.collectionLabel,
            fromPubKey = zpubA,
            fromPubLabel = "Deposit",
            isBatchMode = false,
            payments = listOf(
                DraftPayment(
                    address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
                    amountSats = 420_000L,
                    isMax = false,
                    label = "Invoice",
                ),
            ),
        )
        assertTrue(SendDraftStore.save(draft, SendDraftStore.currentGeneration()))

        val fragmentB = launchFragment(colB)
        val rootB = fragmentB.requireView()

        // Form stays empty
        assertEquals("", rootB.findViewById<EditText>(R.id.btcAddress).text.toString())
        assertEquals("", rootB.findViewById<EditText>(R.id.btcEditText).text.toString())

        // Banner shows collection name, Open + discard, and NO amount
        val otherBar = rootB.findViewById<View>(R.id.draftOtherCollectionBar)
        assertEquals(View.VISIBLE, otherBar.visibility)
        val otherText = rootB.findViewById<TextView>(R.id.draftOtherCollectionText).text.toString()
        assertEquals("Unfinished payment in Everyday.", otherText)
        assertFalse(otherText.contains("420"))
        assertFalse(otherText.contains("BTC"))

        shot(fragmentB, "02-other-collection-draft-line")

        // Leaving colB empty keeps colA's draft
        destroyController()
        assertNotNull(SendDraftStore.current())
        assertEquals("col-a", SendDraftStore.current()?.sourceCollectionId)

        // Opening colB again and tapping discard drops the draft
        val fragmentB2 = launchFragment(colB)
        fragmentB2.requireView().findViewById<View>(R.id.draftOtherCollectionDiscardBtn).performClick()
        idle()
        assertNull(SendDraftStore.current())
        assertEquals(View.GONE, fragmentB2.requireView().findViewById<View>(R.id.draftOtherCollectionBar).visibility)
    }

    @Test
    fun clearWithUndoAndLockWipesLiveFormAndBlocksUndoAndTeardownResave() {
        val colA = makeCollection("col-a", "Everyday", zpubA)
        val fragment = launchFragment(colA)
        val root = fragment.requireView()

        root.findViewById<EditText>(R.id.btcAddress)
            .setText("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
        root.findViewById<EditText>(R.id.destinationLabelEditText).setText("Rent")
        root.findViewById<EditText>(R.id.btcEditText).setText("0.00500000")
        settle()

        val toolbar = root.findViewById<MaterialToolbar>(R.id.sendAppBar)
        val clearItem = toolbar.menu.findItem(R.id.action_clear_draft)
        assertTrue(clearItem.isVisible)

        // Tap Clear -> form empties, Undo bar shows
        toolbar.menu.performIdentifierAction(R.id.action_clear_draft, 0)
        settle()
        assertEquals("", root.findViewById<EditText>(R.id.btcAddress).text.toString())
        assertEquals("", root.findViewById<EditText>(R.id.destinationLabelEditText).text.toString())
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.draftClearedUndoBar).visibility)

        // Tap Undo -> restores address and label
        root.findViewById<View>(R.id.draftClearedUndoBtn).performClick()
        settle()
        assertEquals(
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            root.findViewById<EditText>(R.id.btcAddress).text.toString(),
        )
        assertEquals("Rent", root.findViewById<EditText>(R.id.destinationLabelEditText).text.toString())

        // Now tap Clear again so Undo bar is visible, then trigger wallet lock!
        toolbar.menu.performIdentifierAction(R.id.action_clear_draft, 0)
        settle()
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.draftClearedUndoBar).visibility)

        lockIdleSecrets(access)
        idle()

        // Lock wiped the draft, hid Undo (Undo must not survive lock), and emptied the live form
        assertNull(SendDraftStore.current())
        assertEquals(View.GONE, root.findViewById<View>(R.id.draftClearedUndoBar).visibility)
        assertEquals("", root.findViewById<EditText>(R.id.btcAddress).text.toString())

        // Also test locking while live form has content -> empties immediately and teardown cannot re-save!
        val fragment2 = launchFragment(colA)
        val root2 = fragment2.requireView()
        root2.findViewById<EditText>(R.id.btcAddress)
            .setText("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
        root2.findViewById<EditText>(R.id.destinationLabelEditText).setText("Secret")
        settle()

        lockIdleSecrets(access)
        idle()
        assertEquals("", root2.findViewById<EditText>(R.id.btcAddress).text.toString())
        assertEquals("", root2.findViewById<EditText>(R.id.destinationLabelEditText).text.toString())
        assertNull(SendDraftStore.current())

        // Tearing down the activity after lock must NOT re-save anything
        destroyController()
        assertNull(SendDraftStore.current())
    }

    @Test
    fun streetModeMasksRestoredAmountsWhileKeepingLabelsAddressesAndFeeVisible() {
        prefs.streetMode = true
        val colA = makeCollection("col-a", "Everyday", zpubA)
        val draft = SendDraft(
            sourceCollectionId = colA.id,
            sourceCollectionName = colA.collectionLabel,
            fromPubKey = zpubA,
            fromPubLabel = "Deposit",
            isBatchMode = false,
            payments = listOf(
                DraftPayment(
                    address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
                    amountSats = 250_000L,
                    isMax = false,
                    label = "Studio rent",
                ),
            ),
            feeChoice = DraftFeeChoice.Custom("11", 11.0),
        )
        assertTrue(SendDraftStore.save(draft, SendDraftStore.currentGeneration()))

        val fragment = launchFragment(colA)
        val root = fragment.requireView()

        // Payment amount masked, address/label/fee visible
        assertEquals("••••••", root.findViewById<EditText>(R.id.btcEditText).text.toString())
        assertEquals("••••••", root.findViewById<EditText>(R.id.fiatEditText).text.toString())
        assertEquals(
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            root.findViewById<EditText>(R.id.btcAddress).text.toString(),
        )
        assertEquals("Studio rent", root.findViewById<EditText>(R.id.destinationLabelEditText).text.toString())
        assertEquals("11", root.findViewById<EditText>(R.id.customFeeInput).text.toString())

        shot(fragment, "03-restored-street-mode")
    }

    @Test
    fun lockWipesStoppedLiveBatchFormUnderLockScreenAndTeardownCannotResave() {
        val colA = makeCollection("col-a", "Everyday", zpubA)
        val fragment = launchFragment(colA)
        val root = fragment.requireView()

        // Enter batch mode and fill both rows
        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        val batchList = root.findViewById<ViewGroup>(R.id.batchPaymentsList)
        assertEquals(2, batchList.childCount)
        val row0 = batchList.getChildAt(0)
        val row1 = batchList.getChildAt(1)
        row0.findViewById<EditText>(R.id.batchRowAddress)
            .setText("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
        row0.findViewById<EditText>(R.id.batchRowLabel).setText("Private invoice")
        row1.findViewById<EditText>(R.id.batchRowAddress)
            .setText("bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3")
        row1.findViewById<EditText>(R.id.batchRowLabel).setText("Vault sweep")
        settle()

        // Simulate lock screen covering Send: pause + stop so viewLifecycleOwner is STOPPED
        controller?.pause()?.stop()
        idle()
        assertNotNull("Draft should exist before lock", SendDraftStore.current())

        // Wallet locks while Send is stopped underneath
        lockIdleSecrets(access)
        idle()

        // Store is wiped AND live batch views underneath are synchronously emptied
        assertNull(SendDraftStore.current())
        assertEquals(0, batchList.childCount)
        assertEquals(View.GONE, root.findViewById<View>(R.id.batchSectionContainer).visibility)
        assertEquals("", root.findViewById<EditText>(R.id.btcAddress).text.toString())
        assertEquals("", root.findViewById<EditText>(R.id.destinationLabelEditText).text.toString())
        assertFalse(fragment.viewModel.isBatchMode())

        // Tearing down the stopped activity after lock must NOT re-save anything
        controller?.destroy()
        controller = null
        idle()
        assertNull(SendDraftStore.current())
    }
}
