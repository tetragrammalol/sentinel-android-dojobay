package com.samourai.sentinel.ui.settings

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
    // Complete envelope, or a tail-truncated one that lost its closing brace.
    return trimmed.endsWith("}") || !trimmed.contains("}")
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
