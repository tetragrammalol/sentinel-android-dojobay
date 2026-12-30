package com.samourai.sentinel.ui

import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.applyScreenshotPolicy
import com.samourai.sentinel.ui.views.hasShowingLockScreen
import com.samourai.sentinel.ui.views.hideUntrustedOverlays
import com.samourai.sentinel.ui.views.isScreenshotBlocked
import com.samourai.sentinel.ui.views.refuseObscuredTouches
import com.samourai.sentinel.ui.views.screenshotsBlocked
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException

/** A screen that can reopen its label editor with the unsaved text. */
internal interface LabelRetryTarget {
    val labelRetryActivity: android.app.Activity?
    fun canReopenLabelEditor(): Boolean
    fun reopenLabelEditor(text: String)
    fun reopenLabelEditor(text: String, retryErase: Long, retrySequence: Long) = reopenLabelEditor(text)
    fun closeLabelRetryEditor()
}

/**
 * Runs one label write the user asked for. Cancellation and serious
 * errors pass through. Only the exception type is logged: exception
 * messages can contain database values.
 */
internal suspend fun trySaveUserLabel(write: suspend () -> Unit): Boolean {
    try {
        write()
        return true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Timber.d("User label could not be saved: %s", e.javaClass.simpleName)
        return false
    }
}

/**
 * In-memory warnings for failed user label saves. Only an unlocked,
 * resumed wallet screen may show one. Messages are fixed text.
 */
internal object LabelSaveWarnings {

    internal class Token internal constructor(
        internal val erase: Long,
        internal val lock: Long,
        internal val sequence: Long = 0L,
    )

    private class EditOrder {
        var issued = 0L
        var latest = 0L
        var editorSequence: Long? = null
    }

    private class Warning(
        val afterBroadcast: Boolean,
        var target: WeakReference<LabelRetryTarget>? = null,
        var text: String? = null,
        val network: String? = null,
        val edit: Token? = null,
    ) {
        fun forgetText() {
            text = null
            target = null
        }
    }

    private class Shown(
        val host: WeakReference<SentinelActivity>,
        val warning: Warning,
        val dialog: Dialog,
    )

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val lock = Any()
    private val pending = ArrayDeque<Warning>()
    private var shown: Shown? = null
    private var resumed: WeakReference<SentinelActivity>? = null
    private val editors = mutableListOf<WeakReference<LabelRetryTarget>>()
    private var eraseGeneration = 0L
    private var lockGeneration = 0L
    private val editOrders = java.util.WeakHashMap<LabelRetryTarget, EditOrder>()

    fun token(): Token = synchronized(lock) { Token(eraseGeneration, lockGeneration) }

    /** Capture the order of an edit when the user asks to save it. */
    fun token(target: LabelRetryTarget): Token = synchronized(lock) {
        val order = editOrders.getOrPut(target) { EditOrder() }
        order.issued++
        Token(eraseGeneration, lockGeneration, order.issued)
    }

    /** True when a newer result has replaced the edit this retry editor refers to. */
    fun isStaleRetry(target: LabelRetryTarget, retry: Token): Boolean = synchronized(lock) {
        if (retry.erase != eraseGeneration) return true
        retry.sequence != 0L && (editOrders[target]?.latest ?: 0L) > retry.sequence
    }

    /** Start a save, refusing a retry whose edit has been superseded. */
    fun saveToken(target: LabelRetryTarget, retry: Token?): Token? = synchronized(lock) {
        if (retry != null && isStaleRetry(target, retry)) null else token(target)
    }

    fun retryToken(erase: Long, sequence: Long): Token = synchronized(lock) {
        Token(erase, lockGeneration, sequence)
    }

    /** Only a result newer than every reported result for this target is accepted. */
    private fun acceptResult(token: Token, target: LabelRetryTarget): Boolean {
        if (token.sequence == 0L) return true
        val order = editOrders.getOrPut(target) { EditOrder() }
        if (token.sequence <= order.latest) return false
        order.latest = token.sequence
        return true
    }

    fun editFailed(
        token: Token,
        target: LabelRetryTarget,
        text: String,
        network: String,
    ) {
        synchronized(lock) {
            if (token.erase != eraseGeneration) return
            if (!acceptResult(token, target)) return
            removeEditsFor(target)
            val warning = Warning(afterBroadcast = false, network = network, edit = token)
            if (token.lock == lockGeneration && !isLockedSession()) {
                warning.target = WeakReference(target)
                warning.text = text
            }
            pending.addLast(warning)
        }
        closeStaleEditor(target)
        schedule()
    }

