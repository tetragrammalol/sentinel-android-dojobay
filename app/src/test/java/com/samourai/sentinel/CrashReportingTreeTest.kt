package com.samourai.sentinel

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrashReportingTreeTest {

    private lateinit var root: File
    private lateinit var logs: File
    private lateinit var tree: Timber.Tree

    @Before
    fun setUp() {
        root = Files.createTempDirectory("crash-reporting-test").toFile()
        logs = File(root, "logs")
        val constructor = Class.forName("com.samourai.sentinel.SentinelApplication${'$'}CrashReportingTree")
            .getDeclaredConstructor(File::class.java)
        constructor.isAccessible = true
        tree = constructor.newInstance(logs) as Timber.Tree
        Timber.plant(tree)
    }

    @After
    fun tearDown() {
        Timber.uproot(tree)
        root.deleteRecursively()
    }

    private fun logAndWait(marker: String): String {
        Timber.e(IllegalStateException(marker))
        val file = File(logs, "error_dump.log")
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            if (file.exists()) {
                val content = file.readText()
                if (content.contains(marker)) return content
            }
            Thread.sleep(20)
        }
        throw AssertionError("crash dump was not written")
    }

    @Test
    fun recreatesEvictedLogDirectoryAndWritesCrashDump() {
        assertTrue(logs.mkdirs())
        logAndWait("synthetic-first-failure")

        assertTrue(logs.deleteRecursively())
        assertFalse(logs.exists())

        val content = logAndWait("synthetic-after-eviction")
        assertTrue(logs.isDirectory)
        assertFalse(content.contains("synthetic-first-failure"))
    }

    @Test
    fun subsequentCrashDumpsAppendToExistingFile() {
        assertFalse(logs.exists())
        logAndWait("synthetic-first-failure")
        val content = logAndWait("synthetic-second-failure")
        assertTrue(content.contains("synthetic-first-failure"))
        assertTrue(content.contains("synthetic-second-failure"))
    }
}
