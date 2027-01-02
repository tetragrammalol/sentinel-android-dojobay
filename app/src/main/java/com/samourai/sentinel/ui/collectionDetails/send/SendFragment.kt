package com.samourai.sentinel.ui.collectionDetails.send

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.viewModelScope
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.transition.MaterialContainerTransform
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeFreshness
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.collapsedNormalPerVb
import com.samourai.sentinel.databinding.FragmentBroadcastTxBinding
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.send.SuggestedFee
import android.os.Handler
import android.os.Looper
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.collectionDetails.CollectionDetailsActivity
import com.samourai.sentinel.ui.isHostSessionLocked
import com.samourai.sentinel.ui.broadcast.BroadcastTx
import com.samourai.sentinel.ui.utils.AndroidUtil
import com.samourai.sentinel.ui.utils.PermissionResult
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.SensitiveClipboard
import com.samourai.sentinel.ui.utils.permissionResultOf
import com.samourai.sentinel.ui.utils.hideKeyboard
import com.samourai.sentinel.ui.views.codeScanner.CameraFragmentBottomSheet
import android.os.SystemClock
import com.samourai.sentinel.ui.utils.shouldAdmitScan
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.utils.startDocumentPickerForResult
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.ui.views.acquireHideUntrustedOverlays
import com.samourai.sentinel.ui.views.refuseObscuredTouches
import com.samourai.sentinel.ui.views.releaseHideUntrustedOverlays
import com.samourai.sentinel.util.figuresFor
import com.samourai.wallet.util.FormatsUtilGeneric
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bouncycastle.util.encoders.Hex
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.*

class SendFragment : Fragment() {

    private var isBTCEditing = false
    private var isFiatEditing = false
    private var amountSats: Long = 0L
    private var rate: ExchangeRateRepository.Rate = ExchangeRateRepository.Rate("", 0)
    private val exchangeRateRepository: ExchangeRateRepository by inject(ExchangeRateRepository::class.java)
    private var address: String = ""
    private val feeRepository: FeeRepository by inject(FeeRepository::class.java)
    // #666: the wallet's display selection (BTC / sats / masked) and
    // street mode - the same singleton the home balance reads; the
    // diagram rows follow it at render time.
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private var feeLow: Long = 0L
    private var feeMed: Long = 0L
    private var feeHigh: Long = 0L
    // #784: the user moved the slider or turned Custom on; a refreshed
    // estimate then leaves their rate alone.
    private var userChoseFeeRate = false
    // #784: the freshness of the tiers this screen's slider is built on.
    private var appliedTiersFreshness: FeeFreshness = FeeFreshness.Defaults
    // #784: the repository tiers (per-kB, before normalisation) the slider was built on.
    private var appliedRepositoryTiers: Triple<Long, Long, Long>? = null
    var mCollection: PubKeyCollection? = null
    private val decimalFormat = DecimalFormat("##.00")
    // #77: the typed fee rate (and freshness note) on the fee selector.
    private var customFeeControl: CustomFeeControl? = null
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    private var draftLockGeneration: Long = SendDraftStore.currentGeneration()
    private var clearUndoDraft: SendDraft? = null
    private var clearUndoGeneration: Long = -1L
    private var draftRestoredForView: Boolean = false
    private var restoringDraftUi: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clearUndoHideRunnable = Runnable { hideClearUndoBar() }
    private val draftWipeListener = SendDraftStore.WipeListener { reason, gen ->
        onDraftStoreWiped(reason, gen)
    }
    private var qrCodeString: String? = null
    private val decimalFormatBTC = DecimalFormat("#")
    private var _fragmentSpendBinding: FragmentSpendBinding? = null
    private val fragmentSpendBinding get() = _fragmentSpendBinding!!
    private var indexPubSelector = -1
    val viewModel: SendViewModel by viewModels()
    private var availableBalance: Long = 0L
    // #190: the account's spendable figure; availableBalance is this, or the
    // pinned coins' total while a manual selection is in force.
    // #612: only shown until the account's coins load; after that the
    // figure is the ViewModel's selectableSpendable, summed from the coins.
    private var accountSpendable: Long = 0L

    // #385: one open per destination. A second tap while the first
    // screen is still opening used to start another transform (or
    // another activity) on top of the first.
    private val unsignedScreen = ScreenLatch()
    private val broadcastScreen = ScreenLatch()

    // #706: the Compose tap has started a review that is not open yet.
    // It opens when the diagram has painted and the QR outcome is ready:
    // animated frames, or (#785) the oversized-QR file-export fallback.
    private var reviewPending = false
    private var diagramLanded = false
    private var qrLanded = false
    private val exportMenu = ScreenLatch()

    // #350: the shared scan-gate state, the #247/#248 shape - payload and
    // clock stamp of the last admitted decode (valid or not). The sheet's
    // decode callback re-fires while the same QR sits in frame; the gate
    // keeps a repeat inside the window out of the listeners below.
    private var lastDecodePayload: String? = null
    private var lastDecodeAtMs: Long = 0L

    // #635: while true, the To field's text watcher is replaying the
    // picker's fresh address and must not re-file it as a typed
    // (external) destination.
    private var applyingOwnDestination = false
    private var pendingBip21Address: String? = null

    // #713 leg-7: while true, the zebra re-stripe is replaying the To
    // field's own text - neither text watcher may react to it.
    private var stripingToField = false

    private val HARDENED = 2147483648
    private val PREMIX_ACC = 2147483645L

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View? {
        _fragmentSpendBinding = FragmentSpendBinding.inflate(inflater, container, false)
        val view = fragmentSpendBinding.root
        return view
    }

    override fun onPause() {
        saveDraftIfNeeded()
        super.onPause()
    }

    override fun onDestroyView() {
        saveDraftIfNeeded()
        mainHandler.removeCallbacks(clearUndoHideRunnable)
        SendDraftStore.unregisterWipeListener(draftWipeListener)
        clearUndoDraft = null
        draftRestoredForView = false
        cancelQr()
        reviewPending = false
        activity?.window?.releaseHideUntrustedOverlays(this)
        super.onDestroyView()
    }

    override fun onResume() {
        // #385: Broadcast is its own activity. The latch stays held from
        // the tap until this fragment is on screen again, so a second
        // tap before the activity covers us is ignored, and a tap after
        // Back is a new broadcast.
        broadcastScreen.tryClose()
        if (!isHostSessionLocked() && SendDraftStore.currentGeneration() != draftLockGeneration) {
            draftLockGeneration = SendDraftStore.currentGeneration()
            emptyFormForWipe()
        } else if (isHostSessionLocked()) {
            emptyFormForWipe()
        } else {
            refreshOtherCollectionBanner()
        }
        if (indexPubSelector != -1 && indexPubSelector != 0)
            setBalance(mCollection!!.pubs[indexPubSelector-1])
        else
            setBalance(mCollection!!.pubs[findFirstNonAddressPubkey()-1])
        viewModel.refreshUnsyncedPubs()
        super.onResume()
        val batch = viewModel.batchState.value
        if (view != null && _fragmentSpendBinding != null && batch?.isBatchMode == true) {
            refreshingBatchOnResume = true
            try {
                renderBatchSendState(batch)
                renderBalanceCheck(viewModel.balanceCheck.value)
                renderSmallChangeOffer(viewModel.smallChangeOffer.value)
            } finally {
                refreshingBatchOnResume = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.containsKey(KEY_BATCH_SCAN_TARGET_ROW) == true) {
            batchScanTargetRowId = savedInstanceState.getLong(KEY_BATCH_SCAN_TARGET_ROW)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        batchScanTargetRowId?.let { outState.putLong(KEY_BATCH_SCAN_TARGET_ROW, it) }
    }

    fun setIndexPubSelector(index: Int) {
        indexPubSelector = index
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // #565: compose and the in-sheet broadcast confirm refuse
        // obscured taps; the host Activity window hides overlays on
        // API 31+. Released in onDestroyView so Collection Details
        // does not keep the hide after Send leaves.
        activity?.window?.acquireHideUntrustedOverlays(this)
        fragmentSpendBinding.composeBtn.refuseObscuredTouches()
        fragmentSpendBinding.fragmentBroadcastTx.broadCastTransactionBtn.refuseObscuredTouches()
        context?.cacheDir?.let { viewModel.bindShareCache(it) }

        parentFragmentManager.setFragmentResultListener(REQUEST_SCAN_PAYMENT, viewLifecycleOwner) { _, bundle ->
            val decoded = bundle.getString(CameraFragmentBottomSheet.RESULT_TEXT) ?: return@setFragmentResultListener

            // #350: the #247/#248 scan gate at the consumer. The sheet's
            // decode callback re-fires while the same QR sits in frame, and the
            // scan-time advisory below would toast on every frame without it.
            val now = SystemClock.elapsedRealtime()
            if (!shouldAdmitScan(lastDecodePayload, lastDecodeAtMs, decoded, now)) {
                return@setFragmentResultListener
            }
            lastDecodePayload = decoded
            lastDecodeAtMs = now
            if (FormatsUtilGeneric.getInstance().isBitcoinUri(decoded)) {
                // #350: the amount can be absent (bech32 fallback, no ?amount=) -
                // null-safe above. The verdict is on the extracted address.
                val scannedAddress = FormatsUtilGeneric.getInstance().getBitcoinAddress(decoded)
                // Edge case 2: remember that this single-send destination came
                // from a payment request, so the card can say so after a swap.
                if (!viewModel.isBatchMode()) pendingBip21Address = scannedAddress
                val satsAmount = FormatsUtilGeneric.getInstance().getBitcoinAmount(decoded)?.toDoubleOrNull() ?: 0.0
                if (viewModel.isBatchMode()) {
                    val targetRowId = resolveBatchScanTargetRowId()
                    if (targetRowId != null) {
                        viewModel.setBatchRowAddress(targetRowId, scannedAddress.orEmpty(), BatchEntrySource.SCANNED)
                        if (satsAmount.toLong() > 0L) {
                            viewModel.setBatchRowAmount(targetRowId, satsAmount.toLong())
                        }
                    }
                    batchScanTargetRowId = null
                } else {
                    fragmentSpendBinding.btcAddress.setText(scannedAddress)
                    fragmentSpendBinding.btcEditText.setText(MonetaryUtil.getInstance().getBTCDecimalFormat(satsAmount.toLong()))
                }
                adviseScannedPayment(scannedAddress)
            } else if (decoded.length < 100) {
                if (viewModel.isBatchMode()) {
                    val targetRowId = resolveBatchScanTargetRowId()
                    if (targetRowId != null) {
                        viewModel.setBatchRowAddress(targetRowId, decoded, BatchEntrySource.SCANNED)
                    }
                    batchScanTargetRowId = null
                } else {
                    fragmentSpendBinding.btcAddress.setText(decoded)
                }
                adviseScannedPayment(decoded)
            }
            (parentFragmentManager.findFragmentByTag(TAG_SCAN) as? CameraFragmentBottomSheet)?.dismiss()
        }
        parentFragmentManager.setFragmentResultListener(REQUEST_SCAN_ADDRESS, viewLifecycleOwner) { _, bundle ->
            val decoded = bundle.getString(CameraFragmentBottomSheet.RESULT_TEXT) ?: return@setFragmentResultListener

            // #350: the #247/#248 scan gate at the consumer. The sheet's
            // decode callback re-fires while the same QR sits in frame, and the
            // scan-time advisory below would toast on every frame without it.
            val now = SystemClock.elapsedRealtime()
            if (!shouldAdmitScan(lastDecodePayload, lastDecodeAtMs, decoded, now)) {
                return@setFragmentResultListener
            }
            lastDecodePayload = decoded
            lastDecodeAtMs = now
            if (decoded.length < 100) {
                if (viewModel.isBatchMode()) {
                    val targetRowId = resolveBatchScanTargetRowId()
                    if (targetRowId != null) {
                        viewModel.setBatchRowAddress(targetRowId, decoded, BatchEntrySource.SCANNED)
                    }
                    batchScanTargetRowId = null
                } else {
                    fragmentSpendBinding.btcAddress.setText(decoded)
                }
                adviseScannedPayment(decoded)
            }
            (parentFragmentManager.findFragmentByTag(TAG_SCAN) as? CameraFragmentBottomSheet)?.dismiss()
        }

        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        exchangeRateRepository.getRateLive().observe(this.viewLifecycleOwner) {
            rate = it
            DecimalFormat.getNumberInstance().currency = Currency.getInstance(rate.currency)
        }

        fragmentSpendBinding.fragmentComposeTx.totalBTC.setOnClickListener { spendAvailable() }
        fragmentSpendBinding.fragmentComposeTx.textView12.setOnClickListener { spendAvailable() }

        watchAddressAndAmount()

        fragmentSpendBinding.toEditText.setEndIconOnClickListener {
            val string = AndroidUtil.getClipBoardString(requireContext())
            fragmentSpendBinding.btcAddress.setText(string)
        }

        setBalance(mCollection!!.pubs[findFirstNonAddressPubkey()-1])

        if (isAdded) {
            setPubKeySelector()
            if (indexPubSelector != -1) {
                setDropDownPub(indexPubSelector)
            }
        }


        setUpFee()
        disableSendTextViewStateSaving()
        setUpDraftUi()
        restoreOrShowDraftOnOpen()

        fragmentSpendBinding.fragmentBroadcastTx.broadCastTransactionBtn.setOnClickListener {
            // #385: same latch as COMPOSE. startActivity does not cover
            // the button until the new window is up, so a second tap
            // stacked a second Broadcast screen.
            if (!broadcastScreen.tryOpen()) return@setOnClickListener
            // #635: proceed re-verifies the reviewed wallet. A reviewed
            // input spent or frozen since the review closes it (the
            // freshReview observer toasts) and the broadcast never starts.
            if (!viewModel.recheckReviewedInputs()) {
                broadcastScreen.tryClose()
                return@setOnClickListener
            }
            val host = context
            if (host == null) {
                broadcastScreen.tryClose()
                return@setOnClickListener
            }
            startActivity(Intent(host, BroadcastTx::class.java))
        }

        viewModel.psbtLive.observe(viewLifecycleOwner) {
            // #671: the PSBT hex card is gone from the review sheet -
            // Copy/Export read this same reviewed snapshot.
            if (!it.isNullOrBlank()) {
                viewModel.markPsbtExportedOrShared()
            }
            generateQRCode(it)
            qrCodeString = it
        }

        // #635: paint the pre-QR diagram for the snapshot the screen
        // just opened - and clear the card when the review closes.
        // #706: its landing is one half of what opens the review.
        viewModel.txDiagram.observe(viewLifecycleOwner) {
            renderTxDiagram(it)
            if (reviewPending) {
                diagramLanded = true
                openReviewWhenReady()
            }
        }

        // #566: a reviewed input was spent or frozen. Close the review
        // and say so. An unrelated coin change does not post this.
        viewModel.freshReview.observe(viewLifecycleOwner) { resId ->
            if (resId == null || _fragmentSpendBinding == null) return@observe
            viewModel.consumeFreshReview()
            toast(resId)
            closeUnsignedScreen()
        }
        // #635: the fresh-destination verdict - confirmed or refused -
        // is said out loud, once.
        viewModel.destinationNotice.observe(viewLifecycleOwner) { resId ->
            if (resId == null) return@observe
            viewModel.consumeDestinationNotice()
            // #635: a confirmed own destination lands its fresh
            // address in the To field; the watcher guard keeps the
            // replay from filing it as a typed external destination.
            // #873: an automatic swap before compose lands its fresh
            // address in To the same way, and keeps the label beside it.
            if (resId == R.string.send_destination_fresh_confirmed ||
                resId == R.string.send_freshness_autoswapped
            ) {
                // #729 item 3: a swap is the one To change the label
                // the user typed survives - read it now (the latest
                // text, not a copy from the tap) and put it back below.
                val keptLabel = fragmentSpendBinding.destinationLabelEditText.text?.toString()
                    .takeIf { viewModel.lastConfirmedWasSwap() }
                applyingOwnDestination = true
                fragmentSpendBinding.btcAddress.setText(
                    viewModel.destinationAddress()
                )
                applyingOwnDestination = false
                // The To change above cleared the label; any other To
                // change still does.
                if (keptLabel != null) {
                    fragmentSpendBinding.destinationLabelEditText.setText(keptLabel)
                }
            }
            // #646 leg 4: a confirmed verdict names the index the walk
            // landed on, so a counter/walk divergence can never hide
            // behind a bare "confirmed" again.
            val walked = viewModel.destinationWalkIndex()
            if (resId == R.string.send_freshness_autoswapped) {
                // The advisory under To says what happened; no toast.
            } else if (resId == R.string.send_destination_fresh_confirmed && walked != null) {
                val host = context
                if (host != null) {
                    Toast.makeText(
                        host,
                        host.getString(
                            // #729: never say "confirmed, unused" while the
                            // freshness note says it could not be confirmed.
                            if (viewModel.destinationFreshness.value == null) {
                                R.string.send_destination_fresh_confirmed_index
                            } else {
                                R.string.send_destination_fresh_unconfirmed_index
                            },
                            walked
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                toast(resId)
            }
        }
        // A do-not-spend mark does not rewrite the UTXO rows, so the
        // table observer never sees a freeze on its own. #612: the figure
        // and the pool compose spends are re-derived with it.
        UtxoMetaUtil.blockedChanges.observe(viewLifecycleOwner) {
            viewModel.onDoNotSpendChanged()
        }

        // #730: the reviewed offer's re-check state - warning
        // only, never a block. Null hides the card: no reviewed
        // automatic offer, or no opinion about it.
        viewModel.offerReview.observe(viewLifecycleOwner) { renderOfferReview() }
        // #730: the explicit recompose tap - ViewModel-owned and
        // fail-safe; the button only ever enables on a STALE
        // verdict, and Broadcast stays reachable throughout.
        fragmentSpendBinding.fragmentBroadcastTx.staleOfferRecomposeButton.setOnClickListener {
            viewModel.recomposeStaleOffer()
        }

        viewModel.validSpend.observe(viewLifecycleOwner) {
            fragmentSpendBinding.composeBtn.isEnabled = it
            fragmentSpendBinding.composeBtn.alpha = if (it) 1f else 0.6f
        }

        // #669/#685: the compose progress pair - the bar and its line
        // live in the bottom strip now, above the Compose button, and
        // show while selection validation runs OR the Compose-tap work
        // does, so the button's wait reads as work in progress, not as
        // a dead button.
        viewModel.composing.observe(viewLifecycleOwner) { renderComposeStatus() }

        // #294: say why the button is disabled, on the field responsible.
        viewModel.spendBlocker.observe(viewLifecycleOwner) { showSpendBlocker(it) }
        fragmentSpendBinding.composeRetryBtn.setOnClickListener { viewModel.retryCompose() }
        viewModel.unsyncedXpubNote.observe(viewLifecycleOwner) { note ->
            val label = fragmentSpendBinding.unsyncedXpubNote
            label.text = note.orEmpty()
            label.visibility = if (note.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        // #702: the neutral round note - up while a sync round has the
        // verdict quieted, gone the moment an honest verdict lands.
        viewModel.roundNotice.observe(viewLifecycleOwner) { resId ->
            val note = fragmentSpendBinding.roundNote
            note.text = resId?.let { getString(it) }.orEmpty()
            note.visibility = if (resId == null) View.GONE else View.VISIBLE
        }
        viewModel.selectableSpendable.observe(viewLifecycleOwner) { showAvailable() }

        setUpCoinControl()
        setUpDestinationPicker()
        setUpBatchSend()

        fragmentSpendBinding.fragmentBroadcastTx.psbtCopyBtn.setOnClickListener {
            viewModel.markPsbtExportedOrShared()
            val psbt = viewModel.psbtLive.value
            if (psbt?.length == 0) {
                return@setOnClickListener
            }
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
            val clipData = SensitiveClipboard.sensitivePlainText("PSBT", psbt)
            if (cm != null) {
                SensitiveClipboard.copy(context, cm, clipData)
                Toast.makeText(context, getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT)
                        .show()
            }
        }

        // #612: a spend-all sends the coins' total minus the miner fee.
        // setBtcEdit does not count as an edit, so spend-all stays on.
        viewModel.spendAllSentSats.observe(viewLifecycleOwner) { sent ->
            if (sent == null || _fragmentSpendBinding == null || !viewModel.isSpendAll()) {
                return@observe
            }
            amountSats = sent
            if (prefsUtil.streetMode == true) {
                setBtcEdit("••••••")
                if (prefsUtil.fiatDisabled != true) {
                    setFiatEdit("••••••")
                }
            } else {
                setBtcEdit(SatsAmount.formatBtc(sent))
                setFiatFor(sent)
            }
        }

        viewModel.minerFee.observe(viewLifecycleOwner) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.totalMinerFee.text = it
        }

        fragmentSpendBinding.fragmentBroadcastTx.psbtShareBtn.setOnClickListener { view1 ->
            // #385: a second tap before the menu window is up showed
            // another menu on top of the first. Dismiss (item chosen
            // or cancelled) releases it, so Export works again.
            if (!exportMenu.tryOpen()) return@setOnClickListener
            val popup = PopupMenu(requireContext(), view1)
            popup.setOnDismissListener { _ -> exportMenu.tryClose() }
            popup.menuInflater.inflate(R.menu.send_share_menu, popup.menu)
            popup.setOnMenuItemClickListener {
                when (it.itemId) {
                    R.id.menu_share_as_text -> sharePsbtAsText()
                    R.id.menu_save_as_psbt -> {
                        sharePSBTFile()
                    }
                    R.id.menu_share_psbt -> {
                        shareReviewedPsbt()
                    }
                    R.id.menu_save_as_text_file -> {
                        saveTxtFile()
                    }
                }
                true
            }
            popup.show()
        }

        fragmentSpendBinding.composeBtn.setOnClickListener {
            it.hideKeyboard()
            // #385: one Unsigned Transaction screen. The second tap of a
            // double tap used to call makeTx() and containerTransform
            // again while the first transform was still running; Back
            // then left that second screen up. A compose that produces
            // no PSBT releases the latch so the form can be retried.
            if (!unsignedScreen.tryOpen()) return@setOnClickListener
            // #685/#706: the bar goes up at the tap and a frame draws
            // with it BEFORE the compose work starts - the work used to
            // run inside this handler, so the frame never drew and only
            // the status bar colour (a window attribute, applied apart
            // from the view tree) showed. The review opens once the
            // diagram and the QR frames have both landed.
            reviewPending = true
            diagramLanded = false
            qrLanded = false
            viewModel.beginComposeTap()
            afterBarFrame { composeTap() }
        }

        setUpToolbar()
    }

    /**
     * #350: the scan-time verdict - the moment of scan says something.
     * The #334 inline field errors still land afterwards off the
     * watcher, and manual typing keeps its own toast; what was missing
     * is the advisory AT scan: invalid payloads named at the moment of
     * scan, and a well-formed address for the OTHER network named too -
     * FormatsUtil.isValidBitcoinAddress decodes bech32 without comparing
     * the HRP to the active network, so a mainnet bc1 scans as valid on
     * a testnet rig and the watcher stays silent (#294 classifier here).
     */
    private fun adviseScannedPayment(scanned: String?) {
        if (scanned == null || scanned.isBlank() ||
            !FormatsUtil.isValidBitcoinAddress(scanned)
        ) {
            Toast.makeText(requireContext(), getString(R.string.send_error_invalid_address), Toast.LENGTH_LONG).show()
            return
        }
        if (viewModel.isWrongNetworkAddress(scanned)) {
            Toast.makeText(requireContext(), getString(R.string.send_error_wrong_network), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * #706: run [work] once a frame carrying the compose bar has been
     * drawn. The first frame callback runs at the start of the frame
     * that lays out and draws the bar; the second at the start of the
     * next, after that frame was handed to the renderer.
     */
    private fun afterBarFrame(work: () -> Unit) {
        val choreographer = Choreographer.getInstance()
        choreographer.postFrameCallback {
            choreographer.postFrameCallback {
                if (_fragmentSpendBinding != null && reviewPending) work()
            }
        }
    }

    /** #706: the Compose-tap work - makeTx, then the diagram build. */
    private fun composeTap() {
        // #644: the label typed beside To is noted at compose, for a
        // typed external destination and (#729) for a verified
        // own-collection pick alike, but only held for the review: it
        // is written when a transaction paying that address is
        // broadcast, so backing out of the review stores nothing. An
        // own pick's label is stored so the fresh-address walk does
        // not count it, so it never marks the receive address as
        // handed out. A blank label notes nothing.
        viewModel.setDestinationLabel(
            fragmentSpendBinding.destinationLabelEditText.text?.toString().orEmpty()
        )
        if (!viewModel.makeTx()) {
            unsignedScreen.tryClose()
            when (viewModel.takeSnapshotError()) {
                SendViewModel.PsbtSnapshotError.REBUILD_IN_FLIGHT ->
                    // #702: a round in flight is the likelier reason
                    // a rebuild is owed - say that, not "rebuilding".
                    if (SyncRoundSignal.isRoundInFlight) {
                        toast(R.string.send_syncing_input_note)
                    } else {
                        toast(R.string.send_psbt_rebuilding)
                    }
                SendViewModel.PsbtSnapshotError.UNUSABLE ->
                    toast(R.string.send_psbt_unusable)
                null -> Unit
            }
            // #685: no review opens - the bar comes down here.
            reviewPending = false
            viewModel.endComposeTap()
            return
        }
        viewModel.buildTxDiagram()
    }

    /**
     * #706: open the review once the diagram has painted and the QR
     * outcome is ready, so the bar is up from the tap until the screen
     * is there. #785: exceeding the QR frame cap is also a completed QR
     * outcome; the review opens with file export instead of animation.
     */
    private fun openReviewWhenReady() {
        if (!reviewPending || !diagramLanded || !qrLanded) return
        reviewPending = false
        viewModel.endComposeTap()
        requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), R.color.v3_accent)
        containerTransform(fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView, fragmentSpendBinding.composeBtn)
    }

    private fun setUpToolbar() {
        fragmentSpendBinding.fragmentBroadcastTx.unsignedTxToolbar.setNavigationOnClickListener {
            closeUnsignedScreen()
        }
        fragmentSpendBinding.sendAppBar.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.mpm_black))
        (activity as SentinelActivity).window.navigationBarColor = ContextCompat.getColor(requireContext(), R.color.grey_homeActivity)
        fragmentSpendBinding.sendAppBar.setNavigationOnClickListener {
            requireActivity().onBackPressed()
        }

        fragmentSpendBinding.sendAppBar.setOnMenuItemClickListener { menu ->
            if (menu.itemId == R.id.action_clear_draft) {
                clearFormWithUndo()
                return@setOnMenuItemClickListener true
            }
            if (menu.itemId == R.id.action_scan_qr) {
                if (!AndroidUtil.isPermissionGranted(
                        Manifest.permission.CAMERA,
                        requireContext()
                    )
                ) {
                    this.askCameraPermission()
                } else {
                    showScanner(REQUEST_SCAN_PAYMENT)
                }
            }
            true
        }
    }

    fun askCameraPermission() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(resources.getString(R.string.permission_alert_dialog_title_camera))
            .setMessage(resources.getString(R.string.permission_dialog_message_camera))
            .setNegativeButton(resources.getString(R.string.no)) { _, _ ->
                Toast.makeText(context, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            }
            .setPositiveButton(resources.getString(R.string.yes)) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA),
                        SentinelActivity.CAMERA_PERMISSION
                    )
                }
            }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // NOTE: grantResults can be EMPTY when the dialog is cancelled - never index it directly.
        if (requestCode != SentinelActivity.CAMERA_PERMISSION) return
        when (permissionResultOf(grantResults)) {
            // #446: the toolbar scan is a payment scan (URI amount plus
            // address). The grant arm used to open the address-only
            // scanner, and a denial still opened that sheet. Open the
            // same payment scanner the already-granted toolbar path uses,
            // and leave the send screen alone when the camera is refused.
            PermissionResult.GRANTED -> showScanner(REQUEST_SCAN_PAYMENT)
            PermissionResult.DENIED ->
                Toast.makeText(context, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            PermissionResult.CANCELLED -> Unit
        }
    }

    /**
     * #385: the scan icon is showAsAction=always, so a double tap can
     * arrive before the sheet's window takes the gesture. One sheet
     * per tag, the same guard the coin picker already uses. isAdded
     * covers the permission dialog outliving the fragment.
     */
    private fun showScanner(requestKey: String, targetRowId: Long? = null) {
        if (!isAdded) return
        if (parentFragmentManager.findFragmentByTag(TAG_SCAN) != null) return
        batchScanTargetRowId = targetRowId
        CameraFragmentBottomSheet.newInstance(requestKey)
            .show(parentFragmentManager, TAG_SCAN)
    }


    private fun sharePsbtAsText() {
        viewModel.markPsbtExportedOrShared()
        val psbtString = viewModel.psbtLive.value
        val sendIntent: Intent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, psbtString)
            type = "text/plain"
        }
        val shareIntent = Intent.createChooser(sendIntent, null)
        try {
            startActivity(shareIntent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "PSBT text share failed")
            toast(R.string.send_share_failed)
        }
    }

