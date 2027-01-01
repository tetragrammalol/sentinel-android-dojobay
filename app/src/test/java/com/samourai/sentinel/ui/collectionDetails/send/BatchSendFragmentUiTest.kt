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

    private fun launchFragment(key: String = zpub): SendFragment {
        val pub = PubKeyModel(
            pubKey = key,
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
    private fun field(target: Any, name: String): java.lang.reflect.Field =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> live(target: Any, name: String): MutableLiveData<T> =
        field(target, name).get(target) as MutableLiveData<T>

    private fun openBatch(key: String = zpub, count: Int = 3): SendFragment {
        val fragment = launchFragment(key)
        val root = fragment.requireView()
        root.findViewById<View>(R.id.addPaymentBtn).performClick()
        settle()
        repeat(count - 2) {
            root.findViewById<View>(R.id.batchAddPaymentBtn).performClick()
            settle()
        }
        return fragment
    }

    private fun stopAndResume(change: () -> Unit) {
        controller!!.pause().stop()
        change()
        controller!!.restart().start().resume()
        settle()
    }

    @Test
    fun resumingAppliesStreetModeToBatchRowsBalanceAndSmallChange() {
        val fragment = openBatch()
        val root = fragment.requireView()
        val vm = fragment.viewModel
        val ids = vm.batchState.value!!.rows.map { it.id }
        val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        vm.setBatchRowAddress(ids[0], address, BatchEntrySource.TYPED)
        vm.setBatchRowAmount(ids[0], 40_000L)
        vm.setBatchRowAmount(ids[1], 30_000L)
        settle()

        fun publishChecks() {
            live<BatchBalanceCheck?>(vm, "_balanceCheck").value = BatchBalanceCheck(
                inputsSats = 72_000L,
                paymentsSats = 70_000L,
                changeSats = 800L,
                feeSats = 1_200L,
            )
            live<SmallChangeOffer?>(vm, "_smallChangeOffer").value = SmallChangeOffer(
                changeSats = 800L,
                thresholdSats = 1_000L,
                isDust = false,
                foldedFeeSats = 2_000L,
                extraFeeOverNoChangeSats = 955L,
                accepted = false,
            )
            settle()
        }
        publishChecks()

        val firstAmount = rows(fragment).getChildAt(0).findViewById<TextView>(R.id.batchRowAmount)
        val secondAmount = rows(fragment).getChildAt(1).findViewById<TextView>(R.id.batchRowAmount)
        val firstFiat = rows(fragment).getChildAt(0).findViewById<TextView>(R.id.batchRowFiat)
        fun text(id: Int) = root.findViewById<TextView>(id).text.toString()

        val amountBefore = firstAmount.text.toString()
        val secondBefore = secondAmount.text.toString()
        assertEquals("Payments: 0.00070000 BTC", text(R.id.balanceCheckPaymentsRow))
        assertEquals("Only 800 sats left as change", text(R.id.smallChangeTitle))
        val feeBefore = text(R.id.balanceCheckFeeRow)
        val changeBefore = text(R.id.balanceCheckChangeRow)
        assertTrue(amountBefore.contains("0.0004"))

        // The focused amount is hidden and cleared, as when focusing a masked field.
        firstAmount.requestFocus()
        assertTrue(firstAmount.hasFocus())
        stopAndResume { prefs.streetMode = true }

        assertEquals("", firstAmount.text.toString())
        assertEquals("••••••", secondAmount.text.toString())
        assertEquals("••••••", firstFiat.text.toString())
        assertTrue(!firstFiat.isEnabled)
        val mask = com.samourai.sentinel.util.StreetModeDisplay.formatBalance(
            70_000L, prefs.balanceDisplayMode, true,
        )
        assertTrue(!mask.contains("0.0007"))
        assertEquals("Payments: $mask", text(R.id.balanceCheckPaymentsRow))
        assertEquals("Change: $mask", text(R.id.balanceCheckChangeRow))
        assertEquals("Only a little change remains", text(R.id.smallChangeTitle))
        assertEquals(feeBefore, text(R.id.balanceCheckFeeRow))
        assertEquals(
            address,
            rows(fragment).getChildAt(0).findViewById<TextView>(R.id.batchRowAddress).text.toString(),
        )
        assertEquals(listOf(40_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })

        stopAndResume { prefs.streetMode = false }
        assertEquals(amountBefore, firstAmount.text.toString())
        assertEquals(secondBefore, secondAmount.text.toString())
        assertTrue(firstFiat.isEnabled)
        assertEquals("Payments: 0.00070000 BTC", text(R.id.balanceCheckPaymentsRow))
        assertEquals(changeBefore, text(R.id.balanceCheckChangeRow))
        assertEquals(feeBefore, text(R.id.balanceCheckFeeRow))
        assertEquals("Only 800 sats left as change", text(R.id.smallChangeTitle))
    }

    @Test
    fun postmixSourceFlagsLegacyAndNestedBatchPayees() {
        val seed = ByteArray(32) { (it + 11).toByte() }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        // 2147483646 hardened encodes as 0xFFFFFFFE.
        val postmix = XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB,
            3.toByte(),
            0,
            -2,
            master.chainCode,
            master.pubKey,
        )
        val fragment = openBatch(postmix, count = 3)
        val vm = fragment.viewModel
        val ids = vm.batchState.value!!.rows.map { it.id }
        val legacy = "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"
        val nested = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"
        val segwit = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

        fun awaitRefused(expected: Set<Long>) {
            val until = System.currentTimeMillis() + 5_000L
            do {
                settle()
                if (vm.batchValidation.value?.postmixRefusedRowIds == expected) return
                Thread.sleep(10)
            } while (System.currentTimeMillis() < until)
            assertEquals(expected, vm.batchValidation.value?.postmixRefusedRowIds)
        }

        vm.setBatchRowAddress(ids[0], legacy, BatchEntrySource.PASTED)
        vm.setBatchRowAddress(ids[1], nested, BatchEntrySource.PASTED)
        vm.setBatchRowAddress(ids[2], segwit, BatchEntrySource.PASTED)
        ids.forEach { vm.setBatchRowAmount(it, 10_000L) }
        awaitRefused(setOf(ids[0], ids[1]))
        settle()
        for (i in 0..1) {
            val note = rows(fragment).getChildAt(i).findViewById<TextView>(R.id.batchRowNote)
            assertEquals(View.VISIBLE, note.visibility)
            assertEquals(fragment.getString(R.string.send_batch_postmix_refused), note.text.toString())
        }
        val segwitNote = rows(fragment).getChildAt(2).findViewById<TextView>(R.id.batchRowNote)
        assertTrue(segwitNote.text.toString() != fragment.getString(R.string.send_batch_postmix_refused))

        // The same payees from an ordinary account are not a Postmix refusal.
        val collection = fragment.mCollection!!
        val ordinary = collection.pubs[0].copy(pubKey = zpub)
        val ordinaryCollection = collection.copy(pubs = arrayListOf(ordinary))
        vm.setPublicKey(ordinary, fragment.viewLifecycleOwner, ordinaryCollection)
        vm.setBatchRowAddress(ids[0], legacy, BatchEntrySource.PASTED)
        vm.setBatchRowAddress(ids[1], nested, BatchEntrySource.PASTED)
        ids.forEach { vm.setBatchRowAmount(it, 10_000L) }
        awaitRefused(emptySet())
    }

    private fun deliverScan(fragment: SendFragment, request: String, value: String) {
        fragment.parentFragmentManager.setFragmentResult(
            request,
            android.os.Bundle().apply {
                putString(com.samourai.sentinel.ui.views.codeScanner.CameraFragmentBottomSheet.RESULT_TEXT, value)
            },
        )
        settle()
    }

    private fun startRowScan(fragment: SendFragment, index: Int) {
        rows(fragment).getChildAt(index).findViewById<View>(R.id.batchRowScanBtn).performClick()
        settle()
        assertEquals(
            fragment.viewModel.batchState.value!!.rows[index].id,
            field(fragment, "batchScanTargetRowId").get(fragment),
        )
    }

    /** Recreates the activity, so the Send fragment is a new instance restored from saved state. */
    private fun recreateSend(fragment: SendFragment): SendFragment {
        val collection = fragment.mCollection!!
        // Keep the camera out of the restoration; the result is delivered directly.
        fragment.parentFragmentManager.findFragmentByTag("scan_address")?.let {
            fragment.parentFragmentManager.beginTransaction().remove(it).commitNow()
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                if (activity is SendHostActivity) {
                    activity.setTheme(R.style.AppThemeV3)
                    activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
                        object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                            override fun onFragmentPreCreated(
                                fm: androidx.fragment.app.FragmentManager,
                                f: androidx.fragment.app.Fragment,
                                savedInstanceState: android.os.Bundle?,
                            ) {
                                if (f is SendFragment) f.mCollection = collection
                            }
                        },
                        false,
                    )
                }
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        try {
            controller!!.recreate()
            settle()
        } finally {
            app.unregisterActivityLifecycleCallbacks(callbacks)
        }
        val restored = controller!!.get().supportFragmentManager.findFragmentByTag("send") as SendFragment
        assertTrue("a new Send fragment is restored", restored !== fragment)
        return restored
    }

    @Test
    fun scannedPaymentReturnsToItsOriginalRowAfterRecreation() {
        var fragment = openBatch()
        val ids = fragment.viewModel.batchState.value!!.rows.map { it.id }
        val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        startRowScan(fragment, 1)
        fragment = recreateSend(fragment)
        deliverScan(fragment, "send_scan_payment", "bitcoin:$address?amount=0.0002")

        val after = fragment.viewModel.batchState.value!!.rows
        assertEquals(ids, after.map { it.id })
        assertEquals(listOf("", address, ""), after.map { it.address })
        assertEquals(listOf(null, 20_000L, null), after.map { it.amountSats })
        assertEquals(null, field(fragment, "batchScanTargetRowId").get(fragment))

        val second = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        startRowScan(fragment, 2)
        fragment = recreateSend(fragment)
        deliverScan(fragment, "send_scan_address", second)
        assertEquals(
            listOf("", address, second),
            fragment.viewModel.batchState.value!!.rows.map { it.address },
        )
    }

    @Test
    fun scanIsDroppedWhenItsTargetRowWasRemoved() {
        var fragment = openBatch(count = 4)
        val ids = fragment.viewModel.batchState.value!!.rows.map { it.id }
        val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

        startRowScan(fragment, 1)
        fragment.viewModel.removeBatchPayment(ids[1])
        settle()
        fragment = recreateSend(fragment)
        val before = fragment.viewModel.batchState.value!!.rows
        deliverScan(fragment, "send_scan_payment", "bitcoin:$address?amount=0.0002")
        assertEquals(before, fragment.viewModel.batchState.value!!.rows)
        assertEquals(null, field(fragment, "batchScanTargetRowId").get(fragment))

        startRowScan(fragment, 2)
        val secondTarget = fragment.viewModel.batchState.value!!.rows[2].id
        fragment.viewModel.removeBatchPayment(secondTarget)
        settle()
        val beforeAddressScan = fragment.viewModel.batchState.value!!.rows
        deliverScan(fragment, "send_scan_address", address)
        assertEquals(beforeAddressScan, fragment.viewModel.batchState.value!!.rows)

        // A general toolbar scan still fills the first blank row.
        val show = SendFragment::class.java.getDeclaredMethod("showScanner", String::class.java, Long::class.javaObjectType)
        show.isAccessible = true
        show.invoke(fragment, "send_scan_payment", null)
        settle()
        deliverScan(fragment, "send_scan_payment", "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3")
        assertEquals(
            "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3",
            fragment.viewModel.batchState.value!!.rows[0].address,
        )
    }

    @Test
    fun changingBatchRowAmountInvalidatesReviewedSnapshot() {
        val fragment = openBatch(count = 2)
        val vm = fragment.viewModel
        val ids = vm.batchState.value!!.rows.map { it.id }
        val snapshotClass = Class.forName(SendViewModel::class.java.name + "\$ReviewedPsbt")
        val ctor = snapshotClass.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val reviewed = field(vm, "reviewedPsbt")
        reviewed.set(vm, ctor.newInstance(byteArrayOf(1, 2, 3), emptySet<String>(), "", null, null, null))
        assertTrue(reviewed.get(vm) != null)

        vm.setBatchRowAmount(ids[1], 12_345L)

        assertEquals(null, reviewed.get(vm))
        assertEquals(12_345L, vm.batchState.value!!.rows[1].amountSats)
        assertEquals(null, vm.batchState.value!!.rows[0].amountSats)
    }

    private fun plantBatchReview(vm: SendViewModel): java.lang.reflect.Field {
        val snapshotClass = Class.forName(SendViewModel::class.java.name + "\$ReviewedPsbt")
        val ctor = snapshotClass.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val reviewed = field(vm, "reviewedPsbt")
        reviewed.set(vm, ctor.newInstance(byteArrayOf(1, 2, 3), emptySet<String>(), "", null, null, null))
        return reviewed
    }

    private fun openBatchWithAmounts(): SendFragment {
        val fragment = openBatch()
        val vm = fragment.viewModel
        val ids = vm.batchState.value!!.rows.map { it.id }
        vm.setBatchRowAmount(ids[0], 40_000L)
        vm.setBatchRowAmount(ids[1], 30_000L)
        settle()
        return fragment
    }

    @Test
    fun typingAfterResumeEnablesStreetModeReplacesFocusedMaskedAmount() {
        val fragment = openBatchWithAmounts()
        val vm = fragment.viewModel
        val amount = rows(fragment).getChildAt(0).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        amount.requestFocus()
        assertTrue(amount.hasFocus())
        val reviewed = plantBatchReview(vm)
        val snapshot = reviewed.get(vm)

        stopAndResume { prefs.streetMode = true }

        assertTrue(amount.hasFocus())
        assertEquals("", amount.text.toString())
        assertEquals(listOf(40_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })
        assertTrue(reviewed.get(vm) === snapshot)

        amount.append("1")
        settle()
        assertEquals("1", amount.text.toString())
        assertEquals(listOf(100_000_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })
        assertEquals(null, reviewed.get(vm))

        stopAndResume { prefs.streetMode = false }
        assertEquals("1.00000000", amount.text.toString())
    }

    @Test
    fun disablingStreetModeRestoresFocusedAmountsHiddenWithoutEditing() {
        val fragment = openBatchWithAmounts()
        val vm = fragment.viewModel
        val first = rows(fragment).getChildAt(0).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        val second = rows(fragment).getChildAt(1).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        val firstBefore = first.text.toString()
        val secondBefore = second.text.toString()
        val reviewed = plantBatchReview(vm)
        val snapshot = reviewed.get(vm)

        first.requestFocus()
        stopAndResume { prefs.streetMode = true }
        assertTrue(first.hasFocus())
        assertEquals("", first.text.toString())

        stopAndResume { prefs.streetMode = false }
        assertTrue(first.hasFocus())
        assertEquals(firstBefore, first.text.toString())

        // Gaining focus on an already masked field clears it in the same way.
        stopAndResume { prefs.streetMode = true }
        assertEquals("••••••", second.text.toString())
        second.requestFocus()
        assertTrue(second.hasFocus())
        assertEquals("", second.text.toString())

        stopAndResume { prefs.streetMode = false }
        assertTrue(second.hasFocus())
        assertEquals(secondBefore, second.text.toString())
        assertEquals(listOf(40_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })
        assertTrue(reviewed.get(vm) === snapshot)
    }

    @Test
    fun editingResidualMaskReplacesItAndMaskCharactersAreNotAmounts() {
        val fragment = openBatchWithAmounts()
        val vm = fragment.viewModel
        val first = rows(fragment).getChildAt(0).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        val second = rows(fragment).getChildAt(1).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        first.requestFocus()
        stopAndResume { prefs.streetMode = true }
        val reviewed = plantBatchReview(vm)
        val snapshot = reviewed.get(vm)

        // Seed a displayed mask without treating it as a user edit.
        fun showMask(edit: android.widget.EditText) {
            val rendering = field(fragment, "renderingBatchRows")
            rendering.setBoolean(fragment, true)
            try {
                edit.setText("••••••")
            } finally {
                rendering.setBoolean(fragment, false)
            }
        }

        showMask(first)
        first.text.delete(5, 6)
        settle()
        assertEquals("", first.text.toString())
        assertEquals(40_000L, vm.batchState.value!!.rows[0].amountSats)
        assertTrue(reviewed.get(vm) === snapshot)

        first.append("••••••")
        settle()
        assertEquals("", first.text.toString())
        assertEquals(40_000L, vm.batchState.value!!.rows[0].amountSats)
        assertTrue(reviewed.get(vm) === snapshot)

        showMask(first)
        first.text.insert(2, "2")
        settle()
        assertEquals("2", first.text.toString())
        assertEquals(listOf(200_000_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })
        assertEquals(null, reviewed.get(vm))

        // Even if a masked value remains visible, disabling Street Mode restores the stored amount.
        showMask(first)
        stopAndResume { prefs.streetMode = false }
        assertEquals("2.00000000", first.text.toString())
        assertEquals("0.00030000", second.text.toString())
        assertEquals(listOf(200_000_000L, 30_000L, null), vm.batchState.value!!.rows.map { it.amountSats })
    }

    @Test
    fun draftKeepsStoredAmountsWhileFocusedBatchAmountIsHiddenByStreetMode() {
        val fragment = openBatchWithAmounts()
        val vm = fragment.viewModel
        val ids = vm.batchState.value!!.rows.map { it.id }
        val firstAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        val secondAddress = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        vm.setBatchRowAddress(ids[0], firstAddress, BatchEntrySource.PASTED)
        vm.setBatchRowAddress(ids[1], secondAddress, BatchEntrySource.SCANNED)
        settle()
        val first = rows(fragment).getChildAt(0).findViewById<android.widget.EditText>(R.id.batchRowAmount)
        first.requestFocus()
        stopAndResume { prefs.streetMode = true }
        assertTrue(first.hasFocus())
        assertEquals("", first.text.toString())

        controller!!.pause()
        settle()
        val saved = SendDraftStore.current()!!
        assertEquals(listOf(40_000L, 30_000L, null), saved.payments.map { it.amountSats })
        assertEquals(listOf(firstAddress, secondAddress, ""), saved.payments.map { it.address })
        controller!!.resume()
        settle()

        val restored = recreateSend(fragment)
        val restoredRows = restored.viewModel.batchState.value!!.rows
        assertEquals(listOf(40_000L, 30_000L, null), restoredRows.map { it.amountSats })
        assertEquals(listOf(firstAddress, secondAddress, ""), restoredRows.map { it.address })
        assertEquals(null, restored.viewModel.txDiagram.value)

        stopAndResume { prefs.streetMode = false }
        assertEquals(
            "0.00040000",
            rows(restored).getChildAt(0).findViewById<android.widget.EditText>(R.id.batchRowAmount).text.toString(),
        )
    }

    @Test
    fun scannedPaymentKeepsItsRowAfterEarlierRowsWereRemovedAndDraftRestored() {
        var fragment = openBatch(count = 4)
        val initial = fragment.viewModel.batchState.value!!.rows.map { it.id }
        fragment.viewModel.setBatchRowLabel(initial[1], "Second payment")
        fragment.viewModel.setBatchRowLabel(initial[2], "Third payment")
        startRowScan(fragment, 2)
        fragment.viewModel.removeBatchPayment(initial[0])
        fragment.viewModel.removeBatchPayment(initial[2])
        settle()

        fragment = recreateSend(fragment)
        assertEquals(
            listOf(initial[1], initial[3]),
            fragment.viewModel.batchState.value!!.rows.map { it.id },
        )
        val before = fragment.viewModel.batchState.value!!.rows
        deliverScan(fragment, "send_scan_payment", "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
        assertEquals(before, fragment.viewModel.batchState.value!!.rows)

        startRowScan(fragment, 0)
        fragment = recreateSend(fragment)
        val address = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        deliverScan(fragment, "send_scan_address", address)
        assertEquals(
            listOf(address, ""),
            fragment.viewModel.batchState.value!!.rows.map { it.address },
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun restoringBatchWithOwnDestinationKeepsFoldForRevalidationAndDropsOldReview() {
        val fragment = openBatch(count = 2)
        val vm = fragment.viewModel
        val collection = fragment.mCollection!!
        collection.id = "draft-fold-source"
        val repo = GlobalContext.get().get<CollectionRepository>()
        val collections = field(repo, "pubKeyCollections").get(repo) as MutableCollection<PubKeyCollection>
        collections.add(collection)
        try {
            val draft = SendDraft(
                sourceCollectionId = collection.id,
                sourceCollectionName = collection.collectionLabel,
                fromPubKey = zpub,
                fromPubLabel = "Deposit",
                isBatchMode = true,
                payments = listOf(
                    DraftPayment(
                        address = "",
                        amountSats = 40_000L,
                        entrySource = BatchEntrySource.PICKED,
                        ownTarget = DraftOwnTarget(collection.id, collection.collectionLabel, zpub, null),
                    ),
                    DraftPayment(
                        address = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3",
                        amountSats = 30_000L,
                    ),
                ),
                acceptedFoldedFeeSats = 800L,
            )
            plantBatchReview(vm)
            vm.restoreDraft(draft)
            assertEquals(800L, field(vm, "acceptedFoldedFeeSats").get(vm))
            assertEquals(800L, field(vm, "pendingDraftFoldedFeeSats").get(vm))
            assertEquals(null, vm.txDiagram.value)
            assertEquals(null, field(vm, "reviewedPsbt").get(vm))

            vm.clearComposeForm()
            assertEquals(null, field(vm, "acceptedFoldedFeeSats").get(vm))
            assertEquals(null, field(vm, "pendingDraftFoldedFeeSats").get(vm))
            assertEquals(null, vm.txDiagram.value)
        } finally {
            collections.remove(collection)
        }
    }
    @Test
    fun batchRowSwapCardShowsSyncNoteWithoutBlockingActions() {
        val bus = com.samourai.sentinel.core.SyncStateBus.syncState
        val health = com.samourai.sentinel.data.repository.PubSyncHealth
        try {
            bus.value = com.samourai.sentinel.core.SyncState.Idle
            health.markSynced(zpub, 1_764_000_000_000L, incompleteHistory = false)
            val fragment = openBatch(count = 2)
            val vm = fragment.viewModel
            val state = live<BatchSendState>(vm, "_batchState")
            val current = state.value!!
            state.value = current.copy(rows = current.rows.mapIndexed { i, row ->
                if (i != 0) row else row.copy(
                    address = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2",
                    ownCollectionId = "desktop",
                    ownCollectionName = "Desktop",
                    ownPubKey = zpub,
                    ownReceiveIndex = 1,
                    swapInfo = BatchRowSwapInfo(
                        originalAddress = "original",
                        originalIndex = 0,
                        originalCollectionId = "desktop",
                        originalCollectionName = "Desktop",
                        reason = BatchSwapReason.USED,
                    ),
                )
            })
            settle()
            val rowView = rows(fragment).getChildAt(0)
            val note = rowView.findViewById<android.widget.TextView>(R.id.batchRowSwapSyncNote)
            val compose = fragment.requireView().findViewById<View>(R.id.composeBtn)
            assertEquals(View.VISIBLE, rowView.findViewById<View>(R.id.batchRowSwapCard).visibility)
            assertEquals(View.GONE, note.visibility)
            val composeEnabled = compose.isEnabled
            val action = rowView.findViewById<View>(R.id.batchRowSwapActionBtn)

            bus.value = com.samourai.sentinel.core.SyncState.Syncing(0, 1)
            settle()
            assertEquals(View.VISIBLE, note.visibility)
            assertTrue(note.text.toString(), note.text.toString().contains("syncing"))
            assertEquals(composeEnabled, compose.isEnabled)
            assertTrue(action.isEnabled)
            assertEquals(View.VISIBLE, action.visibility)

            // Binding the row again shows the same note.
            note.visibility = View.GONE
            val render = SendFragment::class.java.getDeclaredMethod("renderBatchSendState", BatchSendState::class.java)
            render.isAccessible = true
            render.invoke(fragment, state.value!!)
            settle()
            assertEquals(View.VISIBLE, rows(fragment).getChildAt(0).findViewById<View>(R.id.batchRowSwapSyncNote).visibility)

            health.markFailed(zpub, com.samourai.sentinel.data.repository.SyncFailureKind.TRANSPORT)
            bus.value = com.samourai.sentinel.core.SyncState.Failed("offline", true)
            settle()
            assertEquals(View.VISIBLE, note.visibility)
            assertTrue(note.text.toString(), note.text.toString().contains("failed"))
            assertTrue(action.isEnabled)

            health.clear(zpub)
            health.markSynced(zpub, 1_764_000_100_000L, incompleteHistory = false)
            bus.value = com.samourai.sentinel.core.SyncState.Success(1_764_000_100_000L)
            settle()
            assertEquals(note.text.toString(), View.GONE, note.visibility)
        } finally {
            bus.value = com.samourai.sentinel.core.SyncState.Idle
            health.clearAll()
        }
    }

}
