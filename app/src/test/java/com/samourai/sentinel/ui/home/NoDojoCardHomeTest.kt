package com.samourai.sentinel.ui.home

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoConfigureBottomSheet
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executor

/**
 * #223: Home shows a quiet "No Dojo connected" card with "Connect a Dojo"
 * while no Dojo is paired after setup has started. It stays hidden while
 * the first-run choice or the Dojo setup sheet is up, and goes away once
 * a Dojo is paired.
 *
 * With DOJO_223_SHOTS_DIR set, Home with the card is saved as a PNG.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoDojoCardHomeTest {

    private val activities = LiveActivities()
    private var allowBanner = false
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var savedAdmitted = false
    private var homeController: ActivityController<HomeActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        AccessFactory.resetProcessStateForTest()
        setAdmitted(true)
        access.updatePin()
        com.samourai.sentinel.core.SyncStateBus.syncState.value = com.samourai.sentinel.core.SyncState.Idle
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.hideAsTasks = false
        prefs.enableTor = false
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = null
        prefs.apiEndPointTor = null
        val direct = Executor { it.run() }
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
                    single { access }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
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
                    single { ExchangeRateRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            com.samourai.sentinel.core.SyncStateBus.syncState.value = com.samourai.sentinel.core.SyncState.Idle
            AccessFactory.resetProcessStateForTest()
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
            setAdmitted(savedAdmitted)
        }
    }

    private fun setAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }

    private fun settle() {
        val shadow = shadowOf(Looper.getMainLooper())
        repeat(5) { shadow.idle() }
        shadow.idleFor(java.time.Duration.ofSeconds(1))
    }

    private fun launchHome(): HomeActivity {
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        homeController = controller
        controller.setup()
        settle()
        return controller.get()
    }

    private fun card(home: HomeActivity): View = home.findViewById(R.id.noDojoCard)

    private fun shot(home: HomeActivity, name: String) {
        settle()
        if (!allowBanner) {
            assertEquals(
                "unpaired Home screenshot has no unexpected sync error",
                View.GONE,
                home.findViewById<View>(R.id.syncStatusBanner).visibility,
            )
        }
        val dir = System.getenv("DOJO_223_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val decor = home.window.decorView
        if (decor.width <= 0 || decor.height <= 0) return
        val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `the card stays hidden while the Dojo setup sheet is up, and shows once it is dismissed`() {
        val home = launchHome()
        val sheet = home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet")
        assertNotNull("setup opens the Dojo sheet while no Dojo is paired", sheet)
        assertEquals(View.GONE, card(home).visibility)

        (sheet as DojoConfigureBottomSheet).dismiss()
        settle()
        assertEquals(View.VISIBLE, card(home).visibility)
        assertEquals(
            "No Dojo connected",
            home.findViewById<android.widget.TextView>(R.id.noDojoCardText).text.toString(),
        )
        shot(home, "v3-04-home-no-dojo-card")
    }

    @Test
    fun `Connect a Dojo reopens the setup sheet and hides the card`() {
        val home = launchHome()
        (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
        settle()
        assertEquals(View.VISIBLE, card(home).visibility)
        home.findViewById<View>(R.id.noDojoCardConnect).performClick()
        settle()
        val sheet = home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet")
        assertTrue(sheet is DojoConfigureBottomSheet && sheet.dialog?.isShowing == true)
        assertEquals(View.GONE, card(home).visibility)
    }

    @Test
    fun `the card is hidden once a Dojo is paired`() {
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        val home = launchHome()
        assertEquals(View.GONE, card(home).visibility)
    }

    @Test
    fun `the card does not show over the first-run choice`() {
        prefs.firstRun = true
        val home = launchHome()
        val choice = home.supportFragmentManager.fragments.filterIsInstance<ConfirmBottomSheet>()
        // Sideloaded builds show the restore-vs-new choice on first run.
        if (choice.isNotEmpty()) {
            assertEquals(View.GONE, card(home).visibility)
        }
        assertEquals(View.GONE, card(home).visibility)
    }
    private fun bounds(view: View): android.graphics.Rect {
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        return android.graphics.Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    // A write reports completion before the repository posts its update.
    // Wait for the whole background job and deliver its update to Home.
    private fun awaitCollectionWrites() {
        val looper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        fun idle() = com.samourai.sentinel.util.dataBaseJob.children.all { it.isCompleted }
        while (true) {
            looper.idle()
            if (idle()) {
                looper.idle()
                if (idle()) return
            }
            assertTrue("background collection writes did not finish", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    private fun publish(home: HomeActivity, count: Int) {
        val repository = GlobalContext.get().get<CollectionRepository>()
        awaitCollectionWrites()
        val current = repository.collectionsSnapshot()
        if (count == 0) {
            // Make the stored list empty too, so a later repository update
            // cannot bring the previous collections back.
            if (current.isNotEmpty()) repository.reset()
        } else if (current.isEmpty()) {
            listOf("Savings", "Everyday", "Travel", "Gifts", "Family", "Archive", "Books", "Music")
                .take(count).forEach {
                    repository.addNew(com.samourai.sentinel.data.PubKeyCollection(collectionLabel = it))
                }
        }
        awaitCollectionWrites()
        val items = repository.collectionsSnapshot()
        assertEquals(count, items.size)
        repository.collectionsLiveData.value = items
        val list = home.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.collectionRecyclerView)
        val deadline = System.currentTimeMillis() + 5000
        do {
            settle()
            if (list.adapter?.itemCount == items.size && (items.isEmpty() || list.childCount > 0)) break
            Thread.sleep(10)
        } while (System.currentTimeMillis() < deadline)
        assertEquals("Home list did not show the published collections", items.size, list.adapter?.itemCount)
        awaitCollectionWrites()
        list.itemAnimator = null
        settle()
        list.layoutManager?.scrollToPosition(0)
        settle()
    }

    private fun checkHomeLayout(large: Boolean) {
        if (large) org.robolectric.RuntimeEnvironment.setFontScale(2.0f)
        try {
            val home = launchHome()
            assertEquals(if (large) 2.0f else 1.0f, home.resources.configuration.fontScale, 0.01f)
            (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
            settle()
            val suffix = if (large) "-large-font" else ""
            val density = home.resources.displayMetrics.density
            val c = card(home)
            val content = home.findViewById<View>(R.id.homeContent)
            val welcome = home.findViewById<View>(R.id.welcomeMessage)
            val refresh = home.findViewById<View>(R.id.swipeRefreshCollection)
            val list = home.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.collectionRecyclerView)
            val label = home.findViewById<android.widget.TextView>(R.id.noDojoCardText)
            val action = home.findViewById<android.widget.TextView>(R.id.noDojoCardConnect)

            fun checkCard(insetDp: Int) {
                assertEquals(View.VISIBLE, c.visibility)
                val cb = bounds(c)
                val root = bounds(content)
                val expected = (if (insetDp == 35) 35 * density else 24 * density)
                assertEquals("card start", expected, (cb.left - root.left).toFloat(), 1.0f)
                assertEquals("card end", expected, (root.right - cb.right).toFloat(), 1.0f)
                assertTrue(c.background is android.graphics.drawable.GradientDrawable)
                assertEquals(0, welcome.paddingTop)
                assertEquals(0, refresh.paddingTop)
                assertTrue("card above welcome", cb.bottom <= bounds(welcome).top)
                assertTrue("card above list", cb.bottom <= bounds(refresh).top)
                for (text in listOf(label, action)) {
                    assertTrue("content inside card: " + cb + " " + bounds(text), cb.contains(bounds(text)))
                    val layout = text.layout
                    assertNotNull(layout)
                    for (line in 0 until layout.lineCount) {
                        assertEquals(0, layout.getEllipsisCount(line))
                    }
                }
                assertFalseCompat(bounds(label), bounds(action))
                if ((c as android.widget.LinearLayout).orientation == android.widget.LinearLayout.VERTICAL) {
                    assertEquals("stacked text starts together", textStart(label), textStart(action), 1.0f)
                }
            }

            publish(home, 0)
            assertEquals(View.VISIBLE, welcome.visibility)
            checkCard(35)
            assertEquals(bounds(welcome).left, bounds(c).left)
            assertEquals(bounds(welcome).right, bounds(c).right)
            shot(home, if (large) "v3-06-home-empty-large-font" else "v3-04-home-no-dojo-card")

            publish(home, 8)
            assertEquals(View.GONE, welcome.visibility)
            assertTrue(list.childCount > 0)
            checkCard(24)
            val first = list.findViewHolderForAdapterPosition(0)!!.itemView
            val icon = first.findViewById<View>(R.id.rvItemCollectionIcon)
            assertEquals(bounds(icon).left, bounds(c).left)
            assertTrue(bounds(c).bottom <= bounds(first).top)
            shot(home, if (large) "v3-07-home-collections-large-font" else "v3-05-home-collections")

            // The list still scrolls with the app bar, and rows stay below the card.
            val originTop = bounds(content).top
            val consumed = IntArray(2)
            androidx.core.view.ViewCompat.startNestedScroll(list, androidx.core.view.ViewCompat.SCROLL_AXIS_VERTICAL)
            androidx.core.view.ViewCompat.dispatchNestedPreScroll(list, 0, (80 * density).toInt(), consumed, null)
            list.scrollBy(0, (120 * density).toInt())
            androidx.core.view.ViewCompat.stopNestedScroll(list)
            settle()
            assertTrue("app bar collapses while scrolling", bounds(content).top < originTop)
            assertTrue(bounds(c).bottom <= bounds(list).top)

            androidx.core.view.ViewCompat.startNestedScroll(list, androidx.core.view.ViewCompat.SCROLL_AXIS_VERTICAL)
            list.scrollToPosition(0)
            val down = IntArray(2)
            androidx.core.view.ViewCompat.dispatchNestedScroll(list, 0, 0, 0, -(400 * density).toInt(), down)
            androidx.core.view.ViewCompat.stopNestedScroll(list)
            settle()

            publish(home, 0)
            assertEquals(View.VISIBLE, welcome.visibility)
            checkCard(35)

            home.findViewById<View>(R.id.noDojoCardConnect).performClick()
            settle()
            assertEquals(View.GONE, c.visibility)
            assertEquals(
                home.resources.getDimensionPixelSize(R.dimen.spacing_xlarge),
                (welcome.layoutParams as android.view.ViewGroup.MarginLayoutParams).topMargin,
            )
            assertEquals("hidden card leaves no gap", bounds(content).top +
                home.resources.getDimensionPixelSize(R.dimen.spacing_xlarge), bounds(welcome).top)
        } finally {
            if (large) org.robolectric.RuntimeEnvironment.setFontScale(1.0f)
        }
    }


    private fun textStart(view: android.widget.TextView): Float {
        val layout = view.layout
        assertNotNull(layout)
        return view.left + view.totalPaddingLeft + layout.getPrimaryHorizontal(0)
    }

    @Test
    fun `the stacked card aligns its text on the first layout pass`() = checkFirstStackedLayout(false)

    @Test
    fun `the stacked card aligns its text on the first layout pass in RTL`() = checkFirstStackedLayout(true)

    private fun checkFirstStackedLayout(rtl: Boolean) {
        org.robolectric.RuntimeEnvironment.setFontScale(2.0f)
        try {
            val home = launchHome()
            val root = android.view.LayoutInflater.from(home).inflate(R.layout.activity_home, null)
            val fresh = root.findViewById<NoDojoCardLayout>(R.id.noDojoCard)
            fresh.visibility = View.VISIBLE
            if (rtl) fresh.layoutDirection = View.LAYOUT_DIRECTION_RTL
            val density = home.resources.displayMetrics.density
            val label = fresh.findViewById<android.widget.TextView>(R.id.noDojoCardText)
            val action = fresh.findViewById<android.widget.TextView>(R.id.noDojoCardConnect)

            fun layOut(widthDp: Int) {
                fresh.measure(
                    View.MeasureSpec.makeMeasureSpec((widthDp * density).toInt(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                fresh.layout(0, 0, fresh.measuredWidth, fresh.measuredHeight)
            }

            layOut(290)
            assertEquals(android.widget.LinearLayout.VERTICAL, fresh.orientation)
            assertEquals("first stacked layout", textStart(label), textStart(action), 1.0f)

            // Switching back and forth must also align in a single pass.
            layOut(900)
            assertEquals(android.widget.LinearLayout.HORIZONTAL, fresh.orientation)
            val params = action.layoutParams as android.view.ViewGroup.MarginLayoutParams
            assertEquals(0, params.leftMargin)
            assertEquals(0, params.rightMargin)
            layOut(290)
            assertEquals(android.widget.LinearLayout.VERTICAL, fresh.orientation)
            assertEquals("stacked again", textStart(label), textStart(action), 1.0f)
        } finally {
            org.robolectric.RuntimeEnvironment.setFontScale(1.0f)
        }
    }

    @Test
    fun `the end of the welcome text can scroll clear of the New button at a large font size`() {
        org.robolectric.RuntimeEnvironment.setFontScale(2.0f)
        try {
            val home = launchHome()
            (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
            publish(home, 0)
            val welcome = home.findViewById<androidx.core.widget.NestedScrollView>(R.id.welcomeMessage)
            val text = welcome.getChildAt(0) as android.widget.TextView
            val fab = home.findViewById<View>(R.id.fab)

            fun checkEnd(name: String?) {
                welcome.scrollTo(0, text.height)
                settle()
                val lastLineBottom = bounds(text).top + text.totalPaddingTop +
                    text.layout.getLineBottom(text.layout.lineCount - 1)
                assertTrue(
                    "end of welcome text " + lastLineBottom + " is above New " + bounds(fab),
                    lastLineBottom <= bounds(fab).top,
                )
                assertTrue("end of welcome text is visible", lastLineBottom <= bounds(welcome).bottom)
                if (name != null) {
                    allowBanner = home.findViewById<View>(R.id.syncStatusBanner).visibility == View.VISIBLE &&
                        name.endsWith("-banner")
                    try {
                        shot(home, name)
                    } finally {
                        allowBanner = false
                    }
                }
            }

            checkEnd("v3-08-home-empty-large-font-scrolled")

            // Pulling to refresh while no Dojo is paired shows a real banner,
            // which moves the New button up over the welcome text.
            welcome.scrollTo(0, 0)
            com.samourai.sentinel.core.SyncStateBus.syncState.value =
                com.samourai.sentinel.core.SyncState.Failed("No server configured.", retryable = false)
            settle()
            checkEnd("v3-09-home-empty-large-font-scrolled-banner")
        } finally {
            org.robolectric.RuntimeEnvironment.setFontScale(1.0f)
        }
    }

    @Test
    fun `a collection without keys does not report a Dojo error while no Dojo is paired`() {
        val home = launchHome()
        (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
        publish(home, 8)
        val repository = GlobalContext.get().get<CollectionRepository>()
        val transactions = GlobalContext.get().get<TransactionsRepository>()
        val result = kotlinx.coroutines.runBlocking {
            transactions.fetchFromServer(repository.collectionsSnapshot().first().id)
        }
        assertEquals(com.samourai.sentinel.data.repository.CollectionTxSyncResult.ProvenEmpty, result)
        settle()
        val state = com.samourai.sentinel.core.SyncStateBus.syncState.value
        assertTrue("unexpected sync state: " + state, state !is com.samourai.sentinel.core.SyncState.Failed)
        assertEquals(View.GONE, home.findViewById<View>(R.id.syncStatusBanner).visibility)
    }

    @Test
    fun `a repository update after clearing collections keeps the welcome text visible`() {
        val home = launchHome()
        (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
        settle()
        publish(home, 8)
        val welcome = home.findViewById<View>(R.id.welcomeMessage)
        val list = home.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.collectionRecyclerView)
        assertEquals(View.GONE, welcome.visibility)

        publish(home, 0)
        val repository = GlobalContext.get().get<CollectionRepository>()
        repository.sync()
        awaitCollectionWrites()
        settle()

        assertEquals(0, repository.collectionsSnapshot().size)
        assertEquals(0, list.adapter?.itemCount)
        assertEquals(View.VISIBLE, welcome.visibility)
    }

    private fun assertFalseCompat(a: android.graphics.Rect, b: android.graphics.Rect) {
        assertTrue("label and action overlap: $a $b", !android.graphics.Rect.intersects(a, b))
    }

    @Test
    fun `the card lines up with the welcome text and the collection list`() = checkHomeLayout(false)

    @Test
    fun `the card lines up with Home content at a large font size`() = checkHomeLayout(true)
}
