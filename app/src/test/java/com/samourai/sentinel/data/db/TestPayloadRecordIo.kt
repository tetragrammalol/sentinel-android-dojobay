package com.samourai.sentinel.data.db

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Collections

/**
 * File operations for [PayloadRecord] tests: real disk operations, with
 * optional faults per step and a log of the order in which renames, folder
 * syncs and unlinks happened.
 */
internal class TestPayloadRecordIo : PayloadRecordIo {

    @Volatile
    var hook: ((PayloadRecord.RewriteStep, File) -> Unit)? = null

    /** Returns the rename result to use instead of a real rename, or null for a real one. */
    @Volatile
    var renameOverride: ((File, File) -> Boolean?)? = null

    /** Returns the unlink result to use instead of a real unlink, or null for a real one. */
    @Volatile
    var deleteOverride: ((File) -> Boolean?)? = null

    @Volatile
    var failDirectorySync = false

    val events: MutableList<String> = Collections.synchronizedList(ArrayList())

    fun record(name: String, dir: File) = PayloadRecord(dir.absolutePath, name, this)

    override fun beforeStep(step: PayloadRecord.RewriteStep, file: File) {
        hook?.invoke(step, file)
    }

    override fun rename(from: File, to: File): Boolean {
        val result = renameOverride?.invoke(from, to) ?: from.renameTo(to)
        events.add("rename ${from.name} -> ${to.name} $result")
        return result
    }

    override fun delete(file: File): Boolean {
        val result = deleteOverride?.invoke(file) ?: file.delete()
        events.add("delete ${file.name} $result")
        return result
    }

    override fun syncDirectory(dir: File) {
        if (failDirectorySync) {
            events.add("sync folder failed")
            throw IOException("fsync: I/O error")
        }
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        events.add("sync folder")
    }

    fun reset() {
        hook = null
        renameOverride = null
        deleteOverride = null
        failDirectorySync = false
        events.clear()
    }
}
