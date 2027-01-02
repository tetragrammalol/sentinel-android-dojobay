package com.samourai.sentinel.crypto

import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.Argon2Kdf
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.crypto.BackupDecryptException
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Field

/** #793: backup password characters are cleared on every exit, including a failed key derivation. */
class BackupPasswordWipeTest {

    private val password = "synthetic-backup-password"

    private fun hook(): Field =
        BackupCodec::class.java.getDeclaredField("beforeDeriveForTest").apply { isAccessible = true }

    private fun setHook(value: ((CharArray) -> Unit)?) {
        hook().set(null, value)
    }

    @After
    fun tearDown() {
        setHook(null)
    }

    private fun lowRamBackup(format: Int): String {
        val profile = Argon2Kdf.BACKUP_PROFILE_LOW_RAM
        val salt = ByteArray(16) { 5 }
        val chars = password.toCharArray()
        val key = Argon2Kdf.derive(
            chars, salt, profile.memoryKiB, profile.iterations, profile.parallelism, AesGcm.KEY_LEN
        )
        chars.fill('\u0000')
        val aad = if (format == BackupCodec.FORMAT_AES_GCM) {
            BackupCodec.backupAad(
                format = format,
                version = 55,
                declaredNetwork = null,
                kdf = "argon2id",
                memoryKiB = profile.memoryKiB,
                iterations = profile.iterations,
                parallelism = profile.parallelism,
            )
        } else {
            null
        }
        val blob = try {
            AesGcm.encrypt(key, "synthetic backup".toByteArray(Charsets.UTF_8), aad)
        } finally {
            key.fill(0)
        }
        return JSONObject()
            .put("format", format)
            .put("version", 55)
            .put("time", 1L)
            .put("kdf", "argon2id")
            .put("salt", Base64.toBase64String(salt))
            .put("memoryKiB", profile.memoryKiB)
            .put("iterations", profile.iterations)
            .put("parallelism", profile.parallelism)
            .put("payload", Base64.toBase64String(blob))
            .toString()
    }

    private fun assertFailureClearsPassword(failure: Throwable, action: () -> Unit) {
        var captured: CharArray? = null
        setHook { chars ->
            assertEquals(password, String(chars))
            captured = chars
            throw failure
        }
        try {
            action()
            fail("key derivation failure was not propagated")
        } catch (e: Throwable) {
            assertSame(failure, e)
        } finally {
            setHook(null)
        }
        val chars = captured ?: throw AssertionError("key derivation was not reached")
        assertTrue("password characters were not cleared", chars.all { it == '\u0000' })
    }

    @Test
    fun encryptClearsPasswordWhenKeyDerivationFails() {
        assertFailureClearsPassword(IllegalArgumentException("synthetic derivation failure")) {
            BackupCodec.encrypt("synthetic backup", password, 55, 1L)
        }
        assertFailureClearsPassword(OutOfMemoryError("synthetic derivation failure")) {
            BackupCodec.encrypt("synthetic backup", password, 55, 1L)
        }
    }

    @Test
    fun decryptClearsPasswordWhenKeyDerivationFails() {
        for (format in listOf(BackupCodec.FORMAT_AES_GCM, BackupCodec.FORMAT_AES_GCM_V3)) {
            val envelope = lowRamBackup(format)
            assertFailureClearsPassword(IllegalArgumentException("synthetic derivation failure")) {
                BackupCodec.decryptEnvelope(envelope, password)
            }
            assertFailureClearsPassword(OutOfMemoryError("synthetic derivation failure")) {
                BackupCodec.decryptEnvelope(envelope, password)
            }
            assertEquals("synthetic backup", BackupCodec.decryptEnvelope(envelope, password))
        }
    }

    @Test
    fun successfulAndAuthenticationFailurePathsClearPassword() {
        val captured = mutableListOf<CharArray>()
        setHook { captured.add(it) }

        val envelope = BackupCodec.encrypt("synthetic backup", password, 55, 1L)
        assertEquals("synthetic backup", BackupCodec.decryptEnvelope(envelope, password))
        try {
            BackupCodec.decryptEnvelope(envelope, "wrong-synthetic-password")
            fail("wrong password opened the backup")
        } catch (_: BackupDecryptException) {
            // expected
        }

        assertEquals(3, captured.size)
        for (chars in captured) {
            assertTrue("password characters were not cleared", chars.all { it == '\u0000' })
        }
    }
}
