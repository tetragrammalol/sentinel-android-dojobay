package com.samourai.sentinel.ui.settings

import android.app.Dialog
import android.os.Bundle
import android.view.Window
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.GenericBottomSheet
import com.samourai.sentinel.ui.views.keepScreenshotsBlocked
import com.samourai.sentinel.ui.views.refuseObscuredTouches
import com.samourai.sentinel.ui.views.screenshotsBlocked

/**
 * #789: one backup export sheet, shown after the PIN gate. It asks for
 * the password twice and offers Save to file as the primary exit, with
 * Copy to clipboard one tap below it.
 *
 * The confirmed password goes straight to the current Settings fragment
 * in memory. It is never put in a Fragment Result or saved state.
 */
class BackupExportBottomSheet : GenericBottomSheet() {

    private var submitted = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        applyScreenshotPolicy(dialog.window)
        return dialog
    }

    private fun applyScreenshotPolicy(window: Window?) {
        if (window == null) return
        val prefs = PrefsUtil(requireContext())
        if (screenshotsBlocked(prefs.displaySecure, prefs.hideAsTasks) ||
            arguments?.getBoolean(ARG_SECURE, false) == true
        ) {
            window.keepScreenshotsBlocked()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.layout_bottom_sheet, container, false)
        view.findViewById<TextView>(R.id.dialogTitle).text = getString(R.string.backup_export_title)
        val content = view.findViewById<FrameLayout>(R.id.contentContainer)
        inflater.inflate(R.layout.content_bottom_sheet_backup_export, content, true)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyScreenshotPolicy(dialog?.window)
        val passwordLayout = view.findViewById<TextInputLayout>(R.id.backupExportPasswordLayout)
        val confirmLayout = view.findViewById<TextInputLayout>(R.id.backupExportConfirmLayout)
        val passwordInput = view.findViewById<TextInputEditText>(R.id.backupExportPasswordInput)
        val confirmInput = view.findViewById<TextInputEditText>(R.id.backupExportConfirmInput)
        val shortWarning = view.findViewById<TextView>(R.id.backupExportShortWarning)
        val saveButton = view.findViewById<MaterialButton>(R.id.backupExportSaveToFileBtn)
        val copyButton = view.findViewById<MaterialButton>(R.id.backupExportCopyBtn)
        saveButton.refuseObscuredTouches()
        copyButton.refuseObscuredTouches()
        saveButton.isEnabled = !submitted
        copyButton.isEnabled = !submitted

        fun refreshShortWarning() {
            val password = passwordInput.text?.toString().orEmpty()
            shortWarning.visibility =
                if (BackupExportPassword.isShort(password)) View.VISIBLE else View.GONE
        }
        refreshShortWarning()

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                passwordLayout.error = null
                confirmLayout.error = null
                refreshShortWarning()
            }
        }
        passwordInput.addTextChangedListener(watcher)
        confirmInput.addTextChangedListener(watcher)

        fun submit(copyToClipboard: Boolean) {
            if (submitted) return
            val password = passwordInput.text?.toString().orEmpty()
            val confirm = confirmInput.text?.toString().orEmpty()
            when (BackupExportPassword.check(password, confirm)) {
                BackupExportPassword.Problem.BLANK -> {
                    passwordLayout.error = getString(R.string.backup_export_password_blank)
                    return
                }
                BackupExportPassword.Problem.MISMATCH -> {
                    confirmLayout.error = getString(R.string.backup_export_password_mismatch)
                    return
                }
                null -> Unit
            }
            // Look up the host now so a sheet restored after rotation
            // reaches the recreated Settings fragment.
            val host = (parentFragment as? MainSettingsFragment)
                ?: parentFragmentManager.fragments
                    .filterIsInstance<MainSettingsFragment>()
                    .firstOrNull { it.isAdded && !it.isRemoving }
            if (host == null ||
                !host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                // Never hold the password for later delivery.
                return
            }
            submitted = true
            saveButton.isEnabled = false
            copyButton.isEnabled = false
            val secret = CharArray(password.length) { password[it] }
            host.onBackupExportChosen(secret, copyToClipboard)
            dismiss()
        }

        saveButton.setOnClickListener { submit(false) }
        copyButton.setOnClickListener { submit(true) }
    }

    override fun onDestroyView() {
        view?.let { current ->
            for (id in intArrayOf(R.id.backupExportPasswordInput, R.id.backupExportConfirmInput)) {
                val text = current.findViewById<TextInputEditText>(id)?.text
                if (text != null) {
                    text.clear()
                }
            }
        }
        super.onDestroyView()
    }

    companion object {
        const val TAG = "backup_export_sheet"

        fun newInstance(secure: Boolean = false): BackupExportBottomSheet =
            BackupExportBottomSheet().apply {
                arguments = Bundle().apply { putBoolean(ARG_SECURE, secure) }
            }
    }
}

/**
 * #789 / #607: export password rules. Blank and mismatched entries are
 * refused. A short password only earns a hint; there is no minimum.
 */
internal object BackupExportPassword {
    /** NIST SP 800-63B-4 single-factor minimum, used as the hint threshold only. */
    const val SHORT_LENGTH = 15
    const val MAX_LENGTH = 128

    enum class Problem { BLANK, MISMATCH }

    fun check(password: String, confirm: String): Problem? = when {
        password.isBlank() -> Problem.BLANK
        password != confirm -> Problem.MISMATCH
        else -> null
    }

    fun isShort(password: String): Boolean =
        password.isNotEmpty() && password.length < SHORT_LENGTH
}
