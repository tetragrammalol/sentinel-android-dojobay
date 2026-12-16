package com.samourai.sentinel.data.db

import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.MemoryPinMaterialStore
import com.samourai.sentinel.core.access.NoAtRestSealer
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.ui.settings.enablePinOnKeylessInstall
import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.SecureRandom

/**
 * #817: postponing migration must not leave `sentinel.dat` in the clear
 * once a PIN exists, and a failed unlink must not leave the bytes behind.
 *
 * The file stays until the user imports it or starts fresh. These tests
 * run the real [LegacySentinelDat] and [PinVault] code on a temp file.
 */
class LegacySentinelDatTest {

    private val access = AccessFactory.getInstance(null)
    private val io = TestPayloadRecordIo()
    private val dirs = ArrayList<File>()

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
        dirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun postponedMigrationKeepsTheFileAndEncryptsItWhenAPinIsUnlocked() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)

        // No PIN yet: the rest of the wallet is plaintext too, so this stays readable.
        assertFalse(postponeLegacyMigration(dat, null))
        assertEquals(PLAIN, file.readText())
        assertTrue(dat.isWaiting())
        assertTrue(dat.isPlaintext())

        val key = ByteArray(AesGcm.KEY_LEN)
        SecureRandom().nextBytes(key)
        assertTrue(postponeLegacyMigration(dat, key))

        assertTrue("the file stays so it can still be imported", dat.isWaiting())
        assertFalse(dat.isPlaintext())
        assertTrue(PayloadCipher.isModern(file.readText()))
        assertEquals(PLAIN, dat.readPlain(key))
        assertFalse("plaintext is not left beside the file", File(file.path + ".bak").exists())
        assertFalse(File(file.path + ".tmp").exists())
        assertFalse(file.readText().contains("Savings"))

        // A second postpone does not mint a second copy or drop the data.
        assertTrue(postponeLegacyMigration(dat, key))
        assertEquals(PLAIN, dat.readPlain(key))
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test
    fun pinEnableWithTheOldFilePresentEncryptsItAndLeavesItImportable() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        val store = MemoryPinMaterialStore()

        enablePinOnKeylessInstall(
            PinVault(store, access, NoAtRestSealer),
            PIN,
            emptyList(),
            dat,
        )

        val key = access.dataKey
        assertTrue(key != null && key.isNotEmpty())
        assertEquals(true, store.pinEnabled)
        assertTrue(PayloadCipher.isModern(file.readText()))
        assertEquals("the old wallet can still be imported", PLAIN, dat.readPlain(key))
        assertTrue(dat.isWaiting())
        assertFalse(dat.isPlaintext())
        assertFalse(File(file.path + ".bak").exists())
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test
    fun pinRemovalWritesTheOldFileBackInTheClear() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        enablePinOnKeylessInstall(vault, PIN, emptyList(), dat)
        assertTrue(PayloadCipher.isModern(file.readText()))

        assertTrue(vault.disable(PIN, emptyList(), dat))
        assertEquals(PLAIN, file.readText())
        assertEquals(false, store.pinEnabled)
        assertTrue(dat.isPlaintext())
        assertFalse(File(file.path + ".bak").exists())
        // PIN removal writes the file back in the clear, so Settings
        // says so even though a PIN is no longer set.
        assertEquals(
            LegacySentinelNotice.WAITING_IN_CLEAR,
            legacySentinelNotice(
                form = dat.readForm(),
                pinConfigured = store.pinEnabled == true,
            ),
        )
    }

    @Test
    fun pinRemovalLeavesThePinOnWhenTheOldFileCannotBeWrittenBack() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        val store = MemoryPinMaterialStore()
        val vault = PinVault(store, access, NoAtRestSealer)
        enablePinOnKeylessInstall(vault, PIN, emptyList(), dat)
        val encrypted = file.readText()

        io.renameOverride = { from, _ ->
            if (from.name == "sentinel.dat.tmp") false else null
        }
        assertFalse(vault.disable(PIN, emptyList(), dat))
        assertEquals("ciphertext kept", encrypted, file.readText())
        assertEquals(true, store.pinEnabled)
        assertEquals(PLAIN, dat.readPlain(access.dataKey))
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test
    fun failedRenameDuringPinEnableLeavesThePlaintextUntouched() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        io.renameOverride = { from, _ ->
            if (from.name == "sentinel.dat.tmp") false else null
        }

        enablePinOnKeylessInstall(
            PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer),
            PIN,
            emptyList(),
            dat,
        )

        assertEquals(PLAIN, file.readText())
        assertFalse(File(file.path + ".tmp").exists())
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test
    fun failedUnlinkEmptiesTheFileAndRetries() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        var attempts = 0
        var lengthAtRetry = -1L
        io.deleteOverride = { target ->
            if (target.name == "sentinel.dat") {
                attempts++
                if (attempts == 1) {
                    false
                } else {
                    lengthAtRetry = target.length()
                    null
                }
            } else {
                null
            }
        }

        assertTrue(dat.remove())
        assertEquals(2, attempts)
        assertEquals("emptied before the retry", 0L, lengthAtRetry)
        assertFalse(file.exists())
        assertFalse(dat.isWaiting())
    }

    @Test
    fun unlinkThatCannotSucceedLeavesTheFileEmpty() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        File(file.path + ".tmp").writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        io.deleteOverride = { target ->
            if (target.name == "sentinel.dat" || target.name == "sentinel.dat.tmp") false else null
        }

        assertTrue(dat.remove())
        assertTrue(file.exists())
        assertEquals("no plaintext left in the file", 0L, file.length())
        assertEquals(0L, File(file.path + ".tmp").length())
        assertFalse(dat.isWaiting())
        assertFalse(dat.isPlaintext())
    }

    @Test
    fun settingsNoticeSaysInTheClearWheneverTheFileIsPlaintext() {
        assertEquals(
            LegacySentinelNotice.HIDDEN,
            legacySentinelNotice(LegacyDatForm.MISSING, pinConfigured = false),
        )
        // No PIN, still plaintext: say it is in the clear.
        assertEquals(
            LegacySentinelNotice.WAITING_IN_CLEAR,
            legacySentinelNotice(LegacyDatForm.PLAINTEXT, pinConfigured = false),
        )
        // PIN set, still plaintext: the stronger warning.
        assertEquals(
            LegacySentinelNotice.WAITING_IN_CLEAR_UNCOVERED,
            legacySentinelNotice(LegacyDatForm.PLAINTEXT, pinConfigured = true),
        )
        // Encrypted: do not say it is in the clear.
        assertEquals(
            LegacySentinelNotice.WAITING,
            legacySentinelNotice(LegacyDatForm.PROTECTED, pinConfigured = true),
        )
        assertEquals(
            LegacySentinelNotice.WAITING,
            legacySentinelNotice(LegacyDatForm.PROTECTED, pinConfigured = false),
        )
        // Unreadable: do not say in the clear, and do not say the PIN fails to cover it.
        assertEquals(
            LegacySentinelNotice.WAITING,
            legacySentinelNotice(LegacyDatForm.UNREADABLE, pinConfigured = false),
        )
        assertEquals(
            LegacySentinelNotice.WAITING,
            legacySentinelNotice(LegacyDatForm.UNREADABLE, pinConfigured = true),
        )
    }

    @Test
    fun leavingMigrationNamesWhatStaysOnTheDevice() {
        assertEquals(
            LegacyMigrationLeave.NOT_WAITING,
            legacyMigrationLeave(LegacyDatForm.MISSING, pinConfigured = false, willEncrypt = false),
        )
        // No data key: the file stays unencrypted, even if a PIN flag is set.
        assertEquals(
            LegacyMigrationLeave.REMAINS_IN_CLEAR,
            legacyMigrationLeave(LegacyDatForm.PLAINTEXT, pinConfigured = false, willEncrypt = false),
        )
        assertEquals(
            LegacyMigrationLeave.REMAINS_IN_CLEAR,
            legacyMigrationLeave(LegacyDatForm.PLAINTEXT, pinConfigured = true, willEncrypt = false),
        )
        // A PIN and a data key means leaving encrypts it.
        assertEquals(
            LegacyMigrationLeave.REMAINS_PROTECTED,
            legacyMigrationLeave(LegacyDatForm.PLAINTEXT, pinConfigured = true, willEncrypt = true),
        )
        // Already encrypted, and a PIN is configured.
        assertEquals(
            LegacyMigrationLeave.REMAINS_PROTECTED,
            legacyMigrationLeave(LegacyDatForm.PROTECTED, pinConfigured = true, willEncrypt = false),
        )
        // Armored bytes with no PIN, or a file we could not read: do not claim a PIN.
        assertEquals(
            LegacyMigrationLeave.REMAINS_UNKNOWN,
            legacyMigrationLeave(LegacyDatForm.PROTECTED, pinConfigured = false, willEncrypt = false),
        )
        assertEquals(
            LegacyMigrationLeave.REMAINS_UNKNOWN,
            legacyMigrationLeave(LegacyDatForm.UNREADABLE, pinConfigured = false, willEncrypt = false),
        )
        assertEquals(
            LegacyMigrationLeave.REMAINS_UNKNOWN,
            legacyMigrationLeave(LegacyDatForm.UNREADABLE, pinConfigured = true, willEncrypt = true),
        )
    }

    @Test
    fun freshImportPinProtectsTheOldFile() {
        val file = sentinelFile()
        file.writeText(PLAIN)
        val dat = LegacySentinelDat(file, io)
        val vault = PinVault(MemoryPinMaterialStore(), access, NoAtRestSealer)
        vault.protectFreshImport(PIN)
        assertTrue(protectLegacySentinelNow(dat))
        assertEquals(LegacyDatForm.PROTECTED, dat.readForm())
        assertEquals(PLAIN, dat.readPlain(access.dataKey))
    }

    @Test
    fun leaveAndSettingsCopyMatchesTheDecision() {
        val strings = source("app/src/main/res/values/strings.xml")
        val clear = stringValue(strings, "legacy_sentinel_summary_clear")
        val uncovered = stringValue(strings, "legacy_sentinel_summary_unprotected")
        val encrypted = stringValue(strings, "legacy_sentinel_summary")
        val leaveClear = stringValue(strings, "legacy_sentinel_leave_clear")
        val leaveProtected = stringValue(strings, "legacy_sentinel_leave_protected")

        assertTrue(clear.contains("in the clear"))
        assertFalse(clear.contains("does not cover"))
        assertTrue(uncovered.contains("in the clear"))
        assertTrue(uncovered.contains("does not cover"))
        assertFalse(encrypted.contains("in the clear"))
        assertFalse(encrypted.contains("unencrypted"))

        assertTrue(leaveClear.contains("unencrypted"))
        assertTrue(leaveClear.contains("in the clear"))
        assertTrue(leaveClear.contains("Settings"))
        assertTrue(leaveProtected.contains("protected by your PIN"))
        assertFalse(leaveProtected.contains("in the clear"))
        assertFalse(leaveProtected.contains("unencrypted"))
        val unknown = stringValue(strings, "legacy_sentinel_leave_unknown")
        assertTrue(unknown.contains("could not read"))
        assertFalse(unknown.contains("protected by your PIN"))
        assertFalse(unknown.contains("in the clear"))
        assertTrue(stringValue(strings, "legacy_sentinel_still_clear").contains("in the clear"))
        assertEquals("Stay", stringValue(strings, "legacy_sentinel_leave_stay"))
        assertEquals("Leave", stringValue(strings, "legacy_sentinel_leave_anyway"))
    }

    @Test
    fun migrationAndPinEnableCallTheOldFileHelpers() {
        val migration = source("app/src/main/java/com/samourai/sentinel/ui/MigrationActivity.kt")
        assertTrue(migration.contains("legacyDat().remove()"))
        assertTrue(migration.contains("readPlain("))
        assertFalse(migration.contains(".delete()"))
        assertTrue(migration.contains("OnBackPressedCallback"))
        assertTrue(migration.contains("confirmLeaveUnfinished()"))
        val answer = functionBody(migration, "REQUEST_KEY_LEAVE,")
        assertTrue(answer.contains("if (bundle.getBoolean(ConfirmBottomSheet.RESULT_CONFIRMED))"))
        assertTrue(answer.contains("finishLeave()"))
        val finishLeave = functionBody(migration, "private fun finishLeave()")
        assertTrue(finishLeave.contains("postponeLegacyMigration("))

        val entry = source("app/src/main/java/com/samourai/sentinel/ui/EntryActivity.kt")
        assertTrue(entry.contains("postponeLegacyMigration("))
        assertTrue(entry.contains(".protect(key)"))
        assertTrue(entry.contains("isWaiting()"))

        val restore = source("app/src/main/java/com/samourai/sentinel/ui/settings/ImportBackUpActivity.kt")
        assertTrue(restore.contains("protectFreshImport("))
        assertTrue(restore.contains("protectLegacySentinelNow("))

        val settings = source("app/src/main/java/com/samourai/sentinel/ui/settings/MainSettingsFragment.kt")
        assertTrue(settings.contains("enablePinOnKeylessInstall("))
        assertTrue(settings.contains("legacySentinel"))
        assertTrue(settings.contains("legacy_sentinel_summary_clear"))
        assertTrue(settings.contains("legacy_sentinel_summary_unprotected"))
        assertTrue(settings.contains("LegacySentinelDat(legacySentinelBesideFiles(filesDir))"))
    }

    private fun sentinelFile(): File {
        val root = File.createTempFile("legacy-dat-", "")
        root.delete()
        root.mkdirs()
        dirs.add(root)
        val dir = File(root, "app_wallet")
        dir.mkdirs()
        return File(dir, LegacySentinelDat.FILE_NAME)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun stringValue(xml: String, name: String): String {
        val marker = "name=\"$name\""
        val at = xml.indexOf(marker)
        assertTrue("missing string $name", at >= 0)
        val open = xml.indexOf('>', at)
        val close = xml.indexOf("</string>", open)
        return xml.substring(open + 1, close)
            .replace("\\'", "'")
    }

    /** From a signature through the matching closing brace. */
    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(start, i + 1)
                }
            }
        }
        error("unclosed $signature")
    }

    companion object {
        private const val PIN = "24680"
        private const val PLAIN = """{"bip84":[{"zpub6rSYNTHETICxxxx":"Savings"}]}"""
    }
}
