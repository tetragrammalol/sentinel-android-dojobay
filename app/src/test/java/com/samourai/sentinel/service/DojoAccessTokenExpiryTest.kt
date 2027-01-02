package com.samourai.sentinel.service

import android.app.Application
import android.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The proactive check before the first websocket connect reads only the expiry claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoAccessTokenExpiryTest {

    private fun token(payload: String): String {
        val enc = { s: String -> Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
        return enc("{\"alg\":\"HS256\"}") + "." + enc(payload) + ".signature"
    }

    @Test
    fun `an expired token needs renewal`() {
        assertTrue(dojoAccessTokenExpired(token("{\"exp\":1000}"), 2_000_000L))
        assertTrue(dojoAccessTokenExpired(token("{\"exp\":1000}"), 1_000_000L))
    }

    @Test
    fun `a token that is still valid does not need renewal`() {
        assertFalse(dojoAccessTokenExpired(token("{\"exp\":3000}"), 2_000_000L))
    }

    @Test
    fun `a token without a readable expiry is left to the existing rejection handling`() {
        assertFalse(dojoAccessTokenExpired(token("{\"sub\":\"x\"}"), 2_000_000L))
        assertFalse(dojoAccessTokenExpired("not-a-jwt", 2_000_000L))
        assertFalse(dojoAccessTokenExpired("", 2_000_000L))
        assertFalse(dojoAccessTokenExpired("a.!!!.c", 2_000_000L))
    }
}
