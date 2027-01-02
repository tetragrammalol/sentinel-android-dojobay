package com.samourai.sentinel.data.db

import com.samourai.wallet.crypto.AesGcm
import org.bouncycastle.util.encoders.Base64

/**
 * On-disk payload armor. The prefix keeps this distinct from OpenSSL
 * "Salted__" payloads and from raw JSON.
 *
 * #793: v2 binds the file name and format version as AES-GCM associated
 * data so a ciphertext cannot be swapped into a different payload slot.
 * v1 payloads remain readable for existing installs.
 */
object PayloadCipher {

    const val PREFIX_V1 = "sentinel-gcm-v1:"
    const val PREFIX = "sentinel-gcm-v2:"

    fun isModern(value: String): Boolean =
        value.startsWith(PREFIX) || value.startsWith(PREFIX_V1)

    fun isV2(value: String): Boolean = value.startsWith(PREFIX)

    internal fun payloadAad(fileName: String): ByteArray {
        require(fileName.isNotEmpty()) { "Payload file name required for AAD" }
        return "sentinel-payload\u0000v2\u0000$fileName".toByteArray(Charsets.UTF_8)
    }

    fun encrypt(plaintext: String, key: ByteArray, fileName: String): String {
        val blob = AesGcm.encrypt(
            key,
            plaintext.toByteArray(Charsets.UTF_8),
            payloadAad(fileName),
        )
        return PREFIX + Base64.toBase64String(blob)
    }

    fun decrypt(value: String, key: ByteArray, fileName: String): String {
        if (value.startsWith(PREFIX)) {
            val blob = Base64.decode(value.substring(PREFIX.length))
            return String(AesGcm.decrypt(key, blob, payloadAad(fileName)), Charsets.UTF_8)
        }
        if (value.startsWith(PREFIX_V1)) {
            val blob = Base64.decode(value.substring(PREFIX_V1.length))
            return String(AesGcm.decrypt(key, blob), Charsets.UTF_8)
        }
        throw IllegalArgumentException("Not a current payload")
    }
}

/** OpenSSL "Salted__" armoring, base64, as written by the previous payload format. */
fun isLegacyOpenSslPayload(value: String): Boolean {
    return value.trimStart().startsWith("U2FsdGVkX1")
}
