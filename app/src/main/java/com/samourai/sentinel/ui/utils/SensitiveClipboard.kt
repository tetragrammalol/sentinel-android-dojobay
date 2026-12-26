package com.samourai.sentinel.ui.utils

import android.content.ClipData
import android.os.PersistableBundle

/**
 * #789: marks a clipboard copy as sensitive so Android 13 and later keep
 * it out of the clipboard preview, history, and keyboard suggestions.
 * The extra key is the same string ClipDescription.EXTRA_IS_SENSITIVE
 * uses on API 33+, and older releases simply ignore it.
 */
object SensitiveClipboard {
    const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    fun markSensitive(clip: ClipData): ClipData {
        val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
        extras.putBoolean(EXTRA_IS_SENSITIVE, true)
        clip.description.extras = extras
        return clip
    }

    fun sensitivePlainText(label: CharSequence, text: CharSequence): ClipData =
        markSensitive(ClipData.newPlainText(label, text))
}
