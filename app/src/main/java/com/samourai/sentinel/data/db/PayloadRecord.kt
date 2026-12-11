package com.samourai.sentinel.data.db

import com.google.gson.reflect.TypeToken
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.helpers.toJSON
import com.samourai.sentinel.ui.utils.logThreadInfo
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.util.CharSequenceX
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Raised when an existing payload file could not be decrypted or parsed.
 *
 * This is deliberately distinct from "the payload is empty". Conflating the two
 * was the root cause of wallets being silently erased: a failed decrypt looked
 * exactly like "the user has zero collections", and that empty state was then
 * written back over the real data.
 */
class PayloadReadException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * For managing encrypted and non encrypted app payload files
 * this includes info like collections and its related pubKeys
 * Class itself will handle encryption and decryption when the pin code is set
 */
class PayloadRecord(private val location: String, val name: String) {

    companion object {
        /**
         * Per-path write locks. Multiple repositories can hold different
         * PayloadRecord instances pointing at the same file, so the lock
         * must key on the file, never on the instance.
         */
        private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(target: File): ReentrantLock =
            fileLocks.computeIfAbsent(target.absolutePath) { ReentrantLock() }

        /**
         * Test-only fault injection for [rewriteProtected] and
         * [dropUnprotectedLeftovers]. Called with the step that is about to
         * run, so a test can throw there to model a failed disk operation or
         * an abrupt stop. Always null outside tests.
         */
        @Volatile
        internal var faultHookForTest: ((RewriteStep, File) -> Unit)? = null
    }

    /** Steps of a protected rewrite, in order. */
    internal enum class RewriteStep {
        STAGE_WRITE,
        STAGE_VERIFY,
        REPLACE,
        REPLACE_VERIFY,
        DROP_BACKUP,
        SWEEP_TEMP,
        SWEEP_BACKUP,
    }

    private fun fault(step: RewriteStep) {
        faultHookForTest?.invoke(step, file)
    }

    val file = File("${this.location}${File.separatorChar}$name")

    /** Rotated copy of the last known-good payload, used for recovery. */
    private val backupFile = File("${this.location}${File.separatorChar}$name.bak")

    private val tempFile = File("${this.location}${File.separatorChar}$name.tmp")

    /**
     * #208: deletes every on-disk copy of this payload - primary, rotated
     * backup, and any staged temp file. clearDojo previously removed only
     * the primary, leaving the .bak (which still holds the pairing payload
     * and its node API key) on disk after a Dojo removal or network switch.
     *
     * Holds the same per-path lock writeToFile holds, so a delete cannot
     * interleave with a concurrent write's rename-over. Returns true when
     * nothing remains afterward; an absent file counts as gone - deleting
     * a payload that never existed is a no-op success, not an error.
     */
    fun deleteAll(): Boolean {
        lockFor(file).withLock {
            file.delete()
            backupFile.delete()
            tempFile.delete()
        }
        return !file.exists() && !backupFile.exists() && !tempFile.exists()
    }

    inline fun <reified T> write(value: T, replace: Boolean = false) {
        logThreadInfo("Record write")
        if (file.exists()) {
            if (replace) {
                val data = this.read<T>()
                if (data is ArrayList<*>) {
                    (data as ArrayList<*>).addAll(value as Collection<Nothing>)
                    writeToFile(data.toJSON().toString())
                } else {
                    if (value != null) {
                        writeToFile(value.toJSON().toString())
                    }
                }
            } else {
                writeToFile(value?.toJSON().toString())
            }
        } else {
            if (value != null) {
                writeToFile(value.toJSON().toString())
            }
        }
    }

    /**
     * Lenient read. Returns null both when the file is absent and when it cannot
     * be decoded.
     *
     * Prefer [readOrThrow] for any caller that would otherwise treat null as
     * "empty" and persist that assumption.
     */
    inline fun <reified T> read(): T? {
        val itemType = object : TypeToken<T>() {}.type
        return if (file.exists()) {
            try {
                val string = decrypt(file.readText())
                return fromJSON<T>(string, itemType)
            } catch (e: Exception) {
                Timber.e(e)
                null
            }
        } else {
            null
        }
    }

