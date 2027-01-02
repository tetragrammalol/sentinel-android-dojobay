package com.samourai.sentinel.ui.tools.sweep

import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.ActionMode
import android.view.ContextMenu
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * The sweep private key field. Whether the key is hidden or revealed, this
 * field does not copy, cut, share or send its text to another app. Pasting
 * into it, selecting all, undo and redo still work.
 */
class SweepPrivateKeyEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle,
) : AppCompatEditText(context, attrs, defStyleAttr) {

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (!isAllowed(id)) return false
        return super.onTextContextMenuItem(id)
    }

    private fun isExportKey(keyCode: Int, event: KeyEvent): Boolean =
        keyCode == KeyEvent.KEYCODE_COPY ||
            keyCode == KeyEvent.KEYCODE_CUT ||
            ((event.isCtrlPressed || event.isMetaPressed) &&
                (keyCode == KeyEvent.KEYCODE_C || keyCode == KeyEvent.KEYCODE_X ||
                    keyCode == KeyEvent.KEYCODE_INSERT)) ||
            (event.isShiftPressed && keyCode == KeyEvent.KEYCODE_FORWARD_DEL && hasSelection())

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (isExportKey(keyCode, event)) return true
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isExportKey(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(connection, false) {
            override fun performContextMenuAction(id: Int): Boolean {
                if (!isAllowed(id)) return false
                return super.performContextMenuAction(id)
            }
        }
    }

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? =
        super.startActionMode(callback?.let { wrap(it) }, type)

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? =
        super.startActionMode(callback?.let { wrap(it) })

    override fun onCreateContextMenu(menu: ContextMenu) {
        super.onCreateContextMenu(menu)
        filter(menu)
    }

    // Long-pressing or dragging with a mouse inside selected text starts an
    // outgoing drag. Clear that selection first so no text leaves the field.
    override fun performLongClick(): Boolean = dropSelectionBeforeExport { super.performLongClick() }

    override fun performLongClick(x: Float, y: Float): Boolean =
        dropSelectionBeforeExport { super.performLongClick(x, y) }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE && hasSelection()
        ) {
            setSelection(selectionEnd.coerceIn(0, text?.length ?: 0))
        }
        return super.onTouchEvent(event)
    }

    private fun dropSelectionBeforeExport(block: () -> Boolean): Boolean {
        if (hasSelection()) {
            setSelection(selectionEnd.coerceIn(0, text?.length ?: 0))
        }
        return block()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        for (action in info.actionList.toList()) {
            if (isExportAccessibilityAction(action.id)) {
                info.removeAction(action)
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (isExportAccessibilityAction(action)) return false
        return super.performAccessibilityAction(action, arguments)
    }

    // Share starts at 0x10000000, and Android numbers process-text and smart
    // actions from there. All of them send the selected text to another app.
    private fun isExportAccessibilityAction(id: Int): Boolean =
        id == AccessibilityNodeInfo.ACTION_COPY ||
            id == AccessibilityNodeInfo.ACTION_CUT ||
            id in 0x10000000..0x1000FFFF

    private fun wrap(callback: ActionMode.Callback): ActionMode.Callback {
        return object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                val created = callback.onCreateActionMode(mode, menu)
                filter(menu)
                return created
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                val changed = callback.onPrepareActionMode(mode, menu)
                val removed = filter(menu)
                return changed || removed
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (!isAllowed(item.itemId)) return true
                return callback.onActionItemClicked(mode, item)
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                callback.onDestroyActionMode(mode)
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
                if (callback is ActionMode.Callback2) {
                    callback.onGetContentRect(mode, view, outRect)
                } else {
                    super.onGetContentRect(mode, view, outRect)
                }
            }
        }
    }

    private fun filter(menu: Menu): Boolean {
        var removed = false
        for (i in menu.size() - 1 downTo 0) {
            val item = menu.getItem(i)
            if (!isAllowed(item.itemId)) {
                menu.removeItem(item.itemId)
                removed = true
            }
        }
        return removed
    }

    private companion object {
        fun isAllowed(id: Int): Boolean =
            id == android.R.id.paste ||
                id == android.R.id.pasteAsPlainText ||
                id == android.R.id.selectAll ||
                id == android.R.id.undo ||
                id == android.R.id.redo
    }
}
