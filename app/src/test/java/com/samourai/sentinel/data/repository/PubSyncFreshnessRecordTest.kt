package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #729: what the real sync write path tells Send about each key, which
 * the "couldn't confirm this address is unused" notes read. A real
 * [TransactionsRepository.fetchFromServer] against a mock Dojo: a pub
 * whose answer was applied is marked synced in this process; a failed
 * one is marked failed and not synced; a history that lost a page is
 * marked incomplete; a later success clears the failure. Dummy strings
 * only, as in DojoErrorEnvelopeRoundTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PubSyncFreshnessRecordTest {

    private val direct = Executor { it.run() }

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var repo: TransactionsRepository
    private val seen = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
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
                    single { SentinelCollectionStore() }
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
        // SentinelState posts its keychain observer on first use.
        shadowOf(android.os.Looper.getMainLooper()).idle()
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        seen.clear()
    }

    /** Per-test unwind: the server, the Room instance, and Koin's graph. */
    @After
    fun tearDown() {
        server.shutdown()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }


    @Before
    fun clearMarks() {
        PubSyncHealth.clearAll()
    }

    @Test(timeout = 60_000)
    fun `an applied answer marks the pub synced in this process, complete`() {
        val collection = seedCollection("ok", "xpub-a")
        server.dispatcher = dojo(wallet = { healthy() })
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
        val before = System.currentTimeMillis()
        runBlocking { repo.fetchFromServer(collection.id) }
        val at = PubSyncHealth.syncedAtMillis("xpub-a")
        assertTrue("synced time recorded", at != null && at >= before)
        assertFalse(PubSyncHealth.hasIncompleteHistory("xpub-a"))
        assertFalse(PubSyncHealth.isHidden("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a failed pub is marked failed and not synced, and a later success clears the failure`() {
        val collection = seedCollection("down", "xpub-a")
        var failing = true
        server.dispatcher = dojo(wallet = { if (failing) null else healthy() })
        try {
            runBlocking { repo.fetchFromServer(collection.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the round counts the failure
        }
        assertTrue(PubSyncHealth.isHidden("xpub-a"))
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
        failing = false
        runBlocking { repo.fetchFromServer(collection.id) }
        assertFalse(PubSyncHealth.isHidden("xpub-a"))
        assertTrue(PubSyncHealth.syncedAtMillis("xpub-a") != null)
    }

    @Test(timeout = 60_000)
    fun `a history that lost a page is marked incomplete until a complete answer lands`() {
        prefs.whirlpoolAutoLabels = true
        val collection = seedCollection("paged", "xpub-a")
        var pageFails = true
        server.dispatcher = dojo(
            wallet = { healthy(nTx = 3) },
            txs = { if (pageFails) null else """{"txs":[]}""" },
        )
        runBlocking { repo.fetchFromServer(collection.id) }
        assertTrue("synced, but missing history", PubSyncHealth.syncedAtMillis("xpub-a") != null)
        assertTrue(PubSyncHealth.hasIncompleteHistory("xpub-a"))
        pageFails = false
        server.dispatcher = dojo(wallet = { healthy(nTx = 1) })
        runBlocking { repo.fetchFromServer(collection.id) }
        assertFalse(PubSyncHealth.hasIncompleteHistory("xpub-a"))
    }

    private fun seedCollection(label: String, pubKey: String): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = label,
            pubs = arrayListOf(
                PubKeyModel(pubKey = pubKey, label = "$label key", type = AddressTypes.BIP84),
            ),
        )
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java).addNew(collection)
        return collection
    }

    /** [wallet] and [txs] return a body, or null for a 500. */
    private fun dojo(wallet: () -> String?, txs: () -> String? = { null }): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seen.add(path)
                val body = when {
                    path.startsWith("/wallet") -> wallet()
                    path.startsWith("/txs") -> txs()
                    else -> """{"status":"ok"}"""
                }
                return if (body == null) MockResponse().setResponseCode(500).setBody("""{"status":"error"}""")
                else MockResponse().setResponseCode(200).setBody(body)
            }
        }

    private fun healthy(nTx: Int = 1): String = """
        {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},
        "fees":null},
        "addresses":[{"address":"xpub-a","n_tx":$nTx,"account_index":0,"change_index":0,"final_balance":123}],
        "txs":[{"hash":"tx-a-1","time":1700000000,"version":1,"locktime":0,
        "result":100,"inputs":[],"out":[],"block_height":90,"confirmations":11}],
        "wallet":{"final_balance":123},"unspent_outputs":null}
    """.trimIndent()
}
