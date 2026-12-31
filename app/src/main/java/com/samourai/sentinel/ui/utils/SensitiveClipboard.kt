package com.samourai.sentinel.ui.utils

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.ViewTreeObserver
import java.util.UUID

/**
 * #789: marks a clipboard copy as sensitive so Android 13 and later keep
 * it out of the clipboard preview, history, and keyboard suggestions.
 * The extra key is the same string ClipDescription.EXTRA_IS_SENSITIVE
 * uses on API 33+, and older releases simply ignore it.
 *
 * Before Android 13, [copy] clears the clip after [CLEAR_AFTER_MS] if the
 * clipboard still holds that same copy.
 */
object SensitiveClipboard {
    const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
    const val CLEAR_AFTER_MS = 60_000L
    private const val EXTRA_COPY_ID = "com.samourai.sentinel.extra.CLIP_COPY_ID"

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var timer: Runnable? = null
    private var stopWaiting: (() -> Unit)? = null
    private var generation = 0L

    fun markSensitive(clip: ClipData): ClipData {
        val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
        extras.putBoolean(EXTRA_IS_SENSITIVE, true)
        clip.description.extras = extras
        return clip
    }

    fun sensitivePlainText(label: CharSequence?, text: CharSequence?): ClipData =
        markSensitive(ClipData.newPlainText(label, text))

    fun copy(context: Context?, manager: ClipboardManager, clip: ClipData) {
        markSensitive(clip)
        cancelPending()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.setPrimaryClip(clip)
            return
        }
        val copyId = UUID.randomUUID().toString()
        val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
        extras.putString(EXTRA_COPY_ID, copyId)
        clip.description.extras = extras
        manager.setPrimaryClip(clip)

        val app = context?.applicationContext as? Application
        val current = generation
        val attempt = {
            if (current == generation) {
                val now = try {
                    manager.primaryClip
                } catch (_: SecurityException) {
                    null
                }
                if (now == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && app != null) {
                    // Android 10 to 12 return no clip while our app is in
                    // the background, which is exactly when the user has
                    // switched apps to paste. Check again when we return.
                    false
                } else {
                    if (now?.description?.extras?.getString(EXTRA_COPY_ID) == copyId) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            manager.clearPrimaryClip()
                        } else {
                            manager.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                    cancelPending()
                    true
                }
            } else {
                true
            }
        }
        val runnable = Runnable {
            timer = null
            if (!attempt() && app != null) {
                waitForForeground(app, attempt)
            }
        }
        timer = runnable
        handler.postDelayed(runnable, CLEAR_AFTER_MS)
    }

    private fun cancelPending() {
        generation++
        timer?.let { handler.removeCallbacks(it) }
        timer = null
        val stop = stopWaiting
        stopWaiting = null
        stop?.invoke()
    }

    private fun waitForForeground(app: Application, attempt: () -> Boolean) {
        var watched: ViewTreeObserver? = null
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null

        fun unwatch() {
            val observer = watched
            val listener = focusListener
            if (observer != null && listener != null && observer.isAlive) {
                observer.removeOnWindowFocusChangeListener(listener)
            }
            watched = null
            focusListener = null
        }

        val retry = Runnable { attempt() }
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                unwatch()
                val observer = activity.window.decorView.viewTreeObserver
                val listener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                    if (hasFocus) handler.post(retry)
                }
                watched = observer
                focusListener = listener
                observer.addOnWindowFocusChangeListener(listener)
                handler.post(retry)
                // A dialog in our own app can hold the focus instead of
                // the activity window.
                handler.postDelayed(retry, 1_000L)
            }

            override fun onActivityPaused(activity: Activity) {
                unwatch()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        stopWaiting = {
            handler.removeCallbacks(retry)
            unwatch()
            app.unregisterActivityLifecycleCallbacks(callbacks)
        }
    }
}
