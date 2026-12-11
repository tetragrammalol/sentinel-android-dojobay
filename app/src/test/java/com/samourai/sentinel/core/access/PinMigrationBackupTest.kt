package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadReadException
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.PayloadRecord.RewriteStep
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

    /** Models the process being killed: not an Exception, so no catch(Exception) handles it. */
    private class SimulatedProcessDeath : Error("simulated process death")

    @Before
    fun reset() {
        AccessFactory.setClockForTest { 0L }
        PayloadRecord.faultHookForTest = null
        clearAccess()
    }

    @After
    fun cleanup() {
        PayloadRecord.faultHookForTest = null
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
            record.rewriteProtected(COLLECTIONS_V2)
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
            PayloadRecord.faultHookForTest = null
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
            PayloadRecord.faultHookForTest = null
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
            PayloadRecord.faultHookForTest = null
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
            PayloadRecord.faultHookForTest = null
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
        PayloadRecord.faultHookForTest = { step, file ->
            if (step == RewriteStep.STAGE_VERIFY && file == collections.file) {
                val staged = tmp(collections)
                staged.writeText(staged.readText().take(20))
            }
        }
        assertFalse(vault.upgradeExisting(records))
        PayloadRecord.faultHookForTest = null
        assertEquals(COLLECTIONS_V2, collections.file.readText())
        assertEquals(COLLECTIONS_V1, bak(collections).readText())
        assertFalse(tmp(collections).exists())

        assertTrue(vault.upgradeExisting(records))
        assertCurrent(collections, access.dataKey!!.copyOf(), COLLECTIONS_V2)
        assertNoUnprotectedLeftover(records)
    }

    // Helpers

    private fun dieAt(step: RewriteStep, target: File) {
        PayloadRecord.faultHookForTest = { s, file ->
            if (s == step && file == target) throw SimulatedProcessDeath()
        }
    }

    private fun failAt(step: RewriteStep, target: File) {
        PayloadRecord.faultHookForTest = { s, file ->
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
        PayloadRecord(dir.absolutePath, "collections.payload"),
        PayloadRecord(dir.absolutePath, "dojo.payload"),
        PayloadRecord(dir.absolutePath, "utxo.meta.payload"),
        PayloadRecord(dir.absolutePath, "fee.payload"),
    )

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
        private const val FEE = """{"low":1,"med":2,"high":3}"""
    }
}
