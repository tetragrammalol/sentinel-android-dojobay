package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadChangedException
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadReadException
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.PayloadRecord.RewriteStep
import com.samourai.sentinel.data.db.TestPayloadRecordIo
import com.samourai.sentinel.data.db.isLegacyOpenSslPayload
import com.samourai.sentinel.ui.settings.enablePinOnKeylessInstall
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.util.CharSequenceX
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #786: PIN enable and migration must not leave the plaintext or
 * previous-format bytes behind in `<payload>.bak`, and must never remove the
 * only readable copy on the way.
 *
 * Every test runs the real [PinVault] and [PayloadRecord] code on synthetic
 * payloads in a temp directory, through the same calls the app makes:
 * [enablePinOnKeylessInstall] (enable, rewrite, drop verifier, as Settings
 * does after the confirm pad) and [PinVault.unlock] with the four payload
 * records (as the lock screen does).
 */
class PinMigrationBackupTest {

    private val access = AccessFactory.getInstance(null)

    private val io = TestPayloadRecordIo()

    /** Models the process being killed: not an Exception, so no catch(Exception) handles it. */
    private class SimulatedProcessDeath : Error("simulated process death")

    @Before
    fun reset() {
        AccessFactory.setClockForTest { 0L }
        io.reset()
        clearAccess()
    }

    @After
    fun cleanup() {
        io.reset()
        clearAccess()
        AccessFactory.setClockForTest(null)
    }

    // Starting sets

