package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.LegacySentinelDat
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.PayloadRecordIo
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.AuthTagException
import com.samourai.wallet.util.CharSequenceX
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * #818: crash-safe payload data key rotation tests.
 * All test values are synthetic.
 */
class PinKeyRotationTest {

    private val access = AccessFactory.getInstance(null)
    private lateinit var tempDir: File

    private class SimulatedProcessDeath : Error("simulated process death")

    @Before
    fun setUp() {
        AccessFactory.setClockForTest { 0L }
        clearAccess()
        tempDir = Files.createTempDirectory("pin-key-rotation-test").toFile()
    }

    @After
    fun tearDown() {
        PinVault.beforeRotationStepForTest = null
        clearAccess()
        AccessFactory.setClockForTest(null)
        tempDir.deleteRecursively()
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private fun makeRecords(io: PayloadRecordIo = NoOpSyncIo()): List<PayloadRecord> = listOf(
        PayloadRecord(tempDir.absolutePath, "collections.payload", io),
        PayloadRecord(tempDir.absolutePath, "dojo.payload", io),
    )

    private fun makeLegacyDat(): LegacySentinelDat =
        LegacySentinelDat(File(tempDir, "sentinel.dat"), NoOpSyncIo())

    // --- 1. Unsealed -> sealed unlock rotates data key ---

    @Test
    fun sealingPreviouslyUnsealedWrapRotatesDataKeyAndRetiresOldWrap() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldDek = access.dataKey!!.copyOf()
        val oldWrap = store.pinKeyMaterial!!
        assertTrue(store.isWrapUnsealed())

        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)
        legacyDat.file.writeText(LEGACY_DAT_PLAIN)
        assertTrue(legacyDat.protect(oldDek))

