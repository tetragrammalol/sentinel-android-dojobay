package com.samourai.sentinel.ui.settings

import org.json.JSONObject

/**
 * #825: shape-only check for a Sentinel backup envelope pasted into the
 * password field. Cheap string inspection on purpose: it runs from the
 * password watcher on Main, so it must not parse. It does not validate
 * the envelope - [ImportBackUpActivity.validatePayload] still does that
 * after the text is moved to the backup box.
 *
 * Whole field only: after dropping leading and trailing whitespace and
 * invisible characters (byte order mark, zero-width space and other
 * Unicode format characters, which a copied backup can carry), the text
 * must start with `{`, carry `"payload"`, and carry at least one
 * envelope marker (`format`, `time`, `version`, `external`). A
 * complete envelope ends with `}`. A tail-truncated envelope that lost
 * its closing `}` still counts, so it is moved and then reported
 * damaged. A password that merely looks like JSON
 * (`{"payload":"x"}`, or braces and quotes in ordinary text) stays a
 * password. Nothing here logs.
 */
internal fun looksLikeBackupEnvelope(text: String): Boolean {
    val trimmed = stripBackupEnvelopeEdges(text)
    if (trimmed.length < 2) return false
    if (!trimmed.startsWith("{")) return false
    if (!trimmed.contains("\"payload\"")) return false
    val hasMarker = trimmed.contains("\"format\"") ||
        trimmed.contains("\"time\"") ||
        trimmed.contains("\"version\"") ||
        trimmed.contains("\"external\"")
    if (!hasMarker) return false
    // Complete envelope, or a tail-truncated one whose top-level object
    // never closes, even when a nested object inside it already closed.
    return trimmed.endsWith("}") || topLevelObjectLeftOpen(trimmed)
}

/**
 * True when the text starts an object that is never closed: scanning
 * outside strings, the brace depth never returns to zero. A nested
 * object that closed earlier does not count as the end. A complete
 * object followed by other text does close, so it is not truncated.
 * String contents and escaped quotes are skipped. Parse-free.
 */
private fun topLevelObjectLeftOpen(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth <= 0) return false
            }
        }
    }
    return depth > 0
}

private val BASE64_TEXT = Regex("^[A-Za-z0-9+/]+={0,2}$")

/**
 * Structural check for a pairing envelope moved out of the password
 * field. Pairing envelopes are not checked by BackupCodec, so without
 * this an envelope-shaped password such as
 * {"external":true,"payload":"x"} would be armed as a pairing
 * envelope. A real pairing payload is the Base64 text written by
 * AESUtil: a 16 byte IV followed by whole 16 byte AES blocks. The
 * password itself is not needed. Paste, file pick and scan keep their
 * existing pairing classification.
 */
internal fun looksLikePairingCiphertext(json: JSONObject): Boolean {
    val payload = json.opt("payload") as? String ?: return false
    if (payload.length < 44 || payload.length % 4 != 0) return false
    if (!BASE64_TEXT.matches(payload)) return false
    val padding = payload.countTrailingPadding()
    val bytes = payload.length / 4 * 3 - padding
    return bytes >= 32 && bytes % 16 == 0
}

private fun String.countTrailingPadding(): Int {
    var n = 0
    var i = length - 1
    while (i >= 0 && this[i] == '=') {
        n++
        i--
    }
    return n
}

/**
 * Drops leading and trailing whitespace and invisible Unicode format
 * characters (byte order mark, zero-width space and similar). The local
 * JSON reader strips one leading byte order mark but not a zero-width
 * space, so text moved out of the password field is cleaned the same way
 * before it is validated. Nothing inside the text changes.
 */
internal fun stripBackupEnvelopeEdges(text: String): String =
    text.trim { it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }
