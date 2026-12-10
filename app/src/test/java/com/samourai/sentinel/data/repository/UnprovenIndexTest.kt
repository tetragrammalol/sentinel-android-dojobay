package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * #769: fetchFromServer applied the /wallet answer's account_index and
 * change_index as a plain write, before the round's outcome was known. A
 * round that later turned indeterminate left an unproven answer's counters
 * behind, and a buggy or hostile Dojo could move them either way.
 *
 * The counters now move only after a proven round, as a monotonic max, and
 * a jump larger than the receive gap is flagged in the log instead of being
 * silently accepted. These tests go through the real
 * [TransactionsRepository.fetchFromServer] against a [MockWebServer] Dojo
 * on loopback, the PubSyncIsolationTest harness shape. Dummy keys only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnprovenIndexTest {

    private val direct = Executor { it.run() }

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var repo: TransactionsRepository
    private val logs = CopyOnWriteArrayList<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logs += message
        }
    }

    @Before
    fun setUp() {
        Timber.plant(tree)
        logs.clear()
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        File(app.filesDir, "app_wallet/utxo.meta.payload").delete()
        File(app.filesDir, "app_wallet/utxo.meta.payload.bak").delete()
        prefs = PrefsUtil(app)
        prefs.enableTor = false
        prefs.testnet = false
        prefs.whirlpoolAutoLabels = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { com.samourai.sentinel.data.db.SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
        repo = org.koin.java.KoinJavaComponent.get(TransactionsRepository::class.java)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        UtxoMetaUtil.clearAll()
        DojoReachability.reset()
    }

    @After
    fun tearDown() {
        server.shutdown()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
        Timber.uproot(tree)
        DojoReachability.reset()
    }

    @Test(timeout = 60_000)
    fun `a proven round advances the counters`() {
        val collection = seed(account = 5, change = 7)
        server.dispatcher = answering(account = 9, change = 12)

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        val stored = collections().findById(collection.id)!!
        assertEquals(9, stored.pubs[0].account_index)
        assertEquals(12, stored.pubs[0].change_index)
        // no jump flag: inside the receive gap
        assertTrue(logs.none { it.contains("past the receive gap") })
    }

    @Test(timeout = 60_000)
    fun `an unproven round never moves the counters`() {
        val collection = seed(account = 5, change = 7)
        server.dispatcher = answering(account = 40, change = 50, walletFault = {
            // A Dojo status=error for the /wallet call itself: the pub
            // fails, the round lands Indeterminate, never proven.
            MockResponse().setResponseCode(500).setBody(
                """{"status":"error","error":{"message":"rejected"}}""",
            )
        })
        try {
            runBlocking { repo.fetchFromServer(collection.id) }
            org.junit.Assert.fail("expected every pub failing to throw")
        } catch (_: ApiService.DojoApiError) {
            // One pub, one failing call: the round throws instead of
            // returning Indeterminate. Either way it is not proven.
        }
        val stored = collections().findById(collection.id)!!
        assertEquals(5, stored.pubs[0].account_index)
        assertEquals(7, stored.pubs[0].change_index)
        assertTrue(logs.none { it.contains("past the receive gap") })
    }

    @Test(timeout = 60_000)
    fun `a lower answer never decreases the counters`() {
        val collection = seed(account = 50, change = 60)
        server.dispatcher = answering(account = 5, change = 7)

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        val stored = collections().findById(collection.id)!!
        assertEquals(50, stored.pubs[0].account_index)
        assertEquals(60, stored.pubs[0].change_index)
    }

    @Test(timeout = 60_000)
    fun `a jump larger than the receive gap is flagged`() {
        val collection = seed(account = 5, change = 7)
        server.dispatcher = answering(account = 5 + 101, change = 7 + 101)

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        val stored = collections().findById(collection.id)!!
        // still advances (a genuinely busier wallet must not be pinned),
        // but the leap is named in the log for the maintainer.
        assertEquals(5 + 101, stored.pubs[0].account_index)
        assertEquals(7 + 101, stored.pubs[0].change_index)
        assertTrue(logs.any { it.contains("account_index jumped") })
        assertTrue(logs.any { it.contains("change_index jumped") })
    }

    /**
     * A source-shape pin on the gate itself: the per-pub write of the
     * counters is gone, the staged application lives after the
     * roundProven assignment, and it runs in the same finally that
     * marks the pubs synced.
     */
    @Test
    fun `the source applies the counters only after the round is proven`() {
        val src = source("app/src/main/java/com/samourai/sentinel/data/repository/TransactionsRepository.kt")
        val fetch = src.substringAfter("suspend fun fetchFromServer").substringBefore("\n    /**\n     * #425")
        // the plain per-pub write is gone
        assertTrue(
            "the old plain counter write must be gone",
            !fetch.contains("collection.pubs[index].account_index = accIndex") &&
                !fetch.contains("collection.pubs[index].change_index = changeIndex"),
        )
        val roundProvenAt = fetch.indexOf("roundProven = txOutcome")
        val stagingAt = fetch.indexOf("pendingIndexes.add")
        val applyAt = fetch.indexOf("applyProvenIndexes(collectionId, pendingIndexes)")
        assertTrue("the proof is assigned in this function", roundProvenAt >= 0)
        assertTrue(
            "the counters are staged before the round is proven",
            stagingAt in 0 until roundProvenAt,
        )
        // the application lives in the round's finally, after the proof
        val finallyAt = fetch.indexOf("} finally {")
        assertTrue(
            "the staged counters are applied in the finally after the proof",
            finallyAt in (roundProvenAt + 1) until applyAt,
        )
    }

    //
    // Harness
    //

    private fun seed(account: Int, change: Int): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = "one",
            pubs = arrayListOf(
                PubKeyModel(
                    pubKey = XPUB_A,
                    label = "a",
                    type = AddressTypes.BIP84,
                    balance = 100L,
                    account_index = account,
                    change_index = change,
                ),
            ),
        )
        collections().addNew(collection)
        return collection
    }

    /**
     * The Dojo answers the /wallet call with this round's counters
     * ([walletJson]) unless [walletFault] is set, which makes the pub
     * fail and the round land Indeterminate. Every other route answers
     * ok so the round is otherwise healthy.
     */
    private fun answering(
        account: Int,
        change: Int,
        walletFault: (() -> MockResponse)? = null,
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            if (path.startsWith("/wallet")) {
                walletFault?.let { return it() }
                return MockResponse().setResponseCode(200).setBody(
                    walletJson(account, change),
                )
            }
            return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
        }
    }

    private fun walletJson(account: Int, change: Int): String = """
        {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":null},
        "addresses":[{"address":"$XPUB_A","account_index":$account,"change_index":$change,
        "final_balance":100,"n_tx":1}],
        "txs":[{"hash":"new-a","time":1700000000,"version":1,"locktime":0,
        "result":100,"inputs":[],"out":[],"block_height":90}],
        "wallet":{"final_balance":100},
        "unspent_outputs":[{"tx_hash":"new-a","tx_output_n":0,"value":100}]}
    """.trimIndent()

    private fun collections(): CollectionRepository =
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }

    private companion object {
        const val XPUB_A = "xpub-a"
    }
}