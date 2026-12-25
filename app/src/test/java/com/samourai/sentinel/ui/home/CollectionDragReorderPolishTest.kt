package com.samourai.sentinel.ui.home

import android.app.Application
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.google.android.material.snackbar.Snackbar
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * Home collection drag polish: the dragged row lifts as one card, a
 * light tick marks each slot crossing, and the "Collection moved" hint
 * shows only when the drop leaves a different order than the pickup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionDragReorderPolishTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var repository: CollectionRepository
    private lateinit var db: SentinelRoomDb

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        AccessFactory.resetProcessStateForTest()
        AccessFactory::class.java.getDeclaredField("sessionAdmitted").apply {
            isAccessible = true
            setBoolean(null, true)
        }
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.hideAsTasks = false
        prefs.enableTor = false
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        prefs.lastSynced = System.currentTimeMillis()
        val direct = Executor { it.run() }
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        repository = CollectionRepository()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { repository }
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
            AccessFactory.resetProcessStateForTest()
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    private class Home(
        val activity: HomeActivity,
        val list: RecyclerView,
        val callback: ItemTouchHelper.Callback,
    )

    private fun launchHome(): Home {
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        val activity = controller.create().start().resume().visible().get()
        shadowOf(Looper.getMainLooper()).idle()
        // Home reads the stored payload on start, so seed collections after that.
        repeat(3) { i -> repository.addNew(PubKeyCollection(collectionLabel = "Collection " + i)) }
        val adapter = HomeActivity::class.java.getDeclaredField("collectionsAdapter")
            .apply { isAccessible = true }
            .get(activity) as com.samourai.sentinel.ui.adapters.CollectionsAdapter
        adapter.update(repository.collectionsSnapshot())
        val list = activity.findViewById<RecyclerView>(R.id.collectionRecyclerView)
        layout(list)
        val helper = (0 until list.itemDecorationCount)
            .map { list.getItemDecorationAt(it) }
            .filterIsInstance<ItemTouchHelper>()
            .single()
        val field = ItemTouchHelper::class.java.getDeclaredField("mCallback").apply { isAccessible = true }
        return Home(activity, list, field.get(helper) as ItemTouchHelper.Callback)
    }

    private fun layout(list: RecyclerView) {
        // AsyncListDiffer delivers its result from a background thread.
        val deadline = System.currentTimeMillis() + 5000
        while ((list.adapter?.itemCount ?: 0) < 3 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        list.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        list.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun holder(home: Home, position: Int): RecyclerView.ViewHolder {
        layout(home.list)
        val h = home.list.findViewHolderForAdapterPosition(position)
        assertNotNull("no holder at " + position + ", children=" + home.list.childCount, h)
        return h!!
    }

    private fun order(): List<String> = repository.collectionsSnapshot().map { it.collectionLabel }

    private fun movedHint(home: Home): Snackbar? =
        home.activity.window.decorView.getTag(R.id.floating_snackbar) as? Snackbar

    private fun hintText(home: Home): String? {
        val bar = movedHint(home) ?: return null
        return bar.view.findViewById<android.widget.TextView>(R.id.mainText)?.text?.toString()
    }

    private fun pickUp(home: Home, position: Int): RecyclerView.ViewHolder {
        val h = holder(home, position)
        home.callback.onSelectedChanged(h, ItemTouchHelper.ACTION_STATE_DRAG)
        return h
    }

    private fun release(home: Home, dragged: RecyclerView.ViewHolder) {
        home.callback.onSelectedChanged(null, ItemTouchHelper.ACTION_STATE_IDLE)
        home.callback.clearView(home.list, dragged)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun move(home: Home, from: Int, to: Int) {
        val a = holder(home, from)
        val b = holder(home, to)
        assertTrue(home.callback.onMove(home.list, a, b))
        layout(home.list)
    }

    @Test
    fun pickupLiftsTheRowAsACardAndDropRestoresIt() {
        val home = launchHome()
        val h = holder(home, 0)
        val normalBackground = h.itemView.background
        home.callback.onSelectedChanged(h, ItemTouchHelper.ACTION_STATE_DRAG)
        assertNotSame(normalBackground, h.itemView.background)
        assertNotNull(h.itemView.getTag(R.id.collection_row_drag_background))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        assertTrue("scaleX " + h.itemView.scaleX, h.itemView.scaleX > 1f)
        assertTrue("translationZ " + h.itemView.translationZ, h.itemView.translationZ > 0f)

        home.callback.onSelectedChanged(null, ItemTouchHelper.ACTION_STATE_IDLE)
        home.callback.clearView(home.list, h)
        assertEquals(1f, h.itemView.scaleX, 0f)
        assertEquals(1f, h.itemView.scaleY, 0f)
        assertEquals(0f, h.itemView.translationZ, 0f)
        assertEquals(0f, h.itemView.elevation, 0f)
        assertNull(h.itemView.getTag(R.id.collection_row_drag_background))
        assertEquals(normalBackground?.javaClass, h.itemView.background?.javaClass)
    }

    @Test
    fun nudgeWithoutCrossingASlotShowsNoHint() {
        val home = launchHome()
        val before = order()
        val h = pickUp(home, 0)
        release(home, h)
        assertEquals(before, order())
        assertNull(movedHint(home))
    }

    @Test
    fun roundTripBackToTheStartingSlotShowsNoHint() {
        val home = launchHome()
        val before = order()
        val h = pickUp(home, 0)
        move(home, 0, 1)
        assertFalse(before == order())
        move(home, 1, 0)
        release(home, h)
        assertEquals(before, order())
        assertNull(movedHint(home))
    }

    @Test
    fun realReorderShowsTheHint() {
        val home = launchHome()
        val before = order()
        val h = pickUp(home, 0)
        move(home, 0, 1)
        release(home, h)
        assertFalse(before == order())
        assertEquals(home.activity.getString(R.string.collection_moved_hint), hintText(home))
    }

    @Test
    fun moveWithoutObservedPickupStillConfirmsARealReorder() {
        val home = launchHome()
        val h = holder(home, 0)
        move(home, 0, 1)
        release(home, h)
        assertEquals(home.activity.getString(R.string.collection_moved_hint), hintText(home))
    }

    @Test
    fun slotCrossingRequestsATickHaptic() {
        val home = launchHome()
        pickUp(home, 0)
        move(home, 0, 1)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, shadowOf(home.list).lastHapticFeedbackPerformed())
    }
}
