package com.samourai.sentinel.ui.collectionDetails.receive

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #868: the Receive screen shows an address from its first frame and
 * keeps a verified address on screen through routine re-checks and
 * payment checks, instead of blanking it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiveAlwaysVisibleOfferTest {

    private val xpub =
        "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
    private val otherXpub =
        "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"

    private lateinit var db: SentinelRoomDb
    private val refreshGate = CompletableDeferred<Unit>()
    @Volatile
    private var holdRefresh = false
    private var viewModels = ViewModelStore()
    private var viewModelCount = 0

    private fun receiveViewModel(): ReceiveViewModel =
        ViewModelProvider(
            viewModels,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ReceiveViewModel() as T
            },
        )["receive-${viewModelCount++}", ReceiveViewModel::class.java]

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { CollectionRepository() }
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { true },
                            refresh = {
                                if (holdRefresh) refreshGate.await()
                                CollectionTxSyncResult.Fetched(1)
                            },
                        )
                    }
                },
            )
        }
        PubSyncHealth.clearAll()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun pub(key: String = xpub) =
        PubKeyModel(pubKey = key, label = "Desktop key", type = AddressTypes.BIP84, account_index = 0)

    private fun collection(key: String = xpub) =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(pub(key)))

    private fun selection(key: String = xpub) = ReceiveOfferSelection("desktop", key)

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun coordinator(): InboundCollectionRefreshCoordinator =
        org.koin.java.KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)

    @Test
    fun `opening on unconfirmed keys carries a local preview address from the first emission`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        // The local derivation runs off the main thread, once per request.
        waitUntil { vm.offer.value?.preview != null }
        val first = vm.offer.value
        assertTrue(first?.resolution is ReceiveOfferResolution.Waiting)
        val preview = first?.preview
        assertNotNull("the first emission carries an address to show", preview)
        assertTrue(preview!!.address.startsWith("bc1"))
        assertEquals(0, preview.index)
        val state = receiveScreenState(first, selection(), null, null)
        assertEquals(preview, state.offer)
        assertTrue("a locally checked address is copyable with an advisory", state.actionable)
    }

    @Test
    fun `a routine re-check after a verified offer keeps that offer as retained`() {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val ready = vm.offer.value?.resolution as? ReceiveOfferResolution.Ready
        assertNotNull("the confirmed keys resolve a verified offer", ready)
        val verified = ready!!.offer
        val painted = receiveScreenState(vm.offer.value, selection(), null, null)
        assertTrue(painted.actionable)

        // Asking again for the same selection, as a recreated view does,
        // starts with a waiting emission that keeps the verified offer.
        vm.requestOffer(collection(), pub())
        val recheck = vm.offer.value
        assertTrue(recheck?.resolution is ReceiveOfferResolution.Waiting)
        assertEquals(verified, recheck?.retained)
        val state = receiveScreenState(recheck, selection(), painted, selection())
        assertEquals("the verified address stays on screen during the re-check", verified, state.offer)
        assertTrue(state.actionable)
    }

    @Test
    fun `a payment round keeps the verified offer on screen but not copyable`() {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val verified = (vm.offer.value?.resolution as ReceiveOfferResolution.Ready).offer
        val painted = receiveScreenState(vm.offer.value, selection(), null, null)
        shadowOf(Looper.getMainLooper()).idle()

        holdRefresh = true
        coordinator().request(listOf("desktop"))
        shadowOf(Looper.getMainLooper()).idle()
        val checking = vm.offer.value
        assertTrue("a payment round labels the check", checking?.paymentChecking == true)
        assertEquals("a payment check forgets the verified offer", null, checking?.retained)
        // The pre-payment state is never resolved while the refresh is held.
        Thread.sleep(150)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.offer.value?.paymentChecking == true)
        assertTrue(vm.offer.value?.resolution is ReceiveOfferResolution.Waiting)
        val state = receiveScreenState(checking, selection(), painted, selection())
        assertEquals("the address stays visible during the payment check", verified, state.offer)
        assertFalse("copy and share close while the payment is checked", state.actionable)

        holdRefresh = false
        refreshGate.complete(Unit)
    }

    @Test
    fun `switching to another key never carries the previous key preview`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.preview != null }
        val firstPreview = vm.offer.value?.preview
        assertNotNull(firstPreview)
        vm.requestOffer(collection(otherXpub), pub(otherXpub))
        waitUntil { vm.offer.value?.preview != null }
        val switched = vm.offer.value
        assertEquals(selection(otherXpub), switched?.selection)
        assertEquals(null, switched?.retained)
        val otherPreview = switched?.preview
        assertNotNull(otherPreview)
        assertTrue(otherPreview!!.address != firstPreview!!.address)
        // The fragment clears its painted state on a selection change.
        val state = receiveScreenState(switched, selection(otherXpub), null, selection(otherXpub))
        assertEquals(otherPreview, state.offer)
        // A late result for the old key cannot repaint the new selection.
        val late = receiveScreenState(
            switched?.copy(selection = selection(), preview = firstPreview),
            selection(otherXpub),
            state,
            selection(otherXpub),
        )
        assertEquals(otherPreview, late.offer)
    }
}