    /**
     * Strict read.
     *
     * - Returns null only when no payload has ever been written.
     * - Throws [PayloadReadException] when a payload exists but cannot be
     *   decrypted or parsed, after attempting to fall back to the `.bak` copy.
     */
    inline fun <reified T> readOrThrow(): T? {
        val itemType = object : TypeToken<T>() {}.type
        if (!file.exists()) return null

        val raw = try {
            file.readText()
        } catch (e: Exception) {
            throw PayloadReadException("Unable to read $name", e)
        }

        // An empty file is treated as corrupt rather than as "no data", since a
        // successful write always produces at least a JSON literal.
        if (raw.isNotBlank()) {
            try {
                val decrypted = decrypt(raw)
                val parsed = fromJSON<T>(decrypted, itemType)
                if (parsed != null) return parsed
            } catch (e: Exception) {
                Timber.e(e, "Primary payload $name unreadable, attempting backup")
            }
        }

        // Primary is unusable. Try the last known-good backup before giving up.
        val recovered = tryReadBackup<T>(itemType)
        if (recovered != null) {
            Timber.w("Recovered $name from backup")
            return recovered
        }

        throw PayloadReadException(
            "Payload $name exists but could not be decrypted or parsed. " +
                "Refusing to treat this as empty data."
        )
    }

    /** @suppress internal helper for [readOrThrow] */
    inline fun <reified T> tryReadBackup(itemType: java.lang.reflect.Type): T? {
        val backup = File("${location()}${File.separatorChar}$name.bak")
        if (!backup.exists()) return null
        return try {
            fromJSON<T>(decrypt(backup.readText()), itemType)
        } catch (e: Exception) {
            Timber.e(e, "Backup for $name also unreadable")
            null
        }
    }

    /** @suppress exposes the private location for inline functions */
    fun location(): String = location

    /**
     * Atomically persists [value].
     *
     * Writes to a temp file, then renames over the target. `File.writeText`
     * truncates in place, so a failure partway through a direct write could
     * leave a truncated or empty payload - which previously presented as
     * "all wallets deleted".
     *
     * [keepBackup] copies the current file to `.bak` first. PIN removal
     * passes false so the previous ciphertext is not left beside the
     * plaintext file.
     */
    fun writeToFile(value: String, keepBackup: Boolean = true) {
        // Serialize all writers to the same file. Without this, two
        // concurrent writers share the fixed-name tmp file: one rename
        // consumes it and the other's fallback copy then crashes with
        // NoSuchFileException (seen post-update on fee.payload).
        lockFor(file).withLock {
            val encrypted = encrypt(value)

            if (!file.parentFile.exists()) {
                file.parentFile.mkdirs()
            }

            // Preserve the current good payload before we touch anything.
            if (keepBackup && file.exists() && file.length() > 0) {
                try {
                    file.copyTo(backupFile, overwrite = true)
                } catch (e: Exception) {
                    Timber.e(e, "Could not refresh backup for $name")
                }
            }

            try {
                tempFile.writeText(encrypted)

                // Verify the temp file is readable before we let it replace the original.
                if (tempFile.readText() != encrypted) {
                    throw PayloadReadException("Verification of staged write for $name failed")
                }

                if (!tempFile.renameTo(file)) {
                    // renameTo can fail across some filesystems; fall back to
                    // a copy. The tmp file legitimately no longer exists only
                    // if another (now serialized) writer consumed it.
                    if (tempFile.exists()) {
                        tempFile.copyTo(file, overwrite = true)
                        tempFile.delete()
                    } else if (!file.exists()) {
                        throw PayloadReadException(
                            "Unable to write $name: staging file vanished"
                        )
                    }
                }
                if (!keepBackup) {
                    backupFile.delete()
                }
            } catch (e: Exception) {
                tempFile.delete()
                if (e is PayloadReadException) throw e
                throw PayloadReadException("Unable to write $name", e)
            }
        }
    }

    /**
     * #786: rewrite used when a PIN is enabled or a previous format is
     * migrated to the current one (keepBackup=false).
     *
     * The file being replaced is plaintext or the previous format, so it
     * is never copied to `.bak`. The order keeps one readable copy at
     * every point:
     *
     * 1. Stage the encrypted bytes in `.tmp` and prove they decrypt back
     *    to [value] with the unlocked data key.
     * 2. Rename `.tmp` over the primary. This is atomic, and there is no
     *    copy fallback, so a failed rename leaves the old primary as it was.
     * 3. Prove the primary now decrypts to [value].
     * 4. Only then remove `.bak` (it may hold the old plaintext or
     *    previous-format bytes) and any stale `.tmp`.
     *
     * A failure in steps 1 to 3 throws [PayloadReadException] and leaves
     * `.bak` untouched. A failure to remove `.bak` in step 4 is logged and
     * retried by [dropUnprotectedLeftovers] on the next unlock.
     *
     * Ordinary writes keep using [writeToFile] and its `.bak` rotation.
     */
    fun rewriteProtected(value: String) {
        lockFor(file).withLock {
            val encrypted = encrypt(value)
            if (!PayloadCipher.isModern(encrypted)) {
                throw PayloadReadException("Refusing to rewrite $name without the data key")
            }
            try {
                file.parentFile?.mkdirs()
                fault(RewriteStep.STAGE_WRITE)
                tempFile.writeText(encrypted)
                fault(RewriteStep.STAGE_VERIFY)
                val staged = tempFile.readText()
                if (staged != encrypted || decrypt(staged) != value) {
                    throw PayloadReadException("Verification of staged rewrite for $name failed")
                }
                fault(RewriteStep.REPLACE)
                if (!tempFile.renameTo(file)) {
                    throw PayloadReadException("Unable to replace $name")
                }
            } catch (e: Exception) {
                tempFile.delete()
                if (e is PayloadReadException) throw e
                throw PayloadReadException("Unable to rewrite $name", e)
            }
            val written = try {
                fault(RewriteStep.REPLACE_VERIFY)
                decrypt(file.readText())
            } catch (e: Exception) {
                throw PayloadReadException("Rewritten $name could not be read back", e)
            }
            if (written != value) {
                throw PayloadReadException("Rewritten $name did not read back")
            }
            try {
                fault(RewriteStep.DROP_BACKUP)
                if (backupFile.exists() && !backupFile.delete()) {
                    Timber.w("Could not remove the previous backup of $name")
                }
                tempFile.delete()
            } catch (e: IOException) {
                Timber.w(e, "Could not remove the previous backup of $name")
            } catch (e: SecurityException) {
                Timber.w(e, "Could not remove the previous backup of $name")
            }
        }
    }

