package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.LegacySentinelDat
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.PayloadRecordIo
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.Argon2Kdf
import org.bouncycastle.util.encoders.Base64
import org.junit.Assert.assertArrayEquals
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
        PinVault.beforePinDeriveForTest = null
        PinVault.onRotationOldDekForTest = null
        access.payloadSession.resetState()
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

    @Test
    fun rotatedWritesBindFileNameAndV2PinWrapAad() {
        for (mode in listOf("seal", "change-sealed", "change-unsealed", "resume")) {
            tempDir.listFiles()?.forEach { it.deleteRecursively() }
            clearAccess()
            val store = MemoryPinMaterialStore()
            val unsealed = mode == "change-unsealed"
            val sealer = TestKeystoreSealer(failing = mode == "seal" || mode == "resume" || unsealed)
            val marker = MemorySealMarker()
            val records = makeRecords()
            val legacyDat = makeLegacyDat()

            PinVault(store, access, sealer, marker).enable(PIN_A)
            val oldDek = access.dataKey!!.copyOf()
            try {
                // Start from v1 payloads to verify that rotation upgrades and binds them.
                val files = listOf(records[0].file, records[1].file, legacyDat.file)
                val contents = listOf(COLLECTIONS_PLAIN, DOJO_PLAIN, LEGACY_DAT_PLAIN)
                for (i in files.indices) {
                    files[i].writeText(
                        PayloadCipher.PREFIX_V1 + Base64.toBase64String(
                            AesGcm.encrypt(oldDek, contents[i].toByteArray(StandardCharsets.UTF_8))
                        )
                    )
                }

                clearAccess()
                if (!unsealed) sealer.failing = false
                val pin = if (mode.startsWith("change")) PIN_B else PIN_A

                if (mode == "resume") {
                    PinVault.beforeRotationStepForTest = { step ->
                        if (step == PinVault.RotationStep.AFTER_REWRITE_RECORD) {
                            throw SimulatedProcessDeath()
                        }
                    }
                    try {
                        PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat)
                        fail("expected simulated crash")
                    } catch (_: SimulatedProcessDeath) {
                        // expected
                    } finally {
                        PinVault.beforeRotationStepForTest = null
                    }
                    val pending = JSONObject(store.pinKeyRotationPending!!)
                    val pendingDek = assertPinWrapAad(pending.getString("wrap"), pin, sealer)
                    try {
                        assertPayloadAad(files[0], contents[0], pendingDek)
                    } finally {
                        pendingDek.fill(0)
                    }
                    clearAccess()
                }

                val vault = PinVault(store, access, sealer, marker)
                val result = if (mode.startsWith("change")) {
                    vault.changePin(PIN_A, PIN_B, records, legacyDat)
                } else {
                    vault.unlock(PIN_A, records, legacyDat)
                }
                assertEquals(mode, UnlockResult.Success, result)
                val newDek = assertPinWrapAad(store.pinKeyMaterial!!, pin, sealer)
                try {
                    assertFalse(mode, newDek.contentEquals(oldDek))
                    assertArrayEquals(access.dataKey, newDek)
                    assertEquals(mode, !unsealed, JSONObject(store.pinKeyMaterial!!).getBoolean("sealed"))
                    for (i in files.indices) {
                        assertPayloadAad(files[i], contents[i], newDek)
                    }
                } finally {
                    newDek.fill(0)
                }
            } finally {
                oldDek.fill(0)
            }
        }
    }

    // --- 7. Regression tests for review findings (C-1, H-1, M-1, L-2) ---

    @Test
    fun pinChangeWithLeftoverLegacyOpenSslPayloadUpgradesFirstAndRecoversFromMidRotationCrash() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        // Simulate a leftover legacy OpenSSL payload from an earlier partial migration.
        val legacyEncrypted = AESUtil.encryptSHA256(
            DOJO_PLAIN,
            CharSequenceX(PIN_A),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )
        records[1].file.writeText(legacyEncrypted)

        // Crash right after record 0 is rewritten under newDek (record 1 not yet rotated to newDek).
        var rewrites = 0
        PinVault.beforeRotationStepForTest = { step ->
            if (step == PinVault.RotationStep.AFTER_REWRITE_RECORD) {
                rewrites++
                if (rewrites == 1) throw SimulatedProcessDeath()
            }
        }
        try {
            PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat)
            fail("expected simulated crash")
        } catch (_: SimulatedProcessDeath) {
            // expected
        } finally {
            PinVault.beforeRotationStepForTest = null
        }

        // Process restarts; unlocking with PIN_B must complete rotation with no lockout.
        clearAccess()
        val resume = PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat)
        assertEquals(UnlockResult.Success, resume)
        assertTrue(store.pinKeyRotationPending.isNullOrBlank())
        val newDek = access.dataKey!!.copyOf()
        try {
            assertEquals(COLLECTIONS_PLAIN, PayloadCipher.decrypt(records[0].file.readText(), newDek, records[0].name))
            assertEquals(DOJO_PLAIN, PayloadCipher.decrypt(records[1].file.readText(), newDek, records[1].name))
        } finally {
            newDek.fill(0)
        }
    }

    @Test
    fun pinChangeRefusesRotationWhenLegacyOpenSslPayloadCannotBeUpgraded() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldWrap = store.pinKeyMaterial!!
        records[0].writeToFile(COLLECTIONS_PLAIN)
        // Legacy payload encrypted with an unknown PIN cannot be upgraded under PIN_A.
        val unopenableLegacy = AESUtil.encryptSHA256(
            DOJO_PLAIN,
            CharSequenceX("999999"),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )
        records[1].file.writeText(unopenableLegacy)

        val result = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat)
        assertTrue("must refuse to start rotation", result is UnlockResult.Unavailable)
        assertTrue("must not stage pending rotation", store.pinKeyRotationPending.isNullOrBlank())
        assertEquals("must keep old wrap untouched", oldWrap, store.pinKeyMaterial)

        // Old PIN still unlocks cleanly and reads record 0.
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat))
        assertEquals(COLLECTIONS_PLAIN, PayloadCipher.decrypt(records[0].file.readText(), access.dataKey!!, records[0].name))
    }

    @Test
    fun enableRotationRefusesWhenLegacyOpenSslPayloadCannotBeUpgraded() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldWrap = store.pinKeyMaterial!!
        records[0].writeToFile(COLLECTIONS_PLAIN)
        val unopenableLegacy = AESUtil.encryptSHA256(
            DOJO_PLAIN,
            CharSequenceX("999999"),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )
        records[1].file.writeText(unopenableLegacy)

        try {
            PinVault(store, access, sealer, marker).enable(PIN_B, records, legacyDat)
            fail("expected failure when legacy payload cannot be upgraded")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertTrue("must not stage pending rotation", store.pinKeyRotationPending.isNullOrBlank())
        assertEquals("must keep old wrap untouched", oldWrap, store.pinKeyMaterial)
    }

    @Test
    fun idleLockDuringWithExclusivePayloadIoWaitsStaysPausedAndClearsPromptly() {
        val session = access.payloadSession
        session.resetState()
        val enteredBlock = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val cleared = AtomicBoolean(false)
        val clearLatch = CountDownLatch(1)
        val workerError = AtomicReference<Throwable?>(null)

        val worker = Thread {
            try {
                session.withExclusivePayloadIo {
                    enteredBlock.countDown()
                    assertTrue(releaseBlock.await(5, TimeUnit.SECONDS))
                }
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }
        worker.start()
        assertTrue(enteredBlock.await(5, TimeUnit.SECONDS))

        // Idle lock arrives while exclusive payload IO is running.
        session.lock {
            cleared.set(true)
            clearLatch.countDown()
        }
        // Clear must wait while withExclusivePayloadIo holds an active operation.
        Thread.sleep(50)
        assertFalse("idle lock must wait for exclusive payload IO to finish", cleared.get())

        releaseBlock.countDown()
        worker.join(5_000)
        assertEquals(null, workerError.get())

        assertTrue("deferred idle lock must clear promptly after exit", clearLatch.await(2, TimeUnit.SECONDS))
        assertTrue(cleared.get())
        assertTrue("session must remain paused after idle lock", session.isPaused)
    }

    @Test
    fun idleLockDuringEnableRotationDoesNotCorruptOldDekOrLeaveKeyInstalled() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        val clearLatch = CountDownLatch(1)
        val lockFired = AtomicBoolean(false)
        PinVault.beforePinDeriveForTest = {
            if (lockFired.compareAndSet(false, true)) {
                access.payloadSession.lock {
                    access.clearDataKey()
                    clearLatch.countDown()
                }
            }
        }

        PinVault(store, access, sealer, marker).enable(PIN_B, records, legacyDat)
        assertTrue("idle lock should have fired during wrapDek", lockFired.get())
        assertTrue("deferred idle lock must clear promptly", clearLatch.await(2, TimeUnit.SECONDS))
        assertTrue("session must remain paused after idle lock", access.payloadSession.isPaused)
        assertEquals("new key must not stay installed on a locked session", null, access.dataKey)
        assertTrue("rotation must complete cleanly without corrupting prevDek", store.pinKeyRotationPending.isNullOrBlank())

        // Fresh unlock with PIN_B succeeds and reads all payloads.
        access.payloadSession.resume()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat))
        assertEquals(COLLECTIONS_PLAIN, PayloadCipher.decrypt(records[0].file.readText(), access.dataKey!!, records[0].name))
        assertEquals(DOJO_PLAIN, PayloadCipher.decrypt(records[1].file.readText(), access.dataKey!!, records[1].name))
    }

    @Test
    fun rotationCompletesWhileOldKeyBackupRemainsAndLaterUnlockRemovesIt() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val blockBackupDelete = AtomicBoolean(false)
        val io = object : NoOpSyncIo() {
            override fun syncDirectory(dir: File) {
                if (blockBackupDelete.get()) throw IOException("simulated dir sync failure")
            }
            override fun delete(file: File): Boolean {
                if (blockBackupDelete.get() && file.name.endsWith(".bak")) return false
                return file.delete()
            }
        }
        val records = makeRecords(io)
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        val oldDek = access.dataKey!!.copyOf()
        try {
            // Write twice so collections.payload.bak exists encrypted under oldDek.
            records[0].writeToFile(COLLECTIONS_PLAIN)
            records[0].writeToFile(COLLECTIONS_NEWER)
            records[1].writeToFile(DOJO_PLAIN)
            val bakFile = File(tempDir, "collections.payload.bak")
            assertTrue("precondition: old-key .bak exists", bakFile.exists())

            blockBackupDelete.set(true)
            val result = PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat)
            assertEquals("verified rotation must complete even while old-key .bak remains", UnlockResult.Success, result)
            assertTrue("pinKeyRotationPending must be cleared", store.pinKeyRotationPending.isNullOrBlank())
            assertTrue("old-key .bak is kept when the live payload cannot be made durable", bakFile.exists() && bakFile.length() > 0)
            assertEquals(COLLECTIONS_NEWER, PayloadCipher.decrypt(records[0].file.readText(), access.dataKey!!, records[0].name))
            try {
                PayloadCipher.decrypt(records[0].file.readText(), oldDek, records[0].name)
                fail("old data key still opens collections")
            } catch (_: AuthTagException) {
                // expected
            }

            // Once deletion/sync recovers, a later unlock with PIN_B removes old-key .bak.
            blockBackupDelete.set(false)
            clearAccess()
            val resume = PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat)
            assertEquals(UnlockResult.Success, resume)
            assertTrue(store.pinKeyRotationPending.isNullOrBlank())
            assertFalse("old-key .bak must be removed", bakFile.exists() && bakFile.length() > 0)
            assertEquals(COLLECTIONS_NEWER, PayloadCipher.decrypt(records[0].file.readText(), access.dataKey!!, records[0].name))
        } finally {
            oldDek.fill(0)
        }
    }

    @Test
    fun persistentCleanupFailureDoesNotBlockRotationOrUnlock() {
        val stages = listOf(null, PinVault.RotationStep.BEFORE_PROMOTE_WRAP, PinVault.RotationStep.AFTER_PROMOTE_WRAP)
        val faults = listOf("directory-sync", "delete")
        for (fault in faults) {
            for (interruptAt in stages) {
                tempDir.listFiles()?.forEach { it.deleteRecursively() }
                clearAccess()
                val label = "$fault, interruption: $interruptAt"
                val store = MemoryPinMaterialStore()
                val sealer = TestKeystoreSealer()
                val marker = MemorySealMarker()
                var failing = false
                val attemptedDeletes = mutableSetOf<String>()
                val io = object : NoOpSyncIo() {
                    override fun syncDirectory(dir: File) {
                        if (failing && fault == "directory-sync") throw IOException("persistent dir sync failure")
                    }
                    override fun delete(file: File): Boolean {
                        if (!failing) return file.delete()
                        attemptedDeletes.add(file.name)
                        if (file.name.endsWith(".bak") || file.name.endsWith(".tmp")) {
                            if (fault == "delete") return false
                        }
                        return file.delete()
                    }
                }
                val records = makeRecords(io)
                val legacyDat = makeLegacyDat()
                PinVault(store, access, sealer, marker).enable(PIN_A)
                val oldDek = access.dataKey!!.copyOf()
                try {
                    records[0].writeToFile(COLLECTIONS_PLAIN)
                    records[0].writeToFile(COLLECTIONS_NEWER)
                    records[1].writeToFile(DOJO_PLAIN)
                    val bakFile = File(tempDir, "collections.payload.bak")
                    val tmpFile = File(tempDir, "collections.payload.tmp")
                    assertTrue(label, bakFile.exists())

                    if (interruptAt != null) {
                        PinVault.beforeRotationStepForTest = { step ->
                            if (step == interruptAt) throw SimulatedProcessDeath()
                        }
                        try {
                            PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat)
                            fail("$label: expected simulated crash")
                        } catch (_: SimulatedProcessDeath) {
                            // expected
                        } finally {
                            PinVault.beforeRotationStepForTest = null
                        }
                        assertFalse(label, store.pinKeyRotationPending.isNullOrBlank())
                        clearAccess()
                    }

                    bakFile.writeText(PayloadCipher.encrypt(COLLECTIONS_PLAIN, oldDek, records[0].name))
                    tmpFile.writeText(PayloadCipher.encrypt(COLLECTIONS_PLAIN, oldDek, records[0].name))
                    failing = true
                    // A fresh rotation consumes .tmp while rewriting, so plant
                    // a leftover temp file after the rewrite in that case.
                    if (interruptAt == null) {
                        PinVault.beforeRotationStepForTest = { step ->
                            if (step == PinVault.RotationStep.BEFORE_VERIFY_ALL) {
                                tmpFile.writeText(PayloadCipher.encrypt(COLLECTIONS_PLAIN, oldDek, records[0].name))
                            }
                        }
                    }

                    val vault = PinVault(store, access, sealer, marker)
                    val result = if (interruptAt == null) {
                        vault.changePin(PIN_A, PIN_B, records, legacyDat)
                    } else {
                        vault.unlock(PIN_B, records, legacyDat)
                    }
                    PinVault.beforeRotationStepForTest = null
                    assertEquals(label, UnlockResult.Success, result)
                    assertTrue(label, store.pinKeyRotationPending.isNullOrBlank())

                    repeat(2) {
                        clearAccess()
                        assertEquals(
                            label,
                            UnlockResult.Success,
                            PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat),
                        )
                        assertTrue(label, store.pinKeyRotationPending.isNullOrBlank())
                        assertEquals(
                            COLLECTIONS_NEWER,
                            PayloadCipher.decrypt(records[0].file.readText(), access.dataKey!!, records[0].name),
                        )
                        assertEquals(
                            DOJO_PLAIN,
                            PayloadCipher.decrypt(records[1].file.readText(), access.dataKey!!, records[1].name),
                        )
                    }

                    if (fault != "delete") {
                        assertTrue("$label: backup remains until cleanup recovers", bakFile.exists() && bakFile.length() > 0)
                    }
                    if (fault != "directory-sync") {
                        assertTrue("$label: temp cleanup uses the IO adapter", tmpFile.name in attemptedDeletes)
                        assertTrue("$label: backup cleanup uses the IO adapter", bakFile.name in attemptedDeletes)
                    }

                    failing = false
                    clearAccess()
                    assertEquals(
                        label,
                        UnlockResult.Success,
                        PinVault(store, access, sealer, marker).unlock(PIN_B, records, legacyDat),
                    )
                    assertFalse("$label: leftover backup removed later", bakFile.exists() && bakFile.length() > 0)
                    assertFalse("$label: leftover temp removed later", tmpFile.exists())
                } finally {
                    oldDek.fill(0)
                }
            }
        }
    }

    @Test
    fun normalUnlockSweepsLeftoverOldKeyBackup() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer()
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()

        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)

        // Plant a leftover .bak encrypted with a retired key beside the valid primary.
        val retiredKey = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        val bakFile = File(tempDir, "collections.payload.bak")
        bakFile.writeText(PayloadCipher.encrypt(COLLECTIONS_PLAIN, retiredKey, records[0].name))
        retiredKey.fill(0)
        assertTrue(bakFile.exists())

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat))
        assertFalse("normal unlock must sweep old-key .bak", bakFile.exists() && bakFile.length() > 0)
    }

    @Test
    fun oldDataKeyBufferIsZeroedAfterUnlockChangePinAndEnableRotation() {
        val store = MemoryPinMaterialStore()
        val sealer = TestKeystoreSealer(failing = true)
        val marker = MemorySealMarker()
        val records = makeRecords()
        val legacyDat = makeLegacyDat()
        val zeroKey = ByteArray(AesGcm.KEY_LEN)

        // 1. Unlock rotation (unsealed -> sealed).
        PinVault(store, access, sealer, marker).enable(PIN_A)
        records[0].writeToFile(COLLECTIONS_PLAIN)
        records[1].writeToFile(DOJO_PLAIN)
        clearAccess()
        sealer.failing = false

        var observedOldDek: ByteArray? = null
        PinVault.onRotationOldDekForTest = { observedOldDek = it }
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).unlock(PIN_A, records, legacyDat))
        assertTrue("unlock rotation must capture oldDek", observedOldDek != null)
        assertArrayEquals("oldDek must be zeroed after unlock rotation", zeroKey, observedOldDek)

        // 2. changePin rotation.
        observedOldDek = null
        val beforeChangeAccessKey = access.dataKey!!
        assertEquals(UnlockResult.Success, PinVault(store, access, sealer, marker).changePin(PIN_A, PIN_B, records, legacyDat))
        assertTrue("changePin must capture oldDek", observedOldDek != null)
        assertArrayEquals("oldDek must be zeroed after changePin", zeroKey, observedOldDek)
        assertArrayEquals("previous access.dataKey must be zeroed after changePin", zeroKey, beforeChangeAccessKey)

        // 3. enable rotation.
        observedOldDek = null
        val beforeEnableAccessKey = access.dataKey!!
        PinVault(store, access, sealer, marker).enable(PIN_A, records, legacyDat)
        assertTrue("enable rotation must capture oldDek", observedOldDek != null)
        assertArrayEquals("oldDek copy must be zeroed after enable rotation", zeroKey, observedOldDek)
        assertArrayEquals("previous access.dataKey must be zeroed after enable rotation", zeroKey, beforeEnableAccessKey)
    }

    private fun assertPayloadAad(file: File, plain: String, key: ByteArray) {
        val raw = file.readText()
        assertTrue(file.name, raw.startsWith(PayloadCipher.PREFIX))
        val blob = Base64.decode(raw.removePrefix(PayloadCipher.PREFIX))
        val aad = ("sentinel-payload\u0000v2\u0000" + file.name).toByteArray(StandardCharsets.UTF_8)
        assertEquals(plain, String(AesGcm.decrypt(key, blob, aad), StandardCharsets.UTF_8))
        expectAuthenticationFailure {
            AesGcm.decrypt(key, blob)
        }
        expectAuthenticationFailure {
            AesGcm.decrypt(
                key,
                blob,
                "sentinel-payload\u0000v2\u0000other.payload".toByteArray(StandardCharsets.UTF_8),
            )
        }
    }

    private fun assertPinWrapAad(material: String, pin: String, sealer: TestKeystoreSealer): ByteArray {
        val json = JSONObject(material)
        assertEquals(2, json.getInt("v"))
        val sealed = json.getBoolean("sealed")
        val stored = Base64.decode(json.getString("wrap"))
        val inner = if (sealed) sealer.open(stored) else stored
        val chars = pin.toCharArray()
        val kek = try {
            Argon2Kdf.derive(
                chars,
                Base64.decode(json.getString("salt")),
                json.getInt("memoryKiB"),
                json.getInt("iterations"),
                json.getInt("parallelism"),
                AesGcm.KEY_LEN,
            )
        } finally {
            chars.fill('\u0000')
        }
        fun aad(flag: Boolean): ByteArray = listOf(
            "sentinel-pin-wrap",
            "v=2",
            "kdf=" + json.getString("kdf"),
            "m=" + json.getInt("memoryKiB"),
            "t=" + json.getInt("iterations"),
            "p=" + json.getInt("parallelism"),
            "sealed=" + flag,
        ).joinToString("\u0000").toByteArray(StandardCharsets.UTF_8)
        try {
            expectAuthenticationFailure { AesGcm.decrypt(kek, inner) }
            expectAuthenticationFailure { AesGcm.decrypt(kek, inner, aad(!sealed)) }
            return AesGcm.decrypt(kek, inner, aad(sealed))
        } finally {
            kek.fill(0)
        }
    }

    private fun expectAuthenticationFailure(action: () -> ByteArray) {
        try {
            action()
            fail("ciphertext authenticated without the expected AAD")
        } catch (_: AuthTagException) {
            // expected
        }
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
