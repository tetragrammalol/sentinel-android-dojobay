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
 * #920: a price source chosen in Settings survives a restart, and neither a
 * newly chosen source nor a restored one sends a price request before Tor is
 * ready. Tests adapted from #929, keeping only cases not covered by
 * ExchangeRateSourceRestoreTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PriceSourceRestartAndTorGateTest {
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

    private fun selectInSettings(repo: ExchangeRateRepository, source: String) {
        prefs.exchangeSelection = source
        repo.reloadChanges()
        repo.fetch()
        awaitFetch(repo)
    }

    @Test
    fun `no price request leaves before Tor is ready after choosing a source`() {
        val blocked = listOf(
            Triple(EnumTorState.OFF, 0, false),
            Triple(EnumTorState.STARTING, 50, true),
            Triple(EnumTorState.ON, 99, true),
            Triple(EnumTorState.ON, 100, false),
            Triple(EnumTorState.STOPPING, 100, true),
        )
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>

        for ((source, request) in expected) {
            requests.clear()
            setTor(false)
            val repo = newRepo()
            selectInSettings(repo, source)
            assertEquals(source, prefs.exchangeSelection)
            val restarted = newRepo()
            for ((state, progress, hasProxy) in blocked) {
                proxyField.set(
                    SentinelTorManager,
                    if (hasProxy) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)) else null
                )
                live.value = TorState().apply {
                    this.state = state
                    progressIndicator = progress
                }
                assertFalse(SentinelTorManager.isTorReady())
                repo.fetch()
                awaitFetch(repo)
                restarted.fetch()
                awaitFetch(restarted)
                assertTrue(
                    "a price request escaped the Tor gate for $source in $state",
                    requests.isEmpty()
                )
            }
            assertEquals(source, PrefsUtil(app).exchangeSelection)
            setTor(true)
            assertEquals(source, listOf(request), fetchAndCapture(restarted))
        }
    }

    @Test
    fun `the latest source chosen in Settings is restored after a restart`() {
        setTor(true)
        val repo = newRepo()
        selectInSettings(repo, "cex.io")
        assertEquals(cexCurrencies, repo.getCurrencies())

        requests.clear()
        selectInSettings(repo, "coingecko.com")
        assertEquals(listOf(expected["coingecko.com"]), requests.toList())
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        assertEquals("coingecko.com", PrefsUtil(app).exchangeSelection)

        val restarted = newRepo()
        assertEquals(coinGeckoCurrencies, restarted.getCurrencies())
        assertEquals(listOf(expected["coingecko.com"]), fetchAndCapture(restarted))

        setTor(false)
        requests.clear()
        selectInSettings(restarted, "cex.io")
        assertTrue(requests.isEmpty())
        assertEquals("cex.io", PrefsUtil(app).exchangeSelection)
        val restartedAgain = newRepo()
        assertEquals(cexCurrencies, restartedAgain.getCurrencies())
        setTor(true)
        assertEquals(listOf(expected["cex.io"]), fetchAndCapture(restartedAgain))
        assertFalse(PriceSourceFallbackNotice.take(prefs))
    }

    @Test
    fun `an unavailable source persists its fallback and notice while waiting for Tor`() {
        setTor(false)
        saveRaw("cex.io")
        val repo = newRepo()
        assertEquals(cexCurrencies, repo.getCurrencies())

        saveRaw("removed.example")
        repo.fetch()
        awaitFetch(repo)

        assertTrue("a fallback request escaped the Tor gate", requests.isEmpty())
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        assertEquals("coingecko.com", PrefsUtil(app).exchangeSelection)
        assertEquals(true, PrefsUtil(app).priceSourceFallbackPending)

        val restarted = newRepo()
        restarted.fetch()
        awaitFetch(restarted)
        assertTrue(requests.isEmpty())
        assertEquals(coinGeckoCurrencies, restarted.getCurrencies())
        assertEquals("coingecko.com", PrefsUtil(app).exchangeSelection)
        assertEquals(true, PrefsUtil(app).priceSourceFallbackPending)

        setTor(true)
        assertEquals(listOf(expected["coingecko.com"]), fetchAndCapture(restarted))
        assertTrue(PriceSourceFallbackNotice.take(prefs))
        assertFalse(PriceSourceFallbackNotice.take(prefs))
    }
}
