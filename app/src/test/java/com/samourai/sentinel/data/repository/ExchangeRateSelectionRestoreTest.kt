package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.exchange.ExchangeProviderImpl
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.utils.PrefsUtil
import okhttp3.Response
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

/**
 * #920: the saved price source must be restored when the process starts
 * and used by every fetch, so a privacy choice made in Settings does not
 * silently return to CoinGecko after a restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExchangeRateSelectionRestoreTest {

    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                }
            )
        }
        prefs = PrefsUtil(app)
    }

    @After
    fun tearDown() {
        setProxy(null)
        val live = torStateLive()
        live.value = TorState().apply {
            state = EnumTorState.OFF
            progressIndicator = 0
        }
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun setProxy(proxy: java.net.Proxy?) {
        val field = SentinelTorManager::class.java
            .getDeclaredField("proxy")
            .apply { isAccessible = true }
        field.set(SentinelTorManager, proxy)
    }

    private fun torStateLive(): androidx.lifecycle.MutableLiveData<TorState> {
        val field = SentinelTorManager::class.java
            .getDeclaredField("torStateLiveDataPrivate")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return field.get(SentinelTorManager) as androidx.lifecycle.MutableLiveData<TorState>
    }

    private fun makeTorReady() {
        setProxy(java.net.Proxy.NO_PROXY)
        torStateLive().value = TorState().apply {
            state = EnumTorState.ON
            progressIndicator = 100
        }
    }

    private class FakeProvider(
        private val key: String,
        private val currencies: ArrayList<String>,
        val onFetch: () -> Unit,
    ) : ExchangeProviderImpl {
        override fun getRate(): Long = 1L
        override fun parse(response: Response) {}
        override fun getCurrencies(): ArrayList<String> = currencies
        override fun getCurrency(): String = currencies.first()
        override fun setRate(rate: Long) {}
        override fun getKey(): String = key
        override suspend fun fetch() = onFetch()
    }

    private fun installProviders(repository: ExchangeRateRepository, vararg providers: ExchangeProviderImpl) {
        val field = ExchangeRateRepository::class.java
            .getDeclaredField("exchanges")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repository) as ArrayList<ExchangeProviderImpl>).apply {
            clear()
            addAll(providers)
        }
    }

    @Test
    fun `a saved price source is used by a new repository`() {
        prefs.exchangeSelection = "cex.io"
        val repository = ExchangeRateRepository()
        assertEquals(listOf("USD", "EUR", "GBP"), repository.getCurrencies())
    }

    @Test
    fun `the default price source is used when none was chosen`() {
        val repository = ExchangeRateRepository()
        assertEquals(
            listOf("USD", "EUR", "GBP", "JPY", "RUB", "CHF", "CNY"),
            repository.getCurrencies()
        )
    }

    @Test
    fun `an unknown saved source falls back to the default`() {
        prefs.exchangeSelection = "removed.example"
        val repository = ExchangeRateRepository()
        assertEquals(
            listOf("USD", "EUR", "GBP", "JPY", "RUB", "CHF", "CNY"),
            repository.getCurrencies()
        )
    }

    @Test
    fun `fetch launches the newly saved provider, not the default`() {
        val repository = ExchangeRateRepository()
        val calls = mutableListOf<String>()
        val defaultProvider = FakeProvider("coingecko.com", arrayListOf("USD"), { calls += "default" })
        val chosenProvider = FakeProvider("cex.io", arrayListOf("USD", "EUR", "GBP"), { calls += "chosen" })
        installProviders(repository, defaultProvider, chosenProvider)

        repository.selectExchange("cex.io")
        assertEquals("cex.io", prefs.exchangeSelection)
        assertEquals(listOf("USD", "EUR", "GBP"), repository.getCurrencies())

        makeTorReady()
        repository.fetch()
        val deadline = System.currentTimeMillis() + 5_000
        while (calls.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("chosen"), calls)
    }

    @Test
    fun `a Tor-blocked fetch never reaches any provider`() {
        val repository = ExchangeRateRepository()
        val calls = mutableListOf<String>()
        installProviders(
            repository,
            FakeProvider("coingecko.com", arrayListOf("USD"), { calls += "default" }),
            FakeProvider("cex.io", arrayListOf("USD", "EUR", "GBP"), { calls += "chosen" }),
        )
        repository.selectExchange("cex.io")
        setProxy(null)
        torStateLive().value = TorState().apply { state = EnumTorState.OFF }
        repository.fetch()
        Thread.sleep(200)
        assertFalse("a fetch escaped the Tor gate", calls.isNotEmpty())
    }

    @Test
    fun `settings uses the saving selectExchange call before fetching`() {
        val source = listOf(
            "src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt",
            "app/src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt",
        ).map { File(it) }.firstOrNull { it.isFile }
            ?.readText()
            ?: error("MainSettingsFragment.kt not found from ${File(".").absolutePath}")
        val block = source.substringAfter("findPreference<ListPreference>(\"exchangeSelection\")")
        val listenerAt = block.indexOf("setOnPreferenceChangeListener")
        val selectAt = block.indexOf("exchangeRateRepository.selectExchange(newValue as String)", listenerAt)
        val fetchAt = block.indexOf("exchangeRateRepository.fetch()", selectAt)
        assertTrue("the exchange listener is missing", listenerAt >= 0)
        assertTrue("the listener does not save and apply the selection", selectAt > listenerAt)
        assertTrue("the fetch runs before the new source is applied", fetchAt > selectAt)
    }
}
