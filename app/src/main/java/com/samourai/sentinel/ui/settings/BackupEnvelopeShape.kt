package com.samourai.sentinel.ui.settings

/**
 * #825: shape-only check for a Sentinel backup envelope pasted into the
 * password field. Cheap string inspection on purpose: it runs from the
 * password watcher on Main, so it must not parse. It does not validate
 * the envelope - [ImportBackUpActivity.validatePayload] still does that
 * after the text is moved to the backup box.
 *
 * Whole field only: the trimmed text must start with `{`, end with `}`,
 * carry `"payload"`, and carry at least one envelope marker (`format`,
 * `time`, `version`, `external`). A password that merely looks like JSON
 * (`{"payload":"x"}`, or braces and quotes in ordinary text) stays a
 * password. Nothing here logs.
 */
internal fun looksLikeBackupEnvelope(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.length < 2) return false
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
    if (!trimmed.contains("\"payload\"")) return false
    return trimmed.contains("\"format\"") ||
        trimmed.contains("\"time\"") ||
        trimmed.contains("\"version\"") ||
        trimmed.contains("\"external\"")
}
