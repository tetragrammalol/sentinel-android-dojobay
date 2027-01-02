package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.hatafuri.HatafuriPriceNote
import com.samourai.sentinel.ui.utils.PREFS_OMITTED_FROM_BACKUP
import com.samourai.sentinel.ui.utils.PrefsUtil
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
import org.robolectric.annotation.Config
import java.io.File

/** #921: Hatafuri as a price source: listing, persistence, backup, wipe, note, no exchange fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HatafuriPriceSourceTest {
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private val v3 = "aaaqeayeaudaocajbifqydiob4ibceqtcqkrmfyydenbwha5dyp3kead"

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `Hatafuri is listed after the exchanges and CoinGecko stays the default`() {
        val repo = ExchangeRateRepository()
        assertEquals(listOf("coingecko.com", "cryptocompare.com", "cex.io", "hatafuri"), repo.getExchanges())
        assertEquals("coingecko.com", prefs.exchangeSelection)
    }

    @Test
    fun `a saved Hatafuri selection is restored after a restart and offers USD only`() {
        prefs.exchangeSelection = "hatafuri"
        val repo = ExchangeRateRepository()
        assertEquals(listOf("USD"), repo.getCurrencies())
    }

    @Test
    fun `the address and cached price persist and are cleared on wipe while only the address is backed up`() {
        prefs.hatafuriOnion = "http://$v3.onion"
        prefs.hatafuriPrice = 49145L
        prefs.hatafuriDataTime = 123L
        val again = PrefsUtil(app)
        assertEquals("http://$v3.onion", again.hatafuriOnion)
        assertEquals(49145L, again.hatafuriPrice)

        val backup = prefs.export()
        assertEquals("http://$v3.onion", backup.getString("hatafuriOnion"))
        assertFalse("hatafuriOnion" in PREFS_OMITTED_FROM_BACKUP)
        for (key in listOf("hatafuriPrice", "hatafuriDataTime", "hatafuriLastFetchFailed", "hatafuriBlockHash", "hatafuriHeight",
            "hatafuriPendingReadings", "hatafuriAdvisoryReference", "lastKnownUsdPrice", "hatafuriRestoreFallbackPending")) {
            assertTrue(key, key in PREFS_OMITTED_FROM_BACKUP)
            assertFalse(key, backup.has(key))
        }

        prefs.clearAll()
        assertEquals("", PrefsUtil(app).hatafuriOnion)
        assertEquals(0L, PrefsUtil(app).hatafuriPrice)
    }

    @Test
    fun `restoring a backup restores Hatafuri and its address`() {
        prefs.exchangeSelection = "hatafuri"
        prefs.hatafuriOnion = "http://$v3.onion"
        val backup = prefs.export()
        prefs.clearAll()
        prefs.import(backup)
        assertEquals("hatafuri", prefs.exchangeSelection)
        assertEquals("http://$v3.onion", prefs.hatafuriOnion)
        assertFalse(prefs.hatafuriRestoreFallbackPending == true)
        assertEquals(listOf("USD"), ExchangeRateRepository().getCurrencies())
    }

    @Test
    fun `restoring Hatafuri without a valid address visibly falls back to CoinGecko`() {
        for (address in listOf<Any?>(null, "", "https://example.com", org.json.JSONObject.NULL)) {
            prefs.clearAll()
            prefs.hatafuriOnion = "http://$v3.onion"
            val payload = org.json.JSONObject()
                .put("exchangeSelection", "hatafuri")
                .put("selectedCurrency", "USD")
                .put("exchangeRate", 49145L)
            if (address != null) payload.put("hatafuriOnion", address)
            prefs.import(payload)
            assertEquals("coingecko.com", prefs.exchangeSelection)
            assertEquals("", prefs.hatafuriOnion)
            assertTrue(prefs.hatafuriRestoreFallbackPending == true)
            assertEquals(-1L, prefs.exchangeRate)
            assertEquals(
                listOf("USD", "EUR", "GBP", "JPY", "RUB", "CHF", "CNY"),
                ExchangeRateRepository().getCurrencies()
            )
        }
    }

    @Test
    fun `the note says out of date after a failed fetch and nothing when fresh`() {
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        prefs.hatafuriPrice = 49145L
        prefs.exchangeRate = 49145L
        prefs.hatafuriDataTime = System.currentTimeMillis() - 10 * 60 * 1000L
        val repo = ExchangeRateRepository()
        assertEquals(HatafuriPriceNote.Note.NONE, repo.currentPriceNote())
        prefs.hatafuriLastFetchFailed = true
        assertEquals(HatafuriPriceNote.Note.OUT_OF_DATE, repo.currentPriceNote())
    }

    @Test
    fun `the last Hatafuri price comes back after Settings clears the stored rate`() {
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        prefs.hatafuriPrice = 49145L
        prefs.hatafuriDataTime = System.currentTimeMillis()
        prefs.exchangeRate = -1L
        ExchangeRateRepository().currentPriceNote()
        assertEquals(49145L, prefs.exchangeRate)
    }

    @Test
    fun `Hatafuri never falls back to an exchange`() {
        val provider = source("app/src/main/java/com/samourai/sentinel/data/exchange/HatafuriPriceProvider.kt")
        for (other in listOf("coingecko", "cryptocompare", "cex.io", "CoinGecko", "CryptoCompare", "CexIo")) {
            assertFalse(other, provider.contains(other))
        }
        // Only the dedicated path, which carries no Dojo credentials.
        assertTrue(provider.contains("apiService.hatafuriRequest(request)"))
        val api = source("app/src/main/java/com/samourai/sentinel/api/ApiService.kt")
            .substringAfter("internal suspend fun hatafuriRequest")
            .substringBefore("public fun getAPIUrl")
        assertFalse(api.contains("getAPIUrl"))
        assertFalse(api.contains("prefsUtil"))
        assertTrue(api.contains("excludeAuthenticator = true"))
        assertTrue(api.contains("authToken = null"))
        assertFalse(provider.contains("getAPIUrl"))
        val repo = source("app/src/main/java/com/samourai/sentinel/data/repository/ExchangeRateRepository.kt")
        val fetch = repo.substringAfter("fun fetch() {").substringBefore("private fun emitChanges")
        assertEquals(1, Regex("\\.fetch\\(\\)").findAll(fetch).count())
        assertTrue(fetch.contains("provider.fetch()"))
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}
