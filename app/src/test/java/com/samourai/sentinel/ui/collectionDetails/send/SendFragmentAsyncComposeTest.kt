package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import android.view.View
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
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowToast

/** #685: the Send screen opens its review after a background snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendFragmentAsyncComposeTest {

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
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> =
                emptyList()
            override fun getUTXObyCollectionAndPubKey(
                collectionId: String,
                pubKey: String,
            ): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(
                collectionId: String,
                pubKeys: List<String>,
            ): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> =
                MutableLiveData(emptyList())
            override suspend fun insert(utxo: Utxo) {}
            override suspend fun insertAll(utxos: List<Utxo>) {}
            override suspend fun delete() {}
            override suspend fun delete(txHash: String, outputN: Int) {}
            override suspend fun deleteByPubKey(pubKey: String) {}
            override suspend fun deleteByCollection(collectionId: String) {}
            override suspend fun deleteByCollectionNotIn(
                collectionId: String,
                idxs: List<String>,
            ) {}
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
                    single {
                        com.samourai.sentinel.service.InboundCollectionRefreshCoordinator(
                            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                            awaitReady = { false },
                            refresh = { com.samourai.sentinel.data.repository.CollectionTxSyncResult.Indeterminate() },
                        )
                    }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                }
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
            collectionLabel = "Test",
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
        shadowOf(Looper.getMainLooper()).idle()
        return fragment
    }

    private fun fieldOf(target: Any, name: String) =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }

    private fun flag(fragment: SendFragment, name: String): Boolean =
        fieldOf(fragment, name).getBoolean(fragment)

    private fun setFlag(fragment: SendFragment, name: String, value: Boolean) =
        fieldOf(fragment, name).setBoolean(fragment, value)


    private class GatedPsbt(private val original: com.samourai.wallet.psbt.PSBT) :
        com.samourai.wallet.psbt.PSBT(original.transaction) {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        @Volatile var onMain = true

        override fun toBytes(): ByteArray? {
            onMain = Looper.myLooper() == Looper.getMainLooper()
            entered.countDown()
            check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
            return original.toBytes()
        }
    }

    private fun psbt(): com.samourai.wallet.psbt.PSBT {
        val params = com.samourai.sentinel.core.SentinelState.getNetworkParam()!!
        val script = byteArrayOf(0x51)
        val funding = org.bitcoinj.core.Transaction(params)
        funding.addInput(org.bitcoinj.core.TransactionInput(params, funding, byteArrayOf(0x51)))
        val out = org.bitcoinj.core.TransactionOutput(
            params, funding, org.bitcoinj.core.Coin.valueOf(100_000L), script)
        funding.addOutput(out)
        val tx = org.bitcoinj.core.Transaction(params)
        tx.addInput(out)
        tx.addOutput(org.bitcoinj.core.Coin.valueOf(99_000L), org.bitcoinj.script.Script(script))
        val p = com.samourai.wallet.psbt.PSBT(tx)
        p.addGlobalUnsignedTx(Hex.toHexString(tx.bitcoinSerialize()))
        p.addGlobalSeparator()
        p.addInput(
            com.samourai.wallet.psbt.PSBT.PSBT_IN_NON_WITNESS_UTXO,
            null,
            funding.bitcoinSerialize(),
        )
        p.addInputSeparator()
        p.addOutputSeparator()
        return com.samourai.wallet.psbt.PSBT.fromBytes(p.toBytes(), params)
    }

    private fun begin(fragment: SendFragment, p: com.samourai.wallet.psbt.PSBT) {
        val vm = fragment.viewModel
        val composer = TransactionComposer()
        fieldOf(composer, "psbt").set(composer, p)
        fieldOf(vm, "transactionComposer").set(vm, composer)
        @Suppress("UNCHECKED_CAST")
        (fieldOf(vm, "_validSpend").get(vm) as MutableLiveData<Boolean>).value = true
        vm.diagramLabels = { emptyMap<String, String>() to emptyMap<String, String>() }
        (fieldOf(fragment, "unsignedScreen").get(fragment) as ScreenLatch).tryOpen()
        setFlag(fragment, "reviewPending", true)
        setFlag(fragment, "diagramLanded", false)
        setFlag(fragment, "qrLanded", false)
        vm.beginComposeTap()
        SendFragment::class.java.getDeclaredMethod("composeTap")
            .apply { isAccessible = true }.invoke(fragment)
    }

    private fun settleFor(ms: Long, done: () -> Boolean = { false }) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until && !done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(10)
        }
    }

    @Test
    fun composeOpensTheReviewWithTheSameBytesAfterBackgroundEncoding() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val original = psbt()
        val expected = original.toBytes()!!
        val gated = GatedPsbt(original)
        try {
            begin(fragment, gated)
            assertTrue(gated.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(gated.onMain)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(vm.getPsbtBytes())
            assertTrue(flag(fragment, "reviewPending"))
            assertEquals(true, vm.composing.value)
        } finally {
            gated.release.countDown()
        }
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        val sheet = FragmentSpendBinding.bind(fragment.requireView()).fragmentBroadcastTx
        assertFalse(flag(fragment, "reviewPending"))
        assertArrayEquals(expected, vm.getPsbtBytes())
        assertEquals(Hex.toHexString(expected), vm.psbtLive.value)
        assertArrayEquals(expected, sheet.psbtQRCode.getUR()!!.toBytes())
        assertEquals(psbtFingerprint(expected), sheet.psbtFingerprintLine.text.toString())
        assertEquals(View.VISIBLE, sheet.unsignedTxView.visibility)
    }

    @Test
    fun backDuringEncodingDropsTheSnapshotAndAllowsAnotherCompose() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val original = psbt()
        val gated = GatedPsbt(original)
        try {
            begin(fragment, gated)
            assertTrue(gated.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            fragment.onBackPressed()
            assertFalse(flag(fragment, "reviewPending"))
            assertFalse((fieldOf(fragment, "unsignedScreen").get(fragment) as ScreenLatch).isOpen)
        } finally {
            gated.release.countDown()
        }
        settleFor(500)
        assertNull(vm.getPsbtBytes())
        assertEquals("", vm.psbtLive.value)
        assertFalse(flag(fragment, "reviewPending"))

        val retry = GatedPsbt(original)
        retry.release.countDown()
        begin(fragment, retry)
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        assertFalse(flag(fragment, "reviewPending"))
        assertArrayEquals(original.toBytes(), vm.getPsbtBytes())
    }

    private fun recreateView(fragment: SendFragment) {
        val manager = controller!!.get().supportFragmentManager
        manager.beginTransaction().detach(fragment).commitNow()
        assertNull(fragment.view)
        assertFalse((fieldOf(fragment, "unsignedScreen").get(fragment) as ScreenLatch).isOpen)
        assertFalse(flag(fragment, "reviewPending"))
        assertFalse(flag(fragment, "snapshotPending"))
        assertEquals(false, fragment.viewModel.composing.value)
        manager.beginTransaction().attach(fragment).commitNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fragment.view != null)
    }

    private fun startWithTap(fragment: SendFragment, original: com.samourai.wallet.psbt.PSBT) {
        val vm = fragment.viewModel
        val composer = TransactionComposer()
        fieldOf(composer, "psbt").set(composer, original)
        fieldOf(vm, "transactionComposer").set(vm, composer)
        @Suppress("UNCHECKED_CAST")
        (fieldOf(vm, "_validSpend").get(vm) as MutableLiveData<Boolean>).value = true
        vm.diagramLabels = { emptyMap<String, String>() to emptyMap<String, String>() }
        FragmentSpendBinding.bind(fragment.requireView()).composeBtn.performClick()
    }

    @Test
    fun destroyingViewBeforeTheComposeFrameReleasesTheLatch() {
        val fragment = launchFragment()
        val original = psbt()
        startWithTap(fragment, original)
        assertTrue(flag(fragment, "reviewPending"))
        assertFalse(flag(fragment, "snapshotPending"))

        recreateView(fragment)

        startWithTap(fragment, original)
        assertTrue(flag(fragment, "reviewPending"))
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        assertFalse(flag(fragment, "reviewPending"))
        assertEquals(1, fieldOf(fragment, "snapshotAttempt").getInt(fragment))
        assertArrayEquals(original.toBytes(), fragment.viewModel.getPsbtBytes())
    }

    @Test
    fun destroyingViewWhileTheReviewIsBeingBuiltReleasesTheLatch() {
        val fragment = launchFragment()
        val original = psbt()
        val ready = GatedPsbt(original)
        ready.release.countDown()
        begin(fragment, ready)
        val until = System.currentTimeMillis() + 10_000
        while (flag(fragment, "snapshotPending") && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertFalse(flag(fragment, "snapshotPending"))
        assertTrue(flag(fragment, "reviewPending"))

        recreateView(fragment)

        startWithTap(fragment, original)
        assertTrue(flag(fragment, "reviewPending"))
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        assertFalse(flag(fragment, "reviewPending"))
        assertArrayEquals(original.toBytes(), fragment.viewModel.getPsbtBytes())
        val sheet = FragmentSpendBinding.bind(fragment.requireView()).fragmentBroadcastTx
        assertEquals(View.VISIBLE, sheet.unsignedTxView.visibility)
    }

    @Test
    fun destroyingViewDuringEncodingReleasesTheLatch() {
        val fragment = launchFragment()
        val original = psbt()
        val gated = GatedPsbt(original)
        try {
            begin(fragment, gated)
            assertTrue(gated.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(flag(fragment, "snapshotPending"))
            recreateView(fragment)
        } finally {
            gated.release.countDown()
        }
        settleFor(300)
        assertNull(fragment.viewModel.getPsbtBytes())

        startWithTap(fragment, original)
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        assertFalse(flag(fragment, "reviewPending"))
        assertArrayEquals(original.toBytes(), fragment.viewModel.getPsbtBytes())
    }

    @Test
    fun destroyedViewReleasesItsBindingAndIgnoresDelayedFrameCallbacks() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val original = psbt()
        val oldBinding = fieldOf(fragment, "_fragmentSpendBinding").get(fragment) as FragmentSpendBinding
        assertNotNull(oldBinding)
        assertNotNull(fieldOf(fragment, "customFeeControl").get(fragment))
        SendFragment::class.java.getDeclaredMethod(
            "addressPanelFor", com.samourai.sentinel.databinding.FragmentBroadcastTxBinding::class.java
        ).apply { isAccessible = true }.invoke(fragment, oldBinding.fragmentBroadcastTx)
        assertNotNull(fieldOf(fragment, "txDiagramAddressPanel").get(fragment))

        var delayedCalls = 0
        SendFragment::class.java.getDeclaredMethod("afterBarFrame", kotlin.jvm.functions.Function0::class.java)
            .apply { isAccessible = true }
            .invoke(fragment, ({ delayedCalls++ }) as () -> Unit)
        startWithTap(fragment, original)
        assertTrue(flag(fragment, "reviewPending"))
        setFlag(fragment, "diagramColumnLayoutPosted", true)

        val manager = controller!!.get().supportFragmentManager
        manager.beginTransaction().detach(fragment).commitNow()

        assertNull(fragment.view)
        assertNull(fieldOf(fragment, "_fragmentSpendBinding").get(fragment))
        assertNull(fieldOf(fragment, "customFeeControl").get(fragment))
        assertNull(fieldOf(fragment, "txDiagramAddressPanel").get(fragment))
        assertNull(fieldOf(fragment, "txDiagramAddressPanelHost").get(fragment))
        assertFalse(flag(fragment, "diagramColumnLayoutPosted"))

        settleFor(500)
        assertEquals(0, delayedCalls)
        assertEquals(0, fieldOf(fragment, "snapshotAttempt").getInt(fragment))
        assertNull(vm.getPsbtBytes())
        assertEquals("", vm.psbtLive.value)

        // Late calls from the host and from the old views are harmless too.
        fragment.setDropDownPub(1)
        assertTrue(fragment.onBackPressed())
        oldBinding.btcEditText.setText("0.0001")
        oldBinding.btcAddress.setText("bc1qexample")
        assertNull(vm.getPsbtBytes())
        assertEquals("", vm.psbtLive.value)
        assertNull(fieldOf(fragment, "_fragmentSpendBinding").get(fragment))

        manager.beginTransaction().attach(fragment).commitNow()
        shadowOf(Looper.getMainLooper()).idle()
        val newBinding = fieldOf(fragment, "_fragmentSpendBinding").get(fragment)
        assertNotNull(newBinding)
        assertFalse(newBinding === oldBinding)
        assertNotNull(fieldOf(fragment, "customFeeControl").get(fragment))

        startWithTap(fragment, original)
        settleFor(10_000) { !flag(fragment, "reviewPending") }
        assertEquals(0, delayedCalls)
        assertArrayEquals(original.toBytes(), vm.getPsbtBytes())
        assertEquals(View.VISIBLE, FragmentSpendBinding.bind(fragment.requireView())
            .fragmentBroadcastTx.unsignedTxView.visibility)
    }

    @Test
    fun encodingThatFinishesAfterViewDestructionDoesNotPublish() {
        val fragment = launchFragment()
        val vm = fragment.viewModel
        val gated = GatedPsbt(psbt())
        try {
            begin(fragment, gated)
            assertTrue(gated.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            controller!!.get().supportFragmentManager.beginTransaction()
                .detach(fragment).commitNow()
            assertNull(fieldOf(fragment, "_fragmentSpendBinding").get(fragment))
        } finally {
            gated.release.countDown()
        }
        settleFor(500)
        assertNull(vm.getPsbtBytes())
        assertEquals("", vm.psbtLive.value)
        assertNull(vm.txDiagram.value)
        assertFalse(flag(fragment, "reviewPending"))
        assertFalse(flag(fragment, "snapshotPending"))
        assertNull(fieldOf(fragment, "_fragmentSpendBinding").get(fragment))
    }

    @Test
    fun coinControlIsDisabledUntilTheComposeIsCancelled() {
        val fragment = launchFragment()
        val original = psbt()
        val gated = GatedPsbt(original)
        val vm = fragment.viewModel
        val composer = TransactionComposer()
        fieldOf(composer, "psbt").set(composer, gated)
        fieldOf(vm, "transactionComposer").set(vm, composer)
        @Suppress("UNCHECKED_CAST")
        (fieldOf(vm, "_validSpend").get(vm) as MutableLiveData<Boolean>).value = true
        vm.diagramLabels = { emptyMap<String, String>() to emptyMap<String, String>() }
        val binding = FragmentSpendBinding.bind(fragment.requireView())
        val compose = binding.fragmentComposeTx
        try {
            assertTrue(compose.coinControlBtn.isEnabled)
            binding.composeBtn.performClick()
            assertFalse(compose.coinControlBtn.isEnabled)
            assertFalse(compose.coinControlRow.isEnabled)
            settleFor(10_000) { gated.entered.count == 0L }
            assertTrue(flag(fragment, "snapshotPending"))
            compose.coinControlBtn.performClick()
            compose.coinControlRow.performClick()
            fragment.childFragmentManager.executePendingTransactions()
            assertNull(fragment.childFragmentManager.findFragmentByTag(CoinPickerBottomSheet.TAG))

            fragment.onBackPressed()
            assertTrue(compose.coinControlBtn.isEnabled)
            assertTrue(compose.coinControlRow.isEnabled)
        } finally {
            gated.release.countDown()
        }
        settleFor(300)
        assertTrue(compose.coinControlBtn.isEnabled)
    }
}
