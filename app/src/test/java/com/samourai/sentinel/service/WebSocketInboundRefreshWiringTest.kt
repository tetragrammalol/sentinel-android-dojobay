package com.samourai.sentinel.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSocketInboundRefreshWiringTest {

    @Test
    fun `socket hints use the application coordinator instead of per-pub jobs`() {
        val handler = source("service/WebSocketHandler.kt")
        val application = source("SentinelApplication.kt")
        val notificationBody = handler
            .substringAfter("private fun showTxNotification")
            .substringBefore("fun dispose()")

        assertTrue(
            notificationBody.contains(
                "inboundRefreshes.request(matchingCollectionIds)",
            ),
        )
        assertFalse(notificationBody.contains("ensureScope().launch"))
        assertFalse(notificationBody.contains("transactionsRepository.fetchFromServer"))

        assertTrue(application.contains("InboundCollectionRefreshCoordinator("))
        assertTrue(application.contains("scope = apiScope"))
        assertTrue(application.contains("transactions.fetchFromServer(id)"))
    }

    private fun source(relative: String): String =
        File("src/main/java/com/samourai/sentinel/$relative").readText()
}
