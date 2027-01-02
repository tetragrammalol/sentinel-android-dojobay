package com.samourai.sentinel.ui.collectionDetails.receive

import android.app.Application
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.collectionDetails.CollectionDetailsActivity
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * #872: fragment-level checks of the Receive note. The note keeps its
 * space while hidden, live payment checks wait 1,500 ms, and a pending
 * reveal does not fire while the page is paused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiveNoteFragmentTimingTest {
    private val activities = LiveActivities()
    private lateinit var repository: CollectionRepository
    private lateinit var db: SentinelRoomDb
    private val direct = Executor { it.run() }

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        val prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        repository = CollectionRepository()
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
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { false },
                            refresh = { CollectionTxSyncResult.Indeterminate() },
                        )
                    }
                },
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    private fun launchReceive(): Pair<CollectionDetailsActivity, ReceiveFragment> {
        val collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(
                    pubKey = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs",
                    label = "Savings",
                    type = AddressTypes.BIP84,
                ),
            ),
        )
        repository.addNew(collection)
        val intent = Intent().putExtra("collection", collection.id)
        val a = activities.track(Robolectric.buildActivity(CollectionDetailsActivity::class.java, intent)).setup().get()
        a.findViewById<BottomNavigationView>(R.id.bottomNav)?.selectedItemId = R.id.bottom_nav_receive
        ShadowLooper.idleMainLooper()
        val receive = a.supportFragmentManager.findFragmentByTag("f0") as ReceiveFragment
        return a to receive
    }

    private fun applyNote(fragment: ReceiveFragment, note: ReceiveNote) {
        val m = ReceiveFragment::class.java.getDeclaredMethod("applyNote", ReceiveNote::class.java)
        m.isAccessible = true
        m.invoke(fragment, note)
    }

    private fun noteView(f: ReceiveFragment) = f.requireView().findViewById<TextView>(R.id.receiveFreshnessNote)

    @Test
    fun `the hidden note keeps its space and stays out of accessibility`() {
        val (_, f) = launchReceive()
        val note = noteView(f)
        assertEquals(View.INVISIBLE, note.visibility)
        assertEquals(2, note.minLines)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, note.importantForAccessibility)
        val button = f.requireView().findViewById<View>(R.id.advance_button)
        f.requireView().measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        f.requireView().layout(0, 0, 1080, 1920)
        val before = button.top
        val reserved = note.height
        assertTrue("the hidden note reserves space", reserved > 0)
        note.visibility = View.VISIBLE
        note.text = RECEIVE_PAYMENT_CHECKING
        f.requireView().measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        f.requireView().layout(0, 0, 1080, 1920)
        assertEquals("showing the note does not move the Advanced button", before, button.top)
    }

    @Test
    fun `a live payment check shows its note only after 1500 ms`() {
        val (_, f) = launchReceive()
        val note = noteView(f)
        applyNote(f, ReceiveNote.None)
        applyNote(f, ReceiveNote.Waiting(FreshnessState.SYNCING, 0L, paymentChecking = true))
        ShadowLooper.idleMainLooper(1_499, TimeUnit.MILLISECONDS)
        assertEquals(View.INVISIBLE, note.visibility)
        ShadowLooper.idleMainLooper(2, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, note.visibility)
        assertEquals(RECEIVE_PAYMENT_CHECKING, note.text.toString())
    }

    @Test
    fun `a routine check still shows its note after 300 ms`() {
        val (_, f) = launchReceive()
        val note = noteView(f)
        applyNote(f, ReceiveNote.None)
        applyNote(f, ReceiveNote.Waiting(FreshnessState.SYNCING, 0L, paymentChecking = false))
        ShadowLooper.idleMainLooper(299, TimeUnit.MILLISECONDS)
        assertEquals(View.INVISIBLE, note.visibility)
        ShadowLooper.idleMainLooper(2, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, note.visibility)
    }

    @Test
    fun `pausing cancels a pending reveal and resuming keeps the original deadline`() {
        val (a, f) = launchReceive()
        val note = noteView(f)
        applyNote(f, ReceiveNote.None)
        applyNote(f, ReceiveNote.Waiting(FreshnessState.SYNCING, 0L, paymentChecking = true))
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        f.onPause()
        ShadowLooper.idleMainLooper(3_000, TimeUnit.MILLISECONDS)
        assertEquals("no reveal while paused", View.INVISIBLE, note.visibility)
        f.onResume()
        assertEquals("deadline already passed, so the note is reconciled at once", View.VISIBLE, note.visibility)
    }
}
