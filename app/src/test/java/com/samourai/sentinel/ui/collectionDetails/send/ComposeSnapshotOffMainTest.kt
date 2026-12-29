package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import android.content.Intent
import android.net.Uri
import org.bouncycastle.util.encoders.Hex
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress

/**
 * #566: the file the user saves or shares is the PSBT they reviewed.
 *
 * Compose goes through [TransactionComposer], the same call the send
 * screen makes. The snapshot is what [SendViewModel.makeTx] keeps, and
 * the file is what [PsbtFileExport] writes. A later compose landing in
 * the live composer must not change either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComposeSnapshotOffMainTest {

    private lateinit var wallet: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
        shadowOf(Looper.getMainLooper()).idle()
    }


    private class ProbePsbt(
        private val delegate: PSBT,
        private val gated: Boolean = true,
    ) : PSBT(delegate.transaction) {
        val onMain = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var unusable = false

        override fun toBytes(): ByteArray? {
            onMain.add(Looper.myLooper() == Looper.getMainLooper())
            val bytes = delegate.toBytes()
            entered.countDown()
            if (gated) {
                check(release.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                    "timed out waiting to release the snapshot"
                }
            }
            return if (unusable) null else bytes
        }
    }

    private fun tenCoins(): Pair<TransactionComposer, List<Utxo>> {
        val coins = (0 until 10).map { wallet.funded(1_000_000L, it).utxo }
        val composer = TransactionComposer().apply { setPubKey(listOf(wallet.pub)) }
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                assertTrue(composer.compose(
                    inputUtxos = ArrayList(coins),
                    inputAddress = wallet.externalAddress,
                    inputFee = 2000L,
                    inputAmountSats = 50_000L,
                    explicitSelection = true,
                ))
                fee.await()
            }
        }
        return composer to coins
    }

    private fun model(composer: TransactionComposer): SendViewModel {
        val vm = SendViewModel()
        vm.use(composer)
        vm.markValid(true)
        return vm
    }

    private fun probe(composer: TransactionComposer, gated: Boolean = true): ProbePsbt {
        val original = composer.getPSBT()!!
        return ProbePsbt(original, gated).also { composer.plant(it) }
    }

    private fun start(vm: SendViewModel): kotlinx.coroutines.Deferred<SendViewModel.SnapshotResult> =
        vm.viewModelScope.async(Dispatchers.Main.immediate) { vm.makeTxAsync() }

    private fun waitEntered(probe: ProbePsbt) {
        assertTrue(
            "snapshot encoding did not start",
            probe.entered.await(10, java.util.concurrent.TimeUnit.SECONDS),
        )
    }

    private fun finish(
        result: kotlinx.coroutines.Deferred<SendViewModel.SnapshotResult>,
    ): SendViewModel.SnapshotResult {
        val until = System.currentTimeMillis() + 10_000
        while (!result.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("snapshot did not finish", result.isCompleted)
        return runBlocking { result.await() }
    }

    private fun field(name: String) =
        SendViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test
    fun tenInputSnapshotIsEncodedOffMainAndMatchesTheOriginalBytes() {
        val (composer, coins) = tenCoins()
        val live = composer.getPSBT()!!
        val original = live.toBytes()!!.copyOf()
        val originalInputs = PSBT.fromBytes(original, params()).transaction.inputs
        assertEquals(10, originalInputs.size)

        val synchronous = model(composer)
        assertTrue(synchronous.makeTx())

        val p = probe(composer, gated = false)
        val vm = model(composer)
        assertEquals(SendViewModel.SnapshotResult.BUILT, finish(start(vm)))

        assertEquals(listOf(false), p.onMain.toList())
        assertArrayEquals(original, vm.getPsbtBytes())
        assertArrayEquals(synchronous.getPsbtBytes(), vm.getPsbtBytes())
        assertEquals(Hex.toHexString(original), vm.psbtLive.value)
        assertEquals(synchronous.psbtLive.value, vm.psbtLive.value)
        assertEquals(coins.map { CoinSelection.keyOf(it) }.toSet(), vm.reviewedOutpoints())

        val ur = com.sparrowwallet.hummingbird.UR.fromBytes(
            com.sparrowwallet.hummingbird.registry.RegistryType.CRYPTO_PSBT.type,
            Hex.decode(vm.psbtLive.value),
        )
        assertArrayEquals(original, ur.toBytes())
        assertEquals(
            original.decodeToString(),
            com.invertedx.hummingbird.URQRView.prepareContent(ur),
        )
        assertArrayEquals(original, live.toBytes())
    }

    @Test
    fun snapshotKeepsThePsbtCapturedAtTheTapWhenTheComposerMoves() {
        val (composer, coins) = tenCoins()
        val original = composer.getPSBT()!!.toBytes()!!.copyOf()
        val p = probe(composer)
        val vm = model(composer)
        val result = start(vm)
        try {
            waitEntered(p)
            assertFalse(result.isCompleted)
            assertNull(vm.getPsbtBytes())
            assertEquals("", vm.psbtLive.value)

            // A rebuild of the live composer does not rewrite a review (#566).
            val replacement = compose(wallet.funded(2_000_000L, 20))
            vm.use(replacement)
            field("spendGeneration").let { it.setInt(vm, it.getInt(vm) + 1) }
            val other = wallet.funded(500_000L, 21).utxo
            assertNull(vm.noteReviewedInputs(coins + other) { false })
        } finally {
            p.release.countDown()
        }
        assertEquals(SendViewModel.SnapshotResult.BUILT, finish(result))
        assertArrayEquals(original, vm.getPsbtBytes())
        assertEquals(Hex.toHexString(original), vm.psbtLive.value)
    }

    @Test
    fun editsWhileEncodingDropTheStaleSnapshot() {
        val (composer, coins) = tenCoins()
        val pin = setOf(CoinSelection.keyOf(coins[0]))
        val edits: List<Pair<String, (SendViewModel) -> Unit>> = listOf(
            "amount" to { vm -> vm.setAmountSats(60_000L) },
            "spend-all" to { vm -> vm.setSpendAll(1_000_000L) },
            "fee" to { vm -> vm.setFee(3000f) },
            "destination" to { vm -> vm.setDestinationAddress(wallet.externalAddress) },
            "pin coins" to { vm ->
                assertFalse("refused pin", vm.setPinnedSelection(setOf("missing:0")))
                assertTrue("refused pin keeps the snapshot", field("pendingSnapshot").get(vm) != null)
                assertTrue("pin accepted", vm.setPinnedSelection(pin))
                assertEquals(pin, vm.pinnedOutpoints.value)
            },
            "clear pinned coins" to { vm ->
                assertEquals(pin, vm.pinnedOutpoints.value)
                vm.clearPinnedSelection()
                assertEquals(emptySet<String>(), vm.pinnedOutpoints.value)
            },
        )
        val live = composer.getPSBT()!!
        val failures = mutableListOf<String>()
        for ((name, edit) in edits) {
            composer.plant(live)
            val p = probe(composer)
            val vm = model(composer)
            @Suppress("UNCHECKED_CAST")
            (field("utxos").get(vm) as MutableList<Utxo>).addAll(coins)
            if (name == "clear pinned coins") {
                @Suppress("UNCHECKED_CAST")
                (field("_pinnedOutpoints").get(vm) as MutableLiveData<Set<String>>).value = pin
            }
            val result = start(vm)
            try {
                waitEntered(p)
                edit(vm)
            } finally {
                p.release.countDown()
            }
            val outcome = finish(result)
            if (outcome != SendViewModel.SnapshotResult.STALE) {
                failures.add("$name: $outcome")
                continue
            }
            assertNull(name, vm.getPsbtBytes())
            assertEquals(name, "", vm.psbtLive.value)
            assertTrue(name, vm.reviewedOutpoints().isEmpty())
            assertEquals(name, R.string.send_review_edited, vm.freshReview.value)
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun closedOrSupersededSnapshotCannotPublishOverANewerReview() {
        val (composer, _) = tenCoins()
        val p = probe(composer)
        val vm = model(composer)
        val first = start(vm)
        try {
            waitEntered(p)
            vm.clearReviewedPsbt()
        } finally {
            p.release.countDown()
        }
        assertEquals(SendViewModel.SnapshotResult.STALE, finish(first))
        assertNull(vm.getPsbtBytes())

        val newerComposer = compose(wallet.funded(2_000_000L, 20))
        val newerBytes = newerComposer.getPSBT()!!.toBytes()!!.copyOf()
        val old = probe(composer)
        vm.use(composer)
        val stale = start(vm)
        try {
            waitEntered(old)
            vm.use(newerComposer)
            assertEquals(SendViewModel.SnapshotResult.BUILT, finish(start(vm)))
        } finally {
            old.release.countDown()
        }
        assertEquals(SendViewModel.SnapshotResult.STALE, finish(stale))
        assertArrayEquals(newerBytes, vm.getPsbtBytes())
        assertEquals(Hex.toHexString(newerBytes), vm.psbtLive.value)
    }

    @Test
    fun spentOrFrozenInputWhileEncodingDropsTheSnapshot() {
        val (composer, coins) = tenCoins()
        val live = composer.getPSBT()!!
        for (frozen in listOf(false, true)) {
            composer.plant(live)
            val p = probe(composer)
            val vm = model(composer)
            val result = start(vm)
            try {
                waitEntered(p)
                vm.noteReviewedInputs(if (frozen) coins else coins.drop(1)) {
                    frozen && CoinSelection.keyOf(it) == CoinSelection.keyOf(coins[0])
                }
            } finally {
                p.release.countDown()
            }
            assertEquals(SendViewModel.SnapshotResult.STALE, finish(result))
            assertNull(vm.getPsbtBytes())
            assertEquals("", vm.psbtLive.value)
            assertEquals(R.string.send_review_inputs_changed, vm.freshReview.value)
        }
    }

    @Test
    fun asynchronousSnapshotStillRefusesUnusableOrRebuildingTransactions() {
        val composer = compose(wallet.funded(1_000_000L, 0))
        val p = probe(composer, gated = false)
        p.unusable = true
        val vm = model(composer)
        assertEquals(SendViewModel.SnapshotResult.REFUSED, finish(start(vm)))
        assertEquals(SendViewModel.PsbtSnapshotError.UNUSABLE, vm.takeSnapshotError())
        assertNull(vm.getPsbtBytes())

        vm.markValid(false)
        assertEquals(SendViewModel.SnapshotResult.REFUSED, finish(start(vm)))
        assertEquals(SendViewModel.PsbtSnapshotError.REBUILD_IN_FLIGHT, vm.takeSnapshotError())
        assertNull(vm.getPsbtBytes())
    }

    private class ThrowingPsbt(source: PSBT, private val failure: Throwable) :
        PSBT(source.transaction) {
        override fun toBytes(): ByteArray = throw failure
    }

    private fun withoutUtxoTypes(bytes: ByteArray, drop: Set<Int>): ByteArray {
        val parsed = PSBT.fromBytes(bytes, params())
        val kept = parsed.psbtInputs.filter { entry ->
            val kind = entry.key?.firstOrNull()?.toInt()?.and(0xff)
            kind == null || kind !in drop
        }
        parsed.setPsbtInputs(kept)
        return parsed.toBytes()
    }

    private fun params(): NetworkParameters = SentinelState.getNetworkParam()!!

    private fun review(composer: TransactionComposer): SendViewModel {
        val vm = SendViewModel()
        vm.use(composer)
        vm.markValid(true)
        assertTrue(vm.makeTx())
        return vm
    }

    private fun compose(funded: FundedUtxo): TransactionComposer {
        val composer = TransactionComposer().apply { setPubKey(listOf(wallet.pub)) }
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                val ok = composer.compose(
                    inputUtxos = arrayListOf(funded.utxo),
                    inputAddress = wallet.externalAddress,
                    inputFee = 1000L,
                    inputAmountSats = 50_000L,
                    explicitSelection = true,
                )
                assertTrue(ok)
                fee.await()
            }
        }
        assertNotNull(composer.getPSBT()?.toBytes())
        return composer
    }

    private fun SendViewModel.use(composer: TransactionComposer) {
        val field = SendViewModel::class.java.getDeclaredField("transactionComposer")
        field.isAccessible = true
        field.set(this, composer)
    }

    private fun SendViewModel.markValid(valid: Boolean) {
        val field = SendViewModel::class.java.getDeclaredField("_validSpend")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(this) as MutableLiveData<Boolean>).value = valid
    }

    private fun TransactionComposer.plant(psbt: PSBT?) {
        val field = TransactionComposer::class.java.getDeclaredField("psbt")
        field.isAccessible = true
        field.set(this, psbt)
    }

    private class ProbeStream(private val failure: Throwable) : OutputStream() {
        var closed = false
        override fun write(b: Int) = throw failure
        override fun write(b: ByteArray) = throw failure
        override fun write(b: ByteArray, off: Int, len: Int) = throw failure
        override fun close() {
            closed = true
        }
    }

    private class BoomError : Error("boom")

    private class BareThrowable : Throwable("bare")

    /** #469: the Utxo plus the funding-tx hex the fake Dojo serves. */
    private class FundedUtxo(val utxo: Utxo, val hex: String)

    private class Wallet(val params: NetworkParameters) {
        val zpub: String
        val externalAddress: String
        val pub: PubKeyModel

        init {
            val seed = ByteArray(32) { (it + 7).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(0, true)
                ),
                ChildNumber(0, true)
            )
            zpub = XPUB.makeXPUB(
                XPUB.MAGIC_ZPUB,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            externalAddress = SegwitAddress(
                ECKey.fromPrivate(ByteArray(32) { 0x24 }).pubKey,
                params
            ).bech32AsString
            pub = PubKeyModel(
                pubKey = zpub,
                label = "Deposit",
                type = AddressTypes.BIP84,
                change_index = 3,
                fingerPrint = "0badf00d"
            )
        }

        fun funded(value: Long, index: Int): FundedUtxo {
            val account = HD_Account(params, zpub, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            val address = SegwitAddress(key.pubKey, params).bech32AsString
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            val funding = Transaction(params)
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val hex = Hex.toHexString(funding.bitcoinSerialize())
            val txid = funding.hash.toString()
            served[txid] = hex
            return FundedUtxo(
                Utxo(
                    idx = txid,
                    addr = address,
                    confirmations = 1,
                    script = Hex.toHexString(script),
                    txHash = txid,
                    txOutputN = 0,
                    value = value,
                    path = "m/0/$index",
                    pubKey = zpub
                ),
                hex
            )
        }
    }

    companion object {
        @Volatile
        private var startedKoin = false

        private lateinit var server: MockWebServer

        private val served = HashMap<String, String>()

        private fun serverUrl(): String = server.url("/").toString()

        private fun installDispatcher() {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/hex")
                    val hex = served[txid]
                        ?: return MockResponse().setResponseCode(404)
                            .setBody("""{"status":"error"}""")
                    return MockResponse()
                        .setBody("""{"status":"ok","data":"$hex"}""")
                }
            }
        }

        private fun ensureRuntime(baseUrl: String) {
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { prefs }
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
            startedKoin = true
            check(!SentinelState.isTestNet()) { "fixture is a mainnet zpub" }
            shadowOf(Looper.getMainLooper()).idle()
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            installDispatcher()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            if (startedKoin) {
                stopKoin()
                startedKoin = false
            }
            server.shutdown()
            served.clear()
        }
    }
}
