package com.samourai.sentinel.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Config

/**
 * #908: a sync round that finds a collection at an index must not write
 * a later update to whatever collection has moved into that index. The
 * repository resolves the update by id under its lock, so a drag or
 * delete during the round cannot lose a different collection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CollectionRepositoryUpdateByIdTest {

    private lateinit var db: SentinelRoomDb
    private var startedKoin = false

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SentinelRoomDb::class.java
        ).allowMainThreadQueries().build()
        if (GlobalContext.getOrNull() == null) {
            startKoin {
                androidContext(ApplicationProvider.getApplicationContext())
                modules(
                    module {
                        single { PrefsUtil(ApplicationProvider.getApplicationContext()) }
                        single { SentinelCollectionStore() }
                        single<TxDao> { db.txDao() }
                        single<UtxoDao> { db.utxoDao() }
                        single { CollectionRepository() }
                    }
                )
            }
            startedKoin = true
        }
    }

    @After
    fun tearDown() {
        db.close()
        if (startedKoin) stopKoin()
    }

    private fun repository(): CollectionRepository =
        org.koin.java.KoinJavaComponent.inject(CollectionRepository::class.java).value
            as CollectionRepository

    private fun collection(label: String): PubKeyCollection = PubKeyCollection(
        collectionLabel = label,
        pubs = arrayListOf(
            PubKeyModel(
                pubKey = "tpub-$label",
                label = "$label key",
                type = AddressTypes.BIP84
            )
        )
    )

    private fun payloadFile() =
        (org.koin.java.KoinJavaComponent.inject(SentinelCollectionStore::class.java).value
            as SentinelCollectionStore).getCollectionStore().file

    private fun decodedLabels(): List<String> {
        val file = payloadFile()
        if (!file.exists()) return emptyList()
        val parsed = fromJSON<ArrayList<PubKeyCollection>>(
            file.readText(),
            object : com.google.gson.reflect.TypeToken<ArrayList<PubKeyCollection?>>() {}.type
        ) ?: return emptyList()
        return parsed.map { it.collectionLabel }
    }

    private suspend fun waitForOrder(vararg labels: String) {
        withTimeout(10_000) {
            while (decodedLabels() != labels.toList()) delay(25)
        }
    }

    private fun labels(repository: CollectionRepository): List<String> =
        repository.collectionsSnapshot().map { it.collectionLabel }

    @Test
    fun `an update after a drag lands on the same id, not the old index`() = runBlocking {
        val repository = repository()
        repository.reset()
        repository.addNew(collection("A"))
        repository.addNew(collection("B"))
        repository.addNew(collection("C"))
        waitForOrder("A", "B", "C")

        // The sync round looked the collection up before the drag.
        val a = repository.collectionsSnapshot().first { it.collectionLabel == "A" }
        assertEquals(0, repository.collectionsSnapshot().indexOfFirst { it.id == a.id })

        // The user drags A to the end while the round still holds index 0.
        repository.move(0, 2)
        assertEquals("B", repository.collectionsSnapshot()[0].collectionLabel)
        repository.updateById(a.copy(collectionLabel = "A-updated"))

        assertEquals(listOf("B", "C", "A-updated"), labels(repository))
        assertEquals(3, repository.collectionsSnapshot().map { it.id }.distinct().size)
        waitForOrder("B", "C", "A-updated")
    }

    @Test
    fun `a delete before the update drops the stale update`() = runBlocking {
        val repository = repository()
        repository.reset()
        repository.addNew(collection("A"))
        repository.addNew(collection("B"))
        waitForOrder("A", "B")

        val a = repository.collectionsSnapshot().first { it.collectionLabel == "A" }
        repository.delete(0)
        val written = repository.updateById(a.copy(collectionLabel = "A-updated"))

        assertNull("a deleted collection cannot be updated back in", written)
        assertEquals(listOf("B"), labels(repository))
        waitForOrder("B")
        assertEquals(listOf("B"), decodedLabels())
    }

    @Test
    fun `a legacy id-less collection still updates through the equality fallback`() = runBlocking {
        val repository = repository()
        repository.reset()
        val legacy = collection("Legacy")
        repository.addNew(legacy)
        waitForOrder("Legacy")
        // A payload written before ids existed loads with an empty id.
        legacy.id = ""
        assertTrue(repository.sync().await())
        waitForOrder("Legacy")

        legacy.collectionLabel = "Legacy-synced"
        legacy.lastRefreshed = 42L
        val written = repository.updateById(legacy)

        assertTrue("an id-less collection must still be updatable", written != null)
        assertTrue(written!!.await())
        assertEquals(listOf("Legacy-synced"), labels(repository))
        waitForOrder("Legacy-synced")
    }

    @Test
    fun `several legacy id-less collections survive a read and a write`() = runBlocking {
        val store = (org.koin.java.KoinJavaComponent.inject(SentinelCollectionStore::class.java).value
            as SentinelCollectionStore).getCollectionStore()
        val legacy = arrayListOf(collection("First"), collection("Second"))
        legacy.forEach { it.id = "" }
        store.write(legacy)

        val repository = repository()
        repository.read()
        assertEquals(listOf("First", "Second"), labels(repository))

        assertTrue(repository.sync().await())
        val reread = CollectionRepository()
        reread.read()
        assertEquals(listOf("First", "Second"), labels(reread))
        assertEquals(2, decodedLabels().size)
    }

    @Test
    fun `concurrent moves with updateById never lose or overwrite a collection`() = runBlocking {
        val repository = repository()
        repository.reset()
        val names = listOf("A", "B", "C", "D")
        names.forEach { repository.addNew(collection(it)) }
        waitForOrder(*names.toTypedArray())
        val original = repository.collectionsSnapshot()
        assertEquals(names, original.map { it.collectionLabel })

        val mover = launch(Dispatchers.Default) {
            repeat(100) { i -> repository.move(i % 4, (i + 2) % 4) }
        }
        val writes = java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Deferred<Boolean>>()
        val updater = launch(Dispatchers.Default) {
            repeat(10) { round ->
                original.forEach { collection ->
                    val written = repository.updateById(
                        collection.copy(lastRefreshed = round.toLong())
                    ) ?: error("collection vanished during update: ${collection.id}")
                    writes += written
                }
            }
        }
        listOf(mover, updater).joinAll()
        assertTrue("a collection update was not persisted", writes.all { it.await() })

        val after = repository.collectionsSnapshot()
        assertEquals(names.toSet(), after.map { it.collectionLabel }.toSet())
        assertEquals(names.size, after.map { it.id }.distinct().size)
        for (collection in after) {
            val before = original.first { it.id == collection.id }
            assertEquals(before.collectionLabel, collection.collectionLabel)
        }
        waitForOrder(*after.map { it.collectionLabel }.toTypedArray())
        assertEquals(after.map { it.collectionLabel }, decodedLabels())
    }
}