        // Process restart with working keystore.
        clearAccess()
        sealer.failing = false
        val result = PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat)
        assertEquals(UnlockResult.Success, result)

        val newDek = access.dataKey!!.copyOf()
        assertFalse("data key must rotate", newDek.contentEquals(oldDek))
        assertTrue(store.isWrapSealed())
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertFalse(
            "salt must rotate",
            JSONObject(oldWrap).getString("salt") == JSONObject(store.pinKeyMaterial!!).getString("salt"),
        )

        // Every payload + sentinel.dat opens under newDek and refuses oldDek.
        assertEquals(COLLECTIONS_PLAIN, PayloadCipher.decrypt(records[0].file.readText(), newDek, records[0].name))
        assertEquals(DOJO_PLAIN, PayloadCipher.decrypt(records[1].file.readText(), newDek, records[1].name))
        assertEquals(LEGACY_DAT_PLAIN, legacyDat.readPlain(newDek))

        for (r in records) {
            try {
                PayloadCipher.decrypt(r.file.readText(), oldDek, r.name)
                fail("old data key still opens ${r.name}")
            } catch (_: AuthTagException) {
                // expected
            }
        }
        oldDek.fill(0)
        newDek.fill(0)
    }

    // --- 2. PIN change rotates data key ---

    @Test
    fun pinChangeRotatesDataKeySoOldPinAndOldWrapCannotOpenCurrentPayloads() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldDek = access.dataKey!!.copyOf()
        val oldWrap = store.pinKeyMaterial!!
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)
        legacyDat.file.writeText(LEGACY_DAT_PLAIN)
        assertTrue(legacyDat.protect(oldDek))

        val changed = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat)
        assertEquals(UnlockResult.Success, changed)
        val newDek = access.dataKey!!.copyOf()
        assertFalse("data key must rotate on PIN change", newDek.contentEquals(oldDek))
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertFalse(
            "salt must rotate on PIN change",
            JSONObject(oldWrap).getString("salt") == JSONObject(store.pinKeyMaterial!!).getString("salt"),
        )

        // Old PIN fails; new PIN unlocks and reads all payloads.
        clearAccess()
        assertEquals(UnlockResult.WrongPin, PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat))
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat))
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
        assertEquals(LEGACY_DAT_PLAIN, legacyDat.readPlain(access.dataKey))

        // Old DEK cannot open any rotated payload.
        for (r in records) {
            try {
                PayloadCipher.decrypt(r.file.readText(), oldDek, r.name)
                fail("old key still opens ${r.name}")
            } catch (_: AuthTagException) {
                // expected
            }
        }
        oldDek.fill(0)
        newDek.fill(0)
    }

    // --- 3. Crash-safety at every rotation step (unsealed->sealed and PIN change) ---

    @Test
    fun crashAtEveryStepOfUnsealedToSealedRotationResumesCleanlyWithoutDataLoss() {
        for (crashStep in PinVault.RotationStep.values()) {
            tempDir.listFiles()?.forEach { it.deleteRecursively() }
            clearAccess()
            val store = MemoryPinMaterialStore()
            val sealer = TestKeystoreSealer(failing = true)
            val marker = MemorySealMarker()
            val records = makeRecords()
            val legacyDat = makeLegacyDat()

            PinVault(store, access, sealer, marker).enable(PIN_A)
            val oldDek = access.dataKey!!.copyOf()
            records[0].writeToFile(COLLECTIONS_PLAIN)
            records[1].writeToFile(DOJO_PLAIN)
            legacyDat.file.writeText(LEGACY_DAT_PLAIN)
            assertTrue(legacyDat.protect(oldDek))

            clearAccess()
            sealer.failing = false
            // Crash on the first hit of crashStep (for AFTER_REWRITE_RECORD, that is
            // right after collections.payload is on newDek while dojo.payload is still on oldDek!).
            var crashed = false
            PinVault.beforeRotationStepForTest = { step ->
                if (step == crashStep && !crashed) {
                    crashed = true
                    throw SimulatedProcessDeath()
                }
            }
            try {
                PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat)
                fail("expected simulated crash at $crashStep")
            } catch (_: SimulatedProcessDeath) {
                // simulated process death
            } finally {
                PinVault.beforeRotationStepForTest = null
            }

            // Next boot: resume cleanly.
            clearAccess()
            val resumed = PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat)
            assertEquals("resume after crash at $crashStep", UnlockResult.Success, resumed)
            assertTrue("pending cleared after $crashStep", store.pinKeyRotationPending.isNullOrBlank())
            assertTrue("sealed after $crashStep", store.isWrapSealed())
            val finalKey = access.dataKey!!.copyOf()
            assertFalse("key rotated after $crashStep", finalKey.contentEquals(oldDek))
            assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
            assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
            assertEquals(LEGACY_DAT_PLAIN, legacyDat.readPlain(finalKey))
            oldDek.fill(0)
            finalKey.fill(0)
        }
    }

    @Test
    fun crashMidPinChangeFailsClosedForOldPinAndCompletesWithNewPin() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        // Crash right after collections.payload is rewritten under newDek (dojo.payload still under oldDek).
        var crashed = false
        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_REWRITE_RECORD && !crashed) {
                crashed = true
                throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records)
            fail("expected crash mid-PIN-change")
        } catch (_: SimulatedProcessDeath) {
            // expected
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        // Old PIN must fail closed without clearing pending state.
        clearAccess()
        val oldPinTry = PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        assertTrue("old PIN must fail closed mid-rotation, got $oldPinTry", oldPinTry is UnlockResult.Unavailable)
        assertFalse("pending state must remain durable", store.pinKeyRotationPending.isNullOrBlank())

        // New PIN resumes and finishes rotating dojo.payload, then clears pending.
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_B, records))
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
    }

    @Test
    fun crashBeforeAnyRewriteOnPinChangeAllowsSafeAbortWithOldPin() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldDek = access.dataKey!!.copyOf()
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_STAGE_PENDING_WRAP) {
                throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records)
            fail("expected crash right after staging pending wrap")
        } catch (_: SimulatedProcessDeath) {
            // expected
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        // Because zero files were rewritten, old PIN safely aborts the interrupted rotation.
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_A, records))
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertTrue(access.dataKey!!.contentEquals(oldDek))
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
        oldDek.fill(0)
    }

    // --- 4. Old wrap is NOT retired when a payload fails to rewrite ---

    @Test
    fun oldWrapNotRetiredWhenPayloadRewriteFailsAndResumesOnNextUnlock() {
        val failSecond = AtomicBoolean(true)
        val io = object : NoOpSyncIo() {
            override fun beforeStep(step: PayloadRecord.RewriteStep, file: File) {
                if (step == PayloadRecord.RewriteStep.REPLACE && file.name == "dojo.payload" && failSecond.get()) {
                    throw IOException("synthetic disk fault")
                }
            }
        }
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords(io)

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldWrap = store.pinKeyMaterial!!
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        clearAccess()
        sealer.failing = false
        val failed = PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        assertTrue("failed rotation must return Unavailable", failed is UnlockResult.Unavailable)
        assertEquals("old wrap must not be retired before all payloads verify", oldWrap, store.pinKeyMaterial)
        assertFalse("pending state must stay durable", store.pinKeyRotationPending.isNullOrBlank())

        // Fault clears -> next unlock completes rotation and retires oldWrap.
        failSecond.set(false)
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_A, records))
        assertFalse("old wrap retired once verified", oldWrap == store.pinKeyMaterial)
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
    }

    // --- 5. Concurrent payload writers ---

    @Test
    fun concurrentWriteLandingBeforeRewriteIsPreservedUnderNewKey() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val injected = AtomicBoolean(false)
        val oldKeyRef = AtomicReference<ByteArray>()
        val io = object : NoOpSyncIo() {
            override fun beforeStep(step: PayloadRecord.RewriteStep, file: File) {
                if (step == PayloadRecord.RewriteStep.STAGE_WRITE &&
                    file.name == "collections.payload" &&
                    injected.compareAndSet(false, true)
                ) {
                    // Simulate a concurrent writer that committed newer bytes under oldDek.
                    file.writeText(PayloadCipher.encrypt(COLLECTIONS_NEWER, oldKeyRef.get(), file.name))
                }
            }
        }
        val records = makeRecords(io)
        PinVault(store, access, sealer, marker).enable(PIN_A)
        oldKeyRef.set(access.dataKey!!.copyOf())
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records))
        assertEquals(
            "newer concurrent write must be preserved under new key",
            COLLECTIONS_NEWER,
            records[0].decrypt(records[0].file.readText()),
        )
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
    }

    @Test
    fun concurrentWriterThreadIsBlockedDuringExclusiveRotation() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)

        val insideRotation = CountDownLatch(1)
        val writerTried = CountDownLatch(1)
        val writerCaughtLocked = AtomicBoolean(false)

        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.BEFORE_REWRITE_RECORD) {
                insideRotation.countDown()
                writerTried.await(5, TimeUnit.SECONDS)
            }
        }

        val writerThread = Thread {
            insideRotation.await(5, TimeUnit.SECONDS)
            try {
                records[0].writeToFile(COLLECTIONS_NEWER)
            } catch (_: PayloadLockedException) {
                writerCaughtLocked.set(true)
            } finally {
                writerTried.countDown()
            }
        }
        writerThread.start()

        val res = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records)
        writerThread.join(5_000)
        assertEquals(UnlockResult.Success, res)
        assertTrue("concurrent writer must be paused during rotation", writerCaughtLocked.get())
        // After rotation finishes, normal writes succeed under the new key.
        records[0].writeToFile(COLLECTIONS_NEWER)
        assertEquals(COLLECTIONS_NEWER, records[0].decrypt(records[0].file.readText()))
    }

    // --- 6. User on previous PIN verifier (pinHash only) ---

    @Test
    fun pinChangeFromLegacyPinHashVerifierMigratesAndProtectsPayloads() {
        val store = MemoryPinMaterialStore().apply {
            pinHash = legacyHash(PIN_A)
            pinEnabled = true
        }
        val records = makeRecords()
        records[0].file.writeText(
            AESUtil.encryptSHA256(COLLECTIONS_PLAIN, CharSequenceX(PIN_A), AESUtil.DefaultPBKDF2HMACSHA256Iterations),
        )
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()

        val res = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records)
        assertEquals(UnlockResult.Success, res)
        assertTrue(store.pinHash.isNullOrBlank())
        assertTrue(store.isWrapSealed())
        assertTrue(PayloadCipher.isModern(records[0].file.readText()))
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_B, records))
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
    }

    // --- 7. Lost keystore key ---

    @Test
    fun lostKeystoreKeyOnChangePinFailsClosedWithoutModifyingData() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        val wrapBefore = store.pinKeyMaterial
        val fileBefore = records[0].file.readText()

        sealer.keyLost = true
        val res = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records)
        assertTrue(res is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.SEAL_KEY_LOST, (res as UnlockResult.Unavailable).reason)
        assertEquals(wrapBefore, store.pinKeyMaterial)
        assertEquals(fileBefore, records[0].file.readText())
    }

    @Test
    fun lostKeystoreKeyOnPendingWrapAfterPartialRewriteFailsClosed() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        clearAccess()
        sealer.failing = false
        var crashed = false
        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_REWRITE_RECORD && !crashed) {
                crashed = true
                throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        } catch (_: SimulatedProcessDeath) {
            // crashed after collections.payload was rewritten under newDek
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        // Now keystore loses the key that sealed pendingWrap.
        clearAccess()
        sealer.keyLost = true
        val res = PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        assertTrue(res is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.SEAL_KEY_LOST, (res as UnlockResult.Unavailable).reason)
        assertFalse("pending state preserved when failing closed", store.pinKeyRotationPending.isNullOrBlank())
    }

    @Test
    fun lostKeystoreKeyOnPendingWrapBeforeAnyRewriteRecoversCleanly() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        clearAccess()
        sealer.failing = false
        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_STAGE_PENDING_WRAP) {
                throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        } catch (_: SimulatedProcessDeath) {
            // crashed before touching any payload file
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        // Keystore key for pendingWrap is lost, but all payloads are still under oldDek.
        clearAccess()
        sealer.keyLost = true
        sealer.failing = true
        val res = PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        assertEquals(UnlockResult.Success, res)
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        assertEquals(COLLECTIONS_PLAIN, records[0].decrypt(records[0].file.readText()))
        assertEquals(DOJO_PLAIN, records[1].decrypt(records[1].file.readText()))
    }

    @Test
    fun verifyFailsClosedWhileRotationIsPending() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        clearAccess()
        sealer.failing = false
        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_STAGE_PENDING_WRAP) {
                throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).unlock(PIN_A, records)
        } catch (_: SimulatedProcessDeath) {
            // expected
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        clearAccess()
        val verified = PinVault(store, access, sealer, marker).verify(PIN_A)
        assertTrue(verified is UnlockResult.Unavailable)
        assertFalse(store.pinKeyRotationPending.isNullOrBlank())
    }

    private fun legacyHash(pin: String): String =
        Hash(MessageDigest.getInstance("SHA-256").digest(pin.toByteArray(StandardCharsets.UTF_8))).toString()

    private open class NoOpSyncIo : PayloadRecordIo {
        override fun syncDirectory(dir: File) {}
    }

    private class TestKeystoreSealer(var failing: Boolean = false) : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        var keyLost: Boolean = false
        override val seals: Boolean get() = !failing
        override fun seal(plain: ByteArray): ByteArray {
            if (failing) throw SealUnavailableException()
            return AesGcm.encrypt(key, plain)
        }
        override fun open(sealed: ByteArray): ByteArray {
            if (keyLost) throw SealKeyLostException()
            if (failing) throw SealUnavailableException()
            return AesGcm.decrypt(key, sealed)
        }
    }

    companion object {
        private const val PIN_A = "135792"
        private const val PIN_B = "246813"
        private const val COLLECTIONS_PLAIN = """{"collections":[{"id":"synthetic-c1"}]}"""
        private const val COLLECTIONS_NEWER = """{"collections":[{"id":"synthetic-c1"},{"id":"synthetic-c2"}]}"""
        private const val DOJO_PLAIN = """{"dojo":{"url":"http://synthetic.onion"}}"""
        private const val LEGACY_DAT_PLAIN = """{"bip84":[{"pub":"synthetic-pub"}]}"""
    }
}
