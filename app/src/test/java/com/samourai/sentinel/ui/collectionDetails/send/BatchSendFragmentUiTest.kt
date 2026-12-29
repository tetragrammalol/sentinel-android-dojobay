package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bitcoinj.params.MainNetParams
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
 * #722: batched Send on the real SendFragment. With BATCH_SHOTS_DIR set,
 * the single-payment screen, a three-payment batch, the small-change
 * offer and the review diagram are also saved as PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchSendFragmentUiTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var zpub: String
    private var controller: ActivityController<SendHostActivity>? = null

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.fiatDisabled = false
        prefs.selectedCurrency = "USD"
        prefs.exchangeRate = 99_900L

        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()

        val seed = ByteArray(32) { (it + 11).toByte() }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val accountKey = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        zpub = XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB,
            accountKey.depth.toByte(),
            accountKey.parentFingerprint,
            accountKey.childNumber.i(),
            accountKey.chainCode,
            accountKey.pubKey,
        )
        val utxoDao = object : UtxoDao {
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> = emptyList()
            override fun getUTXObyCollectionAndPubKey(collectionId: String, pubKey: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(collectionId: String, pubKeys: List<String>): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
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
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                },
            )
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    private fun launchFragment(): SendFragment {
        val pub = PubKeyModel(
            pubKey = zpub,
            label = "Deposit",
            type = AddressTypes.BIP84,
            change_index = 0,
            fingerPrint = "0badf00d",
            balance = 50_000_000L,
        )
        val collection = PubKeyCollection(
            collectionLabel = "Everyday collection",
            pubs = arrayListOf(pub),
            balance = 50_000_000L,
        )
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SendFragment().apply { mCollection = collection }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        idle()
        return fragment
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() {
        repeat(8) {
            idle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60))
        }
    }

    private fun rows(fragment: SendFragment): ViewGroup =
        fragment.requireView().findViewById(R.id.batchPaymentsList)

    private fun top(view: View): Int {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return loc[1]
    }

    private fun shot(fragment: SendFragment, name: String) {
        val dir = System.getenv("BATCH_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val root = fragment.requireActivity().window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.width, root.height)
        idle()
        val bmp = Bitmap.createBitmap(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun singlePaymentStaysUnclutteredAndAddPaymentOpensBatch() {
        val fragment = launchFragment()
        val root = fragment.requireView()
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.addressAreaContainer).visibility)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.addPaymentBtn).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.batchSectionContainer).visibility)
        shot(fragment, "single-payment-default")

        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        assertTrue(fragment.viewModel.isBatchMode())
        assertEquals(View.GONE, root.findViewById<View>(R.id.addressAreaContainer).visibility)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.batchSectionContainer).visibility)
        assertEquals(2, rows(fragment).childCount)
    }

    @Test
    fun addingAndRemovingRowsKeepsComposeOrderAndLayoutOrder() {
        val fragment = launchFragment()
        val root = fragment.requireView()
        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        root.findViewById<View>(R.id.batchAddPaymentBtn).performClick()
        settle()
        assertEquals(3, rows(fragment).childCount)

        val titles = (0 until rows(fragment).childCount).map { i ->
            rows(fragment).getChildAt(i).findViewById<TextView>(R.id.batchRowTitle).text.toString()
        }
        assertEquals(listOf("Payment 1", "Payment 2", "Payment 3"), titles)

        val payments = root.findViewById<View>(R.id.batchSectionContainer)
        val from = root.findViewById<View>(R.id.pubKeySelectorLayout)
        val coins = root.findViewById<View>(R.id.coinControlRow)
        val balance = root.findViewById<View>(R.id.balanceCheckCard)
        val fee = root.findViewById<View>(R.id.feeSelector)
        balance.visibility = View.VISIBLE
        settle()
        assertTrue("payments above From", top(payments) < top(from))
        assertTrue("From above coins", top(from) < top(coins))
        assertTrue("coins above balance check", top(coins) < top(balance))
        assertTrue("balance check above fee controls", top(balance) < top(fee))

        val fiat = rows(fragment).getChildAt(0).findViewById<View>(R.id.batchRowFiatLayout)
        assertEquals(View.VISIBLE, fiat.visibility)

        shot(fragment, "batch-three-payments")

        val remove = rows(fragment).getChildAt(1).findViewById<View>(R.id.batchRowRemoveBtn)
        remove.performClick()
        settle()
        assertEquals(2, rows(fragment).childCount)
        assertTrue(fragment.viewModel.isBatchMode())

        rows(fragment).getChildAt(0).findViewById<View>(R.id.batchRowRemoveBtn).performClick()
        settle()
        assertTrue(!fragment.viewModel.isBatchMode())
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.addressAreaContainer).visibility)
    }

    @Test
    fun smallChangeOfferAndReviewDiagramCanBeShown() {
        val fragment = launchFragment()
        val root = fragment.requireView()
        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        root.findViewById<View>(R.id.batchAddPaymentBtn).performClick()
        settle()

        val offerField = generateSequence<Class<*>>(fragment.viewModel.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == "_smallChangeOffer" } }
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val offerLive = offerField.get(fragment.viewModel) as MutableLiveData<SmallChangeOffer?>
        val balanceField = generateSequence<Class<*>>(fragment.viewModel.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == "_balanceCheck" } }
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val balanceLive = balanceField.get(fragment.viewModel) as MutableLiveData<BatchBalanceCheck?>
        balanceLive.value = BatchBalanceCheck(
            inputsSats = 72_000L,
            paymentsSats = 70_000L,
            changeSats = 800L,
            feeSats = 1_200L,
        )
        offerLive.value = SmallChangeOffer(
            changeSats = 800L,
            thresholdSats = 1_000L,
            isDust = false,
            foldedFeeSats = 2_000L,
            extraFeeOverNoChangeSats = 955L,
            accepted = false,
        )
        settle()
        val card = root.findViewById<View>(R.id.smallChangeCard)
        assertEquals(View.VISIBLE, card.visibility)
        assertEquals(
            "Only 800 sats left as change",
            root.findViewById<TextView>(R.id.smallChangeTitle).text.toString(),
        )
        val scroll = root.findViewById<android.widget.ScrollView>(R.id.fragment_compose_tx)
        scroll.scrollTo(0, card.top - (card.height / 2))
        settle()
        shot(fragment, "small-change-offer")
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        settle()
        val slider = root.findViewById<View>(R.id.feeSlider)
        val bar = root.findViewById<View>(R.id.composeBtn).parent as View
        val sliderVisible = android.graphics.Rect()
        val sliderShown = slider.getGlobalVisibleRect(sliderVisible)
        shot(fragment, "batch-fee-slider-bottom")
        val bottom = scroll.scrollY
        val renderMethod = SendFragment::class.java.getDeclaredMethod("renderBatchSendState", BatchSendState::class.java)
        renderMethod.isAccessible = true
        renderMethod.invoke(fragment, fragment.viewModel.batchState.value)
        settle()
        assertEquals("a later update keeps the scrolled position", bottom, scroll.scrollY)
        val feeControls = root.findViewById<View>(R.id.feeSelector)
        assertTrue(
            "all fee controls should be above the Compose bar",
            top(feeControls) + feeControls.height <= top(bar),
        )
        assertEquals(View.VISIBLE, slider.visibility)
        assertTrue(
            "fee slider should be fully visible above the Compose bar: slider " +
                top(slider) + ".." + (top(slider) + slider.height) +
                ", visible " + sliderVisible + ", bar top " + top(bar) +
                ", scroll " + scroll.scrollY + "/" + scroll.getChildAt(0).height +
                " height " + scroll.height,
            sliderShown && sliderVisible.height() == slider.height &&
                top(slider) + slider.height <= top(bar),
        )
        scroll.scrollTo(0, 0)

        val params = MainNetParams.get()
        val addr1 = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        val addr2 = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        val addr3 = "bc1q9vza2e8x573nczrlzms0wvx3gsqjx7vavgkx0l"
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput("a".repeat(64) + ":0", 100_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptForAddress(addr3, params), 30_000L),
                TxDiagramOutput(scriptForAddress(addr1, params), 40_000L),
                TxDiagramOutput(scriptForAddress(addr2, params), 28_500L),
            ),
            destinationAddress = addr1,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = listOf(
                BatchPaymentDiagramInfo(ordinal = 1, address = addr1, label = "Demo rent"),
                BatchPaymentDiagramInfo(ordinal = 2, address = addr2, label = null),
                BatchPaymentDiagramInfo(ordinal = 3, address = addr3, label = "Demo savings"),
            ),
        )
        val render = SendFragment::class.java.getDeclaredMethod("renderTxDiagram", TxDiagram::class.java)
        render.isAccessible = true
        val review = root.findViewById<View>(R.id.fragment_broadcast_tx)
        review.visibility = View.VISIBLE
        render.invoke(fragment, diagram)
        root.findViewById<View>(R.id.psbtQRCodeCard)?.visibility = View.GONE
        settle()
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.txDiagramCard).visibility)
        val outputs = root.findViewById<ViewGroup>(R.id.txDiagramOutputs)
        val numbered = (0 until outputs.childCount)
            .map { outputs.getChildAt(it) }
            .first { v ->
                v.contentDescription?.toString()?.contains("Payment 2") == true
            }
        val name = numbered.findViewById<TextView>(R.id.txDiagramRowName)
        assertEquals(1, name.maxLines)
        assertTrue(name.text.toString() == "Payment 2" || name.text.toString() == "#2")
        assertEquals(0, name.layout.getEllipsisCount(0))
        assertTrue(
            root.findViewById<View>(R.id.txDiagramOutputs).width >
                root.findViewById<View>(R.id.txDiagramInputs).width
        )
        shot(fragment, "review-diagram")
        numbered.performClick()
        settle()
        val caption = root.findViewById<TextView>(R.id.txDiagramAddressPanelCaption).text.toString()
        assertTrue("tap card keeps the full payment name: " + caption, caption.contains("Payment 2"))
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun narrowReviewDiagramKeepsPaymentNumberVisibleAndFullNameInDetails() {
        val fragment = launchFragment()
        val root = fragment.requireView()
        val params = MainNetParams.get()
        val addr1 = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        val addr2 = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        val addr3 = "bc1q9vza2e8x573nczrlzms0wvx3gsqjx7vavgkx0l"
        val diagram = diagramFor(
            inputs = listOf(TxDiagramInput("a".repeat(64) + ":0", 100_000L)),
            outputs = listOf(
                TxDiagramOutput(scriptForAddress(addr3, params), 30_000L),
                TxDiagramOutput(scriptForAddress(addr1, params), 40_000L),
                TxDiagramOutput(scriptForAddress(addr2, params), 28_567L),
            ),
            destinationAddress = addr1,
            params = params,
            coinLabels = emptyMap(),
            addressLabels = emptyMap(),
            batchPayments = listOf(
                BatchPaymentDiagramInfo(ordinal = 1, address = addr1, label = "Demo rent"),
                BatchPaymentDiagramInfo(ordinal = 2, address = addr2, label = null),
                BatchPaymentDiagramInfo(ordinal = 3, address = addr3, label = "Demo savings"),
            ),
        )
        val render = SendFragment::class.java.getDeclaredMethod("renderTxDiagram", TxDiagram::class.java)
        render.isAccessible = true
        val review = root.findViewById<View>(R.id.fragment_broadcast_tx)
        review.visibility = View.VISIBLE
        render.invoke(fragment, diagram)
        root.findViewById<View>(R.id.psbtQRCodeCard)?.visibility = View.GONE
        settle()
        val outputs = root.findViewById<ViewGroup>(R.id.txDiagramOutputs)
        val numbered = (0 until outputs.childCount)
            .map { outputs.getChildAt(it) }
            .first { it.contentDescription?.toString()?.contains("Payment 2") == true }
        val name = numbered.findViewById<TextView>(R.id.txDiagramRowName)
        assertTrue(
            "narrow diagram name: " + name.text,
            name.text.toString() == "Payment 2" || name.text.toString() == "#2",
        )
        val value = numbered.findViewById<TextView>(R.id.txDiagramRowValue)
        assertTrue(top(value) >= top(name) + name.height)
        assertEquals(1, name.maxLines)
        assertEquals(
            "visible diagram name: width=" + name.width + " text=" + name.text,
            0,
            name.layout.getEllipsisCount(0),
        )
        assertTrue(root.findViewById<View>(R.id.txDiagramCard).contentDescription.toString().contains("Payment 2"))
        shot(fragment, "review-diagram-narrow")
        numbered.performClick()
        settle()
        val caption = root.findViewById<TextView>(R.id.txDiagramAddressPanelCaption).text.toString()
        assertTrue(caption, caption.contains("Payment 2"))

    }

    @Test
    fun singlePaymentWithSpendableCoinsKeepsTheExistingTapTotalToSpendAll() {
        val fragment = launchFragment()
        val root = fragment.requireView()
        fragment.viewModel.applySelectableUtxos(
            listOf(
                Utxo(
                    idx = "funded-coin",
                    addr = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
                    confirmations = 6,
                    script = "0014751e76e8199196d454941c45d1b3a323f1433bd6",
                    txHash = "a".repeat(64),
                    txOutputN = 0,
                    value = 50_000_000L,
                    pubKey = zpub,
                ),
            ),
        )
        settle()
        assertTrue(!fragment.viewModel.isBatchMode())
        assertEquals(50_000_000L, fragment.viewModel.selectableSpendable.value)
        val total = root.findViewById<TextView>(R.id.totalBTC)
        assertTrue(total.isShown)
        assertTrue(total.hasOnClickListeners())
        assertTrue(root.findViewById<View>(R.id.textView12).hasOnClickListeners())
        assertTrue(total.text.toString(), total.text.toString().contains("0.5"))
        shot(fragment, "single-payment-funded")
        total.performClick()
        settle()
        assertTrue(fragment.viewModel.isSpendAll())
        val amount = root.findViewById<TextView>(R.id.btcEditText).text.toString()
        assertTrue("amount should be the available balance: " + amount, amount.contains("0.5"))
    }
}