    /**
     * Removes a share cache file that was not handed off.
     * A false return is logged without the path or the PSBT payload.
     */
    private fun deleteShareCache(psbtFile: File) {
        if (psbtFile.delete()) return
        Timber.w("PSBT share cache file was not deleted")
    }

    /**
     * #566: share the reviewed bytes. The cache file is that snapshot,
     * not whatever the composer holds after a resume. A failure here
     * (missing snapshot, FileProvider, no share target) is a message.
     */
    private fun shareReviewedPsbt() {
        viewModel.markPsbtExportedOrShared()
        val host = context ?: return
        val psbtFile = PsbtShareFiles.create(host.cacheDir)
        val outcome = PsbtFileExport.write(
            bytes = viewModel.getPsbtBytes(),
            params = SentinelState.getNetworkParam(),
            documentAlreadyExists = false,
            open = { psbtFile.outputStream() },
            delete = { if (psbtFile.exists()) psbtFile.delete() else true },
        )
        if (outcome !is PsbtFileExport.Outcome.Saved) {
            toast(PsbtFileExport.messageRes(outcome, sharing = true))
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                host,
                "${host.packageName}.provider",
                psbtFile
            )
            startActivity(PsbtShareFiles.chooser(uri))
        } catch (e: CancellationException) {
            // Cancellation is not a share failure. We still remove the cache
            // file, then let the cancellation propagate.
            deleteShareCache(psbtFile)
            throw e
        } catch (e: Exception) {
            // A chooser or setup failure removes the cache file we just wrote.
            // When deletion returns false, we log a warning with no path and
            // no payload.
            deleteShareCache(psbtFile)
            Timber.w(e, "PSBT share failed")
            toast(R.string.send_share_failed)
        }
    }

    private fun sharePSBTFile() {
        val refusal = PsbtFileExport.refusal(
            viewModel.getPsbtBytes(),
            SentinelState.getNetworkParam(),
        )
        if (refusal != null) {
            toast(
                if (refusal == PsbtFileExport.Refusal.MISSING) {
                    R.string.send_export_again
                } else {
                    R.string.send_psbt_unusable
                }
            )
            return
        }
        val fileUUID = UUID.randomUUID()
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, "${fileUUID}.psbt")
        }
        startDocumentPickerForResult(intent, REQ_CODE_SAVE_PSBT)
    }

    private fun saveTxtFile() {
        val refusal = PsbtFileExport.textRefusal(
            viewModel.psbtLive.value,
            SentinelState.getNetworkParam(),
        )
        if (refusal != null) {
            toast(
                if (refusal == PsbtFileExport.Refusal.MISSING) {
                    R.string.send_export_again
                } else {
                    R.string.send_psbt_unusable
                }
            )
            return
        }
        val fileUUID = UUID.randomUUID()
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain" // Set the MIME type for text files
            putExtra(Intent.EXTRA_TITLE, "${fileUUID}.txt")
        }
        startDocumentPickerForResult(intent, REQ_CODE_SAVE_TXT)
    }

    /**
     * #361: the two save doors' results, consumed by the fragment that
     * launched them - the #362 fragment-side shape. The text door still
     * reads the reviewed snapshot at result time.
     *
     * #566: the PSBT door writes that same snapshot and nothing else.
     * If the process died while the picker was open, the snapshot is
     * gone: delete the empty document and ask for another export. Do
     * not compose a new PSBT to fill it.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CODE_SAVE_PSBT && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            val outcome = PsbtFileExport.write(
                bytes = viewModel.getPsbtBytes(),
                params = SentinelState.getNetworkParam(),
                documentAlreadyExists = true,
                open = { context?.contentResolver?.openOutputStream(uri, "rwt") },
                delete = { context?.let { PsbtFileExport.deleteExportedDocument(it, uri) } ?: false },
            )
            if (outcome is PsbtFileExport.Outcome.Saved) {
                view?.let { parent ->
                    requireActivity().showFloatingSnackBar(parent, text = "File saved to ${uri.path}")
                }
            } else {
                toast(PsbtFileExport.messageRes(outcome, sharing = false))
            }
        }
        else if (requestCode == REQ_CODE_SAVE_TXT && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            val host = context ?: return
            val outcome = PsbtFileExport.writeText(
                text = viewModel.psbtLive.value,
                params = SentinelState.getNetworkParam(),
                documentAlreadyExists = true,
                open = { host.contentResolver.openOutputStream(uri, "rwt") },
                delete = { PsbtFileExport.deleteExportedDocument(host, uri) },
            )
            if (outcome is PsbtFileExport.Outcome.Saved) {
                view?.let { parent ->
                    requireActivity().showFloatingSnackBar(parent, text = "Txt file saved to ${uri.path}")
                }
            } else {
                toast(PsbtFileExport.messageRes(outcome, sharing = false))
            }
        }
    }

    /**
     * #294: puts the reason composing is blocked on the field that caused it.
     *
     * An empty address or amount carries no message - the user has not
     * finished typing and does not need telling. Everything else names the
     * problem: a malformed address, an address for the other network, an
     * amount beyond the spendable balance, or no Dojo paired.
     */
    private fun showSpendBlocker(blocker: SendViewModel.SpendBlocker) {
        val addressError = when (blocker) {
            SendViewModel.SpendBlocker.INVALID_ADDRESS ->
                getString(R.string.send_error_invalid_address)
            SendViewModel.SpendBlocker.WRONG_NETWORK ->
                getString(R.string.send_error_wrong_network)
            SendViewModel.SpendBlocker.DESTINATION_UNVERIFIED ->
                getString(R.string.send_destination_unverified)
            SendViewModel.SpendBlocker.CHANGE_IS_DESTINATION ->
                getString(R.string.send_error_change_is_destination)
            else -> null
        }
        val amountError = when (blocker) {
            SendViewModel.SpendBlocker.NO_FUNDS ->
                getString(R.string.send_error_no_funds)
            SendViewModel.SpendBlocker.INSUFFICIENT_FUNDS ->
                getString(R.string.send_error_insufficient_funds)
            SendViewModel.SpendBlocker.CANNOT_COMPOSE ->
                getString(R.string.send_error_cannot_compose)
            SendViewModel.SpendBlocker.SELECTION_INSUFFICIENT ->
                getString(R.string.send_error_selection_insufficient)
            SendViewModel.SpendBlocker.SELECTION_BLOCKED ->
                getString(R.string.send_error_selection_blocked)
            SendViewModel.SpendBlocker.SELECTION_MISSING ->
                getString(R.string.send_error_selection_missing)
            SendViewModel.SpendBlocker.BATCH_TEN_NEEDS_MAX ->
                getString(R.string.send_batch_ten_needs_max)
            SendViewModel.SpendBlocker.BATCH_POSTMIX_UNSUPPORTED ->
                getString(R.string.send_batch_postmix_refused)
            SendViewModel.SpendBlocker.FEE_LIMIT_EXCEEDED ->
                getString(R.string.send_batch_fee_limit_exceeded)
            SendViewModel.SpendBlocker.CHANGE_IS_DUST ->
                getString(R.string.send_batch_change_is_dust)
            else -> null
        }
        // #706/#673: both lines go to the advisory container under the
        // amount rows, never into a field's own error slot - that grew
        // the BTC box and pushed the amount rows out of line.
        setAdvisory(fragmentSpendBinding.addressAdvisory, addressError)
        setAdvisory(fragmentSpendBinding.amountAdvisory, amountError)
        renderComposeStatus()
    }

    private fun setAdvisory(line: TextView, text: String?) {
        line.text = text.orEmpty()
        line.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * #612/#685/#706: the one status row above COMPOSE - the bar and its
     * line while inputs and fee calculate ("Calculating...") and from the
     * Compose tap until the review opens ("Composing..."), or the reason
     * a Dojo or prev-tx failure stopped the compose, with Retry. A Dojo
     * failure is not the amount's fault, so it is shown here instead of
     * under BTC.
     */
    private fun renderComposeStatus() {
        showComposeStatus(viewModel.spendBlocker.value ?: SendViewModel.SpendBlocker.NONE)
    }

    private fun showComposeStatus(blocker: SendViewModel.SpendBlocker) {
        val binding = _fragmentSpendBinding ?: return
        val failure = when (blocker) {
            // #612: no Dojo paired speaks here, once - with the #702
            // refusal it replaces under BTC (same state, named once).
            SendViewModel.SpendBlocker.NO_DOJO ->
                getString(R.string.send_error_no_dojo)
            SendViewModel.SpendBlocker.DOJO_UNREACHABLE ->
                getString(R.string.send_error_dojo_unreachable)
            SendViewModel.SpendBlocker.PREV_TX_UNVERIFIED ->
                getString(R.string.send_error_prev_tx_unverified)
            else -> null
        }
        // A pending review keeps the bar up even if a validation verdict
        // posted just before the tap lands after it and clears the flag.
        val working = (viewModel.composing.value == true || reviewPending) && failure == null
        binding.computingBar.visibility = if (working) View.VISIBLE else View.GONE
        val line = when {
            failure != null -> failure
            working -> getString(
                if (reviewPending) R.string.send_composing_tap else R.string.send_computing
            )
            else -> ""
        }
        binding.composeStatusText.text = line
        binding.composeStatusText.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        binding.composeStatusRow.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        binding.composeRetryBtn.visibility =
            if (failure != null && blocker.canRetry) View.VISIBLE else View.GONE
    }

    /**
     * #190: the coin control affordance. "Automatic" stays the default; the
     * picker pins an exact input set into the ViewModel, and this row shows
     * which mode the next compose will use. While coins are pinned, the
     * available figure (and the tap-to-spend-all on it) is their total, so
     * "spend all" spends exactly the pinned coins.
     */
    private fun setUpCoinControl() {
        val compose = fragmentSpendBinding.fragmentComposeTx
        val openPicker = View.OnClickListener {
            if (childFragmentManager.findFragmentByTag(CoinPickerBottomSheet.TAG) == null) {
                CoinPickerBottomSheet().show(childFragmentManager, CoinPickerBottomSheet.TAG)
            }
        }
        compose.coinControlBtn.setOnClickListener(openPicker)
        compose.coinControlRow.setOnClickListener(openPicker)

        viewModel.pinnedTotal.observe(viewLifecycleOwner) { renderCoinControl() }
        viewModel.pinnedOutpoints.observe(viewLifecycleOwner) { renderCoinControl() }
    }

    /**
     * #635: the destination affordance - open the own-collection
     * picker. One sheet per tag, the coin picker's guard.
     */
    private fun setUpDestinationPicker() {
        // #729 item 3: the used own address card - keep, or swap to the
        // fresh Deposit address it already shows. Advisory only.
        viewModel.reusedAddress.observe(viewLifecycleOwner) { card ->
            if (_fragmentSpendBinding == null) return@observe
            if (viewModel.destinationSwapStatus.value == DestinationSwapStatus.Unchanged) {
                renderReuseCard(fragmentSpendBinding, card)
            }
        }
        viewModel.destinationSwapStatus.observe(viewLifecycleOwner) { status ->
            if (_fragmentSpendBinding == null) return@observe
            renderDestinationSwapCard(fragmentSpendBinding, status, swapCardSyncText(status))
        }
        // #729: one freshness message for a picked or swapped address;
        // it refreshes while a sync runs and clears once the walk is
        // confirmed against a finished sync.
        viewModel.destinationFreshness.observe(viewLifecycleOwner) { note ->
            if (_fragmentSpendBinding == null) return@observe
            renderDestinationFreshnessNote()
        }
        // #873: the advisory after an automatic swap before compose.
        viewModel.autoSwapAdvisory.observe(viewLifecycleOwner) {
            if (_fragmentSpendBinding == null) return@observe
            renderDestinationFreshnessNote()
        }

        fragmentSpendBinding.reusedAddressKeepBtn.setOnClickListener {
            viewModel.keepUsedAddress()
        }
        fragmentSpendBinding.reusedAddressSwapBtn.setOnClickListener {
            // The shared auto-swap card has one action: keep the original
            // after a swap, or go back to a fresh address after keeping it.
            when (viewModel.destinationSwapStatus.value) {
                is DestinationSwapStatus.AutoSwapped -> {
                    viewModel.keepOriginalDestination()
                    return@setOnClickListener
                }
                is DestinationSwapStatus.KeptOriginal -> {
                    viewModel.useFreshAfterKeepDestination()
                    return@setOnClickListener
                }
                else -> Unit
            }
            // the address on the card is the address the tap commits
            val shown = viewModel.reusedAddress.value
            val fresh = shown?.freshAddress
            val freshIndex = shown?.freshIndex
            if (fresh != null && freshIndex != null) {
                viewModel.swapToFreshOwnAddress(fresh, freshIndex)
            }
        }
        fragmentSpendBinding.destinationPickerBtn.setOnClickListener {
            if (childFragmentManager.findFragmentByTag(DestinationPickerBottomSheet.TAG) == null) {
                DestinationPickerBottomSheet()
                    .show(childFragmentManager, DestinationPickerBottomSheet.TAG)
            }
        }
    }

    /**
     * #729/#873: the note under To. A freshness note wins while it
     * stands; otherwise the advisory of an automatic swap before
     * compose, if there is one.
     */
    /** The non-blocking freshness note shown inside the shared swap card, if any. */
    private fun swapCardSyncText(status: DestinationSwapStatus?): String? =
        destinationSwapCardSyncText(requireContext(), status)

    private fun renderDestinationFreshnessNote() {
        val binding = _fragmentSpendBinding ?: return
        val view = binding.destinationFreshnessNote
        val note = viewModel.destinationFreshness.value
        val swapped = viewModel.autoSwapAdvisory.value
        val text = when {
            note != null -> freshnessNoteText(view.context, note)
            swapped != null -> view.context.getString(
                R.string.send_freshness_autoswapped,
                freshnessCollectionName(view.context, swapped),
            )
            else -> ""
        }
        view.text = text
        view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderCoinControl() {
        if (_fragmentSpendBinding == null) return
        val pinned = viewModel.pinnedOutpoints.value ?: emptySet()
        val pinnedTotal = viewModel.pinnedTotal.value
        fragmentSpendBinding.fragmentComposeTx.coinControlMode.text =
            if (pinned.isEmpty()) {
                getString(R.string.coin_picker_mode_auto)
            } else {
                getString(
                    R.string.coin_picker_mode_pinned,
                    pinned.size,
                    // #643: the pinned total rides the same display door.
                    StreetModeDisplay.formatBalance(
                        pinnedTotal ?: 0L, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
                    )
                )
            }
        showAvailable()
    }

    private fun showAvailable() {
        if (_fragmentSpendBinding == null) return
        val pinnedTotal = viewModel.pinnedTotal.value
        val pinned = !viewModel.pinnedOutpoints.value.isNullOrEmpty()
        // #612: the sum of the coins compose spends (#612 fix 1).
        val pool = viewModel.selectableSpendable.value
        availableBalance = if (pinned && pinnedTotal != null) {
            pinnedTotal
        } else {
            pool ?: accountSpendable
        }
        // #643: the available figure follows the wallet's display selection
        // through the one formatter door - street mode masks it with the rest.
        fragmentSpendBinding.fragmentComposeTx.totalBTC.text =
            StreetModeDisplay.formatBalance(
                availableBalance, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
            )
    }

    /**
     * #385: leave the Unsigned Transaction screen once. The toolbar
     * close and system Back both come through here, so a double tap
     * on close does not start a second return transform. Visibility
     * is checked as well as the latch: a screen that is showing must
     * still close if the two ever diverge.
     */
    /**
     * #730: paint the reviewed offer's re-check state on the
     * review sheet, straight from the pure decision: the warning
     * line and the recompose affordance while the state says
     * either is owed, hidden while it does not. Warning only -
     * the broadcast button, the QR, the exports and the reviewed
     * bytes are never touched by this render.
     */
    private fun renderOfferReview() {
        if (_fragmentSpendBinding == null) return
        renderBatchStaleAdvisory(viewModel.batchStaleAdvisory.value)
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val state = viewModel.offerReview.value ?: run {
            sheet.staleOfferCard.visibility = View.GONE
            return
        }
        val decision = offerReviewDecision(state)
        // #730: a state that owes nothing (CURRENT) hides the card
        // entirely - an empty card with margins is not silence,
        // it is clutter.
        if (decision.warning == null && decision.recomposeLabel == null) {
            sheet.staleOfferCard.visibility = View.GONE
            return
        }
        sheet.staleOfferCard.visibility = View.VISIBLE
        sheet.staleOfferWarning.text = decision.warning.orEmpty()
        sheet.staleOfferWarning.visibility =
            if (decision.warning == null) View.GONE else View.VISIBLE
        sheet.staleOfferRecomposeButton.text = decision.recomposeLabel.orEmpty()
        sheet.staleOfferRecomposeButton.visibility =
            if (decision.recomposeLabel == null) View.GONE else View.VISIBLE
        sheet.staleOfferRecomposeButton.isEnabled = decision.recomposeEnabled
    }

    private fun closeUnsignedScreen() {
        // #706: Back while the review is still being built cancels the
        // compose - nothing is on screen to transform away from.
        if (reviewPending) {
            reviewPending = false
            cancelQr()
            viewModel.endComposeTap()
            viewModel.clearReviewedPsbt()
            unsignedScreen.tryClose()
            return
        }
        // #566: the reviewed PSBT does not outlive the screen.
        // clearReviewedPsbt deletes the share cache file.
        cancelQr()
        viewModel.clearReviewedPsbt()
        val unsigned = fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView
        val wasOpen = unsignedScreen.tryClose()
        if (!wasOpen && unsigned.visibility != VISIBLE) return
        containerTransform(fragmentSpendBinding.composeBtn, unsigned)
    }

    private fun containerTransform(enter: View, leaving: View) {
        val sceneRoot = view as ViewGroup
        // #385: an in-flight MaterialContainerTransform adds a
        // full-screen overlay and, on end, reveals its end view. Back
        // during the 400ms compose animation has to finish that
        // transform first, or its end puts the Unsigned Transaction
        // screen back up after the user has left it.
        TransitionManager.endTransitions(sceneRoot)

        val transform = MaterialContainerTransform()
        transform.scrimColor = Color.TRANSPARENT
        transform.drawingViewId = R.id.sendRootLayout

        val transition: MaterialContainerTransform = transform
        transition.startView = leaving
        transition.duration = 400
        transition.endView = enter

        transition.addTarget(enter)
        TransitionManager.beginDelayedTransition(sceneRoot, transition)
        enter.visibility = VISIBLE
        leaving.visibility = GONE
        if (leaving.id == fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView.id) {
            requireActivity().window.statusBarColor =
                    ContextCompat.getColor(requireContext(), android.R.color.transparent)
        } else {
            requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), R.color.v3_accent)
        }
    }

    private fun watchAddressAndAmount() {
        fragmentSpendBinding.fiatEditTextLayout.hint = exchangeRateRepository.getRateLive().value?.currency
        fragmentSpendBinding.destinationLabelEditText.addTextChangedListener {
            if (!restoringDraftUi) updateClearMenuVisibility()
        }
        fragmentSpendBinding.fiatEditText.addTextChangedListener {
            if (restoringDraftUi) return@addTextChangedListener
            val text = cappedEditableText(it)
            onFiatValueChange(text)
            updateClearMenuVisibility()
        }
        fragmentSpendBinding.btcEditText.addTextChangedListener {
            if (restoringDraftUi) return@addTextChangedListener
            val text = cappedEditableText(it)
            onBtcValueChanged(text)
            updateClearMenuVisibility()
        }
        fragmentSpendBinding.btcAddress.addTextChangedListener {
            // #713 leg-7: the zebra re-stripe replays the field's own
            // text as a second change - neither watcher may react to
            // it: no label drop, no re-filing, no toast.
            if (stripingToField || restoringDraftUi) return@addTextChangedListener
            // #644: any change to the To field drops the label with
            // it - a label never survives onto a different address.
            // Runs before the replay guard so a programmatic
            // own-destination apply clears it too.
            fragmentSpendBinding.destinationLabelEditText.setText("")
            if (applyingOwnDestination) return@addTextChangedListener
            if (it.toString().isNotEmpty()) {
                address = it.toString().trim()
                if (FormatsUtil.isValidBitcoinAddress(address)) {
                    val isBip21 = pendingBip21Address != null && pendingBip21Address == address
                    pendingBip21Address = null
                    viewModel.setDestinationAddress(address, fromBip21 = isBip21)
                } else {
                    Toast.makeText(requireContext(), "Invalid address", Toast.LENGTH_SHORT).show()
                    fragmentSpendBinding.composeBtn.alpha = 0.6f
                    fragmentSpendBinding.composeBtn.isEnabled = false
                    // #873: a manual edit left To as a partial or invalid
                    // address, so the picked own destination is no longer
                    // what To shows. Disarm it, so a sync or push that
                    // finishes mid-edit never swaps To or re-enables
                    // Compose. Programmatic own-destination writes and
                    // re-stripes returned above and never get here.
                    viewModel.disarmOwnFreshnessForPartialEdit()
                }
            } else {
                viewModel.setDestinationAddress("")
            }
            updateClearMenuVisibility()
        }

        // #713 leg-7: the To field itself stripes - the address about
        // to be paid is the one string in the wallet worth reading
        // chunk by chunk. This second watcher re-stripes after the
        // filing watcher above; both share the stripingToField guard,
        // so the re-stripe's own change replays through both as a
        // no-op. The filing watcher keeps running first: an invalid
        // or partial address never stripes, and its error handling
        // still speaks. The cursor keeps its offset across the
        // re-stripe, so mid-edit keystrokes never jump. The spans only
        // recolor - validation, compose and share all keep reading
        // the plain string.
        fragmentSpendBinding.btcAddress.addTextChangedListener {
            if (stripingToField) return@addTextChangedListener
            val current = it?.toString().orEmpty()
            val valid = current.isNotEmpty() &&
                FormatsUtil.isValidBitcoinAddress(current)
            if (!ZebraStripedAddress.needsRepaint(it, valid)) {
                return@addTextChangedListener
            }
            // A valid address needs the theme to stripe; clearing
            // leftover spans on a now-invalid field does not.
            val painted = if (valid) {
                val host = context ?: return@addTextChangedListener
                ZebraStripedAddress.paintField(
                    host, current, true,
                    fragmentSpendBinding.btcAddress.selectionStart,
                )
            } else {
                ZebraStripedAddress.paintField(
                    current, false,
                    fragmentSpendBinding.btcAddress.selectionStart,
                )
            }
            stripingToField = true
            try {
                fragmentSpendBinding.btcAddress.setText(painted.text)
                if (painted.cursor >= 0) {
                    fragmentSpendBinding.btcAddress.setSelection(painted.cursor)
                }
            } finally {
                stripingToField = false
            }
        }
    }

    private fun cappedEditableText(editable: CharSequence?): String {
        if (editable == null) return ""
        return if (editable.length > SatsAmount.MAX_INPUT_LENGTH) {
            editable.subSequence(0, SatsAmount.MAX_INPUT_LENGTH + 1).toString()
        } else {
            editable.toString()
        }
    }

    private fun clearEnteredAmount(clearBtcField: Boolean, clearFiatField: Boolean = true) {
        if (clearBtcField) setBtcEdit("")
        if (clearFiatField) setFiatEdit("")
        amountSats = 0L
        viewModel.setAmountSats(0L)
    }

    private fun onBtcValueChanged(btcString: String) {
        if (isBTCEditing) {
            return
        }
        try {
            if (btcString.length > SatsAmount.MAX_INPUT_LENGTH) {
                clearEnteredAmount(clearBtcField = true)
                return
            }
            if (btcString.isEmpty()) {
                setBtcEdit("")
                // #612: an emptied field is no amount, not the last one typed.
                clearEnteredAmount(clearBtcField = false)
                return
            }
            val parts = btcString.split(".")
            val effectiveBtc = if (parts.size == 2 && parts[1].length > 8) {
                (parts[0] + "." + parts[1].take(8)).also { setBtcEdit(it) }
            } else {
                btcString
            }
            // #612: exact decimal to sats. toDouble() then * 1e8 built
            // 28,999,999 sats for 0.29.
            val sats = SatsAmount.parseBtc(effectiveBtc)
            if (sats == null) {
                val overMax = effectiveBtc.trim().toBigDecimalOrNull()
                    ?.let { it > BigDecimal.valueOf(21_000_000L) } == true
                clearEnteredAmount(clearBtcField = overMax)
                return
            }
            if (sats <= 0L) {
                clearEnteredAmount(clearBtcField = false)
                return
            }
            amountSats = sats
            setFiatFor(amountSats)
            viewModel.setAmountSats(amountSats)
        } catch (Ex: Exception) {
            clearEnteredAmount(clearBtcField = false)
        }
    }

    /** The fiat field for [sats]. Display only; the amount stays in sats. */
    private fun setFiatFor(sats: Long) {
        val fiatRate = SatsAmount.satsToFiat(sats, rate.rate)
        setFiatEdit(DecimalFormat.getNumberInstance().format(fiatRate))
    }

    /**
     * #612: tapping the available total is "spend all", not "type this
     * figure". Compose spends every spendable coin to one output, so a
     * figure that lags the coins cannot break it. The field shows the
     * figure until compose reports what is actually sent.
     */
    private fun spendAvailable() {
        // #643: use-max reads the figure out loud and fills the amount
        // field - both leak under street mode, so the tap is a silent
        // no-op; the masked row self-explains.
        if (StreetModeDisplay.masks(prefsUtil.streetMode == true, StreetModeDisplay.Surface.BALANCE)) return
        amountSats = availableBalance
        viewModel.setSpendAll(availableBalance)
        setBtcEdit(SatsAmount.formatBtc(availableBalance))
        setFiatFor(availableBalance)
    }

    private fun onFiatValueChange(fiatString: String) {
        if (isFiatEditing) {
            return
        }
        if (fiatString.length > SatsAmount.MAX_INPUT_LENGTH) {
            clearEnteredAmount(clearBtcField = true, clearFiatField = true)
            return
        }
        // The field is shown in the user's locale (1.234,56 in de-DE), so
        // read it with that locale's separators. #622 review
        val fiatFormat = NumberFormat.getNumberInstance()
        val symbols = (fiatFormat as DecimalFormat).decimalFormatSymbols
        try {
            val plainFiat = SatsAmount.normalizeFiat(fiatString, symbols)
            if (plainFiat == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = false)
                return
            }
            if (plainFiat.isEmpty()) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = true)
                return
            }
            val parts = plainFiat.split(".")
            val effectiveFiat = if (parts.size == 2 && parts[1].length > 2) {
                parts[0] + "." + parts[1].take(2)
            } else {
                plainFiat
            }
            val fiat = SatsAmount.parseFiat(effectiveFiat)
            if (fiat == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = false)
                return
            }
            val sats = SatsAmount.fiatToSats(effectiveFiat, rate.rate)
            if (sats == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = true)
                return
            }

            setFiatEdit(SatsAmount.formatFiatInput(effectiveFiat, fiatFormat))

            // #612: the sats this fiat figure converts to are the amount,
            // computed via BigDecimal without Float rounding loss.
            setBtcEdit(MonetaryUtil.getInstance().formatToBtc(sats))
            amountSats = sats
            viewModel.setAmountSats(amountSats)
        } catch (Ex: Exception) {
            clearEnteredAmount(clearBtcField = true, clearFiatField = false)
        }
    }

    private fun setBtcEdit(value: String) {
        isBTCEditing = true
        fragmentSpendBinding.btcEditText.setText(value)
        fragmentSpendBinding.btcEditText.text?.length?.let { fragmentSpendBinding.btcEditText.setSelection(it) }
        isBTCEditing = false
    }

    private fun setFiatEdit(value: String) {
        isFiatEditing = true
        fragmentSpendBinding.fiatEditText.setText(value)
        fragmentSpendBinding.fiatEditText.text?.length?.let { fragmentSpendBinding.fiatEditText.setSelection(it) }
        isFiatEditing = false
    }


    fun onBackPressed(): Boolean {
        val unsigned = fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView
        // isOpen covers the open animation, where the end view is not
        // a reliable VISIBLE the whole way through. #385
        if (unsignedScreen.isOpen || unsigned.visibility == VISIBLE) {
            closeUnsignedScreen()
            return false
        }
        Timber.i("onBackPressed: ")
        return true
    }

    fun setCollection(mCollection: PubKeyCollection) {
        this.mCollection = mCollection
        // #612: a sync pushes the collection once per key. The figure was
        // only redrawn on resume, a From change or a coin-control change.
        if (_fragmentSpendBinding != null && isAdded) {
            viewModel.onCollectionUpdated()
            showAvailable()
        }
    }

    fun setDropDownPub(index: Int) {
        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        if (mCollection == null || index <= 0 || !isAdded) {
            indexPubSelector = index
            return
        }

        val newIndex = if (mCollection!!.pubs[index-1].type != AddressTypes.ADDRESS) index else findFirstNonAddressPubkey()

        mCollection?.let { pubKeySelector ->
            val items = pubKeySelector.pubs.filter {
                isPubkeyAddressOrPremix(it)
            }.map { it.label }.toMutableList()

            val adapter: ArrayAdapter<String> = ArrayAdapter(
                requireContext(),
                R.layout.dropdown_menu_popup_item, items
            )
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.inputType = InputType.TYPE_NULL
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.threshold = items.size
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setAdapter(adapter)
            val selectPubKeyModel = pubKeySelector.pubs[newIndex-1]
            viewModel.setPublicKey(selectPubKeyModel, viewLifecycleOwner, mCollection!!)
            setBalance(mCollection!!.pubs[newIndex-1])
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setText(mCollection!!.pubs.get(newIndex-1).label, false)

            view?.isEnabled = true
            view?.alpha = 1f
            // #612: COMPOSE follows validSpend. Enabling it here undid the
            // disabled state of the compose this account change started.
            }
    }

    private fun isPubkeyAddressOrPremix(it: PubKeyModel): Boolean {
        //Also has to filter if collection is imported via Samourai Wallet pairing menu

        if (mCollection!!.isImportFromWallet) {
            if (it.label.equals("Deposit BIP49") || it.label.equals("Deposit BIP44"))
                return false
            if (it.label.equals("Deposit BIP84"))
                it.label = "Deposit"
        }

        if (it.type == AddressTypes.ADDRESS)
            return false

        val xpub = XPUB(it.pubKey)
        xpub.decode()
        val account = xpub.child + HARDENED
        if (account == PREMIX_ACC)
            return false

        return true
    }

    private fun findFirstNonAddressPubkey(): Int {
        //Pubkey must also NOT be Premix
        mCollection!!.pubs.forEach {
            if (it.type != AddressTypes.ADDRESS) {
                val xpub = XPUB(it.pubKey)
                xpub.decode()
                val account = xpub.child + HARDENED
                if (account != PREMIX_ACC)
                    return mCollection!!.pubs.indexOf(it)+1
            }
        }
        return 1
    }

    private fun setPubKeySelector() {
        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        if (mCollection == null) {
            return
        }
        mCollection?.let { pubKeySelector ->
            val items = pubKeySelector.pubs.filter { isPubkeyAddressOrPremix(it) }.map { it.label }.toMutableList()
            val adapter: ArrayAdapter<String> = ArrayAdapter(
                    requireContext(),
                    R.layout.dropdown_menu_popup_item, items
            )
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.inputType = InputType.TYPE_NULL
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.threshold = items.size
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setAdapter(adapter)
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.onItemClickListener = AdapterView.OnItemClickListener { _, _, index, _ ->
                val selectPubKeyModel = getPubKeyModelByLabel(items[index])
                viewModel.setPublicKey(selectPubKeyModel, viewLifecycleOwner, mCollection!!)

                setBalance(getPubKeyModelByLabel(items[index]))

                view?.isEnabled = true
                view?.alpha = 1f
                // #612: COMPOSE follows validSpend (see setDropDownPub).
            }
            if (items.size == 0) {
                return
            }
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setText(items.first(), false)
            viewModel.setPublicKey(getPubKeyModelByLabel(items[0]), viewLifecycleOwner,
                mCollection!!
            )
        }
    }

    private fun getPubKeyModelByLabel(label: String): PubKeyModel {
        mCollection?.pubs?.forEach {
            if (it.label == label)
                return it
        }
        return mCollection!!.pubs[0]
    }

    /**
     * #301: the compose screen's available figure from the one
     * derivation (SpendableBalance.kt) - previously two more inline
     * subtractions. The spend LOGIC side (SendViewModel.spendableSats
     * and the compose input filter) already excluded blocked coins and
     * is untouched; this is the displayed figure only.
     *
     * #612: shown only until the account's coins load. The synced
     * balances can run ahead of the coins during a sync.
     */
    private fun setBalance(pub: PubKeyModel) {

        if (mCollection!!.isImportFromWallet && pub.label == "Deposit") {
            // #301: order-independent sum - base's two lists used two
            // different keychain orders (84/44/49 vs 84/49/44).
            val depositPubs = listOf(
                getPubKeyModelByLabel("Deposit BIP84"),
                getPubKeyModelByLabel("Deposit BIP49"),
                getPubKeyModelByLabel("Deposit BIP44")
            )
            val figures = figuresFor(depositPubs)
            accountSpendable = figures.spendable
        } else {
            val figures = figuresFor(pub)
            accountSpendable = figures.spendable
        }
        showAvailable()
    }

    private fun setUpFee() {
        val multiplier = FEE_SLIDER_MULTIPLIER
//        FEE_TYPE = PrefsUtil.getInstance(this).getValue(PrefsUtil.CURRENT_FEE_TYPE, SendActivity.FEE_NORMAL)
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L

        val high = feeHigh / 2 + feeHigh
        val feeHighSliderValue = (high * multiplier)
        val feeMedSliderValue = (feeMed * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.stepSize = 1F
        // #348: a high tier at or near 0 collapses the fallback ceiling
        // to 0 or below, which the slider rejects outright (valueFrom 1
        // must stay below valueTo). Floor the ceiling so every payload
        // yields a usable range; the duplicate valueTo write is folded
        // into this one.
        val sliderCeiling =
            (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo = sliderCeiling
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueFrom = 1F
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.setLabelFormatter { i: Float ->
            val value = (i + multiplier) / multiplier
            val formatted = "${decimalFormat.format(value)} sat/vB"
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = formatted
            formatted
        }
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        // #348: ingestion rejects non-monotonic tiers, and this clamp is
        // the backstop: the payload {2:1,6:21,24:588077} produced a value
        // of 200001 above valueTo 10000 and killed the process at first
        // layout. No payload shape may crash the fee selector.
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value =
            (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        viewModel.setFee(((fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value + multiplier) / multiplier)*1000)
        val nbBlocks = 6
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.addOnChangeListener { slider, sliderVal, fromUser ->
            // #784: a slider the user moved is their own rate.
            if (fromUser) {
                userChoseFeeRate = true
                // The rate is the user's now: the "updated" cue no longer applies.
                customFeeControl?.showUpdatedCue(false)
            }
            // #77: a typed rate owns the fee while Custom is on.
            if (customFeeControl?.active == true) return@addOnChangeListener
            val value = (sliderVal + multiplier) / multiplier
            showEstimatedBlocks(CustomFee.estimatedBlocks(value, feeLow, feeMed, feeHigh))
            setFeeLabels()
            viewModel.setFee(value * 1000)
        }
        fragmentSpendBinding.fragmentComposeTx.feeSelector.estBlockTime.text = "$nbBlocks blocks"
        setUpCustomFee()
    }

    private fun showEstimatedBlocks(blocks: Int) {
        fragmentSpendBinding.fragmentComposeTx.feeSelector.estBlockTime.text =
            CustomFeeControl.blocksText(blocks)
    }

    /**
     * #77: a typed fee rate and the estimate-freshness note (CustomFeeControl,
     * shared with Sweep). The slider stops at 1.5 x the High estimate, which
     * can be far below what a congested mempool needs - above all when the
     * estimates are stale or defaults (no Dojo, #76). While the field holds
     * no usable rate, composing is blocked rather than left on the previous
     * rate.
     */
    private fun setUpCustomFee() {
        val feeSelector = fragmentSpendBinding.fragmentComposeTx.feeSelector
        customFeeControl = CustomFeeControl(
            feeSelector = feeSelector,
            wholeOnly = false,
            tiers = { Triple(feeLow, feeMed, feeHigh) },
            sliderRate = { sliderRate() },
            onRate = { perKb -> viewModel.setFee(perKb) },
            onUnusable = { viewModel.setFeeInvalid() },
            onBackToSlider = {
                val value = sliderRate()
                feeSelector.selectedFeeRate.text = "${decimalFormat.format(value)} sat/vB"
                setFeeLabels()
                showEstimatedBlocks(CustomFee.estimatedBlocks(value, feeLow, feeMed, feeHigh))
                viewModel.setFee(value * 1000)
            },
            onActiveChanged = { active ->
                if (active) {
                    userChoseFeeRate = true
                    customFeeControl?.showUpdatedCue(false)
                }
            },
        ).also {
            it.attach()
            it.showFreshness(appliedTiersFreshness)
        }
        // #784: not fresh (stale, unknown age, or the defaults) with a
        // Dojo configured: fetch again now instead of showing a possibly
        // hours-old rate. Non-blocking; the observer below applies the
        // answer when it lands.
        feeRepository.refreshIfStale()
        feeRepository.getFees().observe(viewLifecycleOwner) {
            onFeeEstimatesChanged()
        }
    }

    /**
     * #784: the repository accepted new tiers (the refresh on open, a sync
     * round). Unless the user moved the slider or picked Custom, rebuild
     * the slider on the new tiers and put it back on Normal, so the rate,
     * the range, the labels and the block estimate agree with the note.
     * If the user chose a rate, keep it and keep the note on the tiers
     * this screen is actually using.
     */
    private fun onFeeEstimatesChanged() {
        if (_fragmentSpendBinding == null) return
        if (repositoryTiersPerKb() == appliedRepositoryTiers) {
            // Same tiers, possibly a newer stamp: the tiers in use are
            // as fresh as the repository says.
            appliedTiersFreshness = feeRepository.freshness()
        } else if (!userChoseFeeRate) {
            applyRefreshedTiers()
        }
        customFeeControl?.showFreshness(appliedTiersFreshness)
    }

    private fun repositoryTiersPerKb(): Triple<Long, Long, Long> = Triple(
        feeRepository.getLowFee().defaultPerKB.toLong(),
        feeRepository.getNormalFee().defaultPerKB.toLong(),
        feeRepository.getHighFee().defaultPerKB.toLong(),
    )

    /** Re-reads the repository tiers and re-applies the Normal tier. */
    private fun applyRefreshedTiers() {
        val multiplier = FEE_SLIDER_MULTIPLIER
        val slider = fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L
        val sliderCeiling = sliderCeiling(feeHigh, multiplier)
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        setSliderCeiling(slider, sliderCeiling)
        val feeMedSliderValue = (feeMed * multiplier)
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        slider.value = (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        val rate = sliderRate()
        showEstimatedBlocks(CustomFee.estimatedBlocks(rate, feeLow, feeMed, feeHigh))
        viewModel.setFee(rate * 1000)
        // #784 L2: once the screen has been laid out, the user may have seen
        // (and be about to review) the old rate. Say that it moved. Before
        // the first layout nothing was shown yet, so no cue.
        customFeeControl?.showUpdatedCue(slider.isLaidOut)
    }

    /** The slider's top, 1.5 x High, floored so every payload is usable (#348). */
    private fun sliderCeiling(feeHigh: Long, multiplier: Int): Float {
        val feeHighSliderValue = ((feeHigh / 2 + feeHigh) * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        return (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
    }

    /**
     * Moves the slider's top without tripping the Slider's value check:
     * a lower top first pulls the value down, a higher top is set first.
     */
    private fun setSliderCeiling(slider: Slider, ceiling: Float) {
        if (slider.value > ceiling) slider.value = ceiling
        if (slider.valueTo != ceiling) slider.valueTo = ceiling
    }

    /**
     * Collapsed-tier spread (#305) and the 1 sat/vB floor, as setUpFee
     * always applied them; the adjusted tiers are written back.
     */
    private fun normalizeFeeTiers() {
        if (feeLow == feeMed && feeMed == feeHigh) {
            feeLow = (feeMed.toDouble() * 0.85).toLong()
            feeHigh = (feeMed.toDouble() * 1.15).toLong()
            val loSf = SuggestedFee()
            loSf.defaultPerKB = BigInteger.valueOf(feeLow * 1000L)
            feeRepository.setLowFee(loSf)
            val hiSf = SuggestedFee()
            hiSf.defaultPerKB = BigInteger.valueOf(feeHigh * 1000L)
            feeRepository.setHighFee(hiSf)
        } else if (feeLow == feeMed || feeMed == feeHigh) {
            // #305: the old check compared a tier to itself, so it always
            // ran, and the stored per-KB value was High. Normal is the average.
            feeMed = collapsedNormalPerVb(feeLow, feeMed, feeHigh)
            val miSf = SuggestedFee()
            miSf.defaultPerKB = BigInteger.valueOf(feeMed * 1000L)
            feeRepository.setNormalFee(miSf)
        }
        if (feeLow < 1L) {
            feeLow = 1L
            val loSf = SuggestedFee()
            loSf.defaultPerKB = BigInteger.valueOf(feeLow * 1000L)
            feeRepository.setLowFee(loSf)
        }
        if (feeMed < 1L) {
            feeMed = 1L
            val miSf = SuggestedFee()
            miSf.defaultPerKB = BigInteger.valueOf(feeMed * 1000L)
            feeRepository.setNormalFee(miSf)
        }
        if (feeHigh < 1L) {
            feeHigh = 1L
            val hiSf = SuggestedFee()
            hiSf.defaultPerKB = BigInteger.valueOf(feeHigh * 1000L)
            feeRepository.setHighFee(hiSf)
        }
    }

    /** The slider's rate in sat/vB, as its change listener computes it. */
    private fun sliderRate(): Float =
        (fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value + FEE_SLIDER_MULTIPLIER) /
            FEE_SLIDER_MULTIPLIER

    private fun setFeeLabels() {
        if (fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo <= 0) {
            return
        }
        val sliderValue: Float = fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value / fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo
        val sliderInPercentage = sliderValue * 100
        if (sliderInPercentage < 33) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.low)
        } else if (sliderInPercentage > 33 && sliderInPercentage < 66) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.normal)
        } else if (sliderInPercentage > 66) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.urgent)
        }
    }

    private fun toast(resId: Int) {
        val host = context ?: return
        Toast.makeText(host, host.getString(resId), Toast.LENGTH_LONG).show()
    }

    /**
     * #644 slice 1: paint the diagram as Sparrow's three zones - the
     * inputs column, the links canvas, the outputs column - inside the
     * card above the QR. The pure builder classifies the rows; the
     * pure pagination splits them at Sparrow's caps (8 inputs / 6
     * outputs) with one aggregate per overflowing side. The fee rides
     * the outputs side as its own last branch, Sparrow's shape.
     *
     * #729: every row keeps its natural height (a payment to the
     * user's own collections grows by its chips), the shorter side is
     * centered, and each arm lands on its row's first line. A payment
     * to one of the user's own collections wears the self-transfer
     * glyph and one chip per collection; any other payment keeps the
     * straight arrow. Tapping a row with an address opens it in the
     * one full-width panel under the diagram (TxDiagramAddressPanel).
     *
     * QA #666: row values follow the wallet's display selection
     * (BTC / sats / masked). Street mode masks the payment amounts.
     * The miner fee stays visible, on screen and in the spoken list,
     * so it can be checked before signing. The fee branch's curve
     * paints amber on the canvas while the high-fee warning fires.
     *
     * TalkBack reads the card's contentDescription: the same rows
     * said out loud, in paint order, so what a sighted user reads and
     * what is spoken cannot drift.
     */
    private fun renderTxDiagram(diagram: TxDiagram?) {
        if (_fragmentSpendBinding == null) return
        val ctx = context ?: return
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val inputsColumn = sheet.txDiagramInputs
        val outputsColumn = sheet.txDiagramOutputs
        val links = sheet.txDiagramLinks
        val footer = sheet.txDiagramFooter
        val panel = addressPanelFor(sheet)
        panel.reset()
        inputsColumn.removeAllViews()
        outputsColumn.removeAllViews()
        footer.visibility = View.GONE
        footer.text = ""
        links.setSlots(emptyList(), emptyList(), 0L)
        diagramCompactNames.clear()
        diagramIsBatch = diagram?.isBatch == true
        if (diagram == null) {
            TxDiagramColumnLayout.reset(sheet.txDiagramBody)
            sheet.txDiagramCard.visibility = View.GONE
            sheet.txDiagramCard.contentDescription = null
            return
        }
        sheet.txDiagramCard.visibility = View.VISIBLE
        val page = paginateTxDiagram(diagram)
        val zebra = ContextCompat.getColor(ctx, R.color.md_grey_500)
        val amber = ContextCompat.getColor(ctx, R.color.md_amber_500)
        val spoken = mutableListOf<String>()

        page.inputs.rows.forEachIndexed { index, row ->
            val name = rowDisplayName(ctx, row)
            val value = satsText(row.sats)
            spoken += "$name $value"
            inputsColumn.addView(
                diagramRow(
                    inputsColumn,
                    TxDiagramRowSpec(name, value, zebra.takeIf { index % 2 == 1 }, TxDiagramGlyph.NONE),
                )
            )
        }
        if (page.inputs.moreCount > 0) {
            val name = ctx.getString(R.string.send_tx_diagram_more, page.inputs.moreCount)
            val value = satsText(page.inputs.moreSats)
            spoken += "$name $value"
            inputsColumn.addView(
                diagramRow(
                    inputsColumn,
                    TxDiagramRowSpec(
                        name, value, zebra.takeIf { page.inputs.rows.size % 2 == 1 },
                        TxDiagramGlyph.NONE,
                    ),
                )
            )
        }

        page.outputs.rows.forEachIndexed { index, row ->
            val name = rowDisplayName(ctx, row)
            val value = satsText(row.sats)
            // #729: the collection names are said with the row - the
            // chips are hidden from TalkBack, the row names them.
            // #722: a Taproot payment also wears a Taproot chip, said the
            // same way. The address caption keeps naming collections only.
            val chips = rowChips(row, ctx.getString(R.string.send_tx_diagram_taproot))
            val said = rowSpokenName(name, chips)
            spoken += "$said $value"
            val glyph = glyphOf(row)
            val caption = row.address?.let {
                ctx.getString(
                    R.string.send_tx_diagram_address_caption,
                    addressCaptionSubject(name, row.collections),
                )
            }
            val numbered = page.isBatch &&
                row.kind == TxDiagramRow.Kind.DESTINATION &&
                row.ordinal > 0 &&
                paymentRowTitle(row.label) == null
            val view = diagramRow(
                outputsColumn,
                TxDiagramRowSpec(
                    name = name,
                    compactName = if (numbered) "#" + row.ordinal else null,
                    value = value,
                    tint = zebra.takeIf { index % 2 == 1 },
                    // #699: every real output row carries its own marker.
                    glyph = glyph,
                    chips = chips,
                    address = row.address,
                    caption = caption,
                    spoken = "$said $value",
                ),
            )
            outputsColumn.addView(view)
            if (row.address != null && caption != null) {
                panel.register(index, view, row.address, caption, glyph)
            }
        }
        if (page.outputs.moreCount > 0) {
            val name = ctx.getString(R.string.send_tx_diagram_more, page.outputs.moreCount)
            val value = satsText(page.outputs.moreSats)
            spoken += "$name $value"
            outputsColumn.addView(
                diagramRow(
                    outputsColumn,
                    TxDiagramRowSpec(
                        name, value, zebra.takeIf { page.outputs.rows.size % 2 == 1 },
                        TxDiagramGlyph.NONE,
                    ),
                )
            )
        }
        val feeName = ctx.getString(R.string.send_tx_diagram_fee)
        val feeValue = feeText(page.feeSats)
        spoken += "$feeName $feeValue"
        outputsColumn.addView(
            // #644 slice 3: the fee row tints amber when the fee is
            // strictly above 10% of the payment - the same tint slot
            // as the zebra stripes, warning color instead.
            diagramRow(
                outputsColumn,
                TxDiagramRowSpec(feeName, feeValue, amber.takeIf { page.feeIsHigh }, TxDiagramGlyph.FEE),
            )
        )

        // #729: each side keeps its real rows at their natural heights;
        // the arms land on the rows' first lines once the columns are
        // measured (layoutDiagramColumns). The fee is the last output
        // slot; highlight it while the high-fee warning fires. The dot
        // radius stays the size encoding either way.
        val slots = linkSlotsFor(page)
        links.setSlots(
            slots.inputs,
            slots.outputs,
            slots.totalSats,
            highlightSlot = slots.highlightSlot,
        )
        layoutDiagramColumns()

        // #644 slice 3: the footer carries the card's closing notes -
        // the high-fee warning, (#729) the Whirlpool advisory, and the
        // no-change line, newline-joined. Amber while a warning fires,
        // zebra grey otherwise; every sentence joins spoken for
        // TalkBack. Non-blocking: the review still opens and exports.
        val footerLines = mutableListOf<String>()
        highFeeWarningRes(page)?.let { footerLines += ctx.getString(it) }
        diagram.whirlpoolAdvisories.forEach { footerLines += whirlpoolAdvisoryText(ctx, it) }
        // #729 item 3: the payment still goes to a used own address
        // (the user kept it). Amber, no swap from here: the form is
        // the place to change the destination.
        diagram.reusedAddresses.forEach { footerLines += reuseReviewLineText(ctx, it) }
        // #729: an own address picked or swapped while Sentinel could
        // not confirm it unused. Neutral: it says what is not known,
        // where the amber lines above say what was found, so it never
        // turns the footer amber by itself.
        diagram.unconfirmedFreshness.forEach { footerLines += freshnessNoteText(ctx, it) }
        page.foldedSmallChangeSats?.let { folded ->
            footerLines += if (prefsUtil.streetMode == true) {
                ctx.getString(R.string.send_small_change_review_note_masked)
            } else {
                ctx.getString(R.string.send_small_change_review_note, formatSatsCompact(folded))
            }
        }
        if (page.spendsEntirely) {
            footerLines += ctx.getString(R.string.send_tx_diagram_no_change)
        }
        footerLines.forEach { spoken += it }
        if (footerLines.isNotEmpty()) {
            footer.text = footerLines.joinToString("\n")
            val warning = page.feeIsHigh || diagram.whirlpoolAdvisories.isNotEmpty() ||
                diagram.reusedAddresses.isNotEmpty()
            footer.setTextColor(if (warning) amber else zebra)
            footer.visibility = View.VISIBLE
        }
        sheet.txDiagramCard.contentDescription = spoken.joinToString(", ")
    }

    /**
     * #729: the address panel bound to the current view's sheet. A new
     * view (after onDestroyView) gets a new panel; the old one held the
     * old views.
     */
    private var txDiagramAddressPanel: TxDiagramAddressPanel? = null
    private var txDiagramAddressPanelHost: View? = null

    private fun addressPanelFor(sheet: FragmentBroadcastTxBinding): TxDiagramAddressPanel {
        val current = txDiagramAddressPanel
        if (current != null && txDiagramAddressPanelHost === sheet.txDiagramAddressPanel) {
            return current
        }
        return TxDiagramAddressPanel(
            panel = sheet.txDiagramAddressPanel,
            icon = sheet.txDiagramAddressPanelIcon,
            caption = sheet.txDiagramAddressPanelCaption,
            addressView = sheet.txDiagramAddressPanelAddress,
            hiddenText = { caption -> getString(R.string.send_tx_diagram_address_hidden, caption) },
        ).also {
            txDiagramAddressPanel = it
            txDiagramAddressPanelHost = sheet.txDiagramAddressPanel
        }
    }

    /** #729: one painted row, bound from [spec]. */
    private var diagramIsBatch = false
    private val diagramCompactNames = mutableListOf<Triple<View, String, String>>()

    private fun diagramRow(container: ViewGroup, spec: TxDiagramRowSpec): View {
        val view = layoutInflater.inflate(R.layout.item_tx_diagram_row, container, false)
        bindTxDiagramRow(view, spec)
        spec.compactName?.let { diagramCompactNames += Triple(view, spec.name, it) }
        return view
    }

    /**
     * #701/#729: share one exact, compact height across the two side
     * columns and the links canvas - the taller side's natural total -
     * with every row at its natural height and the shorter side
     * centered, then hand the rows' first-line centers to the links
     * canvas. The body is never sized to the ScrollView viewport - a
     * minimumHeight plus match_parent columns grew the card until the
     * PSBT QR was pushed off the first screen.
     *
     * Before the first layout (width still 0) both columns wrap their
     * rows and the arms use equal bands, then this runs again on post.
     */
    private var diagramColumnLayoutPosted = false

    private fun layoutDiagramColumns() {
        if (_fragmentSpendBinding == null) return
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val body = sheet.txDiagramBody
        if (sheet.txDiagramCard.visibility != View.VISIBLE) {
            TxDiagramColumnLayout.reset(body)
            return
        }
        val inputs = sheet.txDiagramInputs
        val outputs = sheet.txDiagramOutputs
        val links = sheet.txDiagramLinks
        val columnWidth = diagramColumnWidthPx(body, links)
        if (columnWidth <= 0) {
            TxDiagramColumnLayout.reset(body)
            TxDiagramColumnLayout.wrapColumn(inputs)
            TxDiagramColumnLayout.wrapColumn(outputs)
            links.clearAnchors()
            if (!diagramColumnLayoutPosted) {
                diagramColumnLayoutPosted = true
                body.post {
                    diagramColumnLayoutPosted = false
                    if (_fragmentSpendBinding == null) return@post
                    if (diagramColumnWidthPx(
                            fragmentSpendBinding.fragmentBroadcastTx.txDiagramBody,
                            fragmentSpendBinding.fragmentBroadcastTx.txDiagramLinks,
                        ) > 0
                    ) {
                        layoutDiagramColumns()
                    }
                }
            }
            return
        }
        var inputWidth = columnWidth
        var outputWidth = columnWidth
        val inputLp = inputs.layoutParams as LinearLayout.LayoutParams
        val outputLp = outputs.layoutParams as LinearLayout.LayoutParams
        if (diagramIsBatch) {
            // #722: batch outputs carry numbered payments, so the output
            // side gets the room the input side does not need.
            val total = columnWidth * 2
            val needed = (0 until inputs.childCount).maxOfOrNull {
                TxDiagramColumnLayout.requiredRowWidth(inputs.getChildAt(it))
            } ?: columnWidth
            val minimum = (total * 0.30f).toInt()
            inputWidth = needed.coerceIn(minimum, columnWidth)
            outputWidth = total - inputWidth
            inputLp.weight = inputWidth.toFloat()
            outputLp.weight = outputWidth.toFloat()
        } else {
            inputLp.weight = 1f
            outputLp.weight = 1f
        }
        inputs.layoutParams = inputLp
        outputs.layoutParams = outputLp

        for ((view, full, compact) in diagramCompactNames) {
            val name = view.findViewById<TextView>(R.id.txDiagramRowName) ?: continue
            TxDiagramColumnLayout.setAmountBelowName(view, below = false)
            if (name.text.toString() != full) name.text = full
            if (TxDiagramColumnLayout.requiredRowWidth(view) > outputWidth) {
                name.text = compact
                if (TxDiagramColumnLayout.requiredRowWidth(view) > outputWidth) {
                    // Even the number alone does not fit beside the amount.
                    // Give the name its own line, as in the batch design.
                    TxDiagramColumnLayout.setAmountBelowName(view, below = true)
                    name.text = full
                    if (TxDiagramColumnLayout.requiredNameLineWidth(view) > outputWidth) {
                        name.text = compact
                    }
                }
            }
        }
        TxDiagramColumnLayout.apply(body, inputs, outputs, links, inputWidth, outputWidth)
    }

    private fun diagramColumnWidthPx(body: LinearLayout, links: View): Int {
        val bodyWidth = body.width - body.paddingStart - body.paddingEnd
        if (bodyWidth <= 0) return 0
        val linksWidth = when {
            links.width > 0 -> links.width
            links.layoutParams.width > 0 -> links.layoutParams.width
            else -> resources.getDimensionPixelSize(R.dimen.tx_diagram_links_width)
        }
        return ((bodyWidth - linksWidth) / 2).coerceAtLeast(0)
    }

    private fun rowDisplayName(ctx: Context, row: TxDiagramRow): String = when (row.kind) {
        TxDiagramRow.Kind.INPUT ->
            row.label ?: ctx.getString(R.string.send_tx_diagram_input, row.ordinal)
        // #729: the manual label, or the generic Payment name. The
        // collections it pays ride the row as chips, never the title.
        TxDiagramRow.Kind.DESTINATION ->
            paymentRowTitle(row.label)
                ?: if (row.ordinal > 0) ctx.getString(R.string.send_tx_diagram_payment_n, row.ordinal)
                else ctx.getString(R.string.send_tx_diagram_payment)
        TxDiagramRow.Kind.CHANGE ->
            row.label ?: ctx.getString(R.string.send_tx_diagram_change)
    }

    // QA #666 item 1 / #643: row amounts follow the wallet's display
    // selection (BTC / sats / masked). Street mode masks them. The
    // same strings feed the spoken list, so TalkBack masks with the
    // pixels. The miner fee asks [feeText] instead.
    // #698: the diagram rows' amounts ride the compact door - no unit
    // suffix, no trailing zeros - so all significant digits fit beside
    // the name.
    private fun satsText(sats: Long): String =
        StreetModeDisplay.formatBalance(
            sats,
            prefsUtil.balanceDisplayMode,
            prefsUtil.streetMode == true,
            diagramStyle = true,
        )

    /** #741: the diagram's miner fee stays visible in Street Mode. */
    private fun feeText(sats: Long): String =
        StreetModeDisplay.formatMinerFee(
            sats,
            prefsUtil.balanceDisplayMode,
            prefsUtil.streetMode == true,
            diagramStyle = true,
        )

    /**
     * #706: the one QR build in flight, so a newer review, Back, a cleared
     * review or the view going away cancels it. A stale build must never
     * paint a PSBT other than the one the review holds.
     */
    private var qrJob: Job? = null

    /** #706/#785: cancel the QR build and reset the whole QR card. */
    private fun cancelQr() {
        qrJob?.cancel()
        qrJob = null
        val sheet = _fragmentSpendBinding?.fragmentBroadcastTx ?: return
        sheet.psbtQRCode.apply {
            clear()
            visibility = VISIBLE
        }
        sheet.qrError.apply {
            text = ""
            visibility = GONE
        }
        sheet.largePsbtQrWarningCard.visibility = GONE
    }

    /**
     * #711: paint the fingerprint line under the review QR - the
     * bytes this QR encodes are the bytes the review exports. Not
     * masked in street mode: a truncated SHA-256 reveals no amount,
     * address or txid and cannot be matched to the chain, so the
     * line stays honest in every mode.
     */
    private fun showPsbtFingerprint(binding: FragmentSpendBinding, bytes: ByteArray?) {
        val line = binding.fragmentBroadcastTx.psbtFingerprintLine
        if (bytes == null) {
            clearPsbtFingerprintLine()
            return
        }
        val text = psbtFingerprint(bytes) ?: ""
        line.text = text
        // TalkBack says what the line is, then the value - the bare
        // text would read as six stray hex characters.
        line.contentDescription = "PSBT fingerprint $text"
        line.visibility = View.VISIBLE
    }

    /** #711: drop the fingerprint line - no review, or none to show. */
    private fun clearPsbtFingerprintLine() {
        _fragmentSpendBinding?.fragmentBroadcastTx?.psbtFingerprintLine?.apply {
            text = ""
            contentDescription = null
            visibility = View.GONE
        }
    }

    /** #706: the bytes the QR encodes are the bytes the review exports. */
    private fun isReviewedPsbt(bytes: ByteArray?): Boolean =
        bytes != null && viewModel.getPsbtBytes()?.contentEquals(bytes) == true

    /**
     * #706/#785: an actual decode/encode failure still fails closed.
     * Unlike the frame-cap fallback, no QR outcome is available to review:
     * the bar comes down, the snapshot is dropped and the form says so.
     */
    private fun failReview() {
        if (!reviewPending) return
        reviewPending = false
        cancelQr()
        viewModel.endComposeTap()
        viewModel.clearReviewedPsbt()
        unsignedScreen.tryClose()
        toast(R.string.send_qr_failed)
    }

    /**
     * #785: route the renderer's two failure kinds differently. Exceeding
     * the frame cap says nothing is wrong with the reviewed PSBT, so keep
     * its exact bytes, diagram and fingerprint and open the same review
     * with file export in place of the animation. An encoding exception
     * retains the existing fail-closed behaviour.
     */
    private fun onQrFrameFailure(
        bytes: ByteArray?,
        failure: com.invertedx.hummingbird.URQRView.FrameFailure,
    ) {
        if (!reviewPending || !isReviewedPsbt(bytes)) return
        when (failure) {
            com.invertedx.hummingbird.URQRView.FrameFailure.FRAME_LIMIT_EXCEEDED -> {
                val sheet = fragmentSpendBinding.fragmentBroadcastTx
                sheet.qrError.setText(R.string.send_qr_too_large_file_export)
                sheet.qrError.visibility = VISIBLE
                sheet.psbtQRCode.visibility = GONE
                qrLanded = true
                openReviewWhenReady()
            }
            com.invertedx.hummingbird.URQRView.FrameFailure.ENCODING_FAILED ->
                failReview()
        }
    }

    private fun generateQRCode(uri: String) {
        // Every emission supersedes the last build. Clearing the review
        // publishes an empty string: nothing to draw, and decoding it is
        // not a PSBT.
        cancelQr()
        // #711: no review, no fingerprint - the empty emission
        // that closes or cancels a review lands here too.
        clearPsbtFingerprintLine()
        if (uri.isEmpty()) return
        qrJob = viewModel.viewModelScope.launch(Dispatchers.Default) {
            // #706: the decode runs here; the frame encode is off the
            // main thread inside URQRView.
            val bytes = try {
                Hex.decode(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val ur = bytes?.let {
                try {
                    UR.fromBytes(RegistryType.CRYPTO_PSBT.type, it)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            withContext(Dispatchers.Main) {
                val binding = _fragmentSpendBinding ?: return@withContext
                // A review that moved on while this build ran is not ours
                // to draw.
                if (!isReviewedPsbt(bytes)) return@withContext
                if (ur == null) {
                    Timber.e("QR: the reviewed PSBT did not decode")
                    failReview()
                    return@withContext
                }
                // #711: the fingerprint of the bytes this QR encodes
                // - the same verified snapshot the review exports.
                // Paint only once the QR itself is going to draw.
                showPsbtFingerprint(binding, bytes)
                showLargePsbtQrWarning(binding, bytes)
                val qr = binding.fragmentBroadcastTx.psbtQRCode
                // The review opens once the frames of THIS snapshot land.
                qr.setOnFramesReadyListener {
                    if (reviewPending && isReviewedPsbt(bytes)) {
                        qrLanded = true
                        openReviewWhenReady()
                    }
                }
                qr.setOnFramesFailedListener { failure ->
                    onQrFrameFailure(bytes, failure)
                }
                qr.maxFragmentLength = 40
                qr.fps = 5
                qr.setContent(ur)
            }
        }
    }


    // =========================================================================
    // #722: Batched Send compose screen UI & motion
    // =========================================================================

    private var lastRenderedBatchMode = false
    private var renderingBatchRows = false
    private var batchScanTargetRowId: Long? = null
    private var lastRenderedBatchStreetMode: Boolean? = null
    private var refreshingBatchOnResume = false

    private fun resolveBatchScanTargetRowId(): Long? {
        val state = viewModel.batchState.value ?: return null
        val explicit = batchScanTargetRowId
        if (explicit != null) {
            // Never move a scan to another payment if its target was removed.
            return explicit.takeIf { id -> state.rows.any { it.id == id } }
        }
        return state.rows.firstOrNull { it.address.isBlank() }?.id ?: state.rows.lastOrNull()?.id
    }

    private fun setUpBatchSend() {
        fragmentSpendBinding.addPaymentBtn.setOnClickListener {
            val currentLabel = fragmentSpendBinding.destinationLabelEditText.text?.toString().orEmpty()
            viewModel.enterBatchMode(currentLabel)
        }
        fragmentSpendBinding.fragmentComposeTx.batchAddPaymentBtn.setOnClickListener {
            viewModel.addBatchPayment()
        }
        fragmentSpendBinding.fragmentBroadcastTx.batchStaleRefreshBtn.setOnClickListener {
            viewModel.recomposeBatchWithFreshAddresses()
        }

        viewModel.batchState.observe(viewLifecycleOwner) { state ->
            if (_fragmentSpendBinding == null || state == null) return@observe
            renderBatchSendState(state)
        }
        com.samourai.sentinel.core.SyncStateBus.syncState.observe(viewLifecycleOwner) {
            // Refresh only the advisory notes, keeping focus and every action as it is.
            val container = _fragmentSpendBinding?.fragmentComposeTx?.batchPaymentsList ?: return@observe
            val state = viewModel.batchState.value ?: return@observe
            for (i in 0 until container.childCount) {
                val item = container.getChildAt(i)
                val row = state.rows.firstOrNull { it.id == item.tag } ?: continue
                val note = item.findViewById<android.widget.TextView>(R.id.batchRowSwapSyncNote) ?: continue
                val text = liveDestinationSwapCardSyncText(item.context, batchRowSwapStatus(row))
                note.text = text.orEmpty()
                note.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            }
        }
        viewModel.batchValidation.observe(viewLifecycleOwner) { summary ->
            if (_fragmentSpendBinding == null) return@observe
            renderBatchValidation(summary)
            // Row notes such as the Postmix refusal depend on the validation.
            val state = viewModel.batchState.value
            if (state != null && state.isBatchMode) renderBatchSendState(state)
        }
        viewModel.batchMaxComputedSats.observe(viewLifecycleOwner) {
            if (_fragmentSpendBinding == null) return@observe
            val state = viewModel.batchState.value ?: return@observe
            if (state.isBatchMode) renderBatchSendState(state)
        }
        viewModel.balanceCheck.observe(viewLifecycleOwner) { check ->
            if (_fragmentSpendBinding == null) return@observe
            renderBalanceCheck(check)
        }
        viewModel.smallChangeOffer.observe(viewLifecycleOwner) { offer ->
            if (_fragmentSpendBinding == null) return@observe
            renderSmallChangeOffer(offer)
        }
        viewModel.batchStaleAdvisory.observe(viewLifecycleOwner) { advisory ->
            if (_fragmentSpendBinding == null) return@observe
            renderBatchStaleAdvisory(advisory)
        }
    }

    private fun isReducedMotion(): Boolean = try {
        val resolver = requireContext().contentResolver
        val animator = android.provider.Settings.Global.getFloat(
            resolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        val transition = android.provider.Settings.Global.getFloat(
            resolver,
            android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f,
        )
        animator == 0f || transition == 0f
    } catch (_: Exception) {
        false
    }

    private val batchMotionEase = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
    private val batchMotionAnimators = mutableListOf<android.animation.ValueAnimator>()
    private var batchMotionGeneration = 0
    private var renderedBatchRowIds: List<Long> = emptyList()
    private var pendingBatchKeyboardRowId: Long? = null
    private var lockedBatchScrollY: Int? = null
    private val composeBottomPadding = java.util.WeakHashMap<View, Int>()

    /** #722: in batch mode the whole form, including the fee controls,
     * can scroll clear of the Compose bar overlaid at the bottom. */
    private fun updateComposeBottomSpace() {
        val binding = _fragmentSpendBinding ?: return
        val scroll = binding.fragmentComposeTx.composeTxRoot
        val content = scroll.getChildAt(0) ?: return
        val bar = binding.composeBtn.parent as? View ?: return
        if (!composeBottomPadding.containsKey(content)) {
            if (!lastRenderedBatchMode) return
            composeBottomPadding[content] = content.paddingBottom
            bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (_fragmentSpendBinding === binding) updateComposeBottomSpace()
            }
            scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (_fragmentSpendBinding === binding) updateComposeBottomSpace()
            }
        }
        val original = composeBottomPadding[content] ?: content.paddingBottom
        var overlap = 0
        if (lastRenderedBatchMode && bar.visibility == View.VISIBLE) {
            val scrollAt = IntArray(2)
            val barAt = IntArray(2)
            scroll.getLocationInWindow(scrollAt)
            bar.getLocationInWindow(barAt)
            overlap = if (scroll.height > 0 && bar.height > 0) {
                (scrollAt[1] + scroll.height - barAt[1]).coerceIn(0, bar.height)
            } else {
                bar.height
            }
        }
        val wanted = original + overlap
        if (content.paddingBottom != wanted) {
            content.setPaddingRelative(
                content.paddingStart, content.paddingTop,
                content.paddingEnd, wanted,
            )
        }
    }

    /** Stop running motion where it is, so the next change continues from the current positions. */
    private fun stopBatchMotionInPlace() {
        batchMotionGeneration++
        val running = batchMotionAnimators.toList()
        batchMotionAnimators.clear()
        running.forEach { it.cancel() }
    }

    private fun lockBatchScroll() {
        val scroll = _fragmentSpendBinding?.fragmentComposeTx?.composeTxRoot ?: return
        lockedBatchScrollY = scroll.scrollY
    }

    private fun restoreBatchScroll() {
        val scroll = _fragmentSpendBinding?.fragmentComposeTx?.composeTxRoot ?: return
        val y = lockedBatchScrollY ?: return
        if (scroll.scrollY != y) scroll.scrollTo(0, y)
    }

    private fun animateHeight(
        view: View,
        from: Int,
        to: Int,
        fromAlpha: Float,
        toAlpha: Float,
        durationMs: Long,
        onEnd: (() -> Unit)? = null,
    ) {
        val generation = batchMotionGeneration
        view.layoutParams = view.layoutParams.apply { height = from }
        view.alpha = fromAlpha
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = batchMotionEase
            addUpdateListener {
                val t = it.animatedFraction
                view.layoutParams = view.layoutParams.apply {
                    height = (from + (to - from) * t).toInt().coerceAtLeast(0)
                }
                view.alpha = fromAlpha + (toAlpha - fromAlpha) * t
                restoreBatchScroll()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    batchMotionAnimators.remove(animation as? android.animation.ValueAnimator)
                    if (cancelled || generation != batchMotionGeneration) return
                    if (to > 0) {
                        view.layoutParams = view.layoutParams.apply {
                            height = ViewGroup.LayoutParams.WRAP_CONTENT
                        }
                        view.alpha = 1f
                    }
                    restoreBatchScroll()
                    onEnd?.invoke()
                }
            })
        }
        batchMotionAnimators += anim
        anim.start()
    }

    private fun measuredWrapHeight(view: View): Int {
        val parentWidth = (view.parent as? View)?.width?.takeIf { it > 0 }
            ?: view.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        view.measure(
            View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return view.measuredHeight.coerceAtLeast(1)
    }

    private fun expandBatchView(view: View, durationMs: Long, onEnd: (() -> Unit)? = null) {
        if (isReducedMotion()) {
            view.layoutParams = view.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(100L).withEndAction { onEnd?.invoke() }.start()
            return
        }
        val start = if (view.height in 1 until measuredWrapHeight(view)) view.height else 0
        view.visibility = View.VISIBLE
        view.post {
            val target = measuredWrapHeight(view)
            val from = if (view.height > 0 && view.layoutParams.height != ViewGroup.LayoutParams.WRAP_CONTENT) view.height else start
            animateHeight(view, from, target, view.alpha.coerceIn(0f, 1f).let { if (from == 0) 0f else it }, 1f, durationMs, onEnd)
        }
    }

    private fun collapseBatchView(view: View, durationMs: Long, onEnd: (() -> Unit)? = null) {
        if (isReducedMotion()) {
            view.animate().alpha(0f).setDuration(100L).withEndAction {
                onEnd?.invoke()
                view.alpha = 1f
                view.layoutParams = view.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            }.start()
            return
        }
        val start = view.height.coerceAtLeast(1)
        animateHeight(view, start, 0, view.alpha, 0f, durationMs, onEnd)
    }

    private fun showKeyboardAfterMotion(rowId: Long, delayMs: Long) {
        val generation = batchMotionGeneration
        val host = _fragmentSpendBinding?.root ?: return
        host.postDelayed({
            if (generation != batchMotionGeneration || _fragmentSpendBinding == null) return@postDelayed
            val container = fragmentSpendBinding.fragmentComposeTx.batchPaymentsList
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                if (child.tag as? Long != rowId) continue
                val edit = child.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowAddress)
                edit.requestFocus()
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                restoreBatchScroll()
                break
            }
        }, delayMs)
    }

    private fun renderBatchSendState(state: BatchSendState) {
        val binding = _fragmentSpendBinding ?: return
        val compose = binding.fragmentComposeTx
        val batchMode = state.isBatchMode

        val modeChanged = batchMode != lastRenderedBatchMode
        val reduced = isReducedMotion()
        if (modeChanged) {
            stopBatchMotionInPlace()
            lockBatchScroll()
            if (batchMode) {
                // Entering batch: Payment 1 stays, Payment 2 expands below it over 350 ms.
                val addressArea = binding.addressAreaContainer
                if (reduced) {
                    addressArea.visibility = View.GONE
                    compose.batchSectionContainer.visibility = View.VISIBLE
                    compose.batchSectionContainer.alpha = 0f
                    compose.batchSectionContainer.animate().alpha(1f).setDuration(100L).start()
                } else {
                    collapseBatchView(addressArea, 350L) {
                        addressArea.visibility = View.GONE
                        addressArea.alpha = 1f
                        addressArea.layoutParams = addressArea.layoutParams.apply {
                            height = ViewGroup.LayoutParams.WRAP_CONTENT
                        }
                    }
                    compose.batchSectionContainer.visibility = View.VISIBLE
                }
            } else {
                // Returning to one payment reverses the 350 ms transition by collapsing the batch rows.
                val section = compose.batchSectionContainer
                val restoreSingle = {
                    section.visibility = View.GONE
                    section.alpha = 1f
                    section.layoutParams = section.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                    binding.addressAreaContainer.visibility = View.VISIBLE
                    binding.addressAreaContainer.alpha = 1f
                    renderedBatchRowIds = emptyList()
                    restoreBatchScroll()
                }
                if (section.visibility == View.VISIBLE) {
                    collapseBatchView(section, 350L, restoreSingle)
                    if (reduced) {
                        binding.addressAreaContainer.visibility = View.VISIBLE
                        binding.addressAreaContainer.alpha = 0f
                        binding.addressAreaContainer.animate().alpha(1f).setDuration(100L).start()
                    } else {
                        binding.addressAreaContainer.visibility = View.VISIBLE
                        expandBatchView(binding.addressAreaContainer, 350L)
                    }
                } else {
                    restoreSingle()
                }
            }
            lastRenderedBatchMode = batchMode
        } else {
            binding.addressAreaContainer.visibility = if (batchMode) View.GONE else View.VISIBLE
            compose.batchSectionContainer.visibility = if (batchMode) View.VISIBLE else View.GONE
        }
        updateComposeBottomSpace()
        updateClearMenuVisibility()
        if (!batchMode) return

        compose.batchAddPaymentBtn.isEnabled = state.canAddPayment
        compose.batchAddPaymentBtn.alpha = if (state.canAddPayment) 1f else 0.45f

        val container = compose.batchPaymentsList
        val inflater = LayoutInflater.from(requireContext())
        var structural = false
        renderingBatchRows = true
        try {
            val existingById = HashMap<Long, View>()
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                val id = child.tag as? Long ?: continue
                existingById[id] = child
            }
            val wantedIds = state.rows.map { it.id }.toSet()
            val previousIds = renderedBatchRowIds
            val addedIds = state.rows.map { it.id }.filter { it !in previousIds }
            val removedIds = previousIds.filter { it !in wantedIds }
            structural = addedIds.isNotEmpty() || removedIds.isNotEmpty()
            if (structural && !modeChanged) {
                stopBatchMotionInPlace()
                lockBatchScroll()
            }
            for (i in container.childCount - 1 downTo 0) {
                val child = container.getChildAt(i)
                val id = child.tag as? Long
                if (id == null || id !in wantedIds) {
                    if (id != null && id in removedIds && !modeChanged && child.height > 0) {
                        collapseBatchView(child, 250L) {
                            (child.parent as? ViewGroup)?.removeView(child)
                        }
                    } else {
                        container.removeViewAt(i)
                    }
                }
            }

            val maxComputed = viewModel.batchMaxComputedSats.value
            val validation = viewModel.batchValidation.value
            val street = prefsUtil.streetMode == true
            val streetChanged = lastRenderedBatchStreetMode != street
            lastRenderedBatchStreetMode = street

            state.rows.forEachIndexed { idx, row ->
                val existing = existingById[row.id]
                val itemView = existing ?: inflater.inflate(R.layout.item_batch_payment_row, container, false).also { v ->
                    v.tag = row.id
                    val aEdit = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowAddress)
                    val amtEdit = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowAmount)
                    val lblEdit = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowLabel)
                    val fiatEdit = v.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowFiat)
                    // #763: never let Android save Send text fields into saved instance state.
                    aEdit.isSaveEnabled = false
                    amtEdit.isSaveEnabled = false
                    lblEdit.isSaveEnabled = false
                    fiatEdit.isSaveEnabled = false
                    aEdit.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: android.text.Editable?) {
                            if (renderingBatchRows) return
                            val rid = v.tag as? Long ?: return
                            val typed = s?.toString().orEmpty()
                            val cur = viewModel.batchState.value?.rows?.firstOrNull { it.id == rid }
                            if (cur != null && typed != cur.address) {
                                viewModel.setBatchRowAddress(rid, typed, BatchEntrySource.TYPED)
                            }
                        }
                    })
                    amtEdit.addTextChangedListener(object : android.text.TextWatcher {
                        private var displayed = amtEdit.text?.toString().orEmpty()
                        private var inserted = ""

                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            if (renderingBatchRows) return
                            inserted = s?.subSequence(start, start + count)?.toString().orEmpty()
                        }
                        override fun afterTextChanged(s: android.text.Editable?) {
                            val previous = displayed
                            var text = s?.toString().orEmpty()
                            displayed = text
                            if (renderingBatchRows) return
                            val rid = v.tag as? Long ?: return

                            if (previous.contains('•') || text.contains('•')) {
                                // Treat the first edit like gaining focus on a masked field,
                                // which clears the mask and lets the new input start fresh.
                                val replacement = if (previous.contains('•')) inserted.replace("•", "") else previous
                                renderingBatchRows = true
                                try {
                                    s?.replace(0, s.length, replacement)
                                    text = s?.toString().orEmpty()
                                    displayed = text
                                    if (replacement == text) {
                                        amtEdit.setSelection(text.length)
                                    }
                                } finally {
                                    renderingBatchRows = false
                                }
                                // Deleting only the mask, or pasting mask characters,
                                // keeps the stored amount and the reviewed transaction.
                                if (!previous.contains('•') || text.isEmpty()) return
                                if (text.contains('•')) return
                            }

                            text = text.trim()
                            if (text.contains('•')) return
                            val parsed = parseBtcToSatsOrNull(text)
                            val cur = viewModel.batchState.value?.rows?.firstOrNull { it.id == rid }
                            if (cur != null && (parsed != cur.amountSats || cur.isMax)) {
                                viewModel.setBatchRowAmount(rid, parsed)
                            }
                        }
                    })
                    amtEdit.setOnFocusChangeListener { _, hasFocus ->
                        if (hasFocus && !renderingBatchRows && amtEdit.text?.toString()?.contains('•') == true) {
                            renderingBatchRows = true
                            try {
                                amtEdit.setText("")
                            } finally {
                                renderingBatchRows = false
                            }
                        }
                    }
                    fiatEdit.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: android.text.Editable?) {
                            if (renderingBatchRows || !fiatEdit.hasFocus()) return
                            val rid = v.tag as? Long ?: return
                            val text = s?.toString()?.trim().orEmpty()
                            if (text == "••••••") return
                            val parsed = parseBatchFiatToSatsOrNull(text)
                            val cur = viewModel.batchState.value?.rows?.firstOrNull { it.id == rid }
                            if (cur != null && (parsed != cur.amountSats || cur.isMax)) {
                                viewModel.setBatchRowAmount(rid, parsed)
                            }
                        }
                    })
                    lblEdit.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: android.text.Editable?) {
                            if (renderingBatchRows) return
                            val rid = v.tag as? Long ?: return
                            val text = s?.toString().orEmpty()
                            val cur = viewModel.batchState.value?.rows?.firstOrNull { it.id == rid }
                            if (cur != null && text != cur.label) {
                                viewModel.setBatchRowLabel(rid, text)
                            }
                        }
                    })
                }
                if (itemView.parent == null) {
                    val isNewRow = row.id in addedIds
                    val expandNewBeforeAttach = isNewRow && !(modeChanged && idx == 0)
                    if (expandNewBeforeAttach && !isReducedMotion()) {
                        itemView.layoutParams = itemView.layoutParams.apply { height = 0 }
                        itemView.alpha = 0f
                    }
                    container.addView(itemView, idx.coerceAtMost(container.childCount))
                    val expandNew = isNewRow && !(modeChanged && idx == 0)
                    if (expandNew) {
                        // A new row expands over 350 ms. Undo restores a removed row over 250 ms.
                        val undoRestore = !modeChanged && (
                            row.address.isNotBlank() || row.amountSats != null || row.label.isNotBlank() || row.isMax
                        )
                        val ms = if (undoRestore) 250L else 350L
                        expandBatchView(itemView, ms)
                        if (row.address.isBlank()) pendingBatchKeyboardRowId = row.id
                    }
                } else {
                    val curIdx = container.indexOfChild(itemView)
                    if (curIdx != idx) {
                        container.removeViewAt(curIdx)
                        container.addView(itemView, idx.coerceAtMost(container.childCount))
                    }
                }

                val title = itemView.findViewById<TextView>(R.id.batchRowTitle)
                val scanBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowScanBtn)
                val walletBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowWalletBtn)
                val removeBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowRemoveBtn)
                val addrLayout = itemView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.batchRowAddressLayout)
                val addrEdit = itemView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowAddress)
                val ownInfo = itemView.findViewById<TextView>(R.id.batchRowOwnInfo)
                val amountEdit = itemView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowAmount)
                val fiatLayout = itemView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.batchRowFiatLayout)
                val fiatEdit = itemView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowFiat)
                val maxBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowMaxBtn)
                val maxNote = itemView.findViewById<TextView>(R.id.batchRowMaxNote)
                val labelEdit = itemView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.batchRowLabel)
                val rowNote = itemView.findViewById<TextView>(R.id.batchRowNote)
                val actionsRow = itemView.findViewById<LinearLayout>(R.id.batchRowActions)
                val primaryBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowActionPrimary)
                val secondaryBtn = itemView.findViewById<com.google.android.material.button.MaterialButton>(R.id.batchRowActionSecondary)

                val oneBased = idx + 1
                title.text = row.displayName(oneBased)

                // Tap title to view full address card (never masked in Street Mode).
                title.setOnClickListener {
                    if (row.address.isNotBlank()) {
                        showFullAddressCard(row.displayName(oneBased), row.address, row.ownCollectionName, row.ownDerivationPath)
                    }
                }

                scanBtn.setOnClickListener {
                    showScanner(REQUEST_SCAN_PAYMENT, row.id)
                }

                walletBtn.setOnClickListener {
                    DestinationPickerBottomSheet.newInstance(targetRowId = row.id)
                        .show(childFragmentManager, "destination_picker_batch")
                }

                removeBtn.setOnClickListener {
                    val undo = viewModel.removeBatchPayment(row.id)
                    if (undo != null) {
                        com.google.android.material.snackbar.Snackbar.make(
                            binding.sendRootLayout,
                            getString(R.string.send_batch_removed_snackbar, row.displayName(oneBased)),
                            com.google.android.material.snackbar.Snackbar.LENGTH_LONG,
                        ).setAction(R.string.send_batch_undo) {
                            viewModel.undoRemoveBatchPayment(undo)
                        }.show()
                    }
                }

                if (!addrEdit.hasFocus() || row.entrySource != BatchEntrySource.TYPED || row.swapInfo != null) {
                    if (addrEdit.text?.toString().orEmpty() != row.address) {
                        addrEdit.setText(row.address)
                    }
                }
                addrLayout.setEndIconOnClickListener {
                    val clip = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val pasted = clip?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                    if (pasted.isNotEmpty()) {
                        viewModel.setBatchRowAddress(row.id, pasted, BatchEntrySource.PASTED)
                    }
                }

                if (row.ownCollectionId != null) {
                    val colName = row.ownCollectionName ?: row.ownCollectionId
                    val base = if (row.sameCollectionAsFrom) {
                        getString(R.string.send_batch_same_collection_from, colName)
                    } else colName
                    val detail = listOfNotNull(base, row.ownDerivationPath).joinToString(" · ")
                    ownInfo.text = detail
                    ownInfo.visibility = View.VISIBLE
                } else {
                    ownInfo.visibility = View.GONE
                }

                val effectiveSats = state.effectiveAmountSats(row, maxComputed)
                val formattedAmount = when {
                    street && effectiveSats != null -> "••••••"
                    effectiveSats != null -> MonetaryUtil.getInstance().getBTCDecimalFormat(effectiveSats)
                    else -> ""
                }
                val refreshAmountPrivacy =
                    (street && (streetChanged || refreshingBatchOnResume)) ||
                    (!street && (streetChanged || amountEdit.text?.toString()?.contains('•') == true))
                if (!amountEdit.hasFocus() || row.isMax || refreshAmountPrivacy) {
                    // A focused field starts empty, as it does when focus moves to a masked field.
                    val amountText =
                        if (street && effectiveSats != null && amountEdit.hasFocus() && !row.isMax) ""
                        else formattedAmount
                    if (amountEdit.text?.toString().orEmpty() != amountText) {
                        amountEdit.setText(amountText)
                    }
                }

                val showFiat = prefsUtil.fiatDisabled != true
                fiatLayout.visibility = if (showFiat) View.VISIBLE else View.GONE
                if (showFiat) {
                    val currency = rate.currency.ifBlank {
                        exchangeRateRepository.getRateLive().value?.currency.orEmpty()
                    }
                    if (currency.isNotBlank()) fiatLayout.hint = currency
                    val fiatText = when {
                        street && effectiveSats != null -> "••••••"
                        effectiveSats != null && rate.rate > 0L ->
                            java.text.DecimalFormat.getNumberInstance().format(
                                SatsAmount.satsToFiat(effectiveSats, rate.rate)
                            )
                        else -> ""
                    }
                    if (!fiatEdit.hasFocus() || row.isMax || street ||
                        fiatEdit.text?.toString() == "••••••") {
                        if (fiatEdit.text?.toString().orEmpty() != fiatText) {
                            fiatEdit.setText(fiatText)
                        }
                    }
                    fiatEdit.isEnabled = !street
                }

                maxBtn.isSelected = row.isMax
                maxBtn.setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (row.isMax) R.color.v3_accent else R.color.txt_grey,
                    )
                )
                maxBtn.setOnClickListener { viewModel.toggleBatchRowMax(row.id) }
                maxNote.visibility = if (row.isMax) View.VISIBLE else View.GONE

                if (!labelEdit.hasFocus() && labelEdit.text?.toString().orEmpty() != row.label) {
                    labelEdit.setText(row.label)
                }

                // Per-row advisory / action buttons
                val postmixBad = validation?.postmixRefusedRowIds?.contains(row.id) == true
                itemView.findViewById<View>(R.id.batchRowSwapCard).visibility = View.GONE
                when {
                    postmixBad -> {
                        rowNote.text = getString(R.string.send_batch_postmix_refused)
                        rowNote.visibility = View.VISIBLE
                        actionsRow.visibility = View.GONE
                    }
                    row.wrongNetwork -> {
                        rowNote.text = getString(R.string.send_error_wrong_network)
                        rowNote.visibility = View.VISIBLE
                        actionsRow.visibility = View.GONE
                    }
                    row.invalidAddress -> {
                        rowNote.text = getString(R.string.send_error_invalid_address)
                        rowNote.visibility = View.VISIBLE
                        actionsRow.visibility = View.GONE
                    }
                    row.swapInfo != null || row.keptUsedAddress != null || row.batchWarning != null ||
                        row.externalUsedInRecords || row.cannotSwapReason != null -> {
                        // The shared amber card, the same one single send shows.
                        rowNote.visibility = View.GONE
                        actionsRow.visibility = View.GONE
                        val cardViews = batchRowSwapCardViews(itemView)
                        val rowStatus = batchRowSwapStatus(row)
                        renderDestinationSwapCardViews(
                            cardViews,
                            rowStatus,
                            syncNoteText = liveDestinationSwapCardSyncText(itemView.context, rowStatus),
                        )
                        cardViews.actionBtn.setOnClickListener {
                            if (row.swapInfo != null) viewModel.undoBatchRowSwap(row.id)
                            else if (row.keptUsedAddress != null) viewModel.useFreshAfterKeepForBatchRow(row.id)
                        }
                        if (batchRowSwapStatus(row) == DestinationSwapStatus.Unchanged && row.cannotSwapReason != null) {
                            cardViews.root.visibility = View.GONE
                            rowNote.text = row.cannotSwapReason
                            rowNote.visibility = View.VISIBLE
                        }
                    }
                    row.restoreNote != null -> {
                        rowNote.text = row.restoreNote
                        rowNote.visibility = View.VISIBLE
                        actionsRow.visibility = View.GONE
                    }
                    else -> {
                        rowNote.visibility = View.GONE
                        actionsRow.visibility = View.GONE
                    }
                }
            }
        } finally {
            renderingBatchRows = false
        }
        renderedBatchRowIds = state.rows.map { it.id }
        val focusId = pendingBatchKeyboardRowId
        if (focusId != null) {
            pendingBatchKeyboardRowId = null
            val delay = if (isReducedMotion()) 100L else 350L
            showKeyboardAfterMotion(focusId, delay)
        }
        // Keep the position stable during a transition, but do not send the
        // user back to an old position when later updates render the form.
        if (structural || modeChanged || batchMotionAnimators.isNotEmpty()) {
            val locked = lockedBatchScrollY
            compose.batchPaymentsList.post {
                if (locked != null && lockedBatchScrollY == locked) restoreBatchScroll()
            }
        }
    }

    private fun renderBatchValidation(summary: BatchValidationSummary?) {
        val compose = _fragmentSpendBinding?.fragmentComposeTx ?: return
        val state = viewModel.batchState.value ?: return
        if (!state.isBatchMode || summary == null) {
            compose.batchCarefulReviewNote.visibility = View.GONE
            compose.batchSummaryCard.visibility = View.GONE
            return
        }

        compose.batchOutputCountText.text = getString(
            if (summary.includesChange) R.string.send_batch_outputs_with_change
            else R.string.send_batch_outputs_no_change,
            summary.outputCount,
        )

        if (summary.carefulReviewNote) {
            compose.batchCarefulReviewNote.text = getString(
                R.string.send_batch_careful_review,
                state.rows.size,
            )
            compose.batchCarefulReviewNote.visibility = View.VISIBLE
        } else {
            compose.batchCarefulReviewNote.visibility = View.GONE
        }

        // One calm summary line for the batch (no stacked banners).
        val dupExt = summary.duplicateExternalGroups.firstOrNull()
        when {
            summary.tenPaymentNeedsMax -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = getString(R.string.send_batch_ten_needs_max)
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            dupExt != null -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                val nums = dupExt.rowIndices.joinToString(" and ") { (it + 1).toString() }
                compose.batchSummaryText.text = getString(R.string.send_batch_duplicate_external_summary, nums)
                compose.batchSummaryActionBtn.visibility = if (dupExt.canMerge) View.VISIBLE else View.GONE
                compose.batchSummaryActionBtn.text = getString(R.string.send_batch_merge_payments)
                compose.batchSummaryActionBtn.setOnClickListener {
                    viewModel.mergeBatchExternalDuplicates(dupExt.scriptKey)
                }
            }
            summary.duplicateOwnGroups.isNotEmpty() -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = getString(R.string.send_batch_duplicate_own_summary)
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            state.lastMergeUndo != null && state.lastMergeNote != null -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = state.lastMergeNote
                compose.batchSummaryActionBtn.visibility = View.VISIBLE
                compose.batchSummaryActionBtn.text = getString(R.string.send_batch_undo_merge)
                compose.batchSummaryActionBtn.setOnClickListener { viewModel.undoBatchMerge() }
            }
            summary.unconfirmedFreshnessCollections.isNotEmpty() -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = getString(
                    R.string.send_batch_freshness_unconfirmed,
                    summary.unconfirmedFreshnessCollections.joinToString(", "),
                )
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            summary.farAheadCollections.isNotEmpty() -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = getString(
                    R.string.send_batch_far_ahead,
                    summary.farAheadCollections.joinToString(", "),
                )
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            summary.externalReusedRowIndices.size >= 2 -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                val nums = summary.externalReusedRowIndices.joinToString(" and ")
                compose.batchSummaryText.text = getString(R.string.send_batch_external_used_summary, nums)
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            summary.linkingCollectionNames.isNotEmpty() -> {
                compose.batchSummaryCard.visibility = View.VISIBLE
                compose.batchSummaryText.text = getString(
                    R.string.send_batch_linking_note,
                    summary.linkingCollectionNames.joinToString(" and "),
                )
                compose.batchSummaryActionBtn.visibility = View.GONE
            }
            else -> {
                compose.batchSummaryCard.visibility = View.GONE
            }
        }
    }

    private fun renderBalanceCheck(check: BatchBalanceCheck?) {
        val compose = _fragmentSpendBinding?.fragmentComposeTx ?: return
        if (check == null || (!viewModel.isBatchMode() && viewModel.smallChangeOffer.value == null)) {
            compose.balanceCheckCard.visibility = View.GONE
            return
        }
        compose.balanceCheckCard.visibility = View.VISIBLE
        val street = prefsUtil.streetMode == true
        val mode = prefsUtil.balanceDisplayMode
        val payStr = StreetModeDisplay.formatBalance(check.paymentsSats, mode, street)
        val chgStr = if (check.changeSats == 0L) {
            getString(R.string.send_balance_check_change_none)
        } else {
            StreetModeDisplay.formatBalance(check.changeSats, mode, street)
        }
        // Miner fees are NEVER masked in Street Mode.
        val feeStr = StreetModeDisplay.formatMinerFee(check.feeSats, mode, street)

        compose.balanceCheckPaymentsRow.text = "${getString(R.string.send_balance_check_payments)}: $payStr"
        compose.balanceCheckChangeRow.text = "${getString(R.string.send_balance_check_change)}: $chgStr"
        compose.balanceCheckFeeRow.text = "${getString(R.string.send_balance_check_fee)}: $feeStr"
        compose.balanceCheckStatusRow.text = if (check.exactMatch) {
            "${getString(R.string.send_balance_check_title)} · ${getString(R.string.send_balance_check_exact)}"
        } else {
            "${getString(R.string.send_balance_check_title)} · ${getString(R.string.send_balance_check_mismatch)}"
        }
    }

    private fun renderSmallChangeOffer(offer: SmallChangeOffer?) {
        val compose = _fragmentSpendBinding?.fragmentComposeTx ?: return
        if (offer == null) {
            compose.smallChangeCard.visibility = View.GONE
            return
        }
        compose.smallChangeCard.visibility = View.VISIBLE
        val street = prefsUtil.streetMode == true
        if (!offer.accepted) {
            compose.smallChangeTitle.text = if (street) {
                getString(R.string.send_small_change_title_masked)
            } else {
                getString(R.string.send_small_change_title, formatSatsCompact(offer.changeSats))
            }
            compose.smallChangeBody.text = getString(R.string.send_small_change_body)
            compose.smallChangeActionBtn.text = getString(R.string.send_small_change_action)
            compose.smallChangeActionBtn.setOnClickListener { viewModel.acceptSmallChangeFold() }
        } else {
            compose.smallChangeTitle.text = if (street) {
                getString(R.string.send_small_change_accepted_title_masked)
            } else {
                getString(R.string.send_small_change_accepted_title, formatSatsCompact(offer.changeSats))
            }
            compose.smallChangeBody.text = getString(R.string.send_small_change_accepted_body)
            compose.smallChangeActionBtn.text = getString(R.string.send_batch_undo)
            compose.smallChangeActionBtn.setOnClickListener { viewModel.undoSmallChangeFold() }
        }
    }

    private fun renderBatchStaleAdvisory(advisory: SendViewModel.BatchStaleAdvisory?) {
        val sheet = _fragmentSpendBinding?.fragmentBroadcastTx ?: return
        // Late findings use the same recompose action as single Send.
        // Keep the separate card only for other rows found by a later sync.
        val onlyLate = viewModel.hasLateBatchReview() && viewModel.offerReview.value != null &&
            viewModel.isLateBatchAdvisoryOnly()
        if (advisory == null || advisory.affectedRows.isEmpty() || onlyLate) {
            sheet.batchStaleAdvisoryCard.visibility = View.GONE
            return
        }
        sheet.batchStaleAdvisoryCard.visibility = View.VISIBLE
        sheet.batchStaleAdvisoryTitle.text = getString(
            R.string.send_batch_stale_title,
            advisory.affectedRows.size,
        )
        val detail = advisory.affectedRows.joinToString(", ") {
            "Payment ${it.ordinal} (${it.collectionName})"
        }
        sheet.batchStaleAdvisoryBody.text = "${getString(R.string.send_batch_stale_body)} $detail."
    }

    private fun showLargePsbtQrWarning(binding: FragmentSpendBinding, bytes: ByteArray?) {
        val sheet = binding.fragmentBroadcastTx
        if (bytes == null || bytes.size < LARGE_PSBT_QR_WARNING_BYTES) {
            sheet.largePsbtQrWarningCard.visibility = View.GONE
            return
        }
        val kb = String.format(Locale.US, "%.1f", bytes.size / 1024.0)
        sheet.largePsbtQrWarningTitle.text = getString(R.string.send_qr_large_warning_title, kb)
        sheet.largePsbtQrWarningCard.visibility = View.VISIBLE
    }

    private fun showFullAddressCard(
        title: String,
        address: String,
        collectionName: String?,
        derivationPath: String?,
    ) {
        val detail = buildString {
            if (!collectionName.isNullOrBlank()) {
                append(collectionName)
                if (!derivationPath.isNullOrBlank()) append(" · ").append(derivationPath)
                append("\n\n")
            }
            append(address)
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(detail)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun formatSatsCompact(sats: Long): String =
        NumberFormat.getIntegerInstance(Locale.US).format(sats) + " sats"

    private fun parseBatchFiatToSatsOrNull(text: String): Long? {
        if (text.isEmpty() || rate.rate <= 0L) return null
        val format = java.text.NumberFormat.getNumberInstance()
        val symbols = (format as java.text.DecimalFormat).decimalFormatSymbols
        val plain = SatsAmount.normalizeFiat(text, symbols) ?: return null
        if (plain.isEmpty()) return null
        return SatsAmount.fiatToSats(plain, rate.rate)?.takeIf { it > 0L }
    }

    private fun parseBtcToSatsOrNull(text: String): Long? {
        if (text.isEmpty() || text.contains('•')) return null
        return try {
            val bd = java.math.BigDecimal(text)
            if (bd <= java.math.BigDecimal.ZERO) return null
            bd.movePointRight(8).setScale(0, java.math.RoundingMode.DOWN).longValueExact()
        } catch (_: Exception) {
            null
        }
    }


    // =========================================================================
    // #763: Cached draft transaction lifecycle, restore, Clear + Undo, banners
    // =========================================================================

    private fun disableSendTextViewStateSaving() {
        fragmentSpendBinding.btcAddress.isSaveEnabled = false
        fragmentSpendBinding.destinationLabelEditText.isSaveEnabled = false
        fragmentSpendBinding.btcEditText.isSaveEnabled = false
        fragmentSpendBinding.fiatEditText.isSaveEnabled = false
        fragmentSpendBinding.fragmentComposeTx.pubKeySelector.isSaveEnabled = false
        fragmentSpendBinding.fragmentComposeTx.feeSelector.customFeeInput.isSaveEnabled = false
    }

    private fun setUpDraftUi() {
        draftLockGeneration = SendDraftStore.currentGeneration()
        context?.applicationContext?.let { SendDraftStore.bindScope(it) }
        draftLockGeneration = SendDraftStore.currentGeneration()
        SendDraftStore.registerWipeListener(draftWipeListener)

        fragmentSpendBinding.draftOtherCollectionOpenBtn.setOnClickListener {
            openOtherCollectionDraft()
        }
        fragmentSpendBinding.draftOtherCollectionDiscardBtn.setOnClickListener {
            discardOtherCollectionDraft()
        }
        fragmentSpendBinding.draftRestoreDismissBtn.setOnClickListener {
            viewModel.dismissDraftRestoreSummary()
        }
        fragmentSpendBinding.draftClearedUndoBtn.setOnClickListener {
            undoClearForm()
        }

        viewModel.draftRestoreChanges.observe(viewLifecycleOwner) { changes ->
            renderDraftRestoreSummary(changes)
        }
        viewModel.pinnedOutpoints.observe(viewLifecycleOwner) {
            updateClearMenuVisibility()
        }
        viewModel.batchState.observe(viewLifecycleOwner) {
            updateClearMenuVisibility()
        }
        updateClearMenuVisibility()
    }

    private fun currentFeeChoice(): DraftFeeChoice {
        val custom = customFeeControl
        if (custom?.active == true) {
            val raw = custom.currentRawText()
            val check = CustomFee.check(raw, feeHigh, wholeOnly = false)
            val rate = (check as? CustomFee.Check.Ok)?.satPerVb
            return DraftFeeChoice.Custom(rawText = raw, satPerVb = rate)
        }
        if (!userChoseFeeRate) {
            return DraftFeeChoice.Preset(DraftFeePreset.NORMAL)
        }
        val rate = sliderRate()
        val preset = when {
            kotlin.math.abs(rate - feeLow.toFloat()) < 0.05f -> DraftFeePreset.LOW
            kotlin.math.abs(rate - feeMed.toFloat()) < 0.05f -> DraftFeePreset.NORMAL
            kotlin.math.abs(rate - feeHigh.toFloat()) < 0.05f -> DraftFeePreset.HIGH
            else -> null
        }
        return if (preset != null) DraftFeeChoice.Preset(preset) else DraftFeeChoice.SliderRate(rate)
    }

    private fun buildCurrentDraft(): SendDraft? {
        val col = mCollection ?: return null
        val singleLabel = if (_fragmentSpendBinding != null) {
            fragmentSpendBinding.destinationLabelEditText.text?.toString().orEmpty()
        } else {
            ""
        }
        return viewModel.captureDraft(
            sourceCollectionId = col.id,
            sourceCollectionName = col.collectionLabel,
            singleLabel = singleLabel,
            feeChoice = currentFeeChoice(),
        )
    }

    private fun saveDraftIfNeeded() {
        if (_fragmentSpendBinding == null) return
        if (isHostSessionLocked()) return
        if (SendDraftStore.currentGeneration() != draftLockGeneration) {
            // A lock or broadcast wiped the draft; never re-save on teardown.
            return
        }
        val draft = buildCurrentDraft() ?: return
        if (draft.hasMeaningfulContent()) {
            SendDraftStore.save(draft, draftLockGeneration)
        } else {
            // Leaving an empty form in the draft's own collection clears it if
            // the user manually emptied every field; leaving an empty form in
            // another collection keeps that other collection's draft intact.
            val existing = SendDraftStore.current()
            if (existing != null && existing.sourceCollectionId == draft.sourceCollectionId) {
                SendDraftStore.clearForCollection(draft.sourceCollectionId)
            }
        }
    }

    private fun restoreOrShowDraftOnOpen() {
        val col = mCollection ?: return
        val draft = SendDraftStore.current()
        if (draft == null) {
            fragmentSpendBinding.draftOtherCollectionBar.visibility = GONE
            updateDraftBannerContainerVisibility()
            return
        }
        if (draft.sourceCollectionId == col.id) {
            fragmentSpendBinding.draftOtherCollectionBar.visibility = GONE
            if (!draftRestoredForView) {
                draftRestoredForView = true
                applyDraftToUiAndViewModel(draft)
            }
        } else {
            showOtherCollectionBanner(draft)
        }
        updateDraftBannerContainerVisibility()
    }

    private fun refreshOtherCollectionBanner() {
        if (_fragmentSpendBinding == null) return
        val col = mCollection ?: return
        val draft = SendDraftStore.current()
        if (draft != null && draft.sourceCollectionId != col.id) {
            showOtherCollectionBanner(draft)
        } else {
            fragmentSpendBinding.draftOtherCollectionBar.visibility = GONE
        }
        updateDraftBannerContainerVisibility()
    }

    private fun showOtherCollectionBanner(draft: SendDraft) {
        fragmentSpendBinding.draftOtherCollectionText.text =
            getString(R.string.send_draft_other_collection, draft.sourceCollectionName)
        fragmentSpendBinding.draftOtherCollectionBar.visibility = VISIBLE
    }

    private fun openOtherCollectionDraft() {
        val draft = SendDraftStore.current() ?: return
        val target = try {
            collectionRepository.findById(draft.sourceCollectionId)
        } catch (_: Exception) {
            null
        }
        if (target == null) {
            SendDraftStore.clearForCollection(draft.sourceCollectionId)
            refreshOtherCollectionBanner()
            return
        }
        val ctx = context ?: return
        val intent = Intent(ctx, CollectionDetailsActivity::class.java).apply {
            putExtra("collection", target.id)
            putExtra(CollectionDetailsActivity.EXTRA_OPEN_SEND, true)
        }
        startActivity(intent)
        activity?.finish()
    }

    private fun discardOtherCollectionDraft() {
        SendDraftStore.clear()
        fragmentSpendBinding.draftOtherCollectionBar.visibility = GONE
        updateDraftBannerContainerVisibility()
    }

    private fun applyDraftToUiAndViewModel(draft: SendDraft) {
        val col = mCollection ?: return
        // 1. Select the draft's From account first (setPublicKey resets VM state).
        val matchingPub = col.pubs.firstOrNull {
            draft.fromPubKey.isNotEmpty() && it.pubKey == draft.fromPubKey && isPubkeyAddressOrPremix(it)
        } ?: col.pubs.firstOrNull {
            draft.fromPubLabel.isNotEmpty() && it.label == draft.fromPubLabel && isPubkeyAddressOrPremix(it)
        }
        if (matchingPub != null) {
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setText(matchingPub.label, false)
            viewModel.setPublicKey(matchingPub, viewLifecycleOwner, col)
            setBalance(matchingPub)
        }

        // 2. Restore fee choice before compose runs.
        applyDraftFeeChoice(draft.feeChoice)

        // 3. Replay payment intent through ViewModel validation.
        viewModel.restoreDraft(draft)

        // 4. Populate single-mode UI fields without re-triggering text watchers.
        if (!draft.isBatchMode) {
            val payment = draft.payments.firstOrNull()
            restoringDraftUi = true
            try {
                val addr = payment?.address.orEmpty()
                address = addr
                fragmentSpendBinding.btcAddress.setText(addr)
                fragmentSpendBinding.destinationLabelEditText.setText(payment?.label.orEmpty())
                val street = prefsUtil.streetMode == true
                val sats = payment?.amountSats
                if (payment != null && !payment.isMax && sats != null && sats > 0L) {
                    val btcStr = if (street) "••••••" else MonetaryUtil.getInstance().getBTCDecimalFormat(sats)
                    fragmentSpendBinding.btcEditText.setText(btcStr)
                    if (prefsUtil.fiatDisabled != true && (street || rate.rate > 0)) {
                        val fiatText = if (street) "••••••" else String.format(java.util.Locale.US, "%.2f", (sats.toDouble() / 1e8) * rate.rate)
                        fragmentSpendBinding.fiatEditText.setText(fiatText)
                    } else {
                        fragmentSpendBinding.fiatEditText.setText("")
                    }
                } else {
                    fragmentSpendBinding.btcEditText.setText("")
                    fragmentSpendBinding.fiatEditText.setText("")
                }
            } finally {
                restoringDraftUi = false
            }
        }
        updateClearMenuVisibility()
    }

    private fun applyDraftFeeChoice(choice: DraftFeeChoice) {
        val slider = fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider
        val multiplier = FEE_SLIDER_MULTIPLIER
        when (choice) {
            is DraftFeeChoice.Preset -> {
                customFeeControl?.resetToSlider()
                val targetSatPerVb = when (choice.preset) {
                    DraftFeePreset.LOW -> feeLow
                    DraftFeePreset.NORMAL -> feeMed
                    DraftFeePreset.HIGH -> feeHigh
                }
                userChoseFeeRate = (choice.preset != DraftFeePreset.NORMAL)
                val targetVal = ((targetSatPerVb * multiplier) - multiplier + 1).toFloat()
                    .coerceIn(slider.valueFrom, slider.valueTo)
                slider.value = targetVal
                val rateVal = sliderRate()
                fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text =
                    "${decimalFormat.format(rateVal)} sat/vB"
                setFeeLabels()
                showEstimatedBlocks(CustomFee.estimatedBlocks(rateVal, feeLow, feeMed, feeHigh))
                viewModel.setFee(rateVal * 1000f)
            }
            is DraftFeeChoice.SliderRate -> {
                val targetVal = (choice.satPerVb * multiplier - multiplier).toFloat()
                if (targetVal in slider.valueFrom..slider.valueTo) {
                    customFeeControl?.resetToSlider()
                    userChoseFeeRate = true
                    slider.value = targetVal
                    val rateVal = sliderRate()
                    fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text =
                        "${decimalFormat.format(rateVal)} sat/vB"
                    setFeeLabels()
                    showEstimatedBlocks(CustomFee.estimatedBlocks(rateVal, feeLow, feeMed, feeHigh))
                    viewModel.setFee(rateVal * 1000f)
                } else {
                    userChoseFeeRate = true
                    customFeeControl?.restoreCustomRate(decimalFormat.format(choice.satPerVb))
                }
            }
            is DraftFeeChoice.Custom -> {
                userChoseFeeRate = true
                customFeeControl?.restoreCustomRate(choice.rawText)
            }
        }
    }

    private fun clearFormWithUndo() {
        val snapshot = buildCurrentDraft()
        if (snapshot != null && snapshot.hasClearableContent()) {
            clearUndoDraft = snapshot
            clearUndoGeneration = draftLockGeneration
        } else {
            clearUndoDraft = null
            clearUndoGeneration = -1L
        }
        mCollection?.let { SendDraftStore.clearForCollection(it.id) }
        resetFormUiAndViewModel()
        if (clearUndoDraft != null) {
            fragmentSpendBinding.draftClearedUndoBar.visibility = VISIBLE
            updateDraftBannerContainerVisibility()
            mainHandler.removeCallbacks(clearUndoHideRunnable)
            mainHandler.postDelayed(clearUndoHideRunnable, 5_000L)
        }
    }

    private fun undoClearForm() {
        mainHandler.removeCallbacks(clearUndoHideRunnable)
        val undo = clearUndoDraft
        val gen = clearUndoGeneration
        clearUndoDraft = null
        clearUndoGeneration = -1L
        fragmentSpendBinding.draftClearedUndoBar.visibility = GONE
        updateDraftBannerContainerVisibility()
        if (undo == null) return
        if (gen != SendDraftStore.currentGeneration() || isHostSessionLocked()) return
        applyDraftToUiAndViewModel(undo)
        if (undo.hasMeaningfulContent()) {
            SendDraftStore.save(undo, draftLockGeneration)
        }
    }

    private fun hideClearUndoBar() {
        clearUndoDraft = null
        clearUndoGeneration = -1L
        if (_fragmentSpendBinding != null) {
            fragmentSpendBinding.draftClearedUndoBar.visibility = GONE
            updateDraftBannerContainerVisibility()
        }
    }

    private fun onDraftStoreWiped(reason: SendDraftStore.WipeReason, gen: Long) {
        val action = {
            // Keep draftLockGeneration stale on lock so teardown under the lock
            // screen can never re-save; onResume re-syncs once unlocked.
            draftLockGeneration = if (reason == SendDraftStore.WipeReason.LOCK || isHostSessionLocked()) {
                -1L
            } else {
                gen
            }
            mainHandler.removeCallbacks(clearUndoHideRunnable)
            clearUndoDraft = null
            clearUndoGeneration = -1L
            if (_fragmentSpendBinding != null) {
                emptyFormForWipe()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun emptyFormForWipe() {
        if (_fragmentSpendBinding == null) return
        val unsigned = fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView
        if (unsignedScreen.isOpen || unsigned.visibility == VISIBLE) {
            closeUnsignedScreen()
        }
        resetFormUiAndViewModel()
        fragmentSpendBinding.draftOtherCollectionBar.visibility = GONE
        fragmentSpendBinding.draftRestoreSummaryBar.visibility = GONE
        fragmentSpendBinding.draftClearedUndoBar.visibility = GONE
        updateDraftBannerContainerVisibility()
    }

    private fun resetFormUiAndViewModel() {
        viewModel.clearComposeForm()
        restoringDraftUi = true
        try {
            address = ""
            fragmentSpendBinding.btcAddress.setText("")
            fragmentSpendBinding.destinationLabelEditText.setText("")
            fragmentSpendBinding.btcEditText.setText("")
            fragmentSpendBinding.fiatEditText.setText("")
            wipeBatchRowsImmediately()
        } finally {
            restoringDraftUi = false
        }
        applyDraftFeeChoice(DraftFeeChoice.Preset(DraftFeePreset.NORMAL))
        updateClearMenuVisibility()
    }

    /**
     * #763: wipe batch row EditTexts synchronously without waiting for LiveData
     * (which does not deliver while STOPPED under the lock screen) or collapse animations.
     */
    private fun wipeBatchRowsImmediately() {
        if (_fragmentSpendBinding == null) return
        stopBatchMotionInPlace()
        val compose = fragmentSpendBinding.fragmentComposeTx
        val container = compose.batchPaymentsList
        renderingBatchRows = true
        try {
            for (i in 0 until container.childCount) {
                val child = container.getChildAt(i)
                child.findViewById<android.widget.EditText>(R.id.batchRowAddress)?.setText("")
                child.findViewById<android.widget.EditText>(R.id.batchRowAmount)?.setText("")
                child.findViewById<android.widget.EditText>(R.id.batchRowFiat)?.setText("")
                child.findViewById<android.widget.EditText>(R.id.batchRowLabel)?.setText("")
            }
            container.removeAllViews()
            renderedBatchRowIds = emptyList()
            lastRenderedBatchMode = false
            compose.batchSectionContainer.visibility = View.GONE
            fragmentSpendBinding.addressAreaContainer.visibility = View.VISIBLE
        } finally {
            renderingBatchRows = false
        }
    }

    private fun renderDraftRestoreSummary(changes: List<DraftRestoreChange>) {
        if (_fragmentSpendBinding == null) return
        if (changes.isEmpty()) {
            fragmentSpendBinding.draftRestoreSummaryBar.visibility = GONE
            updateDraftBannerContainerVisibility()
            return
        }
        val lines = changes.map { change ->
            when (change) {
                DraftRestoreChange.AlreadyPreparedForSigning ->
                    getString(R.string.send_draft_already_prepared)
                DraftRestoreChange.SomeCoinsUnavailable ->
                    getString(R.string.send_draft_coins_some_unavailable)
                DraftRestoreChange.AllCoinsUnavailable ->
                    getString(R.string.send_draft_coins_all_unavailable)
                is DraftRestoreChange.PaymentAddressSwapped ->
                    getString(R.string.send_draft_payment_swapped, change.displayName)
                DraftRestoreChange.SingleDestinationSwapped ->
                    getString(R.string.send_draft_destination_swapped)
            }
        }
        fragmentSpendBinding.draftRestoreSummaryText.text = lines.joinToString("\n")
        val summaryBar = fragmentSpendBinding.draftRestoreSummaryBar
        val largeText = resources.configuration.fontScale >= 1.5f
        summaryBar.orientation = if (largeText) android.widget.LinearLayout.VERTICAL else android.widget.LinearLayout.HORIZONTAL
        summaryBar.gravity = if (largeText) android.view.Gravity.END else android.view.Gravity.CENTER_VERTICAL
        val summaryText = fragmentSpendBinding.draftRestoreSummaryText
        val summaryParams = summaryText.layoutParams as android.widget.LinearLayout.LayoutParams
        summaryParams.width = if (largeText) android.view.ViewGroup.LayoutParams.MATCH_PARENT else 0
        summaryParams.weight = if (largeText) 0f else 1f
        summaryText.layoutParams = summaryParams
        summaryBar.visibility = VISIBLE
        updateDraftBannerContainerVisibility()
    }

    private fun updateDraftBannerContainerVisibility() {
        if (_fragmentSpendBinding == null) return
        val anyVisible =
            fragmentSpendBinding.draftOtherCollectionBar.visibility == VISIBLE ||
                fragmentSpendBinding.draftRestoreSummaryBar.visibility == VISIBLE ||
                fragmentSpendBinding.draftClearedUndoBar.visibility == VISIBLE
        fragmentSpendBinding.draftBannerContainer.visibility = if (anyVisible) VISIBLE else GONE
    }

    private fun updateClearMenuVisibility() {
        if (_fragmentSpendBinding == null) return
        val clearItem = fragmentSpendBinding.sendAppBar.menu.findItem(R.id.action_clear_draft) ?: return
        val hasContent = buildCurrentDraft()?.hasClearableContent() == true ||
            !fragmentSpendBinding.btcAddress.text.isNullOrBlank() ||
            !fragmentSpendBinding.btcEditText.text.isNullOrBlank() ||
            !fragmentSpendBinding.destinationLabelEditText.text.isNullOrBlank()
        clearItem.isVisible = hasContent
    }

    companion object {
        /** #722: around 10 KB, warn that the animated QR may be too large for some hardware signers. */
        internal const val LARGE_PSBT_QR_WARNING_BYTES = 10_000
        private const val REQUEST_SCAN_PAYMENT = "send_scan_payment"
        private const val REQUEST_SCAN_ADDRESS = "send_scan_address"
        private const val TAG_SCAN = "scan_address"
        private const val KEY_BATCH_SCAN_TARGET_ROW = "batch_scan_target_row"
        private const val REQ_CODE_SAVE_PSBT = 1
        private const val REQ_CODE_SAVE_TXT = 2
        // The fee slider's scale: slider value = (sat/vB - 1) * this.
        private const val FEE_SLIDER_MULTIPLIER = 10000
    }
}

/**
 * #711: the short fingerprint of the reviewed PSBT bytes - SHA-256,
 * first 6 bytes as 12 lowercase hex chars in two space-separated
 * groups (`a3f19c 02b8e1`). It changes whenever the reviewed PSBT
 * changes; null when there is nothing to fingerprint.
 */
internal fun psbtFingerprint(bytes: ByteArray?): String? {
    if (bytes == null || bytes.isEmpty()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString {
        for (i in 0 until PSBT_FINGERPRINT_BYTES) {
            if (i == PSBT_FINGERPRINT_BYTES / 2) append(' ')
            // and 0xFF: a Byte formats as a signed int otherwise,
            // so a high bit prints eight hex chars, not two.
            append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
        }
    }
}

/** #711: SHA-256 bytes shown - two groups of three. */
private const val PSBT_FINGERPRINT_BYTES = 6
