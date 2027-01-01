package com.samourai.sentinel.ui.utxos

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.db.entity.UtxoLabel
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.whirlpool.CoinLabel
import com.samourai.sentinel.ui.collectionDetails.transactions.LabelEdit
import com.samourai.sentinel.databinding.ActivityUtxoDetailsBinding
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.SensitiveClipboard
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.ui.webview.ExplorerBinding
import com.samourai.sentinel.ui.webview.ExplorerOpener
import com.samourai.sentinel.util.UtxoMetaUtil
import org.koin.java.KoinJavaComponent.bind
import org.koin.java.KoinJavaComponent.inject
import android.widget.EditText
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.text.DecimalFormat

class UtxoDetailsActivity : SentinelActivity(), com.samourai.sentinel.ui.LabelRetryTarget {

    private val repository: CollectionRepository by inject(CollectionRepository::class.java)
    private var collection: PubKeyCollection? = null
    private lateinit var binding: ActivityUtxoDetailsBinding
    private var idx: String? = null
    private var address: String? = null
    private var amount: String? = null
    private var blocked: Boolean? = null
    private val utxoDao: UtxoDao by inject(UtxoDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private var clearCoinAmount: String? = null
    private var currentLabelText: String? = null
    private var storedLabel: String? = null
    private var storedOrigin: String? = null
    private var labelRow: UtxoLabel? = null
    private var coinPubKey: String = ""
    private var coinMarked = false
    private var watchesCoinLabel = false
    val df = DecimalFormat("#")


    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        binding = ActivityUtxoDetailsBinding.inflate(layoutInflater)
        val view = binding.root
        setContentView(view)
        setSupportActionBar(findViewById(R.id.toolbar))
        binding.toolbarUtxoActivity.inflateMenu(R.menu.utxo_details_menu)
        binding.toolbarUtxoActivity.menu.findItem(R.id.utxo_details_menu_action_more_options)?.isVisible = false
        binding.toolbarUtxoActivity.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.utxo_details_view_in_explorer) {
                val txid = idx?.substringBefore(':').orEmpty()
                ExplorerOpener(this).open(ExplorerBinding.ExplorerPage.TX, txid)
                true
            } else {
                false
            }
        }
        window.statusBarColor = ContextCompat.getColor(this, R.color.mpm_black)
        window.navigationBarColor = ContextCompat.getColor(this, R.color.grey_homeActivity)
        binding.toolbarUtxoActivity.setBackgroundColor(ContextCompat.getColor(this, R.color.mpm_black))
        val addressTextView = binding.utxoDetailsAddress
        val statusTextView = binding.utxoDetailsSpendableStatus
        val hashTextView = binding.utxoDetailsHash
        val df = DecimalFormat("#")

        df.minimumIntegerDigits = 1
        df.minimumFractionDigits = 8
        df.maximumFractionDigits = 8

        if (intent.extras != null && intent.extras!!.containsKey("idx")) {
            idx = intent.extras!!.getString("idx")
        } else {
            finish()
        }

        utxoDao.getUTXObyIdx(idx!!).observe(this@UtxoDetailsActivity) {
            // The UTXO can disappear (spent / resync) while this screen is
            // open; an empty emission previously crashed on it[0].
            if (it.isNullOrEmpty()) {
                finish()
                return@observe
            }
            address = it[0].addr
            coinPubKey = it[0].pubKey
            showCoinAmount(df.format(it[0].value?.div(1e8)) + " BTC")
            // #713 leg-7: the detail address stripes like the list
            // row it came from. The copy dialog reads `address` (the
            // plain var) - the spans only recolor, never rewrite.
            // Utxo.addr is String? - the stripe wants a plain String.
            // Empty on null: the old bare assign cleared the line, and
            // stripe() returns an empty string unchanged, so parity holds.
            addressTextView.text = ZebraStripedAddress.stripe(
                this@UtxoDetailsActivity, it[0].addr ?: ""
            )
            if (watchesCoinLabel) renderCoinLabel()
        }
        hashTextView.setText(idx)

        // ---- Label display & editing (network-scoped) ----
        val parts = idx!!.split(":")
        val txid = parts.getOrNull(0)
        val vout = parts.getOrNull(1)?.toIntOrNull()
        if (txid != null && vout != null) {
            watchesCoinLabel = true
            labelRepository.observe(txid, vout).observe(this@UtxoDetailsActivity) { labelEntity ->
                // Coin labels stay visible regardless of Whirlpool
                // auto-labels. The setting hides transaction labels only.
                labelRow = labelEntity
                storedLabel = labelEntity?.label
                storedOrigin = labelEntity?.origin
                renderCoinLabel()
            }
            binding.utxoDetailsLabel.setOnClickListener {
                showLabelDialog(txid, vout)
            }
        } else {
            binding.utxoDetailsLabel.text = idx
        }

        if (isBlocked()) {
            statusTextView.text = getText(R.string.blocked)
        } else {
            statusTextView.text = getText(R.string.spendable)
        }

        addressTextView.setOnClickListener { event: View? ->
            MaterialAlertDialogBuilder(this@UtxoDetailsActivity)
                .setTitle(R.string.app_name)
                .setMessage(R.string.receive_address_to_clipboard)
                .setCancelable(false)
                .setPositiveButton(R.string.yes) { dialog, whichButton ->
                    val clipboard =
                        this@UtxoDetailsActivity.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    var clip: ClipData? = null
                    clip = SensitiveClipboard.sensitivePlainText("address", address)
                    SensitiveClipboard.copy(this@UtxoDetailsActivity, clipboard, clip)
                    Toast.makeText(
                        this@UtxoDetailsActivity,
                        R.string.copied_to_clipboard,
                        Toast.LENGTH_SHORT
                    )
                        .show()
                }.setNegativeButton(R.string.no) { dialog, whichButton -> }.show()
        }

        hashTextView.setOnClickListener { view: View? ->
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage(R.string.txid_to_clipboard)
                .setCancelable(false)
                .setPositiveButton(R.string.yes) { dialog, whichButton ->
                    val clipboard =
                        this@UtxoDetailsActivity.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    val clip: ClipData
                    clip = SensitiveClipboard.sensitivePlainText("tx id", idx)
                    SensitiveClipboard.copy(this@UtxoDetailsActivity, clipboard, clip)
                    Toast.makeText(
                        this@UtxoDetailsActivity,
                        R.string.copied_to_clipboard,
                        Toast.LENGTH_SHORT
                    )
                        .show()
                }.setNegativeButton(R.string.no) { dialog, whichButton -> }.show()
        }
    }

    override fun onAdmittedResume() {
        super.onAdmittedResume()
        // Street Mode is read again after recreation and after Settings.
        clearCoinAmount?.let { showCoinAmount(it) }
    }

    /**
     * #741: the coin value follows Street Mode. The label and the
     * explorer action stay as they are.
     */
    private fun showCoinAmount(clear: String) {
        clearCoinAmount = clear
        if (!::binding.isInitialized) return
        binding.utxoDetailsAmount.text = StreetModeDisplay.amountText(
            clear, prefsUtil.streetMode == true
        )
    }

    /**
     * The row on screen is the composed label. A Bad Bank coin with
     * no user part still reads "Bad Bank", from the flag or from the
     * account on the coin's pub.
     */
    private fun renderCoinLabel() {
        coinMarked = CoinLabel.isMarked(labelRow?.badbank ?: 0, coinPubKey)
        val shown = CoinLabel.display(labelRow?.label, coinMarked)?.takeIf { it.isNotBlank() }
        currentLabelText = shown
        if (!::binding.isInitialized) return
        binding.utxoDetailsLabel.text = shown ?: getString(R.string.utxo_label_empty_hint)
    }

    private var labelRetryDialog: androidx.appcompat.app.AlertDialog? = null
    private var labelRetryInput: EditText? = null
    private var discardCoinRetry: (() -> Unit)? = null

    override val labelRetryActivity: android.app.Activity?
        get() = this

    override fun canReopenLabelEditor(): Boolean =
        !isFinishing && !isDestroyed && labelRetryDialog?.isShowing != true

    override fun reopenLabelEditor(text: String) = openRetryEditor(text, null)

    override fun reopenLabelEditor(text: String, retryErase: Long, retrySequence: Long) =
        openRetryEditor(text, com.samourai.sentinel.ui.LabelSaveWarnings.retryToken(retryErase, retrySequence))

    private fun openRetryEditor(
        text: String,
        retry: com.samourai.sentinel.ui.LabelSaveWarnings.Token?,
    ) {
        val parts = idx?.split(":") ?: return
        val txid = parts.getOrNull(0) ?: return
        val vout = parts.getOrNull(1)?.toIntOrNull() ?: return
        if (canReopenLabelEditor()) showLabelDialog(txid, vout, retryText = text, retry = retry)
    }

    override fun closeLabelRetryEditor() {
        discardCoinRetry?.invoke()
        discardCoinRetry = null
        labelRetryInput?.text?.clear()
        labelRetryDialog?.dismiss()
        labelRetryDialog = null
        labelRetryInput = null
    }

    private fun showLabelDialog(txid: String, vout: Int, retryText: String? = null, retry: com.samourai.sentinel.ui.LabelSaveWarnings.Token? = null) {
        var retryDiscarded = false
        val marked = coinMarked
        val prefill = retryText ?: if (marked) CoinLabel.userPart(storedLabel) else (currentLabelText ?: "")
        val input = EditText(this).apply {
            if (retryText != null) {
                isSaveEnabled = false
                isSaveFromParentEnabled = false
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
            }
            hint = if (marked) {
                getString(R.string.utxo_label_badbank_hint)
            } else {
                getString(R.string.utxo_label_input_hint)
            }
            setText(prefill)
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.utxo_label_dialog_title))
            .setView(container)
            .setPositiveButton("Save") { retryDialog, _ ->
                // A closed retry dialog has already dropped its text.
                if (retryText != null &&
                    (retryDiscarded || (retryDialog as? android.app.Dialog)?.isShowing == false)
                ) {
                    return@setPositiveButton
                }
                if (retry != null &&
                    com.samourai.sentinel.ui.LabelSaveWarnings.isStaleRetry(this@UtxoDetailsActivity, retry)
                ) {
                    retryDiscarded = true
                    input.text.clear()
                    retryDialog.dismiss()
                    return@setPositiveButton
                }
                val text = input.text.toString()
                // Unchanged text must not replace an auto origin with
                // a manual one. That stops phase-1 Bad Bank propagation
                // on a coin that is not yet flagged. A Bad Bank coin
                // compares user parts, so "Bad Bank" or the composed
                // suffix over an unchanged user part does not write.
                if (LabelEdit.isNoOp(text, storedLabel, storedOrigin, currentLabelText, marked)) {
                    return@setPositiveButton
                }
                val network = labelRepository.currentNetwork()
                val warnings = com.samourai.sentinel.ui.LabelSaveWarnings
                val token = warnings.saveToken(this@UtxoDetailsActivity, retry)
                    ?: run {
                        retryDiscarded = true
                        input.text.clear()
                        retryDialog.dismiss()
                        return@setPositiveButton
                    }
                lifecycleScope.launch {
                    if (retry != null && warnings.isStaleRetry(this@UtxoDetailsActivity, retry)) {
                        return@launch
                    }
                    if (com.samourai.sentinel.ui.trySaveUserLabel {
                            labelRepository.setLabel(txid, vout, text, markBadbank = marked)
                        }) {
                        warnings.editSaved(token, this@UtxoDetailsActivity)
                    } else {
                        warnings.editFailed(token, this@UtxoDetailsActivity, text, network)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        if (retryText != null) {
            if (this.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0 ||
                com.samourai.sentinel.ui.views.screenshotsBlocked(prefsUtil.displaySecure, prefsUtil.hideAsTasks)) {
                dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            labelRetryDialog = dialog
            labelRetryInput = input
            discardCoinRetry = { retryDiscarded = true }
            dialog.setOnDismissListener {
                input.text.clear()
                if (labelRetryDialog === dialog) {
                    labelRetryDialog = null
                    labelRetryInput = null
                }
            }
        }
    }

    private fun isBlocked(): Boolean {
        val hash = idx!!.split(":")[0]
        val outN = idx!!.split(":")[1]
        return UtxoMetaUtil.has(hash, outN.toInt())
    }

}