    /**
     * #786: removes copies that earlier versions could leave beside a
     * protected payload: a `.bak` that is plaintext or in the previous
     * format (PIN enable and migration used to rotate the unprotected file
     * into `.bak`), and any stale `.tmp`.
     *
     * Runs only after the live file has been proven to decrypt with the
     * unlocked data key, so it never removes the only readable copy. A
     * `.bak` already in the current format is kept: it is the normal
     * recovery copy. Safe to call on every unlock; once nothing is left it
     * only checks that `.bak` and `.tmp` are absent or current.
     *
     * Returns true when no unprotected leftover remains.
     */
    fun dropUnprotectedLeftovers(): Boolean {
        lockFor(file).withLock {
            if (!backupFile.exists() && !tempFile.exists()) return true
            val liveReadable = try {
                file.isFile && file.length() > 0 && file.readText().let {
                    PayloadCipher.isModern(it) && decrypt(it).isNotEmpty()
                }
            } catch (e: Exception) {
                false
            }
            if (!liveReadable) {
                // The leftover may be the only readable copy.
                return false
            }
            try {
                fault(RewriteStep.SWEEP_TEMP)
                // .tmp is never read; the lock means no write is staging it.
                if (tempFile.exists()) tempFile.delete()
                fault(RewriteStep.SWEEP_BACKUP)
                if (backupFile.exists() && !isCurrentFormat(backupFile)) {
                    backupFile.delete()
                }
            } catch (e: IOException) {
                Timber.w(e, "Could not remove leftovers of $name")
            } catch (e: SecurityException) {
                Timber.w(e, "Could not remove leftovers of $name")
            }
            return !tempFile.exists() && !(backupFile.exists() && !isCurrentFormat(backupFile))
        }
    }

    private fun isCurrentFormat(target: File): Boolean {
        return try {
            PayloadCipher.isModern(target.readText())
        } catch (e: IOException) {
            false
        }
    }

    private fun encrypt(value: String): String {
        val access = AccessFactory.getInstance(null)
        val key = access.dataKey
        if (key != null && key.isNotEmpty()) {
            return PayloadCipher.encrypt(value, key)
        }
        // A PIN-configured process writes with the data key. The previous
        // format is still readable, but new bytes are not written that way.
        if (access.isPinProtected || !access.pin.isNullOrEmpty()) {
            throw PayloadReadException(
                "Refusing to write $name without the data key while a PIN is configured"
            )
        }
        return value
    }

    fun decrypt(value: String): String {
        val access = AccessFactory.getInstance(null)
        if (PayloadCipher.isModern(value)) {
            val key = access.dataKey
            if (key == null || key.isEmpty()) {
                throw PayloadReadException(
                    "Payload $name is encrypted but the data key is not unlocked"
                )
            }
            return PayloadCipher.decrypt(value, key)
        }
        if (isLegacyOpenSslPayload(value)) {
            val pin = access.pin
            if (pin.isNullOrEmpty()) {
                throw PayloadReadException(
                    "Payload $name is encrypted but the PIN is not unlocked"
                )
            }
            return AESUtil.decryptSHA256(value, CharSequenceX(pin), AESUtil.DefaultPBKDF2HMACSHA256Iterations)
        }
        if (access.isPinProtected || access.dataKey != null) {
            throw PayloadReadException(
                "Refusing to read an unprotected $name while a PIN is configured"
            )
        }
        return value
    }

}
