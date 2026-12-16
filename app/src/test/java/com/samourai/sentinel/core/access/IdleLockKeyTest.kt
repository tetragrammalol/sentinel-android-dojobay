package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.TestPayloadRecordIo
import com.samourai.sentinel.ui.shouldBounceUnadmittedSession
import com.samourai.sentinel.ui.views.PinBuffer
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.util.CharSequenceX
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #787. The idle lock drops the in-memory PIN and payload key, background
 * payload work waits for a fresh unlock, and the PIN pad buffer is
 * overwritten on clear.
 */
class IdleLockKeyTest {

    private val access = AccessFactory.getInstance(null)
    private val session get() = access.payloadSession

    @Before
    fun setUp() {
        AccessFactory.setClockForTest { 1_000L }
        AccessFactory.resetProcessStateForTest()
    }

    @After
    fun tearDown() {
        AccessFactory.resetProcessStateForTest()
        AccessFactory.setClockForTest(null)
    }

    @Test
    fun `current payloads do not keep the PIN string`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[]}""")
        assertTrue(vault.upgradeExisting(listOf(record)))
        assertTrue(access.pin.isNullOrEmpty())
        assertNotNull(access.dataKey)
        assertTrue(access.isPinProtected)
    }

    @Test
    fun `an empty payload list is not treated as migrated`() {
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        assertTrue(vault.upgradeExisting(emptyList()))
        assertEquals(PIN, access.pin)
    }

    @Test
    fun `a previous format payload that does not migrate keeps the PIN`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        writeLegacy(record, """{"collections":[{"id":"a"}]}""", "99999")
        access.pin = PIN
        access.setPinProtected(true)
        val before = record.file.readText()
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        assertFalse(vault.upgradeExisting(listOf(record)))
        assertEquals(PIN, access.pin)
        assertEquals(before, record.file.readText())
    }

    @Test
    fun `the PIN is not dropped while a legacy migration is running`() {
        access.beginLegacyMigration()
        access.pin = PIN
        access.dropPinForLock()
        assertEquals(PIN, access.pin)
        assertTrue(access.isLegacyMigrationActive)
        access.endLegacyMigration(false)
        assertTrue(access.pin.isNullOrEmpty())
        assertFalse(access.isLegacyMigrationActive)
    }

    @Test
    fun `idle lock overwrites the payload key and drops the PIN`() {
        val key = byteArrayOf(3, 1, 4, 1, 5)
        access.dataKey = key
        access.pin = PIN
        access.setPinProtected(true)
        val cleared = session.lockBlocking(500) {
            access.dropPinForLock()
            access.clearDataKey()
        }
        assertTrue(cleared)
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.pin.isNullOrEmpty())
        assertTrue(access.isPinProtected)
        assertTrue(session.isPaused)
    }

    @Test
    fun `a payload write in progress keeps the key until it finishes`() {
        assertTrue(session.enter())
        val key = byteArrayOf(9, 8, 7, 6)
        access.dataKey = key
        access.pin = PIN
        val cleared = CountDownLatch(1)
        session.lock {
            access.dropPinForLock()
            access.clearDataKey()
            cleared.countDown()
        }
        assertFalse(cleared.await(200, TimeUnit.MILLISECONDS))
        assertNotNull(access.dataKey)
        assertFalse(key.all { it == 0.toByte() })
        session.exit()
        assertTrue(cleared.await(2, TimeUnit.SECONDS))
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.pin.isNullOrEmpty())
    }

    @Test
    fun `a key installed while a clear is waiting is not wiped`() {
        assertTrue(session.enter())
        val wiped = AtomicInteger(0)
        session.lock {
            wiped.incrementAndGet()
            access.clearDataKey()
        }
        val fresh = byteArrayOf(2, 2, 2, 2)
        access.dataKey = fresh
        session.exit()
        Thread.sleep(300)
        assertEquals(0, wiped.get())
        assertTrue(access.dataKey.contentEquals(fresh))
        assertFalse(fresh.all { it == 0.toByte() })
    }

    @Test
    fun `background work waits across lock and runs again after unlock`() {
        val runs = AtomicInteger(0)
        val waits = AtomicInteger(0)
        val corrupt = AtomicInteger(0)
        val job = object : PayloadSession.Job {
            override val name = "test-background"
            override fun pauseForIdleLock() {}
            override fun resumeAfterUnlock() {
                tick()
            }

            fun tick() {
                when (payloadIoDecision(session.isPaused)) {
                    PayloadIoDecision.WAIT_FOR_UNLOCK -> waits.incrementAndGet()
                    PayloadIoDecision.RUN -> runs.incrementAndGet()
                }
            }
        }
        session.register(job)
        try {
            job.tick()
            assertEquals(1, runs.get())
            assertEquals(0, waits.get())
            access.dataKey = byteArrayOf(1, 1, 1, 1)
            assertTrue(session.lockBlocking(500) {
                access.dropPinForLock()
                access.clearDataKey()
            })
            job.tick()
            assertEquals(1, waits.get())
            assertEquals(1, runs.get())
            assertEquals(0, corrupt.get())
            // Fresh unlock installs a new key, then background work resumes.
            access.dataKey = byteArrayOf(4, 4, 4, 4)
            session.resume()
            assertFalse(session.isPaused)
            assertEquals(2, runs.get())
            job.tick()
            assertEquals(3, runs.get())
            assertEquals(1, waits.get())
            assertEquals(0, corrupt.get())
        } finally {
            session.unregister(job)
        }
    }

    @Test
    fun `a locked read is not a damaged payload and does not rewrite the file`() {
        val dir = tempDir()
        val record = TestPayloadRecordIo().record("collections.payload", dir)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        record.writeToFile("""{"collections":[{"id":"kept"}]}""")
        val onDisk = record.file.readText()
        assertTrue(session.lockBlocking(500) {
            access.dropPinForLock()
            access.clearDataKey()
        })
        try {
            record.read<HashMap<String, Any>>()
            fail("locked read returned a value")
        } catch (e: PayloadLockedException) {
            assertTrue(e.message!!.contains("locked"))
            assertFalse(e.message!!.contains(PIN))
        }
        assertEquals(onDisk, record.file.readText())
    }

    @Test
    fun `paused payload IO is refused and unlock IO is allowed`() {
        assertTrue(session.lockBlocking(200) { })
        assertFalse(session.enter())
        session.allowingPayloadIo {
            assertTrue(session.enter())
            session.exit()
        }
        assertFalse(session.enter())
    }

    @Test
    fun `process death while locked drops the key and requires unlock`() {
        access.admitSession()
        access.setPinProtected(true)
        val key = byteArrayOf(8, 8, 8, 8)
        access.dataKey = key
        access.pin = PIN
        assertTrue(session.lockBlocking(500) {
            access.dropPinForLock()
            access.clearDataKey()
        })
        assertTrue(session.isPaused)
        assertNull(access.dataKey)
        // A new process loads the statics at their initial values.
        // Nothing here is written to preferences.
        AccessFactory.resetProcessStateForTest()
        assertNull(access.dataKey)
        assertTrue(access.pin.isNullOrEmpty())
        assertFalse(access.isPinProtected)
        assertFalse(access.isSessionAdmitted)
        assertFalse(session.isPaused)
        assertTrue(shouldBounceUnadmittedSession(access.isSessionAdmitted))
        assertTrue(key.all { it == 0.toByte() })
        val factory = source("app/src/main/java/com/samourai/sentinel/core/access/AccessFactory.java")
        assertFalse(factory.contains("prefs"))
        assertFalse(factory.contains("pinKeyMaterial"))
    }

    @Test
    fun `activity recreation while locked does not show wallet data`() {
        assertFalse(shouldDisplayWalletSurface(payloadPaused = true))
        assertTrue(shouldDisplayWalletSurface(payloadPaused = false))
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt")
        val onCreate = activity.substring(
            activity.indexOf("final override fun onCreate"),
            activity.indexOf("protected open fun onCreateAdmitted"),
        )
        assertTrue(onCreate.contains("shouldDisplayWalletSurface(accessFactory.payloadSession.isPaused)"))
        assertTrue(onCreate.contains("hideWalletSurface()"))
        val lock = activity.substring(
            activity.indexOf("private fun lockInPlace()"),
            activity.indexOf("private fun hideWalletSurface()"),
        )
        assertTrue(lock.indexOf("hideWalletSurface()") < lock.indexOf("payloadSession.lock"))
        assertTrue(lock.indexOf("payloadSession.lock") < lock.indexOf("startActivity("))
        assertTrue(lock.contains("dropPinForLock()"))
        assertTrue(lock.contains("clearDataKey()"))
        val home = source("app/src/main/java/com/samourai/sentinel/ui/home/HomeActivity.kt")
        assertTrue(home.contains("if (walletSurfaceOpen())"))
        assertTrue(home.contains("if (!walletSurfaceOpen()) return@observe"))
        val model = source("app/src/main/java/com/samourai/sentinel/ui/home/HomeViewModel.kt")
        assertTrue(model.contains("PayloadLockedException"))
        assertTrue(model.contains("deferSyncForLock()"))
        assertTrue(model.contains("Do not post \"Sync interrupted.\""))
        val socket = source("app/src/main/java/com/samourai/sentinel/service/WebSocketHandler.kt")
        assertTrue(socket.contains("noteRefreshPending()"))
        assertTrue(socket.contains("payloadIoDecision("))
    }

    @Test
    fun `the pin pad buffer is overwritten on backspace and clear`() {
        val buffer = PinBuffer(capacity = 8)
        for (digit in charArrayOf('1', '2', '3', '4', '5')) {
            buffer.append(digit)
        }
        assertEquals("12345", buffer.snapshot())
        buffer.backspace()
        assertEquals(4, buffer.length)
        assertEquals('\u0000', buffer.retained()[4])
        assertTrue(buffer.retained().drop(4).all { it == '\u0000' })
        val shown = buffer.snapshot()
        assertEquals("1234", shown)
        buffer.clear()
        assertEquals(0, buffer.length)
        assertTrue(buffer.retained().all { it == '\u0000' })
        assertFalse(buffer.retained().contains('1'))
        val dialog = source("app/src/main/java/com/samourai/sentinel/ui/views/LockScreenDialog.kt")
        assertTrue(dialog.contains("PinBuffer()"))
        assertTrue(dialog.contains("userInput.backspace()"))
        assertTrue(dialog.contains("userInput.clear()"))
        assertFalse(dialog.contains("userInput.delete("))
        assertFalse(dialog.contains("userInput.substring("))
    }

    @Test
    fun `lock wiring does not log the PIN or the key`() {
        listOf(
            "app/src/main/java/com/samourai/sentinel/core/access/PayloadSession.kt",
            "app/src/main/java/com/samourai/sentinel/core/access/AccessFactory.java",
            "app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt",
            "app/src/main/java/com/samourai/sentinel/ui/views/PinBuffer.kt",
        ).forEach { path ->
            val text = source(path)
            assertFalse(path, text.contains("Timber") && text.contains("\$pin"))
            assertFalse(path, text.contains("Log.") && text.contains("dataKey"))
        }
    }

    private fun writeLegacy(record: PayloadRecord, plain: String, pin: String) {
        record.file.parentFile?.mkdirs()
        record.file.writeText(legacyCipher(plain, pin))
    }

    private fun legacyCipher(plain: String, pin: String): String =
        AESUtil.encryptSHA256(
            plain,
            CharSequenceX(pin),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )

    private fun tempDir(): File {
        val dir = File.createTempFile("idle-lock-", "")
        dir.delete()
        dir.mkdirs()
        return dir
    }

    private fun source(path: String): String =
        sequenceOf(File(path), File(path.removePrefix("app/")))
            .firstOrNull { it.isFile }?.readText() ?: error("missing $path")

    companion object {
        private const val PIN = "12345"
    }
}