    fun broadcastLabelFailed(token: Token) {
        synchronized(lock) {
            if (token.erase != eraseGeneration) return
            if (pending.none { it.afterBroadcast }) {
                pending.addLast(Warning(afterBroadcast = true))
            }
        }
        schedule()
    }

    /** A later successful save replaces an earlier unsaved edit on this screen. */
    fun editSaved(token: Token, target: LabelRetryTarget) {
        val had: Boolean
        synchronized(lock) {
            if (token.erase != eraseGeneration) return
            if (!acceptResult(token, target)) return
            had = removeEditsFor(target)
        }
        closeStaleEditor(target)
        if (had) schedule()
    }

    private fun staleEditorOpen(target: LabelRetryTarget): Boolean {
        val order = editOrders[target] ?: return false
        val opened = order.editorSequence ?: return false
        return opened != 0L && order.latest > opened
    }

    private fun closeStaleEditor(target: LabelRetryTarget) {
        if (!synchronized(lock) { staleEditorOpen(target) }) return
        onMain {
            val close = synchronized(lock) {
                if (staleEditorOpen(target)) {
                    editOrders[target]?.editorSequence = null
                    true
                } else false
            }
            if (close) {
                try {
                    target.closeLabelRetryEditor()
                } catch (e: Exception) {
                    Timber.d("Label editor could not be closed: %s", e.javaClass.simpleName)
                }
            }
        }
    }

    private fun removeEditsFor(target: LabelRetryTarget): Boolean {
        var removed = pending.removeAll { !it.afterBroadcast && it.target?.get() === target }
        shown?.let { current ->
            if (!current.warning.afterBroadcast && current.warning.target?.get() === target) {
                // The visible dialog is checked again when its action is used.
                current.warning.forgetText()
            }
        }
        return removed
    }

    fun trackEditor(target: LabelRetryTarget) {
        synchronized(lock) {
            editors.removeAll { it.get() == null || it.get() === target }
            editors.add(WeakReference(target))
        }
    }

    fun onResumed(activity: SentinelActivity) {
        synchronized(lock) { resumed = WeakReference(activity) }
        schedule()
    }

    /** Close a visible warning before its activity stops being visible. */
    fun onPaused(activity: SentinelActivity) {
        suspendDisplay(activity)
        synchronized(lock) {
            if (resumed?.get() === activity) resumed = null
        }
    }

    /** Drop every unsaved label held in memory, keeping only generic warnings. */
    fun onLocked(activity: SentinelActivity? = null) {
        synchronized(lock) {
            lockGeneration++
            pending.forEach { it.forgetText() }
            shown?.warning?.forgetText()
        }
        val hasUi = synchronized(lock) { shown != null || editors.isNotEmpty() }
        if (!hasUi) return
        onMain {
            val currentHost = synchronized(lock) { shown?.host?.get() }
            (currentHost ?: activity)?.let { suspendDisplay(it) }
            closeEditors()
        }
    }

    fun onPinPadShown(activity: android.app.Activity) {
        synchronized(lock) {
            pending.forEach { it.forgetText() }
            shown?.warning?.forgetText()
        }
        if (activity is SentinelActivity) suspendDisplay(activity)
        closeEditors()
    }

    fun onPinPadClosed() = schedule()

    /** Called from either thread when the wallet is erased. */
    fun erase() {
        synchronized(lock) {
            eraseGeneration++
            editOrders.clear()
            pending.forEach { it.forgetText() }
            pending.clear()
            shown?.warning?.forgetText()
            shown?.let {
                val dialog = it.dialog
                shown = null
                onMain { dialog.dismiss() }
            }
        }
        onMain { closeEditors() }
    }

    private fun closeEditors() {
        val targets = synchronized(lock) {
            val list = editors.mapNotNull { it.get() }
            editors.clear()
            list
        }
        targets.forEach {
            try {
                it.closeLabelRetryEditor()
            } catch (e: Exception) {
                Timber.d("Label editor could not be closed: %s", e.javaClass.simpleName)
            }
        }
    }

    private fun suspendDisplay(activity: SentinelActivity) {
        val current = synchronized(lock) {
            val current = shown ?: return
            if (current.host.get() !== activity && current.host.get() != null) return
            shown = null
            if (activity.isFinishing) current.warning.forgetText()
            pending.addFirst(current.warning)
            current
        }
        current.dialog.dismiss()
    }

    private fun isLockedSession(): Boolean {
        val access = AccessFactory.getInstance(null)
        return access.payloadSession.isPaused
    }

