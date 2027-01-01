package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * #920: the saved price source is restored when the repository is created
 * (a new process after a restart) and before every fetch. cex.io offers
 * three currencies, the CoinGecko default offers seven, so the currency
 * list shows which provider is active.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExchangeRateSourceRestoreTest {
    private lateinit var prefs: PrefsUtil
    private val cexCurrencies = listOf("USD", "EUR", "GBP")
    private val coinGeckoCurrencies = listOf("USD", "EUR", "GBP", "JPY", "RUB", "CHF", "CNY")

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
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
    fun `a fresh repository restores the saved price source`() {
        prefs.exchangeSelection = "cex.io"
        val repo = ExchangeRateRepository()
        assertEquals(cexCurrencies, repo.getCurrencies())
    }

    @Test
    fun `a fresh repository keeps CoinGecko when nothing was saved`() {
        val repo = ExchangeRateRepository()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
    }

    @Test
    fun `an unknown saved source falls back to the default`() {
        prefs.exchangeSelection = "not-a-source"
        val repo = ExchangeRateRepository()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
    }

    @Test
    fun `fetch applies a saved source changed outside Settings`() {
        val repo = ExchangeRateRepository()
        assertEquals(coinGeckoCurrencies, repo.getCurrencies())
        prefs.exchangeSelection = "cex.io"
        // Fiat hidden makes fetch return before any network work.
        prefs.fiatDisabled = true
        repo.fetch()
        assertEquals(cexCurrencies, repo.getCurrencies())
    }
}
