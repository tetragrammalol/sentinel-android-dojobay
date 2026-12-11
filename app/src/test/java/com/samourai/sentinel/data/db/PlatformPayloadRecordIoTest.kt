package com.samourai.sentinel.data.db

import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

/** #786: the folder sync used on Android 8 and later. */
class PlatformPayloadRecordIoTest {

    @Test
    fun folderSyncRunsOnAnExistingFolder() {
        val dir = File.createTempFile("payload-sync-", "")
        dir.delete()
        dir.mkdirs()
        File(dir, "collections.payload").writeText("{}")
        PlatformPayloadRecordIo.syncWithChannel(dir)
    }

    @Test
    fun folderSyncReportsAMissingFolder() {
        val dir = File(File.createTempFile("payload-sync-", "").also { it.delete() }, "gone")
        try {
            PlatformPayloadRecordIo.syncWithChannel(dir)
            fail("a missing folder was reported as synced")
        } catch (e: IOException) {
            // expected: the rewrite then keeps .bak
        }
    }
}
