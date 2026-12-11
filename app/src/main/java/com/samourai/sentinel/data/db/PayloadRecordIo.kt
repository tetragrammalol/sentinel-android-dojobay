package com.samourai.sentinel.data.db

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * #786: the file operations of a protected rewrite that tests need to fail
 * or observe. Production uses [PlatformPayloadRecordIo]; tests pass their own
 * through the internal [PayloadRecord] constructor, so no test hook lives in
 * the production class.
 */
internal interface PayloadRecordIo {

    /** Called before each step of a protected rewrite or leftover cleanup. */
    fun beforeStep(step: PayloadRecord.RewriteStep, file: File) {}

    fun rename(from: File, to: File): Boolean = from.renameTo(to)

    fun delete(file: File): Boolean = file.delete()

    /**
     * Makes renames and unlinks inside [dir] durable (fsync of the folder).
     * Throws [IOException] when that could not be confirmed.
     */
    fun syncDirectory(dir: File)
}

internal object PlatformPayloadRecordIo : PayloadRecordIo {

    override fun syncDirectory(dir: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            syncWithChannel(dir)
        } else {
            syncWithOs(dir)
        }
    }

    /** The pattern the platform's own lock settings storage uses for folders. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun syncWithChannel(dir: File) {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun syncWithOs(dir: File) {
        try {
            val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (e: ErrnoException) {
            throw IOException("Could not sync ${dir.name}", e)
        }
    }
}
