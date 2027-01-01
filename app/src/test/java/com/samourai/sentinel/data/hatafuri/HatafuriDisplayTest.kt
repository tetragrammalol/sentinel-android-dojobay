package com.samourai.sentinel.data.hatafuri

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.exchange.HatafuriPriceProvider
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.ui.collectionDetails.transactions.TransactionsViewModel
import com.samourai.sentinel.ui.home.homeFiatLine
import com.samourai.sentinel.ui.home.presentFiatLine
import com.samourai.sentinel.ui.utils.PREFS_OMITTED_FROM_BACKUP
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.StreetModeDisplay
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HatafuriDisplayTest {
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private lateinit var repo: ExchangeRateRepository
    private lateinit var locale: Locale
    private val v3 = "aaaqeayeaudaocajbifqydiob4ibceqtcqkrmfyydenbwha5dyp3kead"
    private val now = 1_798_000_000_000L

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Before fun setUp() {
        locale = Locale.getDefault()
        Locale.setDefault(Locale.US)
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
        repo = org.koin.java.KoinJavaComponent.get(ExchangeRateRepository::class.java)
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "USD"
        prefs.hatafuriOnion = "http://$v3.onion"
        prefs.hatafuriPrice = 50000L
        prefs.exchangeRate = 50000L
        prefs.hatafuriHeight = 880123L
        prefs.hatafuriDataTime = now - 12 * 60_000L
        prefs.hatafuriLastFetchFailed = false
    }

    @After fun tearDown() {
        HatafuriForeground.resetForTest()
        PriceNoteBinding.clock = { System.currentTimeMillis() }
        Locale.setDefault(locale)
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test fun labelsDescribeAnIndicativeOnChainUsdPrice() {
        assertEquals("Hatafuri (on-chain, USD)", priceSourceLabel(app, "hatafuri"))
        assertEquals("coingecko.com", priceSourceLabel(app, "coingecko.com"))
        assertEquals("cryptocompare.com", priceSourceLabel(app, "cryptocompare.com"))
        assertEquals("cex.io", priceSourceLabel(app, "cex.io"))
        assertEquals(
            "24-hour smoothed indicative USD price. Needs a mainnet, unpruned node.",
            app.getString(com.samourai.sentinel.R.string.hatafuri_about),
        )
        val strings = source("app/src/main/res/values/strings.xml")
        for (line in strings.lines().filter { it.contains("hatafuri", ignoreCase = true) }) {
            assertFalse(line, Regex("(?i)\b(spot|live)\b").containsMatchIn(line))
        }
        val xml = source("app/src/main/res/xml/main_preferences.xml")
        assertTrue(xml.contains("app:title=\"@string/hatafuri_about_title\""))
        assertTrue(xml.contains("app:summary=\"@string/hatafuri_about\""))
    }

    @Test fun prefixesHatafuriAmountsOnlyAndPreservesMasking() {
        assertEquals("~87,012.00 USD", HatafuriFiat.format("87,012.00 USD", prefs))
        assertEquals("~87,012.00 USD", HatafuriFiat.format("~87,012.00 USD", prefs))
        assertEquals("", HatafuriFiat.format("", prefs))
        assertEquals("***", HatafuriFiat.format(BalanceDisplayFormatter.MASKED_TEXT, prefs))

        val vm = TransactionsViewModel(app)
        val method = TransactionsViewModel::class.java.getDeclaredMethod(
            "getFiatBalance", Long::class.javaObjectType, ExchangeRateRepository.Rate::class.java,
        )
        method.isAccessible = true
        val rate = ExchangeRateRepository.Rate("USD", 50000L)
        assertTrue((method.invoke(vm, 100_000_000L, rate) as String).startsWith("~"))

        val hatafuri = HatafuriFiat.format(
            homeFiatLine(false, 100_000_000L, rate) { "50,000.00" }, prefs,
        )
        assertEquals("~50,000.00 USD", hatafuri)
        assertEquals("~", HatafuriFiat.sendPrefix(prefs, "50,000.00"))
        assertNull(HatafuriFiat.sendPrefix(prefs, ""))

        prefs.streetMode = true
        assertNull(HatafuriFiat.sendPrefix(prefs, "50,000.00"))
        assertEquals("***", StreetModeDisplay.amountText("1 BTC | $hatafuri", true))
        assertFalse(presentFiatLine(
            BalanceDisplayFormatter.showsFiat(BalanceDisplayMode.BTC, true, false), hatafuri,
        ).visible)
        prefs.streetMode = false
        prefs.balanceDisplayMode = BalanceDisplayMode.MASKED.name
        assertNull(HatafuriFiat.sendPrefix(prefs, "50,000.00"))
        prefs.balanceDisplayMode = BalanceDisplayMode.BTC.name
        prefs.fiatDisabled = true
        assertNull(HatafuriFiat.sendPrefix(prefs, "50,000.00"))
        prefs.fiatDisabled = false

        for (exchange in listOf("coingecko.com", "cryptocompare.com", "cex.io")) {
            prefs.exchangeSelection = exchange
            assertEquals("87,012.00 USD", HatafuriFiat.format("87,012.00 USD", prefs))
            assertNull(HatafuriFiat.sendPrefix(prefs, "50,000.00"))
            assertFalse((method.invoke(vm, 100_000_000L, rate) as String).startsWith("~"))
        }
        prefs.exchangeSelection = "hatafuri"
        prefs.selectedCurrency = "EUR"
        assertEquals("10.00 EUR", HatafuriFiat.format("10.00 EUR", prefs))
    }

    @Test fun everyFiatSurfaceUsesTheSharedPrefix() {
        val surfaces = listOf(
            "ui/home/HomeViewModel.kt",
            "ui/collectionDetails/CollectionDetailsViewModel.kt",
            "ui/collectionDetails/transactions/TransactionsViewModel.kt",
            "ui/collectionDetails/transactions/TransactionsFragment.kt",
            "ui/fragments/TransactionsDetailsBottomSheet.kt",
            "ui/collectionDetails/send/SendFragment.kt",
        )
        for (s in surfaces) {
            assertTrue(s, source("app/src/main/java/com/samourai/sentinel/$s").contains("HatafuriFiat."))
        }
    }

    @Test fun settingsStatusShowsBlockHeightAgeOrOutOfDate() {
        assertEquals("Block 880,123 · 12 min ago", HatafuriStatus.text(app, prefs, now))
        prefs.hatafuriDataTime = now - 30_000L
        assertEquals("Block 880,123 · just now", HatafuriStatus.text(app, prefs, now))
        prefs.hatafuriDataTime = now - 12 * 60_000L

        prefs.hatafuriLastFetchFailed = true
        assertEquals(
            "Price may be out of date · Block 880,123 · 12 min ago",
            HatafuriStatus.text(app, prefs, now),
        )
        prefs.hatafuriLastFetchFailed = false
        assertEquals(
            "Price may be out of date · Block 880,123 · 3 h ago",
            HatafuriStatus.text(app, prefs, now + 3 * 60 * 60_000L - 12 * 60_000L),
        )
        prefs.testnet = true
        assertEquals("Hatafuri is available on mainnet only", HatafuriStatus.text(app, prefs, now))
        prefs.testnet = false

        prefs.hatafuriHeight = -1L
        assertEquals("Last reading 12 min ago", HatafuriStatus.text(app, prefs, now))
        prefs.hatafuriPrice = 0L
        assertEquals("No Hatafuri price yet", HatafuriStatus.text(app, prefs, now))
        prefs.exchangeSelection = "coingecko.com"
        assertNull(HatafuriStatus.text(app, prefs, now))

        assertTrue("hatafuriHeight" in PREFS_OMITTED_FROM_BACKUP)
        prefs.clearAll()
        assertEquals(-1L, prefs.hatafuriHeight)
    }

    @Test fun settingsStatusUpdatesOnlyWhileStarted() {
        var clock = now
        PriceNoteBinding.clock = { clock }
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val rendered = mutableListOf<String?>()
        owner.registry.addObserver(HatafuriStatusBinding(app, prefs, repo) { rendered.add(it) })
        owner.registry.currentState = Lifecycle.State.STARTED
        assertEquals("Block 880,123 · 12 min ago", rendered.last())

        clock += 60_000L
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertEquals("Block 880,123 · 13 min ago", rendered.last())

        owner.registry.currentState = Lifecycle.State.CREATED
        val count = rendered.size
        clock += 60_000L
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
        assertEquals(count, rendered.size)
        owner.registry.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun pollsEveryTenMinutesOnlyInForeground() {
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.CREATED
        var clock = 0L
        var last: Long? = null
        var polls = 0
        var cancels = 0
        var tor = true
        val poller = HatafuriForegroundPoller(
            prefs = prefs,
            lastAttempt = { last },
            poll = { polls++; last = clock },
            cancel = { cancels++ },
            torReady = { tor },
            observeTor = false,
            clock = { clock },
        )
        fun advance(ms: Long) {
            clock += ms
            shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        }
        HatafuriForeground.set(false)
        owner.registry.addObserver(poller)
        advance(20 * 60_000L)
        assertEquals(0, polls)

        owner.registry.currentState = Lifecycle.State.STARTED
        assertTrue(HatafuriForeground.allowed())
        advance(HatafuriForegroundPoller.START_DELAY_MS)
        assertEquals(1, polls)
        advance(10 * 60_000L - 1L)
        assertEquals(1, polls)
        advance(1L)
        assertEquals(2, polls)

        owner.registry.currentState = Lifecycle.State.CREATED
        assertFalse(HatafuriForeground.allowed())
        assertEquals(1, cancels)
        advance(60 * 60_000L)
        assertEquals(2, polls)

        tor = false
        owner.registry.currentState = Lifecycle.State.STARTED
        advance(HatafuriForegroundPoller.START_DELAY_MS)
        assertEquals(2, polls)
        tor = true
        advance(HatafuriForegroundPoller.TOR_RECHECK_MS)
        assertEquals(3, polls)

        // A short trip to the background does not cause an extra poll.
        owner.registry.currentState = Lifecycle.State.CREATED
        advance(60_000L)
        owner.registry.currentState = Lifecycle.State.STARTED
        advance(HatafuriForegroundPoller.START_DELAY_MS)
        assertEquals(3, polls)

        prefs.exchangeSelection = "coingecko.com"
        advance(30 * 60_000L)
        assertEquals(3, polls)
        owner.registry.currentState = Lifecycle.State.DESTROYED
    }

    @Test fun backgroundRequestsAreBlockedForHatafuri() {
        HatafuriForeground.set(false)
        var requests = 0
        val provider = HatafuriPriceProvider().apply {
            torReady = { true }
            transport = {
                requests++
                throw IllegalStateException("unexpected request")
            }
        }
        runBlocking { provider.fetch() }
        repo.fetch()
        repo.pollHatafuri()
        assertEquals(0, requests)
        assertNull(repo.lastHatafuriAttempt())
        assertEquals(false, prefs.hatafuriLastFetchFailed)
        assertEquals(50000L, prefs.hatafuriPrice)

        HatafuriForeground.set(true)
        runBlocking { provider.fetch() }
        assertEquals(1, requests)
    }

    @Test fun pollingIsRegisteredOnlyOnTheProcessLifecycle() {
        val root = listOf(File("app/src/main/java"), File("src/main/java")).first { it.isDirectory }
        val users = root.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .filter { it.readText().let { text -> text.contains("HatafuriForegroundPoller(") || text.contains(".pollHatafuri()") } }
            .map { it.name }
            .toSet()
        assertEquals(setOf("HatafuriForegroundPoller.kt", "SentinelApplication.kt"), users)
        val application = source("app/src/main/java/com/samourai/sentinel/SentinelApplication.kt")
        val registration = application.substringAfter("private fun registerProcessObservers()")
            .substringBefore("private fun registerIdleLock")
        assertTrue(registration.contains("ProcessLifecycleOwner.get().lifecycle"))
        assertTrue(registration.contains("HatafuriForegroundPoller("))
        val poller = source("app/src/main/java/com/samourai/sentinel/data/hatafuri/HatafuriForegroundPoller.kt")
        for (forbidden in listOf("WorkManager", "AlarmManager", "WakeLock", "JobScheduler")) {
            assertFalse(forbidden, poller.contains(forbidden))
        }
    }

    private fun source(relative: String): String =
        sequenceOf(File(relative), File(relative.removePrefix("app/")))
            .first { it.isFile }.readText()
}
