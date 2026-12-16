package com.samourai.sentinel.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #780: the activity retry stays on importXpub, does not clear the
 * pairing, and does not pace. The round itself does not log.
 */
class RetryFailedPathsSourceTest {

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File("app/$relative")).first { it.isFile }
        return file.readText()
    }

    @Test
    fun `retry uses the failed set and the existing import call`() {
        val activity = source("src/main/java/com/samourai/sentinel/ui/settings/NetworkActivity.kt")
        val retry = activity.substringAfter("private fun retryFailedPaths()")
            .substringBefore("private suspend fun registerOne")
        val registerOne = activity.substringAfter("private suspend fun registerOne")
            .substringBefore("\n    // #409")
        assertTrue(retry.contains("claimRetry()"))
        assertTrue(retry.contains("registerListedPaths("))
        assertTrue(retry.contains("retry = true"))
        assertTrue(retry.contains("registerOne(it.pubKey, it.purpose)"))
        assertFalse(retry.contains("collectionsSnapshot"))
        assertFalse(retry.contains("clearDojo"))
        assertFalse(retry.contains("removeDojo"))
        assertFalse(retry.contains("unpair"))
        assertFalse(retry.contains("delay("))
        assertFalse(retry.contains("Thread.sleep"))
        // An escaped failure logs only the exception class. The throwable
        // itself can carry the request URL.
        assertFalse(retry.contains("Timber.e(t"))
        assertFalse(retry.contains("Timber.d"))
        assertTrue(retry.contains("t.javaClass.simpleName"))

        assertTrue(registerOne.contains("importXpub(pubKey, purpose)"))
        assertTrue(registerOne.contains("classifyXpubRegistration"))
        assertTrue(registerOne.contains("classifyXpubFailure"))
        assertFalse(registerOne.contains("Timber"))
        assertFalse(registerOne.contains("clearDojo"))
        assertFalse(registerOne.contains("delay("))
    }

    @Test
    fun `the round does not log paths or pace calls`() {
        val round = source("src/main/java/com/samourai/sentinel/ui/settings/XpubRegistrationRound.kt")
        assertFalse(round.contains("Timber"))
        assertFalse(round.contains("Log."))
        assertFalse(round.contains("delay("))
        assertFalse(round.contains("Thread.sleep"))
        assertFalse(round.contains("clearDojo"))
        assertTrue(round.contains("noteRetrySuccess"))
        assertTrue(round.contains("noteFailed"))
    }
}
