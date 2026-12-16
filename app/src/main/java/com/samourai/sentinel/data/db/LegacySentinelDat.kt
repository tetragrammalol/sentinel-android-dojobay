package com.samourai.sentinel.data.db

import android.content.Context
import com.samourai.sentinel.core.access.AccessFactory
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * #817: the older app's `sentinel.dat`, in `getDir("wallet")` (the
 * `app_wallet` directory beside `files/`).
 *
 * It is plain JSON: tracked xpubs and addresses, with their labels.
 * Postponing migration leaves the file so the user can import it later.
 * We do not delete it until they import, start fresh, or erase the wallet.
 * When a PIN is in use, the plaintext is replaced with the same
 * `sentinel-gcm-v1` armor as the payloads, and no plaintext copy is kept
 * beside it.
 */
internal class LegacySentinelDat(
    val file: File,
    private val io: PayloadRecordIo = PlatformPayloadRecordIo,
) {

    private val tempFile = File(file.path + ".tmp")

    /** True when the file is still holding wallet data (plain or encrypted). */
    fun isWaiting(): Boolean {
        return try {
            file.isFile && file.length() > 0L
        } catch (e: SecurityException) {
            false
        }
    }

    /**
     * True only when the bytes were read and are not the current payload
     * format. An empty, missing, encrypted, or unreadable file is not
     * confirmed plaintext.
     */
    fun isPlaintext(): Boolean = readForm() == LegacyDatForm.PLAINTEXT

    /**
     * What is actually on disk. An [LegacyDatForm.UNREADABLE] file is not
     * treated as protected and is not treated as plaintext.
     */
    fun readForm(): LegacyDatForm {
        if (!isWaiting()) return LegacyDatForm.MISSING
        return try {
            if (PayloadCipher.isModern(file.readText())) {
                LegacyDatForm.PROTECTED
            } else {
                LegacyDatForm.PLAINTEXT
            }
        } catch (e: IOException) {
            LegacyDatForm.UNREADABLE
        } catch (e: SecurityException) {
            LegacyDatForm.UNREADABLE
        }
    }

    /**
     * JSON text. A file already in the current format is decrypted with
     * [key]. Plaintext is returned as it is, so an import can still proceed
     * when encryption has not happened yet.
     */
    fun readPlain(key: ByteArray?): String = locked {
        val raw = file.readText()
        if (!PayloadCipher.isModern(raw)) {
            return@locked raw
        }
        if (key == null || key.isEmpty()) {
            throw PayloadReadException(
                "Old wallet file is encrypted but the data key is not unlocked"
            )
        }
        PayloadCipher.decrypt(raw, key)
    }

    /**
     * Replaces plaintext with the current payload armor under [key].
     * Already-encrypted bytes that open with [key] are left as they are.
     * Returns false when plaintext is still on disk. Never removes the
     * only copy: a failed replace leaves the previous bytes in place.
     */
    fun protect(key: ByteArray): Boolean = locked {
        if (key.isEmpty()) {
            return@locked !isPlaintext()
        }
        try {
            if (!file.exists() || file.length() == 0L) {
                val stagedGone = discardTemp()
                if (file.exists() && file.length() == 0L) io.delete(file)
                return@locked stagedGone
            }
            val raw = file.readText()
            if (PayloadCipher.isModern(raw)) {
                return@locked try {
                    PayloadCipher.decrypt(raw, key)
                    discardTemp()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w("Old wallet file did not open with the data key")
                    false
                }
            }
            val encrypted = PayloadCipher.encrypt(raw, key)
            replaceContents(raw, encrypted) { text ->
                text == encrypted && PayloadCipher.decrypt(text, key) == raw
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not protect the old wallet file")
            discardTemp()
            false
        }
    }

    /**
     * Writes the plaintext back when PIN protection is removed, so the
     * file stays importable after the data key is gone. Returns false
     * when encrypted bytes are still the copy on disk.
     */
    fun release(key: ByteArray): Boolean = locked {
        if (key.isEmpty()) {
            return@locked !isEncrypted()
        }
        try {
            if (!file.exists() || file.length() == 0L) return@locked true
            val raw = file.readText()
            if (!PayloadCipher.isModern(raw)) return@locked true
            val plain = PayloadCipher.decrypt(raw, key)
            replaceContents(raw, plain) { it == plain }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not store the old wallet file in the clear")
            discardTemp()
            false
        }
    }

    /**
     * Removes the file. When the unlink fails, the file is emptied in
     * place (that needs write access to the file only) and the unlink is
     * tried again. The staged `.tmp` is removed the same way, so a copy
     * from an interrupted replace does not stay behind.
     *
     * Returns true when no content remains. An empty file that could not
     * be unlinked still counts: there is nothing left to import.
     */
    fun remove(): Boolean = locked {
        drop(file) && drop(tempFile)
    }

    private fun isEncrypted(): Boolean {
        if (!isWaiting()) return false
        return try {
            PayloadCipher.isModern(file.readText())
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Stages [staged] beside the primary, checks it, then renames it over
     * the primary. There is no copy fallback and no `.bak`: a failed rename
     * leaves the previous bytes as the only copy.
     */
    private fun replaceContents(
        expectedRaw: String,
        staged: String,
        accept: (String) -> Boolean,
    ): Boolean {
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(tempFile).use { out ->
                out.write(staged.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            io.syncFile(tempFile)
            if (!accept(tempFile.readText())) {
                discardTemp()
                return false
            }
            if (!file.isFile || file.readText() != expectedRaw) {
                discardTemp()
                return false
            }
            if (!io.rename(tempFile, file)) {
                discardTemp()
                return false
            }
        } catch (e: CancellationException) {
            discardTemp()
            throw e
        } catch (e: Exception) {
            discardTemp()
            Timber.w(e, "Could not replace the old wallet file")
            return false
        }
        if (tempFile.exists()) discardTemp()
        val written = try {
            file.readText()
        } catch (e: IOException) {
            return false
        }
        if (!accept(written)) return false
        syncFolderBestEffort()
        return true
    }

    /** Drops a staged copy. A failed unlink is emptied, same as [remove]. */
    private fun discardTemp(): Boolean = drop(tempFile)

    /** True when [target] is gone or empty. */
    private fun drop(target: File): Boolean {
        if (!target.exists()) return true
        if (io.delete(target)) {
            syncFolderBestEffort()
            return !target.exists()
        }
        try {
            // Truncate, then make the empty size durable before the retry.
            FileOutputStream(target, false).use { it.fd.sync() }
        } catch (e: IOException) {
            Timber.w(e, "Could not empty ${target.name}")
        }
        if (io.delete(target)) {
            syncFolderBestEffort()
            return !target.exists()
        }
        return !target.exists() || target.length() == 0L
    }

    private fun syncFolderBestEffort() {
        val dir = file.absoluteFile.parentFile ?: return
        try {
            io.syncDirectory(dir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not sync the old wallet folder")
        }
    }

    private inline fun <T> locked(block: () -> T): T = lockFor(file).withLock(block)

    companion object {
        const val FILE_NAME = "sentinel.dat"

        private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(target: File): ReentrantLock =
            fileLocks.computeIfAbsent(target.absolutePath) { ReentrantLock() }
    }
}

/** The file `getDir("wallet")` holds, created if the directory is missing. */
internal fun Context.openLegacySentinelDat(): LegacySentinelDat {
    val dir = getDir("wallet", Context.MODE_PRIVATE)
    return LegacySentinelDat(File(dir, LegacySentinelDat.FILE_NAME))
}

/**
 * Same path as [Context.getDir] for `"wallet"`, from the `files/`
 * directory callers already hold. `getDir("wallet")` is `app_wallet`
 * beside `files/`.
 */
internal fun legacySentinelBesideFiles(filesDir: File): File {
    val parent = filesDir.parentFile ?: filesDir
    return File(parent, "app_wallet/${LegacySentinelDat.FILE_NAME}")
}

/**
 * #817: the user left the migration screen. The file stays so they can
 * import it later. When [dataKey] is set, the plaintext is replaced with
 * the current payload armor. Returns true when no plaintext is left.
 */
internal fun postponeLegacyMigration(dat: LegacySentinelDat, dataKey: ByteArray?): Boolean {
    if (dataKey != null && dataKey.isNotEmpty()) {
        return dat.protect(dataKey)
    }
    // No key: plaintext is expected to remain. Unreadable is not plaintext
    // we can confirm, and it is not something we can encrypt.
    return dat.readForm() != LegacyDatForm.PLAINTEXT
}

/**
 * #817: a restore that just installed a PIN has the data key in memory.
 * Encrypt the old file now. Returns false when confirmed plaintext remains.
 */
internal fun protectLegacySentinelNow(dat: LegacySentinelDat): Boolean {
    val key = AccessFactory.getInstance(null).dataKey
    if (key == null || key.isEmpty()) {
        return dat.readForm() != LegacyDatForm.PLAINTEXT
    }
    return dat.protect(key)
}

/** What Settings should say about an old `sentinel.dat` that is still present. */
internal enum class LegacySentinelNotice {
    HIDDEN,
    /** Encrypted, or otherwise not plaintext. Do not say it is in the clear. */
    WAITING,
    /** Plaintext, and no PIN is set. Say it is in the clear. */
    WAITING_IN_CLEAR,
    /** Plaintext while a PIN is set. The PIN does not cover it yet. */
    WAITING_IN_CLEAR_UNCOVERED,
}

internal fun legacySentinelNotice(
    form: LegacyDatForm,
    pinConfigured: Boolean,
): LegacySentinelNotice = when (form) {
    LegacyDatForm.MISSING -> LegacySentinelNotice.HIDDEN
    // Unreadable is not "in the clear" and is not "the PIN does not cover it".
    LegacyDatForm.UNREADABLE -> LegacySentinelNotice.WAITING
    LegacyDatForm.PROTECTED -> LegacySentinelNotice.WAITING
    LegacyDatForm.PLAINTEXT -> if (pinConfigured) {
        LegacySentinelNotice.WAITING_IN_CLEAR_UNCOVERED
    } else {
        LegacySentinelNotice.WAITING_IN_CLEAR
    }
}

/**
 * #817: what remains if the user leaves migration before import or
 * start fresh. Protected is only claimed when a PIN is configured and
 * the file is already in the current armor, or plaintext that [willEncrypt]
 * will replace. An unreadable file is unknown: we do not claim a PIN
 * protects it.
 */
internal enum class LegacyMigrationLeave {
    /** Nothing left to keep. Leave without asking. */
    NOT_WAITING,
    /** The file will remain unencrypted. */
    REMAINS_IN_CLEAR,
    /** A PIN is configured and the file is or will be in the current armor. */
    REMAINS_PROTECTED,
    /** The file could not be read, or it is armored with no PIN configured. */
    REMAINS_UNKNOWN,
}

internal fun legacyMigrationLeave(
    form: LegacyDatForm,
    pinConfigured: Boolean,
    willEncrypt: Boolean,
): LegacyMigrationLeave = when (form) {
    LegacyDatForm.MISSING -> LegacyMigrationLeave.NOT_WAITING
    LegacyDatForm.UNREADABLE -> LegacyMigrationLeave.REMAINS_UNKNOWN
    LegacyDatForm.PLAINTEXT ->
        if (pinConfigured && willEncrypt) {
            LegacyMigrationLeave.REMAINS_PROTECTED
        } else {
            LegacyMigrationLeave.REMAINS_IN_CLEAR
        }
    LegacyDatForm.PROTECTED ->
        if (pinConfigured) {
            LegacyMigrationLeave.REMAINS_PROTECTED
        } else {
            LegacyMigrationLeave.REMAINS_UNKNOWN
        }
}

/** What a read of `sentinel.dat` found. */
internal enum class LegacyDatForm {
    MISSING,
    PLAINTEXT,
    PROTECTED,
    UNREADABLE,
}
