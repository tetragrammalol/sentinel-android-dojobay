package com.samourai.sentinel.data.hatafuri

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.repository.ExchangeRateRepository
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PriceNoteBindingTest {
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private var now = 1_798_000_000_000L
    private val v3 = "aaaqeayeaudaocajbifqydiob4ibceqtcqkrmfyydenbwha5dyp3kead"

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private lateinit var owner: Owner

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { ExchangeRateRepository() }
            })
        }
        owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        PriceNoteBinding.clock = { now }
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        prefs.hatafuriPrice = 49145L
        prefs.exchangeRate = 49145L
        prefs.hatafuriDataTime = now - HatafuriPriceParser.STALE_AFTER_MS + 10_000L
        prefs.hatafuriLastFetchFailed = false
    }

    @After
    fun tearDown() {
        owner.registry.currentState = Lifecycle.State.DESTROYED
        PriceNoteBinding.clock = { System.currentTimeMillis() }
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun advance(ms: Long) {
        now += ms
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    }

    @Test fun labelsUseResourcesAndKeepExistingNames() {
        val keys = org.koin.java.KoinJavaComponent
            .get<ExchangeRateRepository>(ExchangeRateRepository::class.java).getExchanges()
        assertEquals(listOf("coingecko.com", "cryptocompare.com", "cex.io", "hatafuri"), keys)
        assertEquals(
            listOf("coingecko.com", "cryptocompare.com", "cex.io", "Hatafuri (on-chain, USD)"),
            keys.map { priceSourceLabel(app, it) },
        )
    }

    @Test fun openScreensShowTheNoteTogetherWhenPriceCrossesTwoHours() {
        val first = TextView(app)
        val second = TextView(app)
        first.bindPriceNote(owner)
        second.bindPriceNote(owner)
        assertEquals(View.GONE, first.visibility)
        advance(10_000L)
        assertEquals(View.GONE, first.visibility)
        advance(1L)
        for (v in listOf(first, second)) {
            assertEquals(View.VISIBLE, v.visibility)
            assertEquals("Price may be out of date", v.text.toString())
        }
    }

    @Test fun stoppedScreenWaitsAndCatchesUpWhenStarted() {
        val view = TextView(app)
        view.bindPriceNote(owner)
        owner.registry.currentState = Lifecycle.State.CREATED
        advance(20_000L)
        assertEquals(View.GONE, view.visibility)
        owner.registry.currentState = Lifecycle.State.RESUMED
        assertEquals(View.VISIBLE, view.visibility)
    }

    @Test fun freshReadingRemovesNoteAndSchedulesNextChange() {
        val view = TextView(app)
        view.bindPriceNote(owner)
        advance(10_001L)
        assertEquals(View.VISIBLE, view.visibility)
        prefs.hatafuriDataTime = now - HatafuriPriceParser.STALE_AFTER_MS + 5_000L
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, view.visibility)
        advance(5_001L)
        assertEquals(View.VISIBLE, view.visibility)
    }

    @Test fun hiddenOrMaskedFiatHidesTheNote() {
        prefs.hatafuriLastFetchFailed = true
        val view = TextView(app)
        view.bindPriceNote(owner)
        assertEquals(View.VISIBLE, view.visibility)
        prefs.streetMode = true
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, view.visibility)
        prefs.streetMode = false
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, view.visibility)
        prefs.balanceDisplayMode = "MASKED"
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, view.visibility)
    }
}
