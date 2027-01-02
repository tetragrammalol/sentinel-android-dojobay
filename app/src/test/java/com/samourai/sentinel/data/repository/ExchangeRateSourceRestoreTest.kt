package com.samourai.sentinel.data.repository

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.PriceSourceFallbackNotice
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.Job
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
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #920: the saved price source is restored when the repository is created
 * (a new process after a restart) and before every fetch. Requests are
 * captured from the real API client immediately before it opens a call,
 * and stopped there, so no test contacts a price service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExchangeRateSourceRestoreTest {
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private val cexCurrencies = listOf("USD", "EUR", "GBP")
    private val coinGeckoCurrencies = listOf("USD", "EUR", "GBP", "JPY", "RUB", "CHF", "CNY")
    private val requests = CopyOnWriteArrayList<String>()
    private val repos = mutableListOf<ExchangeRateRepository>()

    private val expected = linkedMapOf(
        "coingecko.com" to "GET https://api.coingecko.com/api/v3/simple/price?ids=bitcoin&vs_currencies=usd",
        "cryptocompare.com" to "GET https://min-api.cryptocompare.com/data/price?fsym=BTC&tsyms=usd",
        "cex.io" to "GET https://cex.io/api/ticker/BTC/USD",
    )

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        prefs = PrefsUtil(app)
        prefs.clearAll()
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { com.samourai.sentinel.data.db.SentinelCollectionStore() }
                single { CollectionRepository() }
                single { DojoUtility() }
                single { ApiService() }
            })
        }
        setTor(false)
        api = KoinJavaComponent.get(ApiService::class.java)
        api.beforeNewCall = { _, request ->
            requests.add(request.method + " " + request.url.toString())
            throw IOException("captured before opening a socket")
        }
        // Both endpoints exist, so only the repository's Tor gate can hold
        // a request back when Tor is off.
        prefs.apiEndPoint = "http://127.0.0.1:9"
        prefs.apiEndPointTor = "http://127.0.0.1:9"
    }

    @After
    fun tearDown() {
        repos.forEach { awaitFetch(it) }
        if (::api.isInitialized) api.beforeNewCall = null
        setTor(false)
        if (GlobalContext.getOrNull() != null) stopKoin()
        DojoUtility.skipAsyncPayloadRead = false
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(
            SentinelTorManager,
            if (on) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)) else null
        )
        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }

    private fun raw() = app.getSharedPreferences(app.packageName + "_preferences", Context.MODE_PRIVATE)

    private fun saveRaw(source: String) {
        assertTrue(raw().edit().putString("exchangeSelection", source).commit())
    }

    private fun newRepo(): ExchangeRateRepository = ExchangeRateRepository().also { repos.add(it) }

    private fun awaitFetch(repo: ExchangeRateRepository) {
        val field = ExchangeRateRepository::class.java.getDeclaredField("job")
        field.isAccessible = true
        val job = field.get(repo) as Job?
        val deadline = System.nanoTime() + 8_000_000_000L
        while (job != null && !job.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        if (job != null && !job.isCompleted) throw AssertionError("price fetch did not finish")
    }

    private fun fetchAndCapture(repo: ExchangeRateRepository): List<String> {
        requests.clear()
        repo.fetch()
        awaitFetch(repo)
        return requests.toList()
    }

    @Test
    fun `a fresh repository restores the saved price source`() {
        prefs.exchangeSelection = "cex.io"
        val repo = newRepo()
        assertEquals(cexCurrencies, repo.getCurrencies())
    }

    @Test
    fun `a fresh repository keeps CoinGecko when nothing was saved`() {
        val repo = newRepo()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        assertFalse(PriceSourceFallbackNotice.take(prefs))
        setTor(true)
        assertEquals(listOf(expected["coingecko.com"]), fetchAndCapture(repo))
    }

    @Test
    fun `every restored source sends only its own requests`() {
        setTor(true)
        for ((source, request) in expected) {
            requests.clear()
            saveRaw(source)
            val repo = newRepo()
            assertTrue("creating the repository sends nothing", requests.isEmpty())
            assertEquals(
                if (source == "cex.io") cexCurrencies else coinGeckoCurrencies,
                repo.getCurrencies()
            )
            assertEquals(source, listOf(request), fetchAndCapture(repo))
            assertEquals(source, listOf(request), fetchAndCapture(repo))
            assertEquals(source, raw().getString("exchangeSelection", null))
            assertFalse(PriceSourceFallbackNotice.take(prefs))
        }
    }

    @Test
    fun `CryptoCompare restored after a restart contacts only CryptoCompare`() {
        prefs.exchangeSelection = "cryptocompare.com"
        setTor(true)
        val repo = newRepo()
        assertEquals(listOf(expected["cryptocompare.com"]), fetchAndCapture(repo))
    }

    @Test
    fun `every source restored from a backup sends only its own request`() {
        setTor(true)
        for ((source, request) in expected) {
            saveRaw(source)
            val backup = prefs.export()
            prefs.clearAll()
            prefs.apiEndPoint = "http://127.0.0.1:9"
            prefs.apiEndPointTor = "http://127.0.0.1:9"
            prefs.import(backup)
            assertEquals(source, listOf(request), fetchAndCapture(newRepo()))
        }
    }

    @Test
    fun `an unknown saved source falls back to the default`() {
        setTor(true)
        for (unknown in listOf("not-a-source", "bitfinex.com", "localbitcoins.com", "")) {
            saveRaw(unknown)
            val repo = newRepo()
            assertEquals(coinGeckoCurrencies, repo.getCurrencies())
            assertEquals("coingecko.com", prefs.exchangeSelection)
            assertTrue(PriceSourceFallbackNotice.take(prefs))
            assertFalse(PriceSourceFallbackNotice.take(prefs))
            assertEquals(listOf(expected["coingecko.com"]), fetchAndCapture(repo))
            newRepo()
            assertFalse(PriceSourceFallbackNotice.take(prefs))
        }
    }

    @Test
    fun `an existing repository also falls back when its saved source is unknown`() {
        setTor(true)
        for (previous in expected.keys) {
            saveRaw(previous)
            val repo = newRepo()
            saveRaw("bitfinex.com")
            assertEquals(listOf(expected["coingecko.com"]), fetchAndCapture(repo))
            assertEquals(coinGeckoCurrencies, repo.getCurrencies())
            assertEquals("coingecko.com", prefs.exchangeSelection)
            assertTrue(PriceSourceFallbackNotice.take(prefs))
            assertFalse(PriceSourceFallbackNotice.take(prefs))
        }
        saveRaw("cex.io")
        val repo = newRepo()
        saveRaw("bitstamp.net")
        repo.reloadChanges()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        assertTrue(PriceSourceFallbackNotice.take(prefs))
    }

    @Test
    fun `fetch applies a saved source changed outside Settings`() {
        val repo = newRepo()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        prefs.exchangeSelection = "cex.io"
        // Fiat hidden makes fetch return before any network work.
        prefs.fiatDisabled = true
        repo.fetch()
        assertEquals(cexCurrencies, repo.getCurrencies())

        prefs.fiatDisabled = false
        setTor(true)
        for (source in listOf("cryptocompare.com", "cex.io", "coingecko.com", "cryptocompare.com")) {
            saveRaw(source)
            assertEquals(source, listOf(expected[source]), fetchAndCapture(repo))
        }
    }

    @Test
    fun `no restored source sends a request while Tor is off`() {
        setTor(false)
        for (source in expected.keys) {
            saveRaw(source)
            assertEquals(source, emptyList<String>(), fetchAndCapture(newRepo()))
        }
    }

    @Test
    fun `Settings saves and applies the chosen source before fetching`() {
        val file = sequenceOf(
            File("app/src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt"),
            File("src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt")
        ).first { it.isFile }
        val listener = file.readText()
            .substringAfter("private fun setExchangeSettings()")
            .substringAfter("findPreference<ListPreference>(\"exchangeSelection\")")
            .substringAfter("setOnPreferenceChangeListener")
        val save = listener.indexOf("prefsUtil.exchangeSelection = newValue as String")
        val apply = listener.indexOf("exchangeRateRepository.reloadChanges()")
        val fetch = listener.indexOf("exchangeRateRepository.fetch()")
        assertTrue(save >= 0 && apply > save && fetch > apply)
    }
}
