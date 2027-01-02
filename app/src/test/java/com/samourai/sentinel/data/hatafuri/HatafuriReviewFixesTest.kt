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

/** #921: cleared prices, confirmed large moves, source tagging and local advisory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HatafuriReviewFixesTest {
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

    private fun price(value: Long, block: Char) {
        fetch(Reply(200, reading(
            "price" to value,
            "block_hash" to block.toString().repeat(64),
        ).toString()))
    }

    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    @Test
    fun largeMoveIsAcceptedAfterThreeDistinctConsistentBlocks() {
        seed(null)
        price(90000, 'b')
        assertKept()
        price(91000, 'b') // Same block does not count again.
        assertKept()
        price(92000, 'c')
        assertKept()
        price(93000, 'd')
        assertEquals(93000L, prefs.hatafuriPrice)
        assertEquals(93000L, prefs.exchangeRate)
        assertEquals(false, prefs.hatafuriLastFetchFailed)
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun inconsistentOrFailedReadingsRestartTheSequence() {
        seed(null)
        price(90000, 'b')
        price(91000, 'c')
        price(20000, 'd')
        assertKept()
        price(21000, 'e')
        fetch(Reply(500))
        assertKept()
        price(20000, 'f')
        price(20500, '1')
        assertKept()
        price(21000, '2')
        assertEquals(21000L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.NONE, note())

        // A reading near the accepted price also clears a pending sequence.
        price(90000, '3')
        price(90000, '4')
        price(21000, '5')
        assertEquals("", prefs.hatafuriPendingReadings)
        price(90000, '6')
        assertEquals(21000L, prefs.hatafuriPrice)
        assertEquals(1, prefs.hatafuriPendingReadings.orEmpty().split(';').size)
    }

    @Test
    fun currencyAndAddressChangesClearPreviousPrices() {
        seed(null)
        idle()
        val publish1 = ExchangeRateRepository::class.java.getDeclaredMethod("emitChanges")
        publish1.isAccessible = true
        publish1.invoke(repo)
        idle()
        assertEquals(50000L, repo.getRateLive().value?.rate)

        prefs.selectedCurrency = "EUR"
        repo.currentPriceNote(now)
        idle()
        assertEquals(-1L, prefs.exchangeRate)
        assertEquals(0L, prefs.hatafuriPrice)
        assertEquals(0L, repo.getRateLive().value?.rate)

        prefs.selectedCurrency = "USD"
        seed(null)
        idle()
        val publish2 = ExchangeRateRepository::class.java.getDeclaredMethod("emitChanges")
        publish2.isAccessible = true
        publish2.invoke(repo)
        idle()
        prefs.hatafuriOnion = ""
        idle()
        assertEquals(-1L, prefs.exchangeRate)
        assertEquals(0L, prefs.hatafuriPrice)
        assertEquals(0L, repo.getRateLive().value?.rate)

        prefs.exchangeSelection = "coingecko.com"
        prefs.exchangeRate = 48000L
        prefs.selectedCurrency = "USD"
        assertEquals(48000L, prefs.exchangeRate)
        prefs.selectedCurrency = "EUR"
        idle()
        assertEquals(-1L, prefs.exchangeRate)
        assertEquals(0L, repo.getRateLive().value?.rate)
    }

    private fun duringResponse(action: () -> Unit) {
        val body = reading("price" to 51000).toString()
        provider.transport = { request ->
            action()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("test")
                .body(body.toResponseBody())
                .header("ETag", "W/\"late\"")
                .build()
        }
        runBlocking { provider.fetch() }
    }

    @Test
    fun responseFromPreviouslySelectedSourceIsDropped() {
        seed(null)
        duringResponse {
            prefs.exchangeSelection = "coingecko.com"
            prefs.exchangeRate = 47000L
        }
        assertEquals(47000L, prefs.exchangeRate)
        assertEquals(50000L, prefs.hatafuriPrice)
        assertEquals(false, prefs.hatafuriLastFetchFailed)

        prefs.exchangeSelection = "hatafuri"
        duringResponse {
            prefs.exchangeSelection = "cryptocompare.com"
            prefs.exchangeSelection = "hatafuri"
        }
        assertEquals(50000L, prefs.hatafuriPrice)

        provider.transport = {
            prefs.exchangeSelection = "cex.io"
            prefs.exchangeRate = 46000L
            throw java.io.IOException("offline")
        }
        runBlocking { provider.fetch() }
        assertEquals(46000L, prefs.exchangeRate)
        assertEquals(false, prefs.hatafuriLastFetchFailed)
    }

    @Test
    fun apiNotConfiguredIsMarkedAsFailedFetch() {
        seed(null)
        provider.transport = { throw com.samourai.sentinel.api.ApiService.ApiNotConfigured() }
        runBlocking { provider.fetch() }
        assertKept()
    }

    @Test
    fun firstHatafuriPriceWarnsWhenItDiffersFromLocalPrice() {
        prefs.exchangeSelection = "coingecko.com"
        prefs.exchangeRate = 50000L
        prefs.exchangeSelection = "hatafuri"
        // Settings clears the displayed rate when it opens.
        PriceState.rememberCurrent(prefs)
        prefs.exchangeRate = -1L
        price(70000, 'a')
        assertEquals(1, requests.size)
        assertEquals(70000L, prefs.hatafuriPrice)
        assertEquals(HatafuriPriceNote.Note.DIFFERENT_PRICE, note())

        price(120000, 'b')
        assertEquals(HatafuriPriceNote.Note.DIFFERENT_PRICE_AND_OUT_OF_DATE, note())

        price(60000, 'c')
        assertEquals(HatafuriPriceNote.Note.NONE, note())
    }

    @Test
    fun firstHatafuriPriceDoesNotWarnAtThirtyPercentOrWithoutCache() {
        price(70000, 'a')
        assertEquals(HatafuriPriceNote.Note.NONE, note())
        assertEquals(0L, prefs.hatafuriAdvisoryReference)

        prefs.hatafuriOnion = ""
        prefs.hatafuriOnion = "http://" + v3 + ".onion"
        prefs.exchangeSelection = "cryptocompare.com"
        PriceState.record(prefs, "USD", 50000L)
        prefs.exchangeSelection = "hatafuri"
        price(65000, 'b')
        assertEquals(HatafuriPriceNote.Note.NONE, note())

        assertFalse(PriceState.differsByMoreThan30Percent(50000, 35000))
        assertTrue(PriceState.differsByMoreThan30Percent(50000, 34999))
        assertTrue(PriceState.differsByMoreThan30Percent(50000, 65001))
    }

    @Test
    fun firstPriceAdvisoryIsVisibleInSettings() {
        prefs.exchangeSelection = "coingecko.com"
        prefs.exchangeRate = 50000L
        prefs.exchangeSelection = "hatafuri"
        price(70000, 'a')
        val context = ApplicationProvider.getApplicationContext<Application>()
        val status = HatafuriStatus.text(context, prefs, now).orEmpty()
        assertTrue(status, status.contains("more than 30%"))
    }
}