    internal fun canDisplay(activity: SentinelActivity): Boolean {
        if (activity.isFinishing || activity.isDestroyed || activity.relocking) return false
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        if (activity.supportFragmentManager.isStateSaved) return false
        val access = AccessFactory.getInstance(null)
        if (!access.isSessionAdmitted || access.payloadSession.isPaused) return false
        if (activity.hasShowingLockScreen()) return false
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return false
        return try {
            val prefs = prefs() ?: return false
            !(prefs.isPinConfigured() && access.isTimedOut)
        } catch (e: Exception) {
            false
        }
    }

    private fun prefs(): PrefsUtil? = GlobalContext.getOrNull()?.getOrNull<PrefsUtil>()

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun schedule() {
        main.post { deliver() }
    }

    private fun retryTarget(activity: SentinelActivity, warning: Warning): LabelRetryTarget? {
        val target = warning.target?.get() ?: return null
        if (warning.text == null) return null
        if (target.labelRetryActivity !== activity) return null
        val network = if (com.samourai.sentinel.core.SentinelState.isTestNet()) "testnet" else "mainnet"
        if (warning.network != network) return null
        return target.takeIf { it.canReopenLabelEditor() }
    }

    private fun deliver() {
        val (activity, warning) = synchronized(lock) {
            if (shown != null || pending.isEmpty()) return
            val activity = resumed?.get() ?: return
            if (!canDisplay(activity)) return
            activity to pending.removeFirst()
        }
        val dialogs: androidx.appcompat.app.AlertDialog
        val retry = retryTarget(activity, warning)
        try {
            val message = if (warning.afterBroadcast) {
                R.string.label_save_failed_after_broadcast
            } else {
                R.string.label_save_failed
            }
            val builder = MaterialAlertDialogBuilder(activity).setMessage(message)
            if (retry != null) {
                builder.setPositiveButton(R.string.label_save_failed_edit_again) { _, _ -> }
                builder.setNegativeButton(android.R.string.ok) { _, _ -> }
            } else {
                builder.setPositiveButton(android.R.string.ok) { _, _ -> }
            }
            dialogs = builder.create()
            val prefs = prefs()
            dialogs.window?.let { window ->
                window.applyScreenshotPolicy(
                    activity.window.isScreenshotBlocked() ||
                        screenshotsBlocked(prefs?.displaySecure, prefs?.hideAsTasks)
                )
                window.hideUntrustedOverlays()
            }
            val current = Shown(WeakReference(activity), warning, dialogs)
            synchronized(lock) { shown = current }
            dialogs.setOnCancelListener { finish(current) }
            dialogs.setOnDismissListener {
                // A dismissal that was not a suspension still ends this warning.
                val ended = synchronized(lock) {
                    if (shown === current) {
                        shown = null
                        warning.forgetText()
                        true
                    } else false
                }
                if (ended) schedule()
            }
            dialogs.show()
            dialogs.getButton(DialogInterface.BUTTON_POSITIVE)?.let { button ->
                button.refuseObscuredTouches()
                button.setOnClickListener {
                    if (synchronized(lock) { shown !== current }) return@setOnClickListener
                    if (!canDisplay(activity)) {
                        suspendDisplay(activity)
                        return@setOnClickListener
                    }
                    val target = retryTarget(activity, warning)
                    val text = warning.text
                    finish(current, showNext = target == null)
                    dialogs.dismiss()
                    if (target != null && text != null) {
                        trackEditor(target)
                        val edit = warning.edit
                        if (edit != null) {
                            synchronized(lock) {
                                editOrders.getOrPut(target) { EditOrder() }.editorSequence = edit.sequence
                            }
                            target.reopenLabelEditor(text, edit.erase, edit.sequence)
                            closeStaleEditor(target)
                        } else {
                            target.reopenLabelEditor(text)
                        }
                    }
                    if (target != null) schedule()
                }
            }
            dialogs.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { button ->
                button.refuseObscuredTouches()
                button.setOnClickListener {
                    finish(current)
                    dialogs.dismiss()
                }
            }
        } catch (e: Exception) {
            Timber.d("Label warning could not be shown: %s", e.javaClass.simpleName)
            synchronized(lock) {
                if (shown?.warning === warning) {
                    val dialog = shown?.dialog
                    shown = null
                    dialog?.setOnDismissListener(null)
                    try {
                        dialog?.dismiss()
                    } catch (_: Exception) {
                    }
                }
                warning.forgetText()
            }
        }
    }

    private fun finish(current: Shown, showNext: Boolean = true) {
        synchronized(lock) {
            if (shown === current) {
                shown = null
                current.warning.forgetText()
            }
        }
        if (showNext) schedule()
    }

    internal fun resetForTest() {
        val dialog = synchronized(lock) {
            val dialog = shown?.dialog
            shown = null
            pending.clear()
            editors.clear()
            editOrders.clear()
            resumed = null
            dialog
        }
        dialog?.dismiss()
    }
}
