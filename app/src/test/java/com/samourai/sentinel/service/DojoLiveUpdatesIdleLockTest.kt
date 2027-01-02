package com.samourai.sentinel.service

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.SentinelApplication
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #917: the application's live-update refresh respects the idle lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoLiveUpdatesIdleLockTest {

    @After
    fun tearDown() {
        AccessFactory.resetProcessStateForTest()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `the application defers live-update refreshes while idle locked`() = runBlocking {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val session = AccessFactory.getInstance(null).payloadSession
        session.resetState()

        val app = SentinelApplication()
        val baseContext = ApplicationProvider.getApplicationContext<Application>()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            .apply { isAccessible = true }
            .invoke(app, baseContext)
        SentinelApplication::class.java.getDeclaredMethod("initializeDI")
            .apply { isAccessible = true }
            .invoke(app)

        val refreshed = mutableListOf<String>()
        val repo = CollectionRepository()
        @Suppress("UNCHECKED_CAST")
        val stored = CollectionRepository::class.java.getDeclaredField("pubKeyCollections")
            .apply { isAccessible = true }
            .get(repo) as ArrayList<PubKeyCollection>
        stored.add(PubKeyCollection(collectionLabel = "Watched", id = "watched"))
        val coordinator = InboundCollectionRefreshCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined),
            awaitReady = { true },
            refresh = { id ->
                refreshed.add(id)
                CollectionTxSyncResult.Fetched(1)
            },
        )
        loadKoinModules(
            module {
                single(override = true) { repo }
                single(override = true) { coordinator }
            },
        )

        val controller = GlobalContext.get().get<DojoLiveUpdatesController>()
        try {
            @Suppress("UNCHECKED_CAST")
            val refreshWatched = DojoLiveUpdatesController::class.java.getDeclaredField("refreshWatched")
                .apply { isAccessible = true }
                .get(controller) as suspend () -> Boolean

            session.lock {}
            refreshWatched()
            assertEquals(emptyList<String>(), refreshed)
            assertTrue(coordinator.states.value.isEmpty())
            assertTrue(session.consumeRefreshPending())

            session.resume()
            refreshWatched()
            assertEquals(listOf("watched"), refreshed)
            assertFalse(session.consumeRefreshPending())
        } finally {
            controller.stop()
        }
    }
}