    @Test
    fun enableOnPlaintextMixedSetLeavesNoPlaintextCopy() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, utxo, fee) = records
        // Plaintext primary with an older plaintext .bak from a normal write.
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        // Dojo never paired: no files at all.
        // Plaintext primary, no .bak.
        writeRaw(utxo.file, UTXO)
        // Plaintext primary plus a plaintext .tmp left by an interrupted write.
        writeRaw(fee.file, FEE)
        writeRaw(tmp(fee), FEE)

        val store = MemoryPinMaterialStore()
        enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)

        val key = access.dataKey!!.copyOf()
        assertCurrent(collections, key, COLLECTIONS_V2)
        assertCurrent(utxo, key, UTXO)
        assertCurrent(fee, key, FEE)
        assertFalse(dojo.file.exists())
        assertNoUnprotectedLeftover(records)

        // A new process opens everything with the PIN.
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
        assertEquals(COLLECTIONS_V2, collections.decrypt(collections.file.readText()))
    }

    @Test
    fun legacyUnlockOnMixedSetLeavesNoPreviousFormatCopy() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, utxo, fee) = records
        writeRaw(collections.file, legacy(COLLECTIONS_V2))
        writeRaw(bak(collections), legacy(COLLECTIONS_V1))
        writeRaw(dojo.file, legacy(DOJO))
        writeRaw(bak(dojo), legacy(DOJO))
        // Previous removal wrote plaintext and stopped before the verifier was cleared.
        writeRaw(utxo.file, UTXO)
        writeRaw(bak(utxo), legacy(UTXO))
        // fee: missing.

        val store = legacyStore()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))

        val key = access.dataKey!!.copyOf()
        assertCurrent(collections, key, COLLECTIONS_V2)
        assertCurrent(dojo, key, DOJO)
        assertCurrent(utxo, key, UTXO)
        assertFalse(fee.file.exists())
        assertNoUnprotectedLeftover(records)
        assertTrue(store.pinHash.isNullOrBlank())
    }

    @Test
    fun unlockRemovesUnprotectedBackupsLeftByEarlierVersions() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, utxo, fee) = records
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)

        // Earlier versions rewrote with keepBackup=true: the plaintext
        // primary was rotated into .bak and the primary became current.
        writeRaw(collections.file, COLLECTIONS_V2)
        collections.writeToFile(COLLECTIONS_V2)
        assertEquals(COLLECTIONS_V2, bak(collections).readText())
        // Same for a previous-format primary.
        writeRaw(dojo.file, legacy(DOJO))
        dojo.writeToFile(DOJO)
        assertTrue(isLegacyOpenSslPayload(bak(dojo).readText()))
        // A current .bak from an ordinary write is the recovery copy.
        utxo.writeToFile(UTXO)
        utxo.writeToFile(UTXO_V2)
        val utxoBak = bak(utxo).readText()
        assertTrue(PayloadCipher.isModern(utxoBak))
        // A stale .tmp beside a current primary.
        fee.writeToFile(FEE)
        writeRaw(tmp(fee), FEE)

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
        val key = access.dataKey!!.copyOf()
        assertCurrent(collections, key, COLLECTIONS_V2)
        assertCurrent(dojo, key, DOJO)
        assertCurrent(utxo, key, UTXO_V2)
        assertCurrent(fee, key, FEE)
        assertFalse(bak(collections).exists())
        assertFalse(bak(dojo).exists())
        assertFalse(tmp(fee).exists())
        assertEquals("current .bak is kept for recovery", utxoBak, bak(utxo).readText())
        assertEquals(UTXO, PayloadCipher.decrypt(utxoBak, key))
        assertNoUnprotectedLeftover(records)
    }

    @Test
    fun cleanupKeepsBackupWhenTheLiveFileDoesNotOpen() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, _, _) = records
        val store = MemoryPinMaterialStore()
        PinVault(store, access, NoAtRestSealer).enable(PIN)

        // Live file damaged: the plaintext .bak may be the only readable copy.
        collections.writeToFile(COLLECTIONS_V2)
        val damaged = collections.file.readText().dropLast(6) + "AAAAAA"
        writeRaw(collections.file, damaged)
        writeRaw(bak(collections), COLLECTIONS_V1)
        // No live file at all, only a .bak.
        writeRaw(bak(dojo), DOJO)

        clearAccess()
        val vault = PinVault(store, access, NoAtRestSealer)
        assertEquals(UnlockResult.Success, vault.unlock(PIN, records))
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertEquals(damaged, collections.file.readText())
        assertEquals(DOJO, bak(dojo).readText())
        assertFalse(collections.dropUnprotectedLeftovers())
        assertFalse(dojo.dropUnprotectedLeftovers())
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertEquals(DOJO, bak(dojo).readText())
    }

    @Test
    fun ordinaryWritesKeepTheBackupRecoveryModel() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V1)
        val store = MemoryPinMaterialStore()
        enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)
        assertFalse(bak(collections).exists())

        collections.writeToFile(COLLECTIONS_V2)
        val backup = bak(collections).readText()
        assertTrue(PayloadCipher.isModern(backup))
        assertEquals(COLLECTIONS_V1, collections.decrypt(backup))

        // Primary damaged: the strict read still recovers from .bak.
        writeRaw(collections.file, "")
        val recovered: Map<String, Any>? = collections.readOrThrow()
        assertNotNull(recovered)
    }

    @Test
    fun protectedRewriteRefusesWithoutTheDataKey() {
        val dir = tempDir()
        val record = records(dir)[0]
        writeRaw(record.file, COLLECTIONS_V1)
        writeRaw(bak(record), COLLECTIONS_V1)
        try {
            record.rewriteProtected(COLLECTIONS_V1, COLLECTIONS_V2)
            fail("rewrote without a data key")
        } catch (e: PayloadReadException) {
            assertTrue(e.message!!.contains("data key"))
        }
        assertEquals(COLLECTIONS_V1, record.file.readText())
        assertTrue(bak(record).exists())
    }

    // Process death at every step

    @Test
    fun processDeathDuringEnableAtEveryStepKeepsAReadableCopy() {
        for (step in REWRITE_STEPS) {
            val dir = tempDir()
            val records = records(dir)
            val collections = records[0]
            writeRaw(collections.file, COLLECTIONS_V2)
            writeRaw(bak(collections), COLLECTIONS_V1)
            writeRaw(records[1].file, DOJO)
            val store = MemoryPinMaterialStore()

            dieAt(step, collections.file)
            try {
                enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)
                fail("$step: the simulated death did not happen")
            } catch (e: SimulatedProcessDeath) {
                // expected
            }
            io.reset()
            val key = access.dataKey!!.copyOf()
            assertEquals("$step", COLLECTIONS_V2, readAnyFormat(collections.file.readText(), key))
            if (step != RewriteStep.DROP_BACKUP) {
                assertEquals("$step: .bak is untouched before the replacement is verified", COLLECTIONS_V1, bak(collections).readText())
            }

            // Restart: the PIN wrap was saved, so the lock screen finishes the job.
            clearAccess()
            assertEquals("$step", UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
            val key2 = access.dataKey!!.copyOf()
            assertCurrent(collections, key2, COLLECTIONS_V2)
            assertCurrent(records[1], key2, DOJO)
            assertNoUnprotectedLeftover(records)
            clearAccess()
        }
    }

    @Test
    fun processDeathDuringLegacyMigrationAtEveryStepKeepsAReadableCopy() {
        for (step in REWRITE_STEPS) {
            val dir = tempDir()
            val records = records(dir)
            val collections = records[0]
            writeRaw(collections.file, legacy(COLLECTIONS_V2))
            writeRaw(bak(collections), legacy(COLLECTIONS_V1))
            val oldBak = bak(collections).readText()
            val store = legacyStore()

            dieAt(step, collections.file)
            try {
                PinVault(store, access, NoAtRestSealer).unlock(PIN, records)
                fail("$step: the simulated death did not happen")
            } catch (e: SimulatedProcessDeath) {
                // expected
            }
            io.reset()
            val key = access.dataKey!!.copyOf()
            assertEquals("$step", COLLECTIONS_V2, readAnyFormat(collections.file.readText(), key))
            if (step != RewriteStep.DROP_BACKUP) {
                assertEquals("$step", oldBak, bak(collections).readText())
            }
            assertFalse("$step: verifier kept until files are current", store.pinHash.isNullOrBlank())

            clearAccess()
            assertEquals("$step", UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
            assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
            assertNoUnprotectedLeftover(records)
            assertTrue("$step", store.pinHash.isNullOrBlank())
            clearAccess()
        }
    }

    @Test
    fun processDeathDuringCleanupOfEarlierLeftoversIsRecoveredOnNextUnlock() {
        for (step in listOf(RewriteStep.SWEEP_TEMP, RewriteStep.SWEEP_BACKUP)) {
            val dir = tempDir()
            val records = records(dir)
            val collections = records[0]
            val store = MemoryPinMaterialStore()
            PinVault(store, access, NoAtRestSealer).enable(PIN)
            writeRaw(collections.file, COLLECTIONS_V2)
            collections.writeToFile(COLLECTIONS_V2)
            writeRaw(tmp(collections), COLLECTIONS_V2)

            clearAccess()
            dieAt(step, collections.file)
            try {
                PinVault(store, access, NoAtRestSealer).unlock(PIN, records)
                fail("$step: the simulated death did not happen")
            } catch (e: SimulatedProcessDeath) {
                // expected
            }
            io.reset()
            assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)

            clearAccess()
            assertEquals("$step", UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
            assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
            assertNoUnprotectedLeftover(records)
            clearAccess()
        }
    }

    // Low storage (a failed disk operation) at every step

    @Test
    fun writeFailureAtEveryStepKeepsARecoverableCopyAndRetries() {
        for (step in REWRITE_STEPS) {
            val dir = tempDir()
            val records = records(dir)
            val collections = records[0]
            writeRaw(collections.file, legacy(COLLECTIONS_V2))
            writeRaw(bak(collections), COLLECTIONS_V1)
            val store = legacyStore()

            failAt(step, collections.file)
            assertEquals("$step", UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
            io.reset()
            val key = access.dataKey!!.copyOf()
            assertEquals("$step", COLLECTIONS_V2, readAnyFormat(collections.file.readText(), key))
            assertFalse("$step: no staged copy left behind", tmp(collections).exists())
            if (step == RewriteStep.DROP_BACKUP) {
                // Replacement verified; only the leftover removal failed.
                assertTrue(PayloadCipher.isModern(collections.file.readText()))
                assertTrue(store.pinHash.isNullOrBlank())
            } else {
                assertEquals("$step: .bak untouched", COLLECTIONS_V1, bak(collections).readText())
                assertFalse("$step: verifier kept", store.pinHash.isNullOrBlank())
            }

            clearAccess()
            assertEquals("$step", UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
            assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
            assertNoUnprotectedLeftover(records)
            assertTrue("$step", store.pinHash.isNullOrBlank())
            clearAccess()
        }
    }

    @Test
    fun shortStagedWriteIsCaughtBeforeTheOldFileIsReplaced() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        vault.enable(PIN)

        // The disk filled up partway through the staged write.
        io.hook = { step, file ->
            if (step == RewriteStep.STAGE_VERIFY && file == collections.file) {
                val staged = tmp(collections)
                staged.writeText(staged.readText().take(20))
            }
        }
        assertFalse(vault.upgradeExisting(records))
        io.reset()
        assertEquals(COLLECTIONS_V2, collections.file.readText())
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertFalse(tmp(collections).exists())

        assertTrue(vault.upgradeExisting(records))
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
        assertNoUnprotectedLeftover(records)
    }

    // A plaintext or older .bak is never served over newer protection (M2, L1)

    @Test
    fun plaintextBackupIsNotServedBeforeUnlockAndNoPlaintextIsWrittenOverTheEncryptedPrimary() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val store = MemoryPinMaterialStore()
        // The .bak removal fails after a verified rewrite, so the plaintext
        // .bak stays beside the encrypted primary.
        failAt(RewriteStep.DROP_BACKUP, collections.file)
        enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)
        io.reset()
        val primary = collections.file.readText()
        assertTrue(PayloadCipher.isModern(primary))
        assertEquals(COLLECTIONS_V1, bak(collections).readText())

        // New process, lock screen not passed yet: nothing in memory.
        clearAccess()
        try {
            collections.readOrThrow<HashMap<String, Any>>()
            fail("served the plaintext .bak before unlock")
        } catch (e: PayloadReadException) {
            // expected
        }
        try {
            collections.writeToFile("""{"collections":[]}""")
            fail("wrote plaintext over the encrypted primary")
        } catch (e: PayloadReadException) {
            assertTrue(e.message!!.contains("unprotected"))
        }
        assertEquals("primary untouched", primary, collections.file.readText())
        assertFalse(tmp(collections).exists())

        // The next unlock removes the leftover.
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
        assertFalse(bak(collections).exists())
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
    }

    @Test
    fun previousFormatPrimaryIsNotOverwrittenWithPlaintextBeforeUnlock() {
        val dir = tempDir()
        val collections = records(dir)[0]
        val previous = legacy(COLLECTIONS_V2)
        writeRaw(collections.file, previous)
        try {
            collections.writeToFile(COLLECTIONS_V1)
            fail("wrote plaintext over a previous-format primary")
        } catch (e: PayloadReadException) {
            // expected
        }
        assertEquals(previous, collections.file.readText())
        assertFalse(bak(collections).exists())
    }

    @Test
    fun emptyPrimaryUsesTheOtherPayloadsToRefuseAPlaintextBackup() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, _, _) = records
        val store = MemoryPinMaterialStore()
        PinVault(store, access, NoAtRestSealer).enable(PIN)
        dojo.writeToFile(DOJO)
        // Primary emptied (a lost write), plaintext .bak from an earlier version.
        writeRaw(collections.file, "")
        writeRaw(bak(collections), COLLECTIONS_V1)

        clearAccess()
        try {
            collections.readOrThrow<HashMap<String, Any>>()
            fail("served a plaintext .bak while the other payloads are encrypted")
        } catch (e: PayloadReadException) {
            // expected
        }
    }

    @Test
    fun installWithoutPinStillRecoversFromItsPlaintextBackup() {
        val dir = tempDir()
        val records = records(dir)
        val (collections, dojo, _, _) = records
        dojo.writeToFile(DOJO)
        collections.writeToFile(COLLECTIONS_V1)
        collections.writeToFile(COLLECTIONS_V2)
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        writeRaw(collections.file, "")

        val recovered: HashMap<String, Any>? = collections.readOrThrow()
        assertEquals("old", label(recovered))
        // Ordinary plaintext writes still work without a PIN.
        collections.writeToFile(COLLECTIONS_V2)
        assertEquals(COLLECTIONS_V2, collections.file.readText())
    }

    @Test
    fun pinRemovalStillWritesPlaintextOverTheEncryptedFiles() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        enablePinOnKeylessInstall(vault, PIN, records)
        assertTrue(PayloadCipher.isModern(collections.file.readText()))

        assertTrue(vault.disable(PIN, records))
        assertEquals(COLLECTIONS_V2, collections.file.readText())
        assertFalse(bak(collections).exists())
    }

    @Test
    fun previousFormatBackupIsNotServedWhenTheCurrentPrimaryIsDamaged() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, legacy(COLLECTIONS_V2))
        writeRaw(bak(collections), legacy(COLLECTIONS_V1))
        val store = legacyStore()
        failAt(RewriteStep.DROP_BACKUP, collections.file)
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
        io.reset()
        assertTrue(store.pinHash.isNullOrBlank())
        assertTrue(isLegacyOpenSslPayload(bak(collections).readText()))

        // One damaged block in the primary, in session.
        val raw = collections.file.readText()
        writeRaw(collections.file, raw.dropLast(3) + "AAA")
        try {
            collections.readOrThrow<HashMap<String, Any>>()
            fail("rolled back to the previous-format .bak")
        } catch (e: PayloadReadException) {
            // expected
        }
    }

    @Test
    fun previousFormatPrimaryStillRecoversFromAPreviousFormatBackupInSession() {
        val dir = tempDir()
        val collections = records(dir)[0]
        writeRaw(collections.file, legacy(COLLECTIONS_V2).dropLast(8) + "AAAAAAA=")
        writeRaw(bak(collections), legacy(COLLECTIONS_V1))
        access.pin = PIN
        access.setPinProtected(true)

        val recovered: HashMap<String, Any>? = collections.readOrThrow()
        assertEquals("old", label(recovered))
    }

    // A write that lands during the upgrade is never lost (M1)

    @Test
    fun writeLandingDuringTheRewriteIsKept() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        var fired = false
        io.hook = { step, file ->
            if (!fired && step == RewriteStep.STAGE_WRITE && file == collections.file) {
                fired = true
                collections.writeToFile(COLLECTIONS_NEWEST)
            }
        }
        assertTrue(vault.upgradeExisting(records))
        io.reset()
        assertTrue(fired)
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_NEWEST)
        assertNoUnprotectedLeftover(records)
    }

    @Test
    fun writerOnAnotherThreadWaitsForTheRewriteAndItsValueIsKept() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        val started = CountDownLatch(1)
        var writer: Thread? = null
        var writerError: Throwable? = null
        io.hook = { step, file ->
            if (writer == null && step == RewriteStep.STAGE_WRITE && file == collections.file) {
                writer = Thread {
                    started.countDown()
                    try {
                        collections.writeToFile(COLLECTIONS_NEWEST)
                    } catch (t: Throwable) {
                        writerError = t
                    }
                }.also { it.start() }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                // Give the writer time to reach the file lock.
                Thread.sleep(100)
            }
        }
        assertTrue(vault.upgradeExisting(records))
        writer!!.join(10_000)
        io.reset()
        assertEquals(null, writerError)
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_NEWEST)
        // The writer rotated the rewritten (encrypted) bytes into .bak.
        assertEquals(COLLECTIONS_V1, PayloadCipher.decrypt(bak(collections).readText(), access.dataKey!!))
        assertNoUnprotectedLeftover(records)
    }

    @Test
    fun rewriteRefusesWhenThePrimaryChangedSinceItWasRead() {
        val dir = tempDir()
        val collections = records(dir)[0]
        PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer).enable(PIN)
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val steps = ArrayList<RewriteStep>()
        io.hook = { step, _ -> steps.add(step) }
        try {
            collections.rewriteProtected(COLLECTIONS_V1, COLLECTIONS_V1)
            fail("replaced bytes it was not derived from")
        } catch (e: PayloadChangedException) {
            // expected
        }
        assertTrue("refused before staging anything: $steps", steps.isEmpty())
        assertEquals(COLLECTIONS_V2, collections.file.readText())
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertFalse(tmp(collections).exists())
    }

    @Test
    fun repeatedConcurrentWritesStopAfterOneRetryWithoutWritingAStaleValue() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        var writes = 0
        io.hook = { step, file ->
            if (step == RewriteStep.STAGE_WRITE && file == collections.file) {
                writes++
                // Lands plaintext each time, as an older writer would.
                writeRaw(collections.file, """{"collections":[{"id":"synthetic-a","label":"w$writes"}]}""")
            }
        }
        assertFalse(vault.upgradeExisting(records))
        io.reset()
        assertEquals("one try and one retry", 2, writes)
        assertEquals("""{"collections":[{"id":"synthetic-a","label":"w2"}]}""", collections.file.readText())
        assertFalse(tmp(collections).exists())

        // The next upgrade finishes the job with the newest value.
        assertTrue(vault.upgradeExisting(records))
        assertCurrent(collections, access.dataKey!!.copyOf(), """{"collections":[{"id":"synthetic-a","label":"w2"}]}""")
    }

    // Durability order (M3) and a .bak that cannot be unlinked (L2)

    @Test
    fun folderIsSyncedAfterTheRenameAndBeforeTheBackupIsRemoved() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        enablePinOnKeylessInstall(PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer), PIN, records)
        val events = io.events.toList()
        val rename = events.indexOf("rename collections.payload.tmp -> collections.payload true")
        val sync = events.indexOf("sync folder")
        val drop = events.indexOf("delete collections.payload.bak true")
        assertTrue(events.toString(), rename >= 0 && sync > rename && drop > sync)
        assertEquals("folder synced again after the unlink", "sync folder", events.last())
        assertFalse(bak(collections).exists())
    }

    @Test
    fun failedFolderSyncKeepsTheBackupUntilTheNextUnlock() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val store = MemoryPinMaterialStore()
        io.failDirectorySync = true
        enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)
        assertTrue(PayloadCipher.isModern(collections.file.readText()))
        assertEquals("other copy kept while the rename is not durable", COLLECTIONS_V1, bak(collections).readText())
        assertFalse(io.events.any { it.startsWith("delete collections.payload.bak") })

        io.reset()
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, NoAtRestSealer).unlock(PIN, records))
        assertFalse(bak(collections).exists())
        val events = io.events.toList()
        assertTrue(events.toString(), events.indexOf("sync folder") < events.indexOf("delete collections.payload.bak true"))
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
    }

    @Test
    fun backupThatCannotBeUnlinkedIsEmptiedAndUnlinkRetried() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        var attempts = 0
        var lengthAtRetry = -1L
        io.deleteOverride = { file ->
            if (file.name == "collections.payload.bak") {
                attempts++
                if (attempts == 1) false else {
                    lengthAtRetry = file.length()
                    null
                }
            } else {
                null
            }
        }
        enablePinOnKeylessInstall(PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer), PIN, records)
        assertEquals(2, attempts)
        assertEquals("emptied before the retry", 0L, lengthAtRetry)
        assertFalse(bak(collections).exists())
    }

    @Test
    fun backupThatCannotBeUnlinkedAtAllIsLeftEmpty() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val store = MemoryPinMaterialStore()
        io.deleteOverride = { file -> if (file.name == "collections.payload.bak") false else null }
        enablePinOnKeylessInstall(PinVault(store, access, NoAtRestSealer), PIN, records)
        assertTrue(bak(collections).exists())
        assertEquals("no plaintext left in the .bak", 0L, bak(collections).length())
        assertTrue(collections.dropUnprotectedLeftovers())

        // Nothing to recover from it before unlock either.
        clearAccess()
        writeRaw(collections.file, "")
        try {
            collections.readOrThrow<HashMap<String, Any>>()
            fail("served something from an emptied .bak")
        } catch (e: PayloadReadException) {
            // expected
        }
    }

    // The rename and the read-back each stop the rewrite on their own (L4)

    @Test
    fun failedRenameStopsTheRewriteAndCleansTheStagedFile() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        io.renameOverride = { from, _ -> if (from.name == "collections.payload.tmp") false else null }
        try {
            collections.rewriteProtected(COLLECTIONS_V2, COLLECTIONS_V2)
            fail("a failed rename was ignored")
        } catch (e: PayloadReadException) {
            assertTrue(e.message, e.message!!.contains("Unable to replace"))
        }
        assertEquals(COLLECTIONS_V2, collections.file.readText())
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertFalse("staged file removed", tmp(collections).exists())
    }

    @Test
    fun primaryWithOtherContentAfterTheRenameKeepsTheBackup() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        io.hook = { step, file ->
            if (step == RewriteStep.REPLACE_VERIFY && file == collections.file) {
                // Opens with the key, but is not what was staged.
                writeRaw(file, PayloadCipher.encrypt(COLLECTIONS_NEWEST, access.dataKey!!))
            }
        }
        try {
            collections.rewriteProtected(COLLECTIONS_V2, COLLECTIONS_V2)
            fail("a replacement with other content was accepted")
        } catch (e: PayloadReadException) {
            assertTrue(e.message, e.message!!.contains("did not read back"))
        }
        assertEquals("the .bak is kept", COLLECTIONS_V1, bak(collections).readText())
    }

    @Test
    fun primaryThatDoesNotReadBackAfterTheRenameKeepsTheBackup() {
        val dir = tempDir()
        val records = records(dir)
        val collections = records[0]
        writeRaw(collections.file, COLLECTIONS_V2)
        writeRaw(bak(collections), COLLECTIONS_V1)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.enable(PIN)
        io.hook = { step, file ->
            if (step == RewriteStep.REPLACE_VERIFY && file == collections.file) {
                writeRaw(file, file.readText().dropLast(6) + "AAAAAA")
            }
        }
        try {
            collections.rewriteProtected(COLLECTIONS_V2, COLLECTIONS_V2)
            fail("an unreadable replacement was accepted")
        } catch (e: PayloadReadException) {
            assertTrue(e.message, e.message!!.contains("read back"))
        }
        assertEquals("the .bak is the readable copy", COLLECTIONS_V1, bak(collections).readText())
    }

    // Helpers

    private fun dieAt(step: RewriteStep, target: File) {
        io.hook = { s, file ->
            if (s == step && file == target) throw SimulatedProcessDeath()
        }
    }

    private fun failAt(step: RewriteStep, target: File) {
        io.hook = { s, file ->
            if (s == step && file == target) throw IOException("No space left on device")
        }
    }

    private fun assertCurrent(record: PayloadRecord, key: ByteArray, expected: String) {
        val raw = record.file.readText()
        assertTrue("${record.name} is in the current format", PayloadCipher.isModern(raw))
        assertEquals(expected, PayloadCipher.decrypt(raw, key))
    }

    /** No plaintext or previous-format copy anywhere beside the payloads. */
    private fun assertNoUnprotectedLeftover(records: List<PayloadRecord>) {
        for (record in records) {
            assertFalse("${record.name}.tmp remains", tmp(record).exists())
            val backup = bak(record)
            if (backup.exists()) {
                assertTrue("${record.name}.bak is not current", PayloadCipher.isModern(backup.readText()))
            }
            if (record.file.exists()) {
                assertTrue("${record.name} is not current", PayloadCipher.isModern(record.file.readText()))
            }
        }
    }

    private fun readAnyFormat(raw: String, key: ByteArray): String = when {
        PayloadCipher.isModern(raw) -> PayloadCipher.decrypt(raw, key)
        isLegacyOpenSslPayload(raw) ->
            AESUtil.decryptSHA256(raw, CharSequenceX(PIN), AESUtil.DefaultPBKDF2HMACSHA256Iterations)
        else -> raw
    }

    private fun records(dir: File): List<PayloadRecord> = listOf(
        io.record("collections.payload", dir),
        io.record("dojo.payload", dir),
        io.record("utxo.meta.payload", dir),
        io.record("fee.payload", dir),
    )

    private fun label(map: Map<String, Any>?): Any? =
        ((map!!["collections"] as List<*>)[0] as Map<*, *>)["label"]

    private fun bak(record: PayloadRecord) = File(record.file.path + ".bak")

    private fun tmp(record: PayloadRecord) = File(record.file.path + ".tmp")

    private fun writeRaw(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    private fun legacy(plain: String): String =
        AESUtil.encryptSHA256(plain, CharSequenceX(PIN), AESUtil.DefaultPBKDF2HMACSHA256Iterations)

    private fun legacyStore(): MemoryPinMaterialStore {
        val store = MemoryPinMaterialStore()
        val digest = MessageDigest.getInstance("SHA-256")
        store.pinHash = Hash(digest.digest(PIN.toByteArray(Charsets.UTF_8))).toString()
        store.pinEnabled = true
        return store
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private fun tempDir(): File {
        val dir = File.createTempFile("pin-bak-", "")
        dir.delete()
        dir.mkdirs()
        return File(dir, "app_wallet")
    }

    companion object {
        private const val PIN = "24680"
        private val REWRITE_STEPS = listOf(
            RewriteStep.STAGE_WRITE,
            RewriteStep.STAGE_VERIFY,
            RewriteStep.REPLACE,
            RewriteStep.REPLACE_VERIFY,
            RewriteStep.DROP_BACKUP,
        )
        private const val COLLECTIONS_V1 = """{"collections":[{"id":"synthetic-a","label":"old"}]}"""
        private const val COLLECTIONS_V2 = """{"collections":[{"id":"synthetic-a","label":"new"}]}"""
        private const val DOJO = """{"pairing":{"url":"http://dojo.invalid","apikey":"synthetic-key"}}"""
        private const val UTXO = """{"blocked":["synthetic-utxo-0"]}"""
        private const val UTXO_V2 = """{"blocked":["synthetic-utxo-1"]}"""
        private const val COLLECTIONS_NEWEST = """{"collections":[{"id":"synthetic-a","label":"newest"}]}"""
        private const val FEE = """{"low":1,"med":2,"high":3}"""
    }
}
