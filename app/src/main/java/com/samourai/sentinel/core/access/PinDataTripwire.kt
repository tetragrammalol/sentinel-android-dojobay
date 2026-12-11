package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.isLegacyOpenSslPayload
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * #790 tripwire: true when any of [records] is stored encrypted on disk,
 * in the current or the previous format.
 *
 * Payloads are only ever written encrypted while a PIN is configured, so
 * encrypted payloads with no PIN data in the preferences mean that data
 * was lost or removed. That state must not be treated as "no PIN": the
 * lock screen and the Export and Erase gates stay, and nothing is
 * written in plaintext over the encrypted files.
 *
 * Reads only the first bytes of each file. A file that cannot be read
 * is not counted.
 */
fun encryptedPayloadOnDisk(records: List<PayloadRecord>): Boolean =
    records.any { isEncryptedOnDisk(it.file) }

private fun isEncryptedOnDisk(file: File): Boolean {
    if (!file.isFile || file.length() == 0L) {
        return false
    }
    val head = try {
        file.inputStream().use { input ->
            val buffer = ByteArray(HEAD_BYTES)
            val read = input.read(buffer)
            if (read <= 0) return false
            String(buffer, 0, read, Charsets.US_ASCII)
        }
    } catch (e: IOException) {
        Timber.w("Could not read the start of %s: %s", file.name, e.javaClass.simpleName)
        return false
    }
    return PayloadCipher.isModern(head) || isLegacyOpenSslPayload(head)
}

private const val HEAD_BYTES = 64
