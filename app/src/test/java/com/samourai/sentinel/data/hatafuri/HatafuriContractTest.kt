package com.samourai.sentinel.data.hatafuri

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.exchange.HatafuriPriceProvider
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber
import java.time.Instant

/** #921: Hatafuri v1.0.1 contract, through the provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HatafuriContractTest {
    private lateinit var prefs: PrefsUtil
    private lateinit var provider: HatafuriPriceProvider
    private lateinit var repo: ExchangeRateRepository
    private val v3 = "aaaqeayeaudaocajbifqydiob4ibceqtcqkrmfyydenbwha5dyp3kead"
    private val hour = 60 * 60 * 1000L
    private var now = Instant.parse("2027-01-01T20:30:00.000Z").toEpochMilli()
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    private data class Reply(val code: Int, val body: String = "", val etag: String? = null)
    private val replies = ArrayDeque<Reply>()
    private val requests = mutableListOf<Request>()
    private val pauses = mutableListOf<Long>()

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app: Application = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
        repo = ExchangeRateRepository()
        provider = HatafuriPriceProvider().apply {
            torReady = { true }
            clock = { now }
            pause = { pauses.add(it) }
            transport = { request ->
                requests.add(request)
                val reply = replies.removeFirst()
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(reply.code)
                    .message("test")
                    .body(reply.body.toResponseBody())
                    .apply { reply.etag?.let { header("ETag", it) } }
                    .build()
            }
        }
    }

    @After
    fun tearDown() {
        HatafuriResponseCache.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun reading(vararg changes: Pair<String, Any?>): JSONObject {
        val json = JSONObject()
            .put("schema", 1)
            .put("currency", "USD")
            .put("price", 50000)
            .put("method", "settled")
            .put("height", 900000)
            .put("block_hash", hashA)
            .put("data_time", Instant.ofEpochMilli(now - 10 * 60 * 1000L).toString())
            .put("health", "ok")
            .put("stale", false)
            .put("revision", "v1.d4f6f7def2e9")
            .put("flags", JSONArray())
        for ((k, v) in changes) json.put(k, v ?: JSONObject.NULL)
        return json
    }

    private fun time(ms: Long) = Instant.ofEpochMilli(ms).toString()

    private fun fetch(vararg next: Reply) {
        replies.addAll(next)
        runBlocking { provider.fetch() }
        assertTrue("unused replies", replies.isEmpty())
    }

    private fun note() = repo.currentPriceNote(now)

    private fun seed(etag: String? = "W/\"one\"") {
        fetch(Reply(200, reading().toString(), etag))
        assertEquals(50000L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    private fun assertKept() {
        assertEquals(50000L, prefs.hatafuriPrice)
        assertEquals(50000L, prefs.exchangeRate)
        assertEquals(true, prefs.hatafuriLastFetchFailed)
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note())
    }

    @Test
    fun `Schema must be the integer one and unknown fields are ignored`() {
        seed(null)
        val base = reading("price" to 51000).toString()
        for (bad in listOf("2", "0", "\"1\"", "1.0", "1e0", "null", "true", "[1]")) {
            val body = base.replace("\"schema\":1", "\"schema\":$bad")
            assertTrue(bad, HatafuriPriceParser.parse(200, body, now) is HatafuriPriceParser.Outcome.Invalid)
            fetch(Reply(200, body))
            assertKept()
        }
        val missing = reading().apply { remove("schema") }
        fetch(Reply(200, missing.toString()))
        assertKept()

        val logs = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs.add(message)
            }
        }
        Timber.plant(tree)
        try {
            fetch(Reply(200, reading("revision" to "v9.future", "new_field" to JSONObject().put("x", 1)).toString()))
            assertEquals(HatafuriPriceNote.Note.NONE, note())
            assertTrue(logs.toString(), logs.any { it.contains("v9.future") })
            fetch(Reply(200, reading("revision" to 42).toString()))
            assertEquals(HatafuriPriceNote.Note.NONE, note())
            fetch(Reply(200, reading("revision" to null).toString()))
            assertEquals(HatafuriPriceNote.Note.NONE, note())
            assertFalse(logs.toString(), logs.any { it.contains(v3) })
        } finally {
            Timber.uproot(tree)
        }
        assertEquals("GET", requests.first().method)
        assertEquals("http://$v3.onion/price.json?method=settled", requests.first().url.toString())
    }

    @Test
    fun `Degraded health is retried once after a delay before the note appears`() {
        seed(null)
        var noteDuringWait: HatafuriPriceNote.Note? = null
        provider.pause = {
            pauses.add(it)
            noteDuringWait = note()
        }
        fetch(
            Reply(200, reading("health" to "degraded", "price" to 50100).toString()),
            Reply(200, reading("price" to 50200).toString()),
        )
        assertEquals(HatafuriPriceNote.Note.NONE, noteDuringWait)
        assertEquals(listOf(HatafuriPriceProvider.DEGRADED_RETRY_MS), pauses)
        assertEquals(50200L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())

        val before = requests.size
        pauses.clear()
        fetch(
            Reply(200, reading("health" to "degraded", "price" to 50300).toString()),
            Reply(200, reading("health" to "degraded", "price" to 50400).toString()),
        )
        assertEquals(2, requests.size - before)
        assertEquals(1, pauses.size)
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note())
        assertEquals(50200L, prefs.hatafuriPrice)
    }

    @Test
    fun `Down and 503 responses report their problems and keep the last price`() {
        seed(null)
        val pruned = JSONObject()
            .put("schema", 1)
            .put("health", "down")
            .put("problems", JSONArray().put("pruned_node"))
            .toString()
        val parsed = HatafuriPriceParser.parse(503, pruned, now)
        assertTrue(parsed.toString(), parsed is HatafuriPriceParser.Outcome.NotFresh)
        parsed as HatafuriPriceParser.Outcome.NotFresh
        assertTrue(parsed.reason, parsed.reason.contains("health down"))
        assertTrue(parsed.reason, parsed.reason.contains("pruned_node"))
        assertFalse(parsed.reason, parsed.reason.contains("syncing"))

        fetch(Reply(503, pruned))
        assertKept()
        fetch(Reply(503))
        assertKept()
        fetch(Reply(503, "<html></html>"))
        assertKept()
        fetch(Reply(200, pruned.replace("}", ",\"currency\":\"USD\",\"method\":\"settled\"}")))
        assertKept()
        // A 2xx other than 200 is not a reading either.
        fetch(Reply(201, reading("price" to 51000).toString()))
        assertKept()
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `304 rechecks the saved reading and marks it stale after two hours`() {
        seed()
        assertNull(requests.last().header("If-None-Match"))
        val dataTime = prefs.hatafuriDataTime!!

        now = dataTime + 2 * hour
        fetch(Reply(304))
        assertEquals("W/\"one\"", requests.last().header("If-None-Match"))
        assertEquals(HatafuriPriceNote.Note.NONE, note())
        assertEquals(dataTime, prefs.hatafuriDataTime)

        now = dataTime + 2 * hour + 1000L
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note())
        fetch(Reply(304))
        assertEquals("W/\"one\"", requests.last().header("If-None-Match"))
        assertKept()
        assertEquals(dataTime, prefs.hatafuriDataTime)

        fetch(Reply(200, reading("price" to 50500, "block_hash" to hashB).toString(), "W/\"two\""))
        assertEquals(HatafuriPriceNote.Note.NONE, note())
        fetch(Reply(304))
        assertEquals("W/\"two\"", requests.last().header("If-None-Match"))
        assertEquals(50500L, prefs.hatafuriPrice)
        for (request in requests) {
            assertNull(request.header("Cache-Control"))
            assertNull(request.header("Pragma"))
        }
    }

    @Test
    fun `304 recovers after a failed fetch only while the saved reading is fresh`() {
        seed()
        fetch(Reply(503))
        assertKept()
        fetch(Reply(304))
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun `304 without a saved response is refused and wipe clears the cache`() {
        fetch(Reply(304))
        assertEquals(true, prefs.hatafuriLastFetchFailed)
        assertEquals(0L, prefs.hatafuriPrice)

        seed()
        prefs.clearAll()
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        fetch(Reply(304))
        assertNull(requests.last().header("If-None-Match"))
        assertEquals(0L, prefs.hatafuriPrice)
    }

    @Test
    fun `Rejects a data time more than two hours in the future`() {
        seed(null)
        fetch(Reply(200, reading("data_time" to time(now + 2 * hour), "price" to 50100).toString(), "W/\"future\""))
        assertEquals(50100L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())

        // The phone clock moved back: the stored reading is now too far ahead.
        now -= 1000L
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note())
        fetch(Reply(304))
        assertEquals(true, prefs.hatafuriLastFetchFailed)
        assertEquals(50100L, prefs.hatafuriPrice)

        fetch(Reply(200, reading("data_time" to time(now), "price" to 50000).toString()))
        fetch(Reply(200, reading("data_time" to time(now + 2 * hour + 1000L), "price" to 52000).toString()))
        assertKept()
    }

    @Test
    fun `Accepts only prices from 99 to 10100000 dollars`() {
        for (p in listOf(98L, 0L, -1L, 10_100_001L)) {
            prefs.hatafuriPrice = 0L
            fetch(Reply(200, reading("price" to p).toString()))
            assertEquals(p.toString(), 0L, prefs.hatafuriPrice)
            assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, note())
        }
        for (p in listOf(99L, 10_100_000L)) {
            prefs.hatafuriPrice = 0L
            fetch(Reply(200, reading("price" to p).toString()))
            assertEquals(p, prefs.hatafuriPrice)
            // The second boundary is accepted too, with the local advisory
            // because it differs greatly from the previous saved price.
            assertEquals(
                if (p == 99L) HatafuriPriceNote.Note.NONE else HatafuriPriceNote.Note.DIFFERENT_PRICE,
                note()
            )
        }
    }

    @Test
    fun `Rejects moves of more than one and a half times in either direction`() {
        seed(null)
        fetch(Reply(200, reading("price" to 75001).toString(), "W/\"jump\""))
        assertKept()
        fetch(Reply(304))
        assertKept()
        fetch(Reply(200, reading("price" to 33333).toString()))
        assertKept()

        fetch(Reply(200, reading("price" to 75000).toString()))
        assertEquals(75000L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())

        fetch(Reply(200, reading("price" to 50000).toString()))
        assertEquals(50000L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun `Accepts a reorganisation where height and time move backwards`() {
        val later = now - 60 * 1000L
        val earlier = now - 20 * 60 * 1000L
        fetch(Reply(200, reading("height" to 900001, "data_time" to time(later)).toString()))
        assertEquals(hashA, prefs.hatafuriBlockHash)
        assertEquals(900001L, prefs.hatafuriHeight)

        fetch(Reply(200, reading("height" to 900000, "data_time" to time(earlier),
            "block_hash" to hashB, "price" to 50100).toString()))
        assertEquals(hashB, prefs.hatafuriBlockHash)
        assertEquals(900000L, prefs.hatafuriHeight)
        assertEquals(earlier, prefs.hatafuriDataTime)
        assertEquals(50100L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun `Does not fetch on testnet and explains that Hatafuri is mainnet only`() {
        seed(null)
        prefs.testnet = true
        val before = requests.size
        fetch()
        assertEquals(before, requests.size)
        assertEquals(HatafuriPriceNote.Note.MAINNET_ONLY, note())
        assertEquals(50000L, prefs.hatafuriPrice)
        prefs.testnet = false
        fetch(Reply(200, reading().toString()))
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }
}
