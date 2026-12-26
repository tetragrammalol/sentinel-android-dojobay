package com.samourai.sentinel.ui.settings

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.views.GenericBottomSheet
import com.samourai.sentinel.ui.views.refuseObscuredTouches

/**
 * #789: one backup export sheet, shown after the PIN gate. It asks for
 * the password twice and offers Save to file as the primary exit, with
 * Copy to clipboard one tap below it.
 *
 * The answer is posted to [REQUEST_KEY] on the parent FragmentManager,
 * so a recreated host still receives it.
 */
class BackupExportBottomSheet : GenericBottomSheet() {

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
        val passwordLayout = view.findViewById<TextInputLayout>(R.id.backupExportPasswordLayout)
        val confirmLayout = view.findViewById<TextInputLayout>(R.id.backupExportConfirmLayout)
        val passwordInput = view.findViewById<TextInputEditText>(R.id.backupExportPasswordInput)
        val confirmInput = view.findViewById<TextInputEditText>(R.id.backupExportConfirmInput)
        val shortWarning = view.findViewById<TextView>(R.id.backupExportShortWarning)
        val saveButton = view.findViewById<MaterialButton>(R.id.backupExportSaveToFileBtn)
        val copyButton = view.findViewById<MaterialButton>(R.id.backupExportCopyBtn)
        saveButton.refuseObscuredTouches()
        copyButton.refuseObscuredTouches()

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
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putString(RESULT_PASSWORD, password)
                    putBoolean(RESULT_COPY_TO_CLIPBOARD, copyToClipboard)
                }
            )
            dismiss()
        }

        saveButton.setOnClickListener { submit(false) }
        copyButton.setOnClickListener { submit(true) }
    }

    companion object {
        const val TAG = "backup_export_sheet"
        const val REQUEST_KEY = "backup_export_sheet_request"
        const val RESULT_PASSWORD = "backup_export_sheet_password"
        const val RESULT_COPY_TO_CLIPBOARD = "backup_export_sheet_copy_to_clipboard"

        fun newInstance(): BackupExportBottomSheet = BackupExportBottomSheet()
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
