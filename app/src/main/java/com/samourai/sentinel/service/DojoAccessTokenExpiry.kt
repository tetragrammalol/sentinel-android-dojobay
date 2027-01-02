package com.samourai.sentinel.service

import android.util.Base64
import com.samourai.sentinel.helpers.SafeJson

/**
 * True when [token] is a JWT whose exp claim is at or before [nowMs].
 * A token that is not a JWT, or has no numeric exp, is treated as not
 * expired, so the existing reaction to a rejected token still applies.
 * The token itself is never logged.
 */
internal fun dojoAccessTokenExpired(token: String, nowMs: Long): Boolean {
    val parts = token.split('.')
    if (parts.size != 3) return false
    return try {
        val payload = String(
            Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
            Charsets.UTF_8,
        )
        val json = SafeJson.parseObject(payload, maxChars = 4_096)
        if (!json.has("exp")) return false
        val exp = json.opt("exp")
        val expSeconds = when (exp) {
            is Number -> exp.toDouble()
            is String -> exp.toDoubleOrNull() ?: return false
            else -> return false
        }
        expSeconds * 1000.0 <= nowMs.toDouble()
    } catch (e: Exception) {
        false
    }
}
