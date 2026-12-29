package com.samourai.wallet.crypto

import com.samourai.wallet.util.CharSequenceX
import org.bouncycastle.util.encoders.Base64
import com.samourai.wallet.util.StrictJsonScreen
import org.json.JSONException
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Versioned backup envelope.
 *
 * Format 4 is AES-256-GCM with a key from Argon2id and AEAD associated data
 * binding the envelope format, app version, declared network, and KDF profile.
 * Format 3 is the earlier AES-256-GCM format (no AAD) written by 6.0 and 6.1,
 * kept readable so every previously shipped backup still opens.
 * Older legacy envelopes stay readable: version 1 uses the historical PBKDF2
 * count, and every later legacy envelope uses
 * [AESUtil.DefaultPBKDF2HMACSHA256Iterations], the same count export used for
 * that format. [com.samourai.sentinel.util.ExportImportUtil] opens both
 * current and legacy sentinel backups through here so the two decrypt paths
 * cannot pick different counts (#278).
 */
object BackupCodec {

    /** Previous AES-256-GCM format (no AAD), kept readable for 6.0 / 6.1 backups. */
    const val FORMAT_AES_GCM_V3 = 3

    /** Current AES-256-GCM format with AEAD associated data (#793). */
    const val FORMAT_AES_GCM = 4

    private const val KDF_ARGON2ID = "argon2id"
    private const val AES_BLOCK_BYTES = 16
    private const val LEGACY_SALTED_HEADER_LEN = 8
    private const val LEGACY_SALT_LEN = 8
    private const val LEGACY_HEADER_LEN = LEGACY_SALTED_HEADER_LEN + LEGACY_SALT_LEN
    private const val LEGACY_MIN_BYTES = LEGACY_HEADER_LEN + AES_BLOCK_BYTES
    private const val GCM_MIN_BYTES = AesGcm.NONCE_LEN + AesGcm.TAG_BITS / 8
    private val SALTED_PREFIX = "Salted__".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    /** Test-only hook to observe password characters and simulate derivation failures. */
    @Volatile
    private var beforeDeriveForTest: ((CharArray) -> Unit)? = null

    fun backupAad(
        format: Int,
        version: Int,
        declaredNetwork: String?,
        kdf: String,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
    ): ByteArray {
        val network = declaredNetwork ?: ""
        return (
            "sentinel-backup\u0000" +
                "format=$format\u0000" +
                "version=$version\u0000" +
                "network=$network\u0000" +
                "kdf=$kdf\u0000" +
                "m=$memoryKiB\u0000" +
                "t=$iterations\u0000" +
                "p=$parallelism"
            ).toByteArray(Charsets.UTF_8)
    }

    /**
     * #404: optional network declaration for the envelope, written beside
     * format/version/time. Only a unanimous keychain produces a value; a
     * mixed or empty one passes null and nothing is written - absent
     * means absent, readers must not guess.
     *
     * #793: writes format 4 with AEAD associated data binding format,
     * version, declared network, and the KDF profile.
     */
    fun encrypt(
        plaintext: String,
        password: String,
        appVersionCode: Int,
        nowMillis: Long = System.currentTimeMillis(),
        declaredNetwork: String? = null
    ): String {
        if (password.isEmpty()) {
            throw BackupDecryptException("Password is empty")
        }
        val normalizedNetwork = if (declaredNetwork == "mainnet" || declaredNetwork == "testnet") {
            declaredNetwork
        } else {
            null
        }
        val salt = ByteArray(16)
        random.nextBytes(salt)
        val passwordChars = password.toCharArray()
        var derivedKey: ByteArray? = null
        try {
            beforeDeriveForTest?.invoke(passwordChars)
            val key = Argon2Kdf.derive(
                passwordChars,
                salt,
                Argon2Kdf.BACKUP_MEMORY_KIB,
                Argon2Kdf.BACKUP_ITERATIONS,
                Argon2Kdf.BACKUP_PARALLELISM,
                AesGcm.KEY_LEN
            )
            derivedKey = key
            val aad = backupAad(
                format = FORMAT_AES_GCM,
                version = appVersionCode,
                declaredNetwork = normalizedNetwork,
                kdf = KDF_ARGON2ID,
                memoryKiB = Argon2Kdf.BACKUP_MEMORY_KIB,
                iterations = Argon2Kdf.BACKUP_ITERATIONS,
                parallelism = Argon2Kdf.BACKUP_PARALLELISM,
            )
            val blob = AesGcm.encrypt(key, plaintext.toByteArray(Charsets.UTF_8), aad)
            val envelope = JSONObject()
                .put("format", FORMAT_AES_GCM)
                .put("version", appVersionCode)
                .put("time", nowMillis)
            // #404: write-site guard - only the two contract values ever
            // land in the envelope, whatever a future caller passes.
            if (normalizedNetwork != null) {
                envelope.put("network", normalizedNetwork)
            }
            return envelope
                .put("kdf", KDF_ARGON2ID)
                .put("salt", Base64.toBase64String(salt))
                .put("memoryKiB", Argon2Kdf.BACKUP_MEMORY_KIB)
                .put("iterations", Argon2Kdf.BACKUP_ITERATIONS)
                .put("parallelism", Argon2Kdf.BACKUP_PARALLELISM)
                .put("payload", Base64.toBase64String(blob))
                .toString()
        } finally {
            passwordChars.fill('\u0000')
            derivedKey?.fill(0)
        }
    }

    /**
     * Validates a parsed Sentinel backup envelope's structure without requiring
     * the password or running a KDF.
     *
     * Throws [BackupCorruptException] when required fields, KDF parameters,
     * Base64 encoding, OpenSSL "Salted__" header, or cipher/GCM byte lengths
     * are missing, malformed, or truncated.
     */
    fun validateEnvelope(json: JSONObject) {
        val rawPayload = json.opt("payload") as? String
        if (rawPayload.isNullOrEmpty()) {
            throw BackupCorruptException("Invalid payload")
        }
        if (json.has("format")) {
            val format = intField(json, "format")
                ?: throw BackupCorruptException("Invalid backup format")
            if (format != FORMAT_AES_GCM && format != FORMAT_AES_GCM_V3) {
                throw BackupCorruptException("Unsupported backup format")
            }
            validateCurrentEnvelope(json, format, rawPayload)
            return
        }
        validateLegacyEnvelope(json, rawPayload)
    }

    private data class CurrentEnvelopeParams(
        val format: Int,
        val version: Int?,
        val declaredNetwork: String?,
        val kdf: String,
        val memoryKiB: Int,
        val iterations: Int,
        val parallelism: Int,
        val salt: ByteArray,
        val blob: ByteArray,
    )

    private fun validateCurrentEnvelope(json: JSONObject, format: Int, rawPayload: String) {
        parseCurrentEnvelope(json, format, rawPayload)
    }

    private fun parseCurrentEnvelope(
        json: JSONObject,
        format: Int,
        rawPayload: String,
    ): CurrentEnvelopeParams {
        val kdf = json.opt("kdf") as? String
        if (kdf != KDF_ARGON2ID) {
            throw BackupCorruptException("Unsupported backup KDF")
        }
        val memoryKiB = intField(json, "memoryKiB") ?: -1
        val iterations = intField(json, "iterations") ?: -1
        val parallelism = intField(json, "parallelism") ?: -1
        // #793 / #609: allow-list check before any decoding or KDF allocation.
        if (!Argon2Kdf.isAllowedBackupProfile(memoryKiB, iterations, parallelism)) {
            throw BackupCorruptException("Unsupported backup KDF profile")
        }
        val version = intField(json, "version")
        val declaredNetwork = if (json.has("network") && !json.isNull("network")) {
            val net = json.opt("network") as? String
            if (format == FORMAT_AES_GCM && net != "mainnet" && net != "testnet") {
                throw BackupCorruptException("Unsupported backup network")
            }
            net
        } else {
            null
        }
        if (format == FORMAT_AES_GCM && version == null) {
            throw BackupCorruptException("Invalid backup version")
        }
        val rawSalt = json.opt("salt") as? String
            ?: throw BackupCorruptException("Unsupported backup salt")
        val salt = decodeStrictBase64(rawSalt)
        if (salt.size < Argon2Kdf.MIN_SALT_LEN || salt.size > Argon2Kdf.MAX_SALT_LEN) {
            throw BackupCorruptException("Unsupported backup salt")
        }
        val blob = decodeStrictBase64(rawPayload)
        if (blob.size < GCM_MIN_BYTES) {
            throw BackupCorruptException("Truncated backup payload")
        }
        return CurrentEnvelopeParams(
            format = format,
            version = version,
            declaredNetwork = declaredNetwork,
            kdf = kdf,
            memoryKiB = memoryKiB,
            iterations = iterations,
            parallelism = parallelism,
            salt = salt,
            blob = blob,
        )
    }

    private fun validateLegacyEnvelope(json: JSONObject, rawPayload: String) {
        val version = legacyVersionField(json)
            ?: throw BackupCorruptException("Invalid backup version")
        val bytes = decodeStrictBase64(rawPayload)
        if (bytes.size < LEGACY_MIN_BYTES || bytes.size % AES_BLOCK_BYTES != 0) {
            throw BackupCorruptException("Truncated or misaligned backup payload")
        }
        if (version != 1) {
            for (i in SALTED_PREFIX.indices) {
                if (bytes[i] != SALTED_PREFIX[i]) {
                    throw BackupCorruptException("Invalid backup header")
                }
            }
        }
    }

    data class DecryptedEnvelope(
        val plaintext: String,
        val authenticated: Boolean,
    )

    fun decryptEnvelope(envelope: String, password: String): String =
        decryptEnvelopeDetailed(envelope, password).plaintext

    fun decryptEnvelopeDetailed(envelope: String, password: String): DecryptedEnvelope {
        // #575: the envelope is the backup file itself. It is screened
        // iteratively (size, depth, value count, strict syntax) before
        // org.json sees it, so a crafted file cannot recurse the parser
        // into a StackOverflowError, which no catch (Exception) stops.
        val json = try {
            StrictJsonScreen.parseObject(envelope, StrictJsonScreen.BACKUP_MAX_CHARS)
        } catch (e: StrictJsonScreen.Rejected) {
            throw BackupCorruptException("Invalid payload")
        } catch (e: JSONException) {
            throw BackupCorruptException("Invalid payload", e)
        }
        validateEnvelope(json)
        if (password.isEmpty()) {
            throw BackupDecryptException("Password is empty")
        }
        val format = intField(json, "format")
        if (format == FORMAT_AES_GCM || format == FORMAT_AES_GCM_V3) {
            return DecryptedEnvelope(decryptCurrent(json, format, password), authenticated = true)
        }
        return DecryptedEnvelope(
            decryptLegacy(json.getString("payload"), json.getInt("version"), password),
            authenticated = false,
        )
    }

    private fun decryptCurrent(json: JSONObject, format: Int, password: String): String {
        val params = parseCurrentEnvelope(json, format, json.optString("payload"))
        val passwordChars = password.toCharArray()
        var derivedKey: ByteArray? = null
        try {
            beforeDeriveForTest?.invoke(passwordChars)
            val key = Argon2Kdf.derive(
                passwordChars,
                params.salt,
                params.memoryKiB,
                params.iterations,
                params.parallelism,
                AesGcm.KEY_LEN
            )
            derivedKey = key
            val aad = if (params.format == FORMAT_AES_GCM) {
                backupAad(
                    format = params.format,
                    version = params.version!!,
                    declaredNetwork = params.declaredNetwork,
                    kdf = params.kdf,
                    memoryKiB = params.memoryKiB,
                    iterations = params.iterations,
                    parallelism = params.parallelism,
                )
            } else {
                null
            }
            val plain = AesGcm.decrypt(key, params.blob, aad)
            return String(plain, Charsets.UTF_8)
        } catch (e: AuthTagException) {
            throw BackupDecryptException("Authentication check failed", e)
        } finally {
            passwordChars.fill('\u0000')
            derivedKey?.fill(0)
        }
    }

    private fun decryptLegacy(payload: String, version: Int, password: String): String {
        val passwordChars = CharSequenceX(password)
        return try {
            if (version == 1) {
                AESUtil.decrypt(payload, passwordChars, AESUtil.DefaultPBKDF2Iterations)
            } else {
                AESUtil.decryptSHA256(
                    payload,
                    passwordChars,
                    AESUtil.DefaultPBKDF2HMACSHA256Iterations
                )
            }
        } catch (e: Exception) {
            throw BackupDecryptException("Unable to decrypt", e)
        }
    }

    private fun intField(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key)
        return when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
            else -> null
        }
    }

    private fun legacyVersionField(json: JSONObject): Int? {
        if (!json.has("version") || json.isNull("version")) return null
        val value = json.opt("version")
        return when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
            is String -> value.toIntOrNull()
            else -> null
        }
    }

    private fun decodeStrictBase64(value: String): ByteArray {
        val cleaned = buildString(value.length) {
            for (ch in value) {
                if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') append(ch)
            }
        }
        if (cleaned.isEmpty() || cleaned.length % 4 != 0) {
            throw BackupCorruptException("Invalid payload encoding")
        }
        val len = cleaned.length
        for (i in 0 until len) {
            val ch = cleaned[i]
            val isBase64Char = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/'
            if (isBase64Char) continue
            if (ch == '=') {
                if (i < len - 2) throw BackupCorruptException("Invalid payload padding")
                if (i == len - 2 && cleaned[len - 1] != '=') throw BackupCorruptException("Invalid payload padding")
                continue
            }
            throw BackupCorruptException("Invalid payload character")
        }
        if (cleaned[len - 1] == '=') {
            if (cleaned[len - 2] == '=') {
                val idx = base64AlphabetIndex(cleaned[len - 3])
                if ((idx and 0x0F) != 0) throw BackupCorruptException("Invalid payload padding")
            } else {
                val idx = base64AlphabetIndex(cleaned[len - 2])
                if ((idx and 0x03) != 0) throw BackupCorruptException("Invalid payload padding")
            }
        }
        return try {
            Base64.decode(cleaned)
        } catch (e: Exception) {
            throw BackupCorruptException("Invalid payload encoding", e)
        }
    }

    private fun base64AlphabetIndex(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}

open class BackupDecryptException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BackupCorruptException(message: String, cause: Throwable? = null) :
    BackupDecryptException(message, cause)
