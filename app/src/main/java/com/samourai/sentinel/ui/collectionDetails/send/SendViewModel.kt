package com.samourai.sentinel.ui.collectionDetails.send

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.core.isSyncInFlight
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.wallet.psbt.PSBT
import org.bitcoinj.core.NetworkParameters
import org.bouncycastle.util.encoders.Hex
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.math.BigInteger
import java.text.NumberFormat
import java.util.Locale
import kotlin.collections.set

class SendViewModel : ViewModel() {

    private val utxos: ArrayList<Utxo> = arrayListOf()
    private val selectedUtxos: ArrayList<Utxo> = arrayListOf()
    private var address: String = ""
    /** #612: whole sats, never a Double. */
    private var amountSats: Long = 0L
    private var enteredAmountSats: Long = 0L
    /** #763: remembered pre-Max amount in single-payment mode. */
    private var preMaxAmountSats: Long? = null
    /** #763: true once PSBT was exported, shared, copied or shown as QR. */
    private var psbtExportedOrShared: Boolean = false
    private val _draftRestoreChanges = MutableLiveData<List<DraftRestoreChange>>(emptyList())
    internal val draftRestoreChanges: LiveData<List<DraftRestoreChange>> = _draftRestoreChanges
    private var pendingDraftPinnedOutpoints: Set<String>? = null
    private var pendingDraftFoldedFeeSats: Long? = null
    private var pendingSingleOwnOldAddress: String? = null
    /** Original address of a swap saved with the draft being restored, if any. */
    private var pendingSingleSwapOrigin: String? = null
    private var pendingSingleFromBip21: Boolean = false
    private val pendingBatchOwnOldAddresses = HashMap<Long, Pair<String, String>>()

    /**
     * #612: set by tapping the available total, cleared by any edit of the
     * amount and by an account change. While set, compose spends every
     * spendable coin it is given to one output and ignores [amountSats].
     */
    private var spendAll = false

    /**
     * #612: what a spend-all actually sends (the coins' total minus the
     * miner fee), so the BTC field can show it. Null when the last compose
     * was not a spend-all or did not succeed.
     */
    private val _spendAllSentSats = MutableLiveData<Long?>(null)
    val spendAllSentSats: LiveData<Long?> = _spendAllSentSats
    var job: Job? = null
    private var selectedFee = 0L

    /**
     * #635: the send screen's destination. External is the typed or
     * pasted string (the only kind before #635); Own is one of our own
     * collections with a guaranteed-fresh receive address, verified by
     * re-derivation before any compose.
     */
    @Volatile
    private var destination: Destination = Destination.External("")
    private var ownDestinationJob: Job? = null
    /** #730: the recompose tap in flight, if any. */
    private var recomposeJob: Job? = null
    private var destinationGeneration = 0

    /**
     * #729: this form's claim on the own address in To, read live, so
     * the walks of other open Send screens move past it.
     */
    private val ownAddressClaim = OwnAddressReservations.register {
        (destination as? Destination.Own)?.freshAddress
    }

    /**
     * #77: set while the custom fee field holds no usable rate. Composing
     * must stop then: the last good rate is still in FeeUtil, and building
     * a PSBT with it would not be the fee the user is looking at.
     */
    private var feeInvalid = false
    private var transactionComposer = TransactionComposer()
    private val utxoDao: UtxoDao by inject(UtxoDao::class.java)
    private val txDao: TxDao by inject(TxDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    /**
     * #730: the process-lived inbound refresh coordinator, the same
     * singleton the websocket wiring and ReceiveViewModel consume.
     */
    private val inbound: InboundCollectionRefreshCoordinator by inject(
        InboundCollectionRefreshCoordinator::class.java,
    )
    /**
     * #643 / #741: the miner fee readout follows the wallet's display
     * selection. Street mode does not mask it.
     */
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    /**
     * #644/#729: the label typed beside To at the last compose tap,
     * not yet tied to a review. [makeTx] takes it (clearing it) and,
     * when the review opens, arms it in [PendingDestinationLabel];
     * nothing reaches the label store until a broadcast pays that
     * address.
     */
    private var destinationLabelDraft: PendingDestinationLabel.Entry? = null

    /**
     * #729: the own-collection warm-up scan for the current
     * destination, and the address it is for (main thread only).
     */
    private var ownOutputWarmJob: Job? = null
    private var ownOutputWarmAddress: String? = null

    /**
     * #729 item 3: the used-own-address card for the typed, pasted or
     * scanned destination: the verdict, and the fresh Deposit address
     * a swap would use (previewed by the same walk the swap runs, so
     * the user checks both addresses before tapping). Null when the
     * destination is not a used own address, after a swap or a pick,
     * and once the user keeps the address. Advisory only.
     */
    internal class ReuseCard(
        val verdict: ReusedOwnAddress,
        val freshAddress: String?,
        val freshIndex: Int?,
        /** #722: addresses a swap must also skip (other outputs of a batch). */
        val exclude: Set<String> = emptySet(),
    )

    private val _reusedAddress = MutableLiveData<ReuseCard?>(null)
    internal val reusedAddress: LiveData<ReuseCard?> = _reusedAddress

    private val _destinationSwapStatus = MutableLiveData<DestinationSwapStatus>(DestinationSwapStatus.Unchanged)
    internal val destinationSwapStatus: LiveData<DestinationSwapStatus> = _destinationSwapStatus

    private var singleFromBip21Request: Boolean = false

    /**
     * #729: the own destination (picked or swapped) that Sentinel could
     * not confirm unused when its walk ran. [note] is what the screen
     * says and refreshes while a sync runs; the rest lets the walk be
     * repeated once the keys have synced, so the note clears only when
     * the same address comes out again.
     */
    private class OwnWalkRecord(
        val generation: Int,
        val collectionId: String,
        val pub: PubKeyModel,
        val address: String,
        val start: Int,
        val historyKeys: List<Pair<String, String>>,
        val exclude: Set<String>,
        val pubKeys: List<String>,
    )

    private var ownWalkRecord: OwnWalkRecord? = null
    private val _destinationFreshness = MutableLiveData<FreshnessNote?>(null)
    internal val destinationFreshness: LiveData<FreshnessNote?> = _destinationFreshness

    /**
     * #873: the collection label of the picked own destination that an
     * inbound payment used before a PSBT was composed, after To moved
     * to the next verified fresh address on its own. The screen says
     * so under To. Null when no such swap happened, and cleared when
     * the destination changes again or a review opens.
     */
    private val _autoSwapAdvisory = MutableLiveData<String?>(null)
    internal val autoSwapAdvisory: LiveData<String?> = _autoSwapAdvisory
    private var lastFreshnessInFlight = false

    private var receivers: HashMap<String, BigInteger> = hashMapOf()

    private val _psbt = MutableLiveData("")
    val psbtLive: LiveData<String> = _psbt

    /**
     * #635: the pre-QR transaction diagram for the reviewed snapshot.
     * Null when there is no review, or the snapshot did not parse
     * into one.
     */
    private val _txDiagram = MutableLiveData<TxDiagram?>(null)
    internal val txDiagram: LiveData<TxDiagram?> = _txDiagram

    /**
     * #635: bumped on every diagram build and every clear, so a build
     * for a superseded snapshot never paints over a newer one - the
     * same generation discipline as [spendGeneration].
     */
    private var diagramGeneration = 0

    /**
     * #635: the fresh-destination verdict for the screen to say out
     * loud - confirmed or refused. Null once consumed.
     */
    private val _destinationNotice = MutableLiveData<Int?>(null)
    val destinationNotice: LiveData<Int?> = _destinationNotice

    /**
     * #646 leg 4: the index the confirmed walk landed on - the notice's
     * number. Null with any other verdict, so the screen only names it
     * on a confirmed one.
     */
    private var destinationWalkedIndex: Int? = null

    /** #646 leg 4: the index the last confirmed walk landed on, or null. */
    fun destinationWalkIndex(): Int? = destinationWalkedIndex

    /**
     * #566: the PSBT the user reviewed, captured once at [makeTx].
     * QR, text, and both file exports read this. None of them re-read
     * the composer, which [prepareSpend] rebuilds on resume and on
     * every coin-set update.
     */
    private var reviewedPsbt: ReviewedPsbt? = null

    /**
     * #566: why [makeTx] refused to open the review. Consumed by the
     * screen so the message is shown once.
     */
    private var snapshotError: PsbtSnapshotError? = null

    /**
     * #566: a reviewed input was spent or frozen. The value is the
     * string the screen shows as it closes the review. Null when the
     * review still holds.
     */
    private val _freshReview = MutableLiveData<Int?>(null)
    val freshReview: LiveData<Int?> = _freshReview

    /**
     * #730: the reviewed offer's state under inbound refreshes of
     * its own collection - warning only, never a block: whatever
     * this says, the reviewed transaction stays exactly what the
     * user reviewed. Null when there is no reviewed automatic
     * offer to have an opinion about.
     */
    private val _offerReview = MutableLiveData<OfferReviewState?>(null)
    internal val offerReview: LiveData<OfferReviewState?> = _offerReview

    /**
     * #730: the last coordinator sequence the review reacted to.
     * Equal phases are not a skip: a second SYNCED completion still
     * has to re-read the offer.
     */
    private var lastOfferSequence: Long? = null

    /**
     * #844: the last coordinator sequence the open form reacted to,
     * per collection. A terminal SYNCED with a new sequence is the
     * evidence-changing moment for the picked own destination or the
     * reuse card; equal phases are not a skip (see [lastOfferSequence]).
     */
    private val lastFormSequences = HashMap<String, Long>()

    private val _minerFee = MutableLiveData("")
    val minerFee: LiveData<String> = _minerFee

    private val _validSpend = MutableLiveData(false)
    val validSpend: LiveData<Boolean> = _validSpend

    /**
     * #669/#685: true while selection validation runs, or while the
     * Compose-tap work does - makeTx, the diagram build, the QR
     * frames (#685, #706). Opened where the compose window opens
     * and at the tap; closed on every verdict - a refusal through
     * [block], a landed verdict on the publish, a dead job in the
     * outer catch, the review opening, the tap refusing or Back
     * cancelling it (#685, #706). Back out of the screen cancels
     * the job outright, so the flag lives and dies with the screen.
     */
    private val _composing = MutableLiveData(false)
    val composing: LiveData<Boolean> = _composing

    /**
     * #294: why composing is not possible, so the screen can say so.
     *
     * validSpend on its own only greys the button out. Every reason was
     * computed here and then discarded, leaving the user to guess whether the
     * address was wrong, on the wrong network, or simply more than they hold.
     * Published separately so existing observers of validSpend are unaffected.
     */
    enum class SpendBlocker {
        NONE,
        NO_ADDRESS,
        INVALID_ADDRESS,
        WRONG_NETWORK,
        NO_AMOUNT,
        NO_FUNDS,
        INSUFFICIENT_FUNDS,
        CANNOT_COMPOSE,
        /**
         * The destination is this wallet's change address. The composer
         * refused the spend so the payment would not be overwritten;
         * the screen names that instead of the generic compose error.
         */
        CHANGE_IS_DESTINATION,
        /**
         * #702: no Dojo is paired, so there is no honest input set to
         * compose from - the table only mirrors the last sync against
         * the previous pairing. Composing would throw ApiNotConfigured
         * out of getAPIUrl, which the compose wall flattened into the
         * vague cannot-compose refusal; this names the Dojo. Trying again
         * cannot succeed until a Dojo is paired (#612), so no Retry.
         */
        NO_DOJO,
        /** #190: the pinned coins do not cover the amount plus the fee. */
        SELECTION_INSUFFICIENT,
        /** #190: a pinned coin has been marked do-not-spend since it was pinned. */
        SELECTION_BLOCKED,
        /** #190: a pinned coin is no longer unspent (spent, or gone after a sync). */
        SELECTION_MISSING,
        /**
         * #77: the custom fee field holds no usable rate (empty, not a
         * number, or out of range). The field says which.
         */
        INVALID_FEE,
        /**
         * #635: an own-collection destination whose fresh address has
         * not been re-derived and matched (walk exhausted, derivation
         * mismatch, or a walk still in flight).
         */
        DESTINATION_UNVERIFIED,
        /**
         * #612: the Dojo answered, but an input's previous transaction did
         * not verify. The screen offers Retry.
         */
        PREV_TX_UNVERIFIED,
        /**
         * #612: the Dojo could not be reached, or would not serve the
         * previous transactions (a login the refresh could not renew, a
         * server error). The screen offers Retry.
         */
        DOJO_UNREACHABLE,
        /**
         * #612: a compose is running. Set when the job starts, so a stale
         * reason from the last compose is cleared and the screen can say
         * it is still working (the prev-tx fetches take a few seconds per
         * coin over Tor).
         */
        COMPOSING,
        /** #722: one or more batch rows still need a valid address or amount. */
        BATCH_INCOMPLETE,
        /** #722: 10 payments require one Max payment (no change) to stay within the 10-output cap. */
        BATCH_TEN_NEEDS_MAX,
        /** #722: two batch rows pay the same destination script. */
        BATCH_DUPLICATE_DESTINATION,
        /** #722: Postmix batch refuses legacy (1...) and nested SegWit (3...) payees. */
        BATCH_POSTMIX_UNSUPPORTED,
        /** #722: miner fee exceeds the 1,000 sat/vB hard ceiling. */
        FEE_LIMIT_EXCEEDED,
        /** #722: change is below 546 sats dust; user may fold into fee or add a coin. */
        CHANGE_IS_DUST;

        /** #612: a failure that trying again can fix, so the screen offers Retry. */
        val canRetry: Boolean get() = this == PREV_TX_UNVERIFIED || this == DOJO_UNREACHABLE
    }

    /** #566: [makeTx] did not take a snapshot. */
    enum class PsbtSnapshotError {
        /** A compose is still running, or the previous one is no longer valid. */
        REBUILD_IN_FLIGHT,
        /** The composer held no bytes, or they do not parse as a PSBT. */
        UNUSABLE,
    }

    private val _spendBlocker = MutableLiveData(SpendBlocker.NO_ADDRESS)
    val spendBlocker: LiveData<SpendBlocker> = _spendBlocker

    // #722: batched Send compose screen state, validation, balance check, and opt-in small-change fold.
    private val _batchState = MutableLiveData(BatchSendState())
    internal val batchState: LiveData<BatchSendState> = _batchState

    private val _batchValidation = MutableLiveData<BatchValidationSummary?>(null)
    internal val batchValidation: LiveData<BatchValidationSummary?> = _batchValidation

    private val _balanceCheck = MutableLiveData<BatchBalanceCheck?>(null)
    internal val balanceCheck: LiveData<BatchBalanceCheck?> = _balanceCheck

    private val _smallChangeOffer = MutableLiveData<SmallChangeOffer?>(null)
    internal val smallChangeOffer: LiveData<SmallChangeOffer?> = _smallChangeOffer

    private val _batchMaxComputedSats = MutableLiveData<Long?>(null)
    val batchMaxComputedSats: LiveData<Long?> = _batchMaxComputedSats

    private val _batchStaleAdvisory = MutableLiveData<BatchStaleAdvisory?>(null)
    internal val batchStaleAdvisory: LiveData<BatchStaleAdvisory?> = _batchStaleAdvisory

    /**
     * #722: explicit user acceptance of folding small change into the miner fee.
     * Stores the exact total folded fee (selected inputs minus payments) accepted
     * for the current transaction. Reset to null on every edit to inputs, amounts,
     * payments or fee rate.
     */
    private var acceptedFoldedFeeSats: Long? = null
    private var currentSourcePubKey: PubKeyModel? = null
    private var currentSourceCollectionId: String? = null

    /**
     * #722: immutable capture of the batch compose inputs, kept self-contained so
     * it can move cleanly into #884's SnapshotRequest when #884 lands.
     */
    internal data class BatchComposeRequest(
        val payments: List<TransactionComposer.Payment>,
        val paymentLabels: List<String>,
        val explicitInputs: List<Utxo>?,
        val selectedFee: Long,
        val acceptedFoldedFeeSats: Long?,
    )

    internal data class BatchStaleRow(
        val rowId: Long,
        val ordinal: Int,
        val collectionId: String,
        val collectionName: String,
        val pubKey: String,
        val usedAddress: String,
        val usedIndex: Int?,
    )

    internal data class BatchStaleAdvisory(
        val affectedRows: List<BatchStaleRow>,
    )

    private var batchLastRequest: BatchComposeRequest? = null
    private val batchRowCheckJobs = HashMap<Long, Job>()

    private val batchAddressClaim: OwnAddressReservations.MultiHolder =
        OwnAddressReservations.registerMany {
            _batchState.value?.heldOwnAddresses().orEmpty()
        }

    fun isBatchMode(): Boolean = _batchState.value?.isBatchMode == true

    /**
     * #612: the Total available amount figure, taken from the same coin
     * list compose spends: this account's UTXO rows, without coins of an
     * XPUB whose last sync failed and without do-not-spend coins.
     *
     * It used to be published only while an XPUB was hidden, and the
     * screen otherwise showed the synced PubKeyModel balances minus the
     * stored do-not-spend amounts. A sync writes those balances key by
     * key before it saves the UTXO rows, and a mark on a coin that has
     * since been spent kept subtracting its stored amount, so the figure
     * and the coins disagreed. A do-not-spend mark only counts here while
     * its coin is still in the pool.
     *
     * Null until this account's coins have loaded.
     */
    private val _selectableSpendable = MutableLiveData<Long?>(null)
    val selectableSpendable: LiveData<Long?> = _selectableSpendable

    private val _unsyncedXpubNote = MutableLiveData<String?>(null)
    val unsyncedXpubNote: LiveData<String?> = _unsyncedXpubNote

    /**
     * #702/#704: the neutral advisory, shown only while a sync round
     * has a pool-derived verdict held. A string resource id; null once
     * an honest verdict lands. Same shape as freshReview.
     */
    private val _roundNotice = MutableLiveData<Int?>(null)
    val roundNotice: LiveData<Int?> = _roundNotice

    private var lastRawUtxos: List<Utxo> = emptyList()

    /**
     * #679/#704: a verdict is being held because the pool was read
     * mid-round - a Missing selection, a quieted pool verdict, or a
     * held success. Cleared at the top of every prepareSpend. The bus
     * observer re-renders when the round ends - a failed round
     * rewrites nothing, so the dao may never re-emit.
     */
    private var verdictHeld = false

    /**
     * #679: the sync round ended - a held verdict re-renders against the
     * last committed pool, whatever it now says. The terminal states and
     * Idle alike: only a live round holds a verdict back. observeForever
     * off the main thread is safe - every bus post is a postValue.
     * Removed in onCleared.
     */
    private val syncStateObserver = Observer<SyncState> { state ->
        if (!isSyncInFlight(state) && verdictHeld) {
            verdictHeld = false
            prepareSpend()
        }
        // #729: a round starting or ending changes what Send can confirm
        // about an own address, so the notes re-read the live state.
        val inFlight = isSyncInFlight(state)
        if (inFlight != lastFreshnessInFlight) {
            val ended = lastFreshnessInFlight && !inFlight
            lastFreshnessInFlight = inFlight
            refreshFreshnessNotes()
            // #873: a full sync round that ends re-checks the reviewed
            // offer too, the way a push or view refresh does. Warning
            // only: the reviewed PSBT is never touched.
            if (ended) {
                recheckReviewedOfferAfterRound()
                recheckBatchAfterSync()
            }
        }
    }

    /** #612: the XPUBs hidden by the last [applySelectableUtxos]. */
    private var lastHiddenPubs: Set<String> = emptySet()

    private fun block(reason: SpendBlocker): Boolean {
        // #702: no alarm while the roll call is still running - a
        // cannot-compose judged a UTXO pool the round is rewriting.
        // The neutral note says so instead; the round's own table
        // writes re-run prepareSpend and land the honest verdict.
        if (shouldBeQuiet(reason, SyncRoundSignal.isRoundInFlight)) {
            // #704: arm the hold - a failed round rewrites nothing, so
            // the dao may never re-emit; without the arm this advisory
            // would hang past the round's end.
            verdictHeld = true
            _validSpend.postValue(false)
            _minerFee.postValue("")
            _roundNotice.postValue(R.string.send_syncing_input_note)
            return false
        }
        _roundNotice.postValue(null)
        _spendBlocker.postValue(reason)
        _validSpend.postValue(false)
        // #294: a figure computed from input we have just rejected is worse
        // than none - the fee kept reading 0.00000850 BTC next to a disabled
        // button on an amount the wallet could not cover.
        if (reason != SpendBlocker.NONE) {
            _minerFee.postValue("")
        }
        // #669: a refusal is a verdict - the compose window is over.
        // COMPOSING is the opposite: it opens the window (#612).
        if (reason != SpendBlocker.COMPOSING) _composing.postValue(false)
        return false
    }

    /**
     * #190: the outpoints ("txid:vout") the user pinned in the coin picker.
     * Empty means automatic selection, which stays the default. Cleared when
     * the account being spent from changes, since a pin is only meaningful
     * against that account's coins.
     */
    private val _pinnedOutpoints = MutableLiveData<Set<String>>(emptySet())
    val pinnedOutpoints: LiveData<Set<String>> = _pinnedOutpoints

    /** #190: the utxoDao LiveData currently observed, so a switch can detach it. */
    private var utxoSource: LiveData<List<Utxo>>? = null

    /** #190: the candidate pool the picker lists - the current account's coins. */
    private val _utxoPool = MutableLiveData<List<Utxo>>(emptyList())
    val utxoPool: LiveData<List<Utxo>> = _utxoPool

    /**
     * #190: total of the pinned coins, or null while selection is automatic
     * (or the pin no longer resolves). The send screen shows it in place of
     * the account's spendable balance, and "spend all" spends it.
     */
    private val _pinnedTotal = MutableLiveData<Long?>(null)
    val pinnedTotal: LiveData<Long?> = _pinnedTotal

    /**
     * #190: pins exactly [outpoints] as the input set. Any key that does not
     * resolve to a spendable coin in the current pool is refused here, before
     * it can reach compose; the picker already disables do-not-spend rows,
     * so a refusal means the pool moved under it.
     *
     * @return false (nothing changed) if the selection was refused.
     */
    fun setPinnedSelection(outpoints: Set<String>): Boolean {
        clearSmallChangeAcceptance()
        val resolution = CoinSelection.resolve(outpoints, utxos) { UtxoMetaUtil.has(it) }
        // #679: mid-round a Missing resolution is the half-written pool, not
        // a refused pin - the rows the user ticked existed. Admit the pin;
        // prepareSpend holds the verdict until the round ends. A Blocked
        // coin (frozen since pinned) is refused as always.
        if (resolution is CoinSelection.Resolution.Blocked) {
            return false
        }
        if (resolution is CoinSelection.Resolution.Missing &&
            !isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)
        ) {
            return false
        }
        _pinnedOutpoints.value = outpoints.toSet()
        prepareSpend()
        return true
    }

    /**
     * #612: whether "Use automatic selection" has anything to do. With no
     * coins pinned, selection is already automatic and [clearPinnedSelection]
     * changes nothing, so the picker disables the button instead of showing
     * a tap that looks like it might help.
     */
    val canClearPinnedSelection: Boolean
        get() = !_pinnedOutpoints.value.isNullOrEmpty()

    /** #190: back to automatic selection. */
    fun clearPinnedSelection() {
        clearSmallChangeAcceptance()
        if (_pinnedOutpoints.value.isNullOrEmpty()) return
        _pinnedOutpoints.value = emptySet()
        prepareSpend()
    }

    /** Spendable total, excluding anything marked do-not-spend. */
    private fun spendableSats(): Long = spendableTotal(utxos) { UtxoMetaUtil.has(it) }


    init {
        // #612: the composer still announces each fee on this channel. The
        // figure is published with the compose verdict instead (see
        // prepareSpend), so a compose that a newer one replaced cannot
        // paint its fee. Draining keeps the composer from waiting here.
        viewModelScope.launch {
            for (ignored in transactionComposer.getMinerFee()) Unit
        }
        // #679: hold-and-re-render rides the bus, not the dao - a failed
        // round rewrites nothing, so this is the only end-of-round notice.
        SyncStateBus.syncState.observeForever(syncStateObserver)
        // #730: an inbound refresh of the reviewed offer's collection
        // re-reads the review's offer state. Warning only.
        viewModelScope.launch {
            inbound.states.collect { states -> onInboundStates(states) }
        }
    }

    /**
     * #702: whether a Dojo is paired. A seam so the compose tests, which
     * serve prev-txs from a fake Dojo with no pairing payload, can say so.
     */
    internal var dojoPaired: () -> Boolean = { SentinelState.isDojoEnabled() }

    // #741: the fee follows the display selection. Street mode does not
    // mask it, so the cost can be checked before signing or exporting.
    private fun formatFee(sats: Long): String =
        StreetModeDisplay.formatMinerFee(
            sats, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
        )

    fun setPublicKey(
        pubKeyModel: PubKeyModel,
        lifecycleOwner: LifecycleOwner,
        mCollection: PubKeyCollection
    ) {
        currentSourcePubKey = pubKeyModel
        currentSourceCollectionId = mCollection.id
        clearSmallChangeAcceptance()
        // #566: a review belongs to the account it was composed against.
        clearReviewedPsbt()
        // #635: a destination belongs to the account it was selected
        // against - an in-flight walk for another collection is dead.
        ownDestinationJob?.cancel()
        destinationGeneration++
        clearOwnFreshness()
        _reusedAddress.value = null
        // A card still being worked out belongs to the account left behind.
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        destination = Destination.External("")
        // #190: a pin belongs to the account it was made against.
        _pinnedOutpoints.value = emptySet()
        // #612: "spend all" was a tap on the other account's total. The
        // figure in the field stays as a typed amount.
        dropSpendAll()
        _pinnedTotal.value = null
        // #612: the figure belongs to the account whose coins it sums.
        _selectableSpendable.value = null
        lastRawUtxos = emptyList()
        lastHiddenPubs = emptySet()
        // #190: each account switch used to add another observer and leave
        // the previous account's attached, so its next emission replaced the
        // pool with the wrong account's coins - which the picker now lists.
        utxoSource?.removeObserver(utxoObserver)
        val source: LiveData<List<Utxo>>
        if (mCollection.isImportFromWallet && pubKeyModel.label.equals("Deposit")) {
            transactionComposer.setPubKey(listOf(
                getPubKeyModelByLabel("Deposit BIP84", mCollection),
                getPubKeyModelByLabel("Deposit BIP49", mCollection),
                getPubKeyModelByLabel("Deposit BIP44", mCollection)
            ))
            source = utxoDao.getUTXObyPubKeys(listOf(
                getPubKeyModelByLabel("Deposit BIP84", mCollection).pubKey,
                getPubKeyModelByLabel("Deposit BIP49", mCollection).pubKey,
                getPubKeyModelByLabel("Deposit BIP44", mCollection).pubKey
            ))
        } else {
            transactionComposer.setPubKey(listOf(pubKeyModel))
            source = utxoDao.getUtxoWithPubKey(pubKeyModel.pubKey)
        }
        utxoSource = source
        source.observe(lifecycleOwner, utxoObserver)
    }

    private fun getPubKeyModelByLabel(label: String, mCollection: PubKeyCollection): PubKeyModel {
        mCollection.pubs?.forEach {
            if (it.label == label)
                return it
        }
        return mCollection.pubs[0]
    }

    /**
     * #190: bumped on every prepareSpend (main thread). A compose job only
     * publishes its verdict while it is still the latest one, so a slower
     * compose for an older input set can neither re-enable the button nor
     * overwrite a newer blocker. A cancelled job used to land in the
     * Exception wall below and flash CANNOT_COMPOSE for the same reason.
     */
    private var spendGeneration = 0

    private fun prepareSpend(): Boolean {
        if (isBatchMode()) {
            return prepareBatchSpend()
        }
        selectedUtxos.clear()
        val generation = ++spendGeneration
        // #679: every fresh verdict starts un-held; the Missing arm below
        // re-arms the flag when the round is still in flight.
        verdictHeld = false

        // #190: resolve the pin against the pool as it is now. Done before
        // the address/amount checks so the picker's total stays current
        // while the user is still typing.
        val selection = CoinSelection.resolve(
            _pinnedOutpoints.value ?: emptySet(),
            utxos
        ) { UtxoMetaUtil.has(it) }
        _pinnedTotal.postValue((selection as? CoinSelection.Resolution.Pinned)?.totalSats)

        if (address.isBlank() || address.isEmpty()) {
            return block(SpendBlocker.NO_ADDRESS)
        }
        // #294: the address was previously only judged inside compose(), which
        // reports one undifferentiated failure. Check it here so the three
        // cases the user can actually act on are told apart.
        if (!FormatsUtil.isValidBitcoinAddress(address)) {
            return block(SpendBlocker.INVALID_ADDRESS)
        }
        if (isWrongNetworkAddress(address)) {
            return block(SpendBlocker.WRONG_NETWORK)
        }

        amountSats = enteredAmountSats
        val spendAll = this.spendAll

        if (!spendAll && amountSats <= 0L) {
            return block(SpendBlocker.NO_AMOUNT)
        }

        // #702: no Dojo paired, no honest input set - the table only
        // mirrors the last sync against the previous pairing, and compose
        // would throw ApiNotConfigured out of getAPIUrl anyway. Before
        // NO_FUNDS: an unpaired wallet's empty-looking pool is stale by
        // definition, so "no spendable coins" would be a guess.
        if (!dojoPaired()) {
            return block(SpendBlocker.NO_DOJO)
        }

        if (utxos.isEmpty()) {
            return block(SpendBlocker.NO_FUNDS)
        }
        if (spendAll && spendableSats() <= 0L) {
            return block(SpendBlocker.NO_FUNDS)
        }
        // Checked before composing so "more than you hold" is distinguishable
        // from a compose that failed for any other reason. The fee is not
        // known yet, so this does not catch an amount that only fails once the
        // fee is added; compose() still reports that as CANNOT_COMPOSE.
        if (!spendAll && amountSats > spendableSats()) {
            return block(SpendBlocker.INSUFFICIENT_FUNDS)
        }
        if (feeInvalid) {
            return block(SpendBlocker.INVALID_FEE)
        }
        // #635: an own-collection destination composes only once its
        // fresh address has been re-derived and matched byte for byte.
        // Anything less refuses here, loudly - never a silent fallback
        // to the raw string.
        val ownDestination = destination as? Destination.Own
        if (ownDestination != null && !ownDestination.verified) {
            return block(SpendBlocker.DESTINATION_UNVERIFIED)
        }
        // #190: an explicit selection that no longer holds, or cannot cover
        // the amount, is reported - never composed around. A coin frozen
        // after it was pinned is the hard do-not-spend strip; it fails the
        // selection rather than silently composing the remainder.
        val explicitInputs: List<Utxo>? = when (selection) {
            is CoinSelection.Resolution.Auto -> null
            is CoinSelection.Resolution.Blocked -> return block(SpendBlocker.SELECTION_BLOCKED)
            is CoinSelection.Resolution.Missing -> {
                // #679: a pool read mid-round is half-written - the coin may
                // only be un-refetched. Hold the verdict until the round
                // ends: the button greys out, silently - no error while a
                // round is in flight. The bus observer re-renders.
                if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
                    verdictHeld = true
                    _validSpend.postValue(false)
                    _minerFee.postValue("")
                    _composing.postValue(false)
                    return false
                }
                return block(SpendBlocker.SELECTION_MISSING)
            }
            is CoinSelection.Resolution.Pinned -> {
                if (!spendAll && amountSats > selection.totalSats) {
                    return block(SpendBlocker.SELECTION_INSUFFICIENT)
                }
                selection.utxos
            }
        }
        job?.let {
            if (it.isActive) {
                it.cancel()
            }
        }
        // #190: the PSBT held by the composer belongs to the previous input
        // set until this compose finishes; makeTx must not hand it out.
        _validSpend.value = false
        // #612: say it is working, clear the last reason, and hide the fee
        // until this compose has one. #669: the compose window is open - the
        // bar above the button says so (block leaves it up for COMPOSING).
        _composing.value = true
        block(SpendBlocker.COMPOSING)
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                receivers = HashMap()
                receivers[address] = BigInteger.valueOf(amountSats)
                try {
                    val isValid = transactionComposer.compose(
                        inputAddress = address,
                        inputAmountSats = amountSats,
                        inputFee = selectedFee,
                        inputUtxos = ArrayList<Utxo>(
                            utxosSelectableForSend(explicitInputs ?: utxos)
                                .filter { utxo -> !UtxoMetaUtil.has(utxo) }
                        ),
                        explicitSelection = explicitInputs != null,
                        spendAll = spendAll,
                        acceptedFoldedFeeSats = acceptedFoldedFeeSats,
                    )
                    val sent = transactionComposer.getComposedAmountSats()
                    val fee = transactionComposer.getComposedFeeSats()
                    withContext(Dispatchers.Main) {
                        if (generation != spendGeneration) return@withContext
                        // #669: the verdict landed - close the window.
                        _composing.postValue(false)
                        // #704: the success post is a pool-derived
                        // verdict too, so it is held with the refusals
                        // while a round runs - or the ready flash
                        // flickers against every half-written snapshot
                        // the round re-emits. The bus observer re-renders
                        // when the round ends.
                        if (SyncRoundSignal.isRoundInFlight) {
                            verdictHeld = true
                            _validSpend.postValue(false)
                            _minerFee.postValue("")
                            _roundNotice.postValue(R.string.send_syncing_input_note)
                            return@withContext
                        }
                        _roundNotice.postValue(null)
                        _spendAllSentSats.value = if (isValid && spendAll) sent else null
                        // #612: the field now shows what the spend-all sends,
                        // so that is the amount if spend-all is dropped.
                        if (isValid && spendAll && sent != null) enteredAmountSats = sent
                        _minerFee.postValue(if (isValid && fee != null) formatFee(fee) else "")
                        _validSpend.postValue(isValid)
                        if (isValid) {
                            _spendBlocker.postValue(SpendBlocker.NONE)
                            publishBalanceAndSmallChange(hasMax = spendAll)
                        } else {
                            _spendBlocker.postValue(SpendBlocker.CANNOT_COMPOSE)
                            _balanceCheck.postValue(null)
                            _smallChangeOffer.postValue(null)
                        }
                    }
                } catch (e: TransactionComposer.FeeLimitException) {
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.FEE_LIMIT_EXCEEDED)
                    }
                } catch (e: TransactionComposer.ChangeIsDestinationException) {
                    Timber.i(e.message)
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.CHANGE_IS_DESTINATION)
                    }
                } catch (e: TransactionComposer.InsufficientSelectionException) {
                    // #190: the pinned coins cover the amount but not the fee.
                    Timber.i(e.message)
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.SELECTION_INSUFFICIENT)
                    }
                } catch (e: TransactionComposer.PrevTxException) {
                    // #612: was the generic CANNOT_COMPOSE. Say which, and
                    // let the user retry instead of waiting for a sync to
                    // happen to recompose.
                    Timber.i("Compose stopped: previous transaction not verified")
                    val reason = if (e.dojoUnreachable) {
                        SpendBlocker.DOJO_UNREACHABLE
                    } else {
                        SpendBlocker.PREV_TX_UNVERIFIED
                    }
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(reason)
                    }
                } catch (e: com.samourai.sentinel.api.ApiService.ApiNotConfigured) {
                    // #125: compose() reaches getTxHex (:351/:375) -> buildClient ->
                    // getAPIUrl, throwing this on an unpaired install. Throwable, so the
                    // Exception wall below is blind and viewModelScope has no CEH: the
                    // throw would have escaped the compose job from the send screen. Same
                    // degrade as :132-136. FQN deliberate: this file has no ApiService
                    // import; simple-name cleanup may follow.
                    // #612: no Dojo is paired, so Retry cannot succeed.
                    Timber.e(e, "Compose aborted: no API endpoint configured")
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.NO_DOJO)
                    }
                } catch (e: CancellationException) {
                    // A cancelled compose is superseded, not failed: no
                    // blocker, no log. The newer compose owns the verdict.
                    throw e
                } catch (e: Exception) {
                    val dust = transactionComposer.getLastDustChangeCandidate()
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) {
                            if (dust != null) {
                                publishDustSmallChangeOffer(dust)
                                block(SpendBlocker.CHANGE_IS_DUST)
                            } else {
                                block(SpendBlocker.CANNOT_COMPOSE)
                            }
                        }
                    }
                    Timber.e(e, "Compose failed")
                }
            } catch (ex: TransactionComposer.ComposeException) {
                // viewModelScope has no handler. Logging leaves the job
                // failed-closed: _validSpend is already false.
                Timber.e(ex, "unable to compose")
                // #669: no verdict lands from a dead job - close the
                // window so the note cannot hang.
                _composing.postValue(false)
            }
        }
        job?.invokeOnCompletion {
            if (it != null) {
                Timber.e("send-job %s", it.javaClass.simpleName)
                viewModelScope.launch(Dispatchers.Main) {
//                    Toast.makeText(requireContext(), it.message, Toast.LENGTH_SHORT).show()
                }
            }
        }

        return true
    }

    /**
     * #294: a bech32 address for the other network.
     *
     * isValidBitcoinAddress() decodes bech32 without comparing the human
     * readable part to the active network, so a mainnet bc1 address passes it
     * on testnet and then fails inside compose() with no explanation. Base58
     * addresses are already rejected by that function, since it builds an
     * Address against the active NetworkParameters.
     */
    internal fun isWrongNetworkAddress(address: String): Boolean {
        val hrp = address.lowercase().take(2)
        if (hrp != "bc" && hrp != "tb") return false
        return if (SentinelState.isTestNet()) hrp == "bc" else hrp == "tb"
    }

    /**
     * #612: the amount in whole sats. The screen parses the BTC text
     * with [SatsAmount.parseBtc]; nothing here goes through a Double.
     */
    fun setAmountSats(sats: Long) {
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        enteredAmountSats = sats
        preMaxAmountSats = sats.takeIf { it > 0L }
        spendAll = false
        _spendAllSentSats.value = null
        prepareSpend()
    }

    /**
     * #612: Retry on a Dojo or prev-tx failure. Composes the same inputs
     * again; prev txs that already verified are not fetched again.
     */
    fun retryCompose() {
        prepareSpend()
    }

    /**
     * #612: the available total was tapped. Compose spends every spendable
     * coin (do-not-spend excluded, the pinned set while coins are pinned)
     * to one output, whatever [displayedSats] says. [displayedSats], then
     * the net amount once a compose succeeds, is the typed amount if
     * spend-all is later dropped by an account change.
     */
    fun setSpendAll(displayedSats: Long) {
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        if (!spendAll) {
            preMaxAmountSats = enteredAmountSats.takeIf { it > 0L }
        }
        enteredAmountSats = displayedSats
        spendAll = true
        _spendAllSentSats.value = null
        prepareSpend()
    }

    internal fun preMaxAmountSats(): Long? = preMaxAmountSats
    internal fun enteredAmountSats(): Long = enteredAmountSats
    internal fun markPsbtExportedOrShared() { psbtExportedOrShared = true }
    internal fun dismissDraftRestoreSummary() { _draftRestoreChanges.value = emptyList() }

    internal fun isSpendAll(): Boolean = spendAll

    /**
     * #612: the account changed under a spend-all. What the field shows
     * (the last spend-all's net amount, or the tapped figure if none
     * composed) becomes a typed amount.
     */
    @VisibleForTesting
    internal fun dropSpendAll() {
        spendAll = false
        _spendAllSentSats.value = null
    }

    private val utxoObserver: Observer<List<Utxo>> = Observer { raw ->
        applySelectableUtxos(raw)
    }

    /** Re-apply the hide after a sync that did not rewrite the UTXO rows. */
    fun refreshUnsyncedPubs() {
        if (lastRawUtxos.isEmpty()) return
        applySelectableUtxos(lastRawUtxos)
    }

    /**
     * #612: the collection was updated (a sync pushes it once per key).
     * The coins themselves arrive through the UTXO table observer; what
     * can change here without a row write is which XPUBs are hidden for a
     * failed sync. Re-apply only then, so a sync does not recompose once
     * per key for nothing.
     */
    fun onCollectionUpdated() {
        if (lastRawUtxos.isEmpty()) return
        if (hiddenPubs(lastRawUtxos) != lastHiddenPubs) {
            applySelectableUtxos(lastRawUtxos)
        }
    }

    /**
     * #612: a do-not-spend mark changed. Marks do not rewrite the UTXO
     * rows, so the figure and the pool are re-derived from the last rows,
     * and a reviewed input that is now frozen still closes the review.
     */
    fun onDoNotSpendChanged() {
        if (lastRawUtxos.isEmpty()) {
            recheckReviewedInputs()
            return
        }
        applySelectableUtxos(lastRawUtxos)
    }

    private fun hiddenPubs(raw: List<Utxo>): Set<String> =
        raw.map { it.pubKey }.filter { PubSyncHealth.isHidden(it) }.toSet()

    @VisibleForTesting
    internal fun applySelectableUtxos(raw: List<Utxo>) {
        lastRawUtxos = raw
        lastHiddenPubs = hiddenPubs(raw)
        val hidden = hiddenXpubCount(raw)
        _unsyncedXpubNote.value = unsyncedXpubNote(hidden)
        val visible = utxosSelectableForSend(raw)
        _selectableSpendable.value = spendableTotal(visible) { UtxoMetaUtil.has(it) }
        utxos.clear()
        utxos.addAll(visible)
        _utxoPool.value = visible
        revalidatePendingDraftCoins()
        // #566: resume and every coin-set write come through here.
        // Close the review only when a reviewed input itself is gone
        // or frozen. A rebuild of the composer is not that.
        noteReviewedInputs(raw) { UtxoMetaUtil.has(it) }
        if (utxos.isEmpty()) {
            block(SpendBlocker.NO_FUNDS)
        } else {
            prepareSpend()
        }
    }

    fun setDestinationAddress(enteredAddress: String, fromBip21: Boolean = false) {
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val previousSwap = _destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped
        this.address = enteredAddress
        this.singleFromBip21Request = fromBip21
        ownDestinationJob?.cancel()
        destinationGeneration++
        clearOwnFreshness()
        destination = Destination.External(enteredAddress)
        warmOwnOutputScan(enteredAddress, previousSwap = previousSwap, fromBip21 = fromBip21)
        prepareSpend()
    }

    /**
     * #644: the label typed beside To, noted at the Compose tap. A
     * blank label notes nothing: a compose is never a delete.
     *
     * #729 (#644 follow-up): nothing is written here. The label is held
     * as a draft, [makeTx] arms it for the review it opens, and it is
     * written only when a transaction paying that address is broadcast
     * (see [PendingDestinationLabel]). An abandoned compose - back out,
     * cancel the review, dismiss the sheet, edit the form, process
     * death - therefore changes nothing in the label store, for a typed
     * external destination and a verified own-collection pick alike.
     *
     * An own pick is written, at that point, through
     * [LabelRepository.setOwnComposeAddrLabel], which the fresh-address
     * walk does not count. #644's guard protected exactly that: a label
     * on the fresh walk address would make the next walk skip it as
     * handed out, so the label must not move the receive index. An
     * unverified own destination (refused, or still walking) notes
     * nothing.
     */
    fun setDestinationLabel(label: String) {
        destinationLabelDraft = null
        if (label.isBlank()) return
        val trimmed = label.trim()
        val params = SentinelState.getNetworkParam() ?: return
        destinationLabelDraft = when (val d = destination) {
            is Destination.External -> {
                if (d.address.isBlank()) return
                draftFor(d.address, trimmed, ownCompose = false, params = params)
            }
            is Destination.Own -> {
                if (!d.verified || d.freshAddress.isBlank()) return
                draftFor(d.freshAddress, trimmed, ownCompose = true, params = params)
            }
        }
    }

    /** The draft for [address], or null when its script cannot be derived. */
    private fun draftFor(
        address: String,
        label: String,
        ownCompose: Boolean,
        params: NetworkParameters,
    ): PendingDestinationLabel.Entry? {
        val script = try {
            scriptForAddress(address, params)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "destination label skipped: no script for the address")
            return null
        }
        return PendingDestinationLabel.Entry(address, script, label, ownCompose)
    }

    fun setFee(fee: Float) {
        Timber.i("setFee: $fee")
        val decFormat = NumberFormat.getInstance(Locale.US)
        decFormat.maximumFractionDigits = 3
        decFormat.minimumFractionDigits = 0
        var customValue = 0.0
        customValue = try {
            fee.toDouble()
        } catch (e: java.lang.Exception) {
            return
        }
        val suggestedFee = SuggestedFee()
        suggestedFee.isStressed = false
        suggestedFee.isOK = true
        suggestedFee.defaultPerKB = BigInteger.valueOf((customValue).toLong())
        FeeUtil.getInstance().suggestedFee = suggestedFee
        selectedFee = fee.toLong()
        feeInvalid = false
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        prepareSpend()
    }

    /**
     * #77: the custom fee field holds no usable rate; block composing until
     * [setFee] is called with one.
     */
    fun setFeeInvalid() {
        if (feeInvalid) return
        invalidateReviewedSnapshot()
        feeInvalid = true
        prepareSpend()
    }

    /**
     * #685: open the Compose-tap window - the pair above the button
     * stays up from the tap through makeTx, the diagram build, and
     * the QR frames, so a many-input compose reads as work in
     * progress, not a hung button. Main thread, like every door
     * that flips [_composing]: setValue, not postValue.
     */
    fun beginComposeTap() {
        _composing.value = true
    }

    /** #685/#706: the review opens, or the tap refused or was cancelled - window closed. */
    fun endComposeTap() {
        _composing.value = false
    }

    /**
     * #566: take the snapshot the review screen will show and export.
     *
     * Called from the Compose tap, on the main thread, so [_psbt] is
     * published with [MutableLiveData.setValue] before the screen
     * opens. Refuses while a compose is still running and when the
     * bytes are missing or do not parse: [PSBT.toBytes] swallows a
     * serialization failure and returns null, and [PSBT.toString]
     * would then crash. Nothing is published in that case.
     */
    fun makeTx(): Boolean {
        snapshotError = null
        // #729: a new compose replaces whatever label the last review
        // armed; the draft is single-use either way.
        PendingDestinationLabel.disarm(this)
        val labelDraft = destinationLabelDraft
        destinationLabelDraft = null
        if (job?.isActive == true || _validSpend.value != true) {
            snapshotError = PsbtSnapshotError.REBUILD_IN_FLIGHT
            return false
        }
        val params = SentinelState.getNetworkParam()
        val live = transactionComposer.getPSBT()
        val raw = try {
            live?.toBytes()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT bytes were not usable")
            null
        }
        if (params == null || PsbtFileExport.refusal(raw, params) != null || raw == null) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        val parsed = try {
            PSBT.fromBytes(raw, params)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT bytes did not parse")
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        val inputs = parsed.transaction?.inputs.orEmpty()
        if (!parsed.isParseOK || inputs.isEmpty()) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        // Same "txid:vout" key the coin picker stores, taken from the
        // parsed bytes so a later edit of the live PSBT cannot move them.
        val outpoints = try {
            inputs.map { input ->
                val outpoint = input.outpoint ?: return@map null
                "${outpoint.hash}:${outpoint.index}"
            }.filterNotNull().toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT inputs were not usable")
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        if (outpoints.size != inputs.size) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        // #729: the label rides only if it is for the very address this
        // review pays; it is written when a broadcast pays it.
        val pendingLabel = labelDraft?.takeIf { it.address == address }
        // #722: capture every payment address with the snapshot, so the
        // review's fee warning compares the fee with the sum of payments.
        val composed = transactionComposer.getComposedPayments()
        val batchPaymentAddresses = composed
            ?.takeIf { it.size > 1 }
            ?.map { it.address }
        val batchDiagramPayments = if (composed != null && composed.size > 1) {
            val rows = _batchState.value?.rows.orEmpty()
            composed.mapIndexed { idx, payment ->
                val row = rows.getOrNull(idx)
                BatchPaymentDiagramInfo(
                    ordinal = idx + 1,
                    address = payment.address,
                    label = row?.label?.trim()?.takeIf { it.isNotEmpty() },
                    isMax = payment.spendAll,
                    amountSats = payment.amountSats,
                )
            }
        } else {
            null
        }
        val primaryDest = batchPaymentAddresses?.firstOrNull() ?: address
        val foldedSmall = transactionComposer.getComposedFoldedSmallChangeSats()
        reviewedPsbt = ReviewedPsbt(
            raw.copyOf(),
            outpoints,
            primaryDest,
            pendingLabel,
            reviewedOffer(),
            batchPaymentAddresses,
        ).apply {
            batchPayments = batchDiagramPayments
            foldedSmallChangeSats = foldedSmall
        }
        // #873: a composed PSBT ends the pre-compose swap advisory.
        _autoSwapAdvisory.value = null
        // #730: the review's offer state starts from the phase the
        // coordinator is in right now - a refresh that already
        // finished while the form was filled says so at open, not
        // on the next websocket hint.
        lastOfferSequence = null
        onInboundStates(inbound.states.value)
        if (pendingLabel != null) PendingDestinationLabel.arm(this, pendingLabel)
        _psbt.value = Hex.toHexString(raw)
        return true
    }

    /**
     * #635: build the pre-QR diagram for the reviewed snapshot.
     *
     * The snapshot is walked here - inputs and outputs as plain data -
     * and the pure builder in TxDiagram.kt classifies it. Input values
     * come from the pool the snapshot was composed from, captured on
     * the main thread next to the makeTx that verified it; a reviewed
     * input missing from the pool closes the review (#566) before this
     * runs. A snapshot that no longer parses, or a wallet with no
     * network parameters, clears the diagram and says so in the log -
     * never a partial one.
     */
    fun buildTxDiagram() {
        val snapshot = reviewedPsbt
        if (snapshot == null) {
            _txDiagram.value = null
            return
        }
        val params = SentinelState.getNetworkParam()
        if (params == null) {
            Timber.e("tx diagram: no network parameters")
            diagramGeneration++
            _txDiagram.value = null
            return
        }
        val generation = ++diagramGeneration
        // L3: the destination the snapshot was composed for, not the
        // field's current text.
        val destination = snapshot.destination
        val pool = lastRawUtxos.associate {
            "${it.txHash}:${it.txOutputN}" to (it.value ?: 0L)
        }
        // #729: the collections the payment is checked against, read
        // here next to the snapshot so the scan sees one stable list,
        // and the collection the picker chose for this very address,
        // which is named first when the address is in several.
        val collections = readOwnOutputCollections()
        val activeIsTestnet = SentinelState.isTestNet()
        val pickedCollectionId = (this.destination as? Destination.Own)
            ?.takeIf { it.verified && it.freshAddress == destination }
            ?.collectionId
        // #729: an own destination Sentinel could not confirm unused
        // says so on the review, from the note the form holds now.
        val ownFreshness = _destinationFreshness.value?.takeIf {
            val own = this.destination as? Destination.Own
            own != null && own.verified && own.freshAddress == destination &&
                ownWalkRecord?.address == destination
        }
        // #729: a warm-up scan for this same address fills the key
        // cache the diagram's scan reads, so the diagram waits for it
        // instead of deriving the same keys twice; one for any other
        // address is dead.
        val warm = ownOutputWarmJob
        if (ownOutputWarmAddress != destination) warm?.cancel()
        viewModelScope.launch(Dispatchers.Default) {
            if (ownOutputWarmAddress == destination) warm?.join()
            val diagram = try {
                val parsed = PSBT.fromBytes(snapshot.bytes.copyOf(), params)
                val tx = parsed.transaction
                    ?: throw IllegalStateException("snapshot held no unsigned tx")
                val inputs = tx.inputs.map { input ->
                    val key = "${input.outpoint.hash}:${input.outpoint.index}"
                    TxDiagramInput(outpoint = key, sats = pool[key] ?: 0L)
                }
                val outputs = tx.outputs.map { output ->
                    TxDiagramOutput(script = output.scriptBytes, sats = output.value.value)
                }
                val (coinLabels, storedAddressLabels) = diagramLabels()
                // #729: the label typed on this tap is not stored yet
                // (it waits for a broadcast), so the diagram shows it
                // from memory, over any stored one it will replace.
                val addressLabels = snapshot.pendingLabel
                    ?.let { storedAddressLabels + (it.address to it.label) }
                    ?: storedAddressLabels
                val batchPayments = snapshot.batchPaymentAddresses?.takeIf { it.size > 1 }
                val ownOutputs = identifyPaymentCollections(
                    destination, params, collections, activeIsTestnet, pickedCollectionId,
                    batchPaymentAddresses = batchPayments,
                ) { ensureActive() }
                // #729 item 3: the review says when the payment still
                // goes to a used own address (the user kept it, or it
                // was never typed through the card). Display only.
                val reusedOutputs = buildMap {
                    for (payment in batchPayments ?: listOf(destination)) {
                        val reused = try {
                            reuseVerdictFor(payment, params, ownOutputs, collections, activeIsTestnet)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "tx diagram: used own address check failed")
                            null
                        }
                        reused?.let { put(ownScriptKey(scriptForAddress(payment, params)), it) }
                    }
                }
                diagramFor(
                    inputs = inputs,
                    outputs = outputs,
                    destinationAddress = destination,
                    params = params,
                    coinLabels = coinLabels,
                    addressLabels = addressLabels,
                    ownOutputs = ownOutputs,
                    // #729: a picked destination is a collection's
                    // receive account, so it never raises the
                    // Whirlpool advisory.
                    destinationFromPicker = pickedCollectionId != null,
                    ownFreshness = ownFreshness,
                    reusedOutputs = reusedOutputs,
                    batchPaymentAddresses = snapshot.batchPaymentAddresses,
                    batchPayments = snapshot.batchPayments,
                    foldedSmallChangeSats = snapshot.foldedSmallChangeSats,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                Timber.e(t, "tx diagram build failed")
                null
            }
            withContext(Dispatchers.Main) {
                if (generation != diagramGeneration) return@withContext
                _txDiagram.value = diagram
            }
        }
    }

    /**
     * #729: the imported collections the payment output is checked
     * against. A seam so a test can hand the real matcher a fixture
     * list without a collection store.
     */
    @VisibleForTesting
    internal var ownOutputCollections: () -> List<PubKeyCollection> = {
        collectionRepository.collectionsSnapshot()
    }

    /**
     * #729: which imported collections the payment pays, keyed by
     * output script. Payment scripts only - change keeps its own
     * treatment - and one call per diagram, so batching (#722) passes
     * every payment script here at once. The match is display only: a
     * scan that fails is logged and reads as no match (a plain
     * Payment row), it never takes the review down with it.
     */
    private fun identifyPaymentCollections(
        destination: String,
        params: NetworkParameters,
        collections: List<PubKeyCollection>,
        activeIsTestnet: Boolean,
        pickedCollectionId: String?,
        batchPaymentAddresses: List<String>? = null,
        checkCancelled: () -> Unit,
    ): Map<String, List<OwnOutputMatch>> {
        val found = try {
            identifyOwnOutputs(
                scripts = (batchPaymentAddresses ?: listOf(destination))
                    .map { scriptForAddress(it, params) },
                collections = collections,
                params = params,
                activeIsTestnet = activeIsTestnet,
                checkCancelled = checkCancelled,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "tx diagram: own-collection scan failed")
            emptyMap()
        }
        if (pickedCollectionId == null) return found
        return found.mapValues { (_, matches) ->
            matches.sortedByDescending { it.collectionId == pickedCollectionId }
        }
    }

    /** #729: the collections for a scan; unreadable reads as none (no names, never a crash). */
    private fun readOwnOutputCollections(): List<PubKeyCollection> =
        try {
            ownOutputCollections()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "own-collection scan: collections unreadable")
            emptyList()
        }

    /**
     * #729: start the own-collection scan for [address] as soon as it
     * is the destination, so the key derivation runs while the user
     * fills in the amount and fee instead of after the Compose tap.
     * The answer is not kept here: the scan's work lands in the key
     * cache, and the diagram build re-asks (and waits for this job when
     * it is for the same address). A newer destination cancels it.
     */
    private fun warmOwnOutputScan(
        address: String,
        previousSwap: DestinationSwapStatus.AutoSwapped? = null,
        fromBip21: Boolean = false,
    ) {
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        _reusedAddress.value = null
        if (destination is Destination.External) {
            _destinationSwapStatus.value = DestinationSwapStatus.Unchanged
        }
        if (!FormatsUtil.isValidBitcoinAddress(address) || isWrongNetworkAddress(address)) return
        val params = SentinelState.getNetworkParam() ?: return
        val collections = readOwnOutputCollections()
        val activeIsTestnet = SentinelState.isTestNet()
        val typed = destination == Destination.External(address)
        ownOutputWarmAddress = address
        ownOutputWarmJob = viewModelScope.launch(Dispatchers.Default) {
            val found = if (collections.isEmpty()) {
                emptyMap()
            } else {
                identifyPaymentCollections(address, params, collections, activeIsTestnet, null) {
                    ensureActive()
                }
            }
            if (!typed) return@launch
            val script = try {
                scriptForAddress(address, params)
            } catch (_: Exception) {
                return@launch
            }
            val matches = found[ownScriptKey(script)].orEmpty()
            val histories = HashMap<Pair<String, String>, Set<String>>()
            for (match in matches) {
                val key = match.collectionId to match.pubKey
                if (key in histories) continue
                histories[key] = txDao.getAllForPub(match.collectionId, match.pubKey)
                    .flatMap { tx -> tx.out }
                    .mapNotNull { it.addr }
                    .toSet()
            }
            val labelled = labelRepository.labelledAddrRefs()
            val network = RecentlyPaidOwnAddresses.networkName(activeIsTestnet)
            val extUsed = if (matches.isEmpty()) {
                isAddressUsedInLocalRecords(address, params, collections)
            } else {
                false
            }
            val keptKey = keptUsedAddress?.let { scriptKeySafe(it, params) }
            val status = evaluateDestinationReuse(
                address = address,
                script = script,
                matches = matches,
                collections = collections,
                activeIsTestnet = activeIsTestnet,
                historyOf = { colId, pubKey -> histories[colId to pubKey].orEmpty() },
                isLabelled = { it in labelled },
                isRecentlyPaid = { RecentlyPaidOwnAddresses.containsAddress(network, it, params) },
                isExternalUsed = { extUsed },
                syncStateOf = { currentFreshnessState(it) },
                lastSyncOf = { lastGoodSyncOf(it) },
                walkFresh = { target, exclude ->
                    val (walk, verified) = walkOwnFresh(target.pub, target.start, target.historyKeys, exclude, activeIsTestnet)
                    val foundWalk = (walk as? FreshWalk.Found)?.takeIf { verified }
                    if (foundWalk != null) FreshWalkOutcome.Found(foundWalk.address, foundWalk.index)
                    else FreshWalkOutcome.Unavailable
                },
                fromBip21Request = fromBip21,
                previousSwap = previousSwap,
                keptScriptKey = keptKey,
                scriptKeyOf = { scriptKeySafe(it, params) },
            )
            withContext(Dispatchers.Main) {
                if (ownOutputWarmAddress != address) return@withContext
                // Edge case 8: if Compose was tapped while this check ran, never mutate
                // the reviewed PSBT silently; surface the stale warning on review instead.
                if (reviewedPsbt != null) {
                    if (status is DestinationSwapStatus.AutoSwapped) {
                        val snapshot = reviewedPsbt!!
                        val offer = if (!isBatchMode() &&
                            destination == Destination.External(address) &&
                            sameScriptSafe(snapshot.destination, address, params)
                        ) lateReviewedOffer(status) else null
                        if (offer != null) {
                            snapshot.lateSwap = status
                            snapshot.lateOffer = offer
                            _offerReview.value = OfferReviewState.STALE
                        } else {
                            _offerReview.value = OfferReviewState.UNAVAILABLE
                        }
                    }
                    return@withContext
                }
                if (destination != Destination.External(address)) return@withContext
                when (status) {
                    is DestinationSwapStatus.AutoSwapped -> {
                        val targetCol = collections.firstOrNull { it.id == status.freshCollectionId }
                        val targetPub = targetCol?.pubs?.firstOrNull { it.pubKey == status.freshPubKey }
                        destination = Destination.Own(
                            status.freshCollectionId,
                            status.freshPubKey,
                            status.freshAddress,
                            true,
                        )
                        this@SendViewModel.address = status.freshAddress
                        destinationWalkedIndex = status.freshIndex
                        lastConfirmedFromSwap = true
                        if (targetPub != null) {
                            val holders = collections.flatMap { c ->
                                c.pubs.filter { it.pubKey == targetPub.pubKey }.map { c.id to it }
                            }
                            val hKeys = holders.map { it.first to it.second.pubKey }.distinct()
                            val pKeys = (hKeys.map { it.second } + targetPub.pubKey).distinct()
                            ownWalkRecord = OwnWalkRecord(
                                destinationGeneration,
                                status.freshCollectionId,
                                targetPub,
                                status.freshAddress,
                                holders.maxOfOrNull { it.second.account_index } ?: targetPub.account_index,
                                hKeys,
                                emptySet(),
                                pKeys,
                            )
                            if (status.freshness != FreshnessState.CONFIRMED) {
                                _destinationFreshness.value = freshnessNoteFor(
                                    status.freshness,
                                    status.freshCollectionLabel,
                                    status.lastGoodSync,
                                )
                            }
                        }
                        _destinationSwapStatus.value = status
                        _destinationNotice.value = R.string.send_freshness_autoswapped
                        prepareSpend()
                    }
                    is DestinationSwapStatus.KeptOriginal -> {
                        keptUsedAddress = status.originalAddress
                        _destinationSwapStatus.value = status
                    }
                    is DestinationSwapStatus.WarningOnly -> {
                        _destinationSwapStatus.value = status
                    }
                    DestinationSwapStatus.Unchanged -> {
                        _destinationSwapStatus.value = DestinationSwapStatus.Unchanged
                    }
                }
            }
        }
    }



    /**
     * #729: a sync round started or ended while the card is up: read
     * the verdict, the preview walk and the sync state again, in place
     * (no flicker through "no card"). The card goes if the address is
     * no longer a used own address, and never comes back for one the
     * user kept or one that left To.
     */
    private fun refreshReuseCard() {
        val currentSwap = _destinationSwapStatus.value
        if (currentSwap is DestinationSwapStatus.AutoSwapped) {
            viewModelScope.launch(Dispatchers.Default) {
                val freshState = currentFreshnessState(listOf(currentSwap.freshPubKey))
                val lastSync = lastGoodSyncOf(listOf(currentSwap.freshPubKey))
                withContext(Dispatchers.Main) {
                    val live = _destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped ?: return@withContext
                    if (live.freshAddress != currentSwap.freshAddress) return@withContext
                    if (freshState != live.freshness || lastSync != live.lastGoodSync) {
                        _destinationSwapStatus.value = live.copy(
                            freshness = freshState,
                            lastGoodSync = lastSync,
                        )
                    }
                }
            }
        }
        val card = _reusedAddress.value ?: return
        val address = card.verdict.address
        val params = SentinelState.getNetworkParam() ?: return
        val collections = readOwnOutputCollections()
        val activeIsTestnet = SentinelState.isTestNet()
        viewModelScope.launch(Dispatchers.Default) {
            val found = identifyPaymentCollections(address, params, collections, activeIsTestnet, null) {
                ensureActive()
            }
            val fresh = reuseCardFor(address, params, found, collections, activeIsTestnet)
                ?.let { ReuseCard(it.verdict, it.freshAddress, it.freshIndex, card.exclude) }
            withContext(Dispatchers.Main) {
                if (destination != Destination.External(address) || keptUsedAddress == address) return@withContext
                if (_reusedAddress.value?.verdict?.address != address) return@withContext
                _reusedAddress.value = fresh
            }
        }
    }

    /**
     * #729 item 3: the card for [address], or null when it is not a
     * used own address. The preview walk is the swap's own walk; a
     * walk that finds nothing leaves the fresh address null. Display
     * only: a failure is logged and reads as no card.
     */
    private suspend fun reuseCardFor(
        address: String,
        params: NetworkParameters,
        ownOutputs: Map<String, List<OwnOutputMatch>>,
        collections: List<PubKeyCollection>,
        activeIsTestnet: Boolean,
    ): ReuseCard? = try {
        val verdict = reuseVerdictFor(address, params, ownOutputs, collections, activeIsTestnet)
        val target = verdict?.target
        when {
            verdict == null -> null
            target == null -> ReuseCard(verdict, null, null)
            else -> {
                val (walk, verified) =
                    walkOwnFresh(target.pub, target.start, target.historyKeys, emptySet(), activeIsTestnet)
                val found = (walk as? FreshWalk.Found)?.takeIf { verified }
                ReuseCard(verdict, found?.address, found?.index)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "used own address check failed")
        null
    }

    /**
     * #729 item 3: the used-own-address verdict for [address] from the
     * matcher's answer: the history of every matched pub, the
     * handed-out labels, the recently-paid list and the sync health.
     * Shared by the card and the review's line, so both say the same.
     */
    private suspend fun reuseVerdictFor(
        address: String,
        params: NetworkParameters,
        ownOutputs: Map<String, List<OwnOutputMatch>>,
        collections: List<PubKeyCollection>,
        activeIsTestnet: Boolean,
    ): ReusedOwnAddress? {
        val script = scriptForAddress(address, params)
        val matches = ownOutputs[ownScriptKey(script)].orEmpty()
        if (matches.isEmpty()) return null
        val histories = HashMap<Pair<String, String>, Set<String>>()
        for (match in matches) {
            val key = match.collectionId to match.pubKey
            if (key in histories) continue
            histories[key] = txDao.getAllForPub(match.collectionId, match.pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNull { it.addr }
                .toSet()
        }
        val labelled = labelRepository.labelledAddrRefs()
        val network = RecentlyPaidOwnAddresses.networkName(activeIsTestnet)
        return reusedOwnAddressFor(
            address = address,
            script = script,
            matches = matches,
            collections = collections,
            activeIsTestnet = activeIsTestnet,
            historyOf = { collectionId, pubKey -> histories[collectionId to pubKey].orEmpty() },
            isLabelled = { it in labelled },
            isRecentlyPaid = { RecentlyPaidOwnAddresses.containsAddress(network, it, params) },
            syncStateOf = { currentFreshnessState(it) },
            lastSyncOf = { lastGoodSyncOf(it) },
        )
    }

    /** Coin and address labels the diagram reads. A seam so a test needs no label store. */
    @VisibleForTesting
    internal var diagramLabels: suspend () -> Pair<Map<String, String>, Map<String, String>> = {
        labelRepository.getAll().associate { "${it.txid}:${it.vout}" to it.label } to
            labelRepository.addrLabels()
    }

    /** #566: the bytes [makeTx] captured. Null when there is no review. */
    fun getPsbtBytes(): ByteArray? = reviewedPsbt?.bytes?.copyOf()

    /** #566: why the last [makeTx] returned false. Null after it is read. */
    fun takeSnapshotError(): PsbtSnapshotError? =
        snapshotError.also { snapshotError = null }

    /**
     * #566: directory that holds the per-share cache files. Set by the
     * screen. [clearReviewedPsbt] deletes them.
     */
    private var shareCacheDir: File? = null

    fun bindShareCache(dir: File) {
        shareCacheDir = dir
    }

    /**
     * #566: drop the reviewed PSBT. The screen calls this when the
     * review closes; [setPublicKey] calls it when the account changes.
     * Each share file in [shareCacheDir] is deleted with it.
     */
    fun clearReviewedPsbt() {
        // #729: a closed review leaves no label behind.
        PendingDestinationLabel.disarm(this)
        reviewedPsbt = null
        // #730: a closed review has no offer state.
        _offerReview.value = null
        _batchStaleAdvisory.value = null
        snapshotError = null
        _psbt.value = ""
        diagramGeneration++
        _txDiagram.value = null
        shareCacheDir?.let { PsbtShareFiles.deleteAll(it) }
    }

    /**
     * An edit to the amount, the fee or the destination while a
     * reviewed snapshot is held: the snapshot no longer describes what
     * the form says. Drop it and close the review with a say-so, so
     * nothing reviewed can be exported after the form moved.
     */
    private fun invalidateReviewedSnapshot() {
        if (reviewedPsbt == null) return
        clearReviewedPsbt()
        _freshReview.value = R.string.send_review_edited
    }

    fun consumeFreshReview() {
        _freshReview.value = null
    }

    /** The outpoints [makeTx] froze into the snapshot. Empty when there is no review. */
    internal fun reviewedOutpoints(): Set<String> = reviewedPsbt?.outpoints ?: emptySet()

    /**
     * #566: a reviewed input spent elsewhere is absent from [raw]; a
     * reviewed input frozen since the review is [isBlocked]. Either
     * one closes the review. Any other coin arriving, leaving, or
     * being frozen does not.
     *
     * @return the fresh-review string, or null when the review still holds.
     */
    internal fun noteReviewedInputs(
        raw: List<Utxo>,
        isBlocked: (Utxo) -> Boolean,
    ): Int? {
        val reviewed = reviewedPsbt ?: return null
        val resolution = CoinSelection.resolve(reviewed.outpoints, raw, isBlocked)
        if (resolution is CoinSelection.Resolution.Missing) {
            // #679: mid-round the pool is half-written - the reviewed coin
            // may only be un-refetched. The review holds, silently; the
            // next committed read re-renders the honest verdict.
            if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
                return null
            }
        }
        if (resolution is CoinSelection.Resolution.Missing ||
            resolution is CoinSelection.Resolution.Blocked
        ) {
            clearReviewedPsbt()
            _freshReview.value = R.string.send_review_inputs_changed
            return R.string.send_review_inputs_changed
        }
        return null
    }

    /**
     * #566: a do-not-spend mark does not rewrite the UTXO rows, so the
     * table observer never runs. The screen calls this when the marks
     * change. No reviewed snapshot, or no coin set yet, is a no-op:
     * an empty pool must not look like every input was spent.
     */
    fun recheckReviewedInputs(): Boolean {
        val raw = lastRawUtxos
        if (raw.isEmpty() || reviewedPsbt == null) return true
        // #679: mid-round the pool cannot judge a reviewed input - the
        // Broadcast door aborts silently and the review holds until the
        // round ends. A genuinely missing input closes on the next
        // committed read.
        if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
            return false
        }
        // #635: null back means the review still holds. False means
        // noteReviewedInputs closed the review and posted its toast
        // (#566) - the Broadcast door aborts on it.
        return noteReviewedInputs(raw) { UtxoMetaUtil.has(it) } == null
    }

    /**
     * #635: destination becomes one of our own collections. Walks that
     * pub's receive chain to the first unused address - unused meaning
     * no output in the synced history pays it and no addr label marks
     * it as handed out - then re-derives the same index from the
     * wallet's own keys and requires a byte-for-byte match before the
     * destination is verified. A walk that exhausts, a derivation that
     * comes back null, or a mismatch all refuse the destination
     * loudly; none of them ever fall back to a raw string.
     *
     * Generation-guarded like prepareSpend: a walk for a superseded
     * selection (account switch, or a typed address arriving) never
     * publishes.
     */
    fun setOwnDestination(collectionId: String, pub: PubKeyModel) {
        if (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey))) {
            val collection = readOwnOutputCollections().firstOrNull { it.id == collectionId }
            startRedirectedOwnWalk(collectionId, pub, collection, depositForOwnDestination(collection, pub))
            return
        }
        startOwnWalk(
            collectionId = collectionId,
            pub = pub,
            start = pub.account_index,
            historyKeys = listOf(collectionId to pub.pubKey),
            exclude = emptySet(),
            fromSwap = false,
        )
    }

    private data class OwnRedirect(
        val source: PubKeyModel,
        val collectionLabel: String,
    )

    private fun depositForOwnDestination(collection: PubKeyCollection?, pub: PubKeyModel): PubKeyModel? {
        if (collection == null) return null
        return ownScriptFormOf(pub.type)?.let { depositFor(collection, pub, it, SentinelState.isTestNet()) }
    }

    private fun startRedirectedOwnWalk(
        collectionId: String,
        pub: PubKeyModel,
        collection: PubKeyCollection?,
        deposit: PubKeyModel?,
        exclude: Set<String> = emptySet(),
        fromSwap: Boolean = false,
        expected: Pair<String, Int>? = null,
    ) {
        if (deposit == null || pubIsCrossNetwork(pub, SentinelState.isTestNet())) {
            // The walk refuses a cross-network key, or shows the warning
            // card when there is no Deposit account to use.
            invalidateReviewedSnapshot()
            ownDestinationJob?.cancel()
            ++destinationGeneration
            lastConfirmedFromSwap = false
            clearOwnFreshness()
            if (pubIsCrossNetwork(pub, SentinelState.isTestNet())) {
                destination = Destination.External("")
                address = ""
                destinationWalkedIndex = null
                _reusedAddress.value = null
                _destinationNotice.value =
                    if (SentinelState.isTestNet()) R.string.send_destination_cross_network_testnet
                    else R.string.send_destination_cross_network_mainnet
                clearPendingSingleRestore()
                prepareSpend()
                return
            }
            failOwnDestinationRedirect(
                pub = pub,
                collectionLabel = collection?.collectionLabel.orEmpty(),
                noDeposit = true,
                keepTypedAddress = expected != null,
            )
            return
        }
        val holders = readOwnOutputCollections().plus(listOfNotNull(collection)).flatMap { c ->
            c.pubs.filter { it.pubKey == deposit.pubKey }.map { c.id to it }
        }
        startOwnWalk(
            collectionId = collectionId,
            pub = deposit,
            start = (holders.maxOfOrNull { it.second.account_index } ?: deposit.account_index)
                .coerceAtLeast(deposit.account_index),
            historyKeys = (holders.map { it.first to it.second.pubKey } + (collectionId to deposit.pubKey)).distinct(),
            exclude = exclude,
            fromSwap = fromSwap,
            expected = expected,
            redirect = OwnRedirect(pub, collection?.collectionLabel.orEmpty()),
        )
    }

    private fun clearPendingSingleRestore() {
        pendingSingleOwnOldAddress = null
        pendingSingleSwapOrigin = null
        pendingSingleFromBip21 = false
    }

    /** No fresh address can be derived for this selection: keep what was saved, if anything, and only warn. */
    private fun failOwnDestinationRedirect(
        pub: PubKeyModel,
        collectionLabel: String,
        noDeposit: Boolean,
        keepTypedAddress: Boolean = false,
    ) {
        val saved = pendingSingleOwnOldAddress
        clearPendingSingleRestore()
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        _reusedAddress.value = null
        clearOwnFreshness()
        val retained = if (keepTypedAddress) {
            address
        } else if (!saved.isNullOrBlank()) {
            saved
        } else if (pub.type == AddressTypes.ADDRESS) {
            pub.pubKey.trim()
        } else {
            ""
        }
        if (!keepTypedAddress) {
            destination = Destination.External(retained)
            address = retained
            destinationWalkedIndex = null
        }
        _destinationSwapStatus.value = DestinationSwapStatus.WarningOnly(
            address = retained,
            kind = if (!noDeposit) DestinationWarningKind.NO_FRESH_ADDRESS
                else if (pub.type == AddressTypes.ADDRESS) DestinationWarningKind.SINGLE_ADDRESS
                else DestinationWarningKind.NO_DEPOSIT_ACCOUNT,
            collectionLabels = listOf(collectionLabel),
            whirlpool = if (pub.type == AddressTypes.ADDRESS) null else WhirlpoolAccount.of(accountNumberOf(pub.pubKey)),
            accountSelection = true,
        )
        prepareSpend()
    }

    /**
     * #729 item 3: swap the used own destination the card shows for
     * the fresh Deposit address of the same collection. The same door
     * as the picker ([setOwnDestination]): network guard, the walk
     * from the counter past everything known (history of every import
     * of the key, handed-out labels, the recently-paid list), the
     * independent re-derivation, the generation guard and the notice.
     *
     * The swap commits what was shown: [expectedAddress] and
     * [expectedIndex] are the fresh address the card displayed. The
     * walk is run again at the tap, and only a verified result that is
     * that very address at that very index (same key, receive chain,
     * network) lands in To. Anything else leaves the typed address
     * untouched, says the fresh address changed, and re-previews on the
     * card, so the address the user checked is never silently replaced.
     * Nothing when there is no swap to make.
     */
    fun swapToFreshOwnAddress(expectedAddress: String, expectedIndex: Int) {
        val card = _reusedAddress.value ?: return
        val target = card.verdict.target ?: return
        if (destination != Destination.External(card.verdict.address)) return
        if (card.freshAddress != expectedAddress || card.freshIndex != expectedIndex) {
            // the tap was for a preview the card no longer shows
            _destinationNotice.value = R.string.send_reuse_swap_changed
            refreshReuseCard()
            return
        }
        startOwnWalk(
            collectionId = target.collectionId,
            pub = target.pub,
            start = target.start,
            historyKeys = target.historyKeys,
            exclude = card.exclude,
            fromSwap = true,
            expected = expectedAddress to expectedIndex,
        )
    }

    /** #729 item 3: the user keeps the used address; the card goes, the review still says so. */
    fun keepUsedAddress() {
        val card = _reusedAddress.value ?: return
        keptUsedAddress = card.verdict.address
        _reusedAddress.value = null
    }

    /**
     * User tapped "Keep original address" on the shared single-send amber card.
     * Switches back to the original used address (preserving label/amount/fee)
     * and collapses the card to a short reuse warning with "Use fresh address".
     */
    fun keepOriginalDestination() {
        val swapped = _destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val collections = readOwnOutputCollections()
        val activeIsTestnet = SentinelState.isTestNet()
        val targetCol = collections.firstOrNull { it.id == swapped.freshCollectionId }
        val targetPub = targetCol?.pubs?.firstOrNull { it.pubKey == swapped.freshPubKey }
        val swapTarget = if (targetCol != null && targetPub != null) {
            val holders = collections.flatMap { c ->
                c.pubs.filter { it.pubKey == targetPub.pubKey }.map { c to it }
            }
            SwapTarget(
                collectionId = targetCol.id,
                collectionLabel = targetCol.collectionLabel,
                pub = targetPub,
                start = holders.maxOfOrNull { it.second.account_index } ?: targetPub.account_index,
                historyKeys = holders.map { it.first.id to it.second.pubKey }.distinct(),
            )
        } else null

        ownDestinationJob?.cancel()
        destinationGeneration++
        clearOwnFreshness()
        keptUsedAddress = swapped.originalAddress
        destination = Destination.External(swapped.originalAddress)
        address = swapped.originalAddress
        destinationWalkedIndex = swapped.originalIndex
        lastConfirmedFromSwap = true
        _destinationSwapStatus.value = DestinationSwapStatus.KeptOriginal(
            originalAddress = swapped.originalAddress,
            originalCollectionId = swapped.originalCollectionId,
            originalCollectionLabel = swapped.originalCollectionLabel,
            originalChain = swapped.originalChain,
            originalIndex = swapped.originalIndex,
            originalWhirlpool = swapped.originalWhirlpool,
            target = swapTarget,
            reason = swapped.reason,
            keptViaReentry = false,
            fromBip21Request = swapped.fromBip21Request,
        )
        _destinationNotice.value = R.string.send_freshness_autoswapped
        prepareSpend()
    }

    /**
     * User tapped "Use fresh address" on the collapsed kept-original card.
     * Re-walks for a fresh verified address and restores the full swap card.
     */
    fun useFreshAfterKeepDestination() {
        val kept = _destinationSwapStatus.value as? DestinationSwapStatus.KeptOriginal ?: return
        val target = kept.target ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        keptUsedAddress = null
        val activeIsTestnet = SentinelState.isTestNet()
        ownDestinationJob?.cancel()
        val generation = ++destinationGeneration
        ownDestinationJob = viewModelScope.launch(Dispatchers.Default) {
            val (walk, verified) = walkOwnFresh(
                target.pub, target.start, target.historyKeys, setOf(kept.originalAddress), activeIsTestnet
            )
            val found = (walk as? FreshWalk.Found)?.takeIf { verified }
            val pubKeys = (target.historyKeys.map { it.second } + target.pub.pubKey).distinct()
            val freshness = currentFreshnessState(pubKeys)
            val lastSync = lastGoodSyncOf(pubKeys)
            withContext(Dispatchers.Main) {
                if (generation != destinationGeneration) return@withContext
                if (found == null) {
                    _destinationSwapStatus.value = DestinationSwapStatus.WarningOnly(
                        address = kept.originalAddress,
                        kind = DestinationWarningKind.NO_FRESH_ADDRESS,
                        collectionLabels = listOf(kept.originalCollectionLabel),
                        whirlpool = kept.originalWhirlpool,
                        chain = kept.originalChain,
                        index = kept.originalIndex,
                    )
                    return@withContext
                }
                destination = Destination.Own(target.collectionId, target.pub.pubKey, found.address, true)
                address = found.address
                destinationWalkedIndex = found.index
                lastConfirmedFromSwap = true
                ownWalkRecord = OwnWalkRecord(
                    generation, target.collectionId, target.pub, found.address,
                    target.start, target.historyKeys, emptySet(), pubKeys,
                )
                if (freshness != FreshnessState.CONFIRMED) {
                    _destinationFreshness.value = freshnessNoteFor(freshness, target.collectionLabel, lastSync)
                }
                _destinationSwapStatus.value = DestinationSwapStatus.AutoSwapped(
                    originalAddress = kept.originalAddress,
                    originalCollectionId = kept.originalCollectionId,
                    originalCollectionLabel = kept.originalCollectionLabel,
                    originalChain = kept.originalChain,
                    originalIndex = kept.originalIndex,
                    originalWhirlpool = kept.originalWhirlpool,
                    freshAddress = found.address,
                    freshCollectionId = target.collectionId,
                    freshCollectionLabel = target.collectionLabel,
                    freshPubKey = target.pub.pubKey,
                    freshIndex = found.index,
                    reason = kept.reason,
                    fromBip21Request = kept.fromBip21Request,
                    freshness = freshness,
                    lastGoodSync = lastSync,
                )
                _destinationNotice.value = R.string.send_freshness_autoswapped
                prepareSpend()
            }
        }
    }

    /** #729 item 3: true when the last confirmed own destination came from a swap. */
    fun lastConfirmedWasSwap(): Boolean = lastConfirmedFromSwap

    private var lastConfirmedFromSwap = false
    @Volatile
    private var keptUsedAddress: String? = null

    /**
     * #635/#729: one fresh-address walk and its verification, shared by
     * the picker, the swap and the card's preview. [historyKeys] are the
     * (collection, pub) pairs whose history counts; [exclude] are more
     * addresses to skip (other outputs of a batch, #722).
     */
    private suspend fun walkOwnFresh(
        pub: PubKeyModel,
        start: Int,
        historyKeys: List<Pair<String, String>>,
        exclude: Set<String>,
        activeIsTestnet: Boolean,
    ): Pair<FreshWalk, Boolean> {
        // Final guard for every fresh-address walk, including sync rechecks.
        if (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey))) {
            return FreshWalk.Exhausted(emptyList()) to false
        }
        val historyAddresses = HashSet<String>()
        for ((collectionId, pubKey) in historyKeys.distinct()) {
            txDao.getAllForPub(collectionId, pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNullTo(historyAddresses) { it.addr }
        }
        val labelled = labelRepository.labelledAddrRefs()
        // A broadcast from this app that paid an address counts as
        // used before the next sync shows it. An entry the history
        // now shows is redundant and dropped; the rest stay.
        val walkParams = SentinelState.getNetworkParam()
        val network = RecentlyPaidOwnAddresses.networkName(activeIsTestnet)
        if (walkParams != null) {
            RecentlyPaidOwnAddresses.pruneSeen(network) { script ->
                val paid = addressOfScript(script, walkParams)
                paid != null &&
                    freshnessOf(paid, historyAddresses, { false }) == FreshnessReason.HISTORY
            }
        }
        val walk = firstFresh(
            start = start,
            ceiling = RECEIVE_WALK_CEILING,
            // #729: and whatever another open Send screen is about to pay
            usedAddresses = historyAddresses + exclude + OwnAddressReservations.heldByOthers(self = ownAddressClaim, selfMulti = batchAddressClaim),
            isLabelled = { it in labelled },
            isRecentlyPaid = { candidate ->
                walkParams != null &&
                    RecentlyPaidOwnAddresses.containsAddress(network, candidate, walkParams)
            },
            derive = { index -> derivedReceiveAddress(pub.pubKey, pub.type, index) },
        )
        // L5: the walk's address must pay the script an independent
        // derivation puts at the same index - bytes, not strings.
        val verified = walk is FreshWalk.Found &&
            walkAddressVerified(walk.address, pub, walk.index)
        return walk to verified
    }

    private fun startOwnWalk(
        collectionId: String,
        pub: PubKeyModel,
        start: Int,
        historyKeys: List<Pair<String, String>>,
        exclude: Set<String>,
        fromSwap: Boolean,
        expected: Pair<String, Int>? = null,
        attempt: Int = 0,
        redirect: OwnRedirect? = null,
    ) {
        invalidateReviewedSnapshot()
        ownDestinationJob?.cancel()
        val generation = ++destinationGeneration
        lastConfirmedFromSwap = false
        // A swap keeps the card up until it lands (or aborts and
        // re-previews); every other walk replaces the destination first.
        if (expected == null) _reusedAddress.value = null
        clearOwnFreshness()
        // #654: classify the pub by its OWN xpub serialization before
        // anything walks - the walk (firstFresh/derivedReceiveAddress)
        // derives on the ACTIVE network parameters, so a cross-network
        // key derives an address that is valid on the wrong network
        // and belongs to no wallet the recipient tracks
        // (DestinationNetworkGuard.kt). The WRONG_NETWORK blocker cannot
        // catch this class: it compares the DERIVED address's hrp
        // against the active network, which the derivation already
        // used, so the derived address always looks right. Refused
        // here the walk never launches, so no index is consumed
        // (#646 leg 4) - and any future caller of this door inherits
        // the refusal.
        val activeIsTestnet = SentinelState.isTestNet()
        if (!pubIsCrossNetwork(pub, activeIsTestnet) &&
            (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey)))
        ) {
            // The same exclusion as batch rows: use the Deposit account of
            // this address type, or warn without deriving a fresh address.
            val col = readOwnOutputCollections().firstOrNull { it.id == collectionId }
            startRedirectedOwnWalk(
                collectionId, pub, col, depositForOwnDestination(col, pub),
                exclude = exclude, fromSwap = fromSwap, expected = expected,
            )
            return
        }
        if (pubIsCrossNetwork(pub, activeIsTestnet)) {
            destination = Destination.External("")
            address = ""
            destinationWalkedIndex = null
            // #654 QA: the refusal names both networks - the single
            // generic sentence ran past the system toast's width and
            // was cut on device.
            _destinationNotice.value =
                if (activeIsTestnet) R.string.send_destination_cross_network_testnet
                else R.string.send_destination_cross_network_mainnet
            prepareSpend()
            return
        }
        // #844: a pick is a view trigger. When the keys are not proven
        // synced within the freshness window, ask the coordinator for
        // this collection alone - never a full round, never a block -
        // so the walk below judges evidence the Dojo just proved. The
        // terminal SYNCED lands in [wakeFormFreshness].
        val pubKeys = (historyKeys.map { it.second } + pub.pubKey).distinct()
        if (dojoPaired() && !collectionFreshWithin(pubKeys)) {
            inbound.requestViewRefresh(listOf(collectionId))
        }
        ownDestinationJob = viewModelScope.launch(Dispatchers.Default) {
            // #729: what the walk can know is what the keys last synced.
            // Read before the walk starts and again once it is done, so a
            // round that begins mid-walk still counts.
            val stateBefore = walkFreshnessState(pubKeys)
            val (walk, verified) = walkOwnFresh(pub, start, historyKeys, exclude, activeIsTestnet)
            val state = worseFreshness(stateBefore, walkFreshnessState(pubKeys))
            val collection = readOwnOutputCollections().firstOrNull { it.id == collectionId }
            withContext(Dispatchers.Main) {
                if (generation != destinationGeneration) return@withContext
                when {
                    verified && attempt < MAX_WALK_RETRIES &&
                        (walk as FreshWalk.Found).address in OwnAddressReservations.heldByOthers(ownAddressClaim) -> {
                        // #729: another open Send screen took this very
                        // address while this walk ran. Walk again, past it.
                        startOwnWalk(
                            collectionId, pub, start, historyKeys, exclude, fromSwap, expected, attempt + 1,
                            redirect = redirect,
                        )
                        return@withContext
                    }
                    verified && expected != null &&
                        ((walk as FreshWalk.Found).address != expected.first || walk.index != expected.second) -> {
                        // The walk no longer lands on the address the card
                        // showed. Nothing moves: To keeps the typed address,
                        // and the card re-previews so the new one can be
                        // checked before another tap.
                        _destinationNotice.value = R.string.send_reuse_swap_changed
                        refreshReuseCard()
                    }
                    verified -> {
                        val found = walk as FreshWalk.Found
                        destination = Destination.Own(collectionId, pub.pubKey, found.address, true)
                        address = found.address
                        destinationWalkedIndex = found.index
                        lastConfirmedFromSwap = fromSwap
                        // #844: every verified pick holds a walk record, so a
                        // terminal SYNCED for this collection can re-check the
                        // address in place ([wakeFormFreshness]); a pick that
                        // was already CONFIRMED just starts with no note.
                        ownWalkRecord = OwnWalkRecord(
                            generation, collectionId, pub, found.address, start,
                            historyKeys, exclude, pubKeys,
                        )
                        if (state != FreshnessState.CONFIRMED) {
                            _destinationFreshness.value = freshnessNoteFor(
                                state, collection?.collectionLabel.orEmpty(),
                                lastGoodSyncOf(pubKeys),
                            )
                        }
                        warmOwnOutputScan(found.address)
                        val oldRestoredAddr = pendingSingleOwnOldAddress
                        pendingSingleOwnOldAddress = null
                        val savedOrigin = pendingSingleSwapOrigin
                        pendingSingleSwapOrigin = null
                        val savedBip21 = pendingSingleFromBip21
                        pendingSingleFromBip21 = false
                        if (oldRestoredAddr != null && (oldRestoredAddr != found.address || savedOrigin != null)) {
                            lastConfirmedFromSwap = true
                            _destinationSwapStatus.value = DestinationSwapStatus.AutoSwapped(
                                originalAddress = savedOrigin ?: oldRestoredAddr,
                                originalCollectionId = collectionId,
                                originalCollectionLabel = collection?.collectionLabel ?: redirect?.collectionLabel.orEmpty(),
                                originalChain = if (redirect?.source?.type == AddressTypes.ADDRESS) null else 0,
                                originalIndex = null,
                                originalWhirlpool = redirect?.source
                                    ?.takeIf { it.type != AddressTypes.ADDRESS }
                                    ?.let { WhirlpoolAccount.of(accountNumberOf(it.pubKey)) },
                                redirectedFromSelectedAccount = redirect != null,
                                freshAddress = found.address,
                                freshCollectionId = collectionId,
                                freshCollectionLabel = collection?.collectionLabel ?: redirect?.collectionLabel.orEmpty(),
                                freshPubKey = pub.pubKey,
                                freshIndex = found.index,
                                reason = DestinationSwapReason.USED_SINCE_SELECTED,
                                fromBip21Request = savedBip21,
                                freshness = state,
                                lastGoodSync = lastGoodSyncOf(pubKeys),
                            )
                            if (oldRestoredAddr != found.address) {
                                appendDraftRestoreChange(DraftRestoreChange.SingleDestinationSwapped)
                            }
                        } else if (!fromSwap) {
                            // Initial picker selection: no card.
                            _destinationSwapStatus.value = DestinationSwapStatus.Unchanged
                        }
                        _destinationNotice.value = R.string.send_destination_fresh_confirmed
                    }
                    walk is FreshWalk.Found -> {
                        destinationWalkedIndex = null
                        // The walk found an address the re-derivation does
                        // not reproduce. Refuse - never hand out an
                        // unmatched pair.
                        if (redirect != null && expected == null) {
                            failOwnDestinationRedirect(redirect.source, redirect.collectionLabel, noDeposit = false)
                        } else if (expected != null) {
                            // A swap must leave the typed address untouched
                            // and re-preview the card, the same as a preview
                            // that moved on.
                            _destinationNotice.value = R.string.send_destination_unverified
                            refreshReuseCard()
                        } else {
                            destination = Destination.Own(collectionId, pub.pubKey, walk.address, false)
                            _reusedAddress.value = null
                            _destinationNotice.value = R.string.send_destination_unverified
                        }
                    }
                    else -> {
                        destinationWalkedIndex = null
                        if (redirect != null && expected == null) {
                            failOwnDestinationRedirect(redirect.source, redirect.collectionLabel, noDeposit = false)
                        } else if (expected != null) {
                            // A swap that finds no fresh address keeps To
                            // as typed; the card re-reads and shows its
                            // no-fresh-address state.
                            _destinationNotice.value = R.string.send_destination_none_fresh
                            refreshReuseCard()
                        } else {
                            destination = Destination.External("")
                            // #635: the walk refused - the stale typed address must not
                            // survive as the compose destination behind a cleared field.
                            address = ""
                            _reusedAddress.value = null
                            _destinationNotice.value = R.string.send_destination_none_fresh
                        }
                    }
                }
                prepareSpend()
            }
        }
    }

    /**
     * The sync state a walk reads, before it starts and again when it
     * is done. A seam so a test can play a round that starts or ends
     * mid-walk.
     */
    @VisibleForTesting
    internal var walkFreshnessState: (Collection<String>) -> FreshnessState =
        { currentFreshnessState(it) }

    /**
     * Whether a walk's address matches an independent derivation at
     * the same index. A seam so a test can play a derivation that
     * does not reproduce the walk's address.
     */
    @VisibleForTesting
    internal var walkAddressVerified: (String, PubKeyModel, Int) -> Boolean =
        { address, pub, index -> walkAddressMatches(address, pub.pubKey, pub.type, index) }

    /**
     * #730: the explicit Recompose with fresh address tap. Re-walks
     * the reviewed offer's collection past everything known used,
     * and only a verified fresh address no other Send screen holds
     * is committed; the same amount, fee and coin selection then
     * compose again and the new snapshot replaces the old one
     * atomically - the QR, the fingerprint and the diagram re-land
     * from the live psbt channel on their own. The review never
     * closes: the destination fields are set directly, never
     * through the setters that invalidate a reviewed snapshot.
     *
     * Fail-safe at every step: a walk that finds nothing, a
     * re-derivation that does not reproduce, an address another
     * screen took, an unreadable store, or a compose that will not
     * land publishes UNAVAILABLE and leaves the reviewed bytes
     * byte-for-byte untouched. A failure after the form destination
     * was rewritten puts that destination back, so the fields still
     * name the address the reviewed transaction pays. The tap is
     * advisory machinery, never a gate.
     */
    fun recomposeStaleOffer() {
        val snapshot = reviewedPsbt ?: return
        if (snapshot.lateBatch.isNotEmpty()) {
            recomposeLateBatchReview(snapshot)
            return
        }
        val offer = snapshot.offer ?: snapshot.lateOffer ?: return
        val lateSwap = snapshot.lateSwap
        if (_offerReview.value != OfferReviewState.STALE) return
        if (recomposeJob?.isActive == true) return
        _offerReview.value = OfferReviewState.CHECKING
        val activeIsTestnet = SentinelState.isTestNet()
        recomposeJob = viewModelScope.launch(Dispatchers.Default) {
            val holders = readOwnOutputCollections().flatMap { c ->
                c.pubs.filter { it.pubKey == offer.pubKey }.map { c to it }
            }
            val pub = if (lateSwap != null) lateSwapTarget(lateSwap) else holders.firstOrNull()?.second
            val walked: Pair<FreshWalk, Boolean>? = if (pub == null) {
                null
            } else {
                val start = recomposeWalkStart(
                    holders.maxOfOrNull { it.second.account_index } ?: 0,
                    offer.index,
                )
                try {
                    walkOwnFresh(
                        pub, start, offer.historyKeys,
                        setOf(offer.address), activeIsTestnet,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "recompose walk failed")
                    null
                }
            }
            val found = (walked?.first as? FreshWalk.Found)
                ?.takeIf { walked?.second == true }
            val fresh = found?.let { it.address to it.index }
            if (fresh == null ||
                fresh.first in OwnAddressReservations.heldByOthers(ownAddressClaim)
            ) {
                withContext(Dispatchers.Main) {
                    if (reviewedPsbt === snapshot) {
                        _offerReview.value = OfferReviewState.UNAVAILABLE
                    }
                }
                return@launch
            }
            val previousForm = withContext(Dispatchers.Main) {
                // The review may have closed while the walk ran.
                // Then nothing is published and nothing moves.
                if (reviewedPsbt !== snapshot) return@withContext null
                val previous = HeldFormDestination(
                    destination = destination,
                    address = address,
                    walkedIndex = destinationWalkedIndex,
                    fromSwap = lastConfirmedFromSwap,
                    walk = ownWalkRecord,
                    freshness = _destinationFreshness.value,
                    reuse = _reusedAddress.value,
                    swapStatus = _destinationSwapStatus.value,
                )
                destination = Destination.Own(offer.collectionId, offer.pubKey, fresh.first, true)
                address = fresh.first
                destinationWalkedIndex = fresh.second
                lastConfirmedFromSwap = false
                clearOwnFreshness()
                warmOwnOutputScan(fresh.first)
                if (lateSwap != null) {
                    lastConfirmedFromSwap = true
                    _destinationSwapStatus.value = lateSwap.copy(
                        freshAddress = fresh.first,
                        freshIndex = fresh.second,
                    )
                }
                if (!prepareSpend()) {
                    restoreFormDestination(previous)
                    _offerReview.value = OfferReviewState.UNAVAILABLE
                    return@withContext null
                }
                previous
            } ?: return@launch
            job?.join()
            withContext(Dispatchers.Main) {
                if (reviewedPsbt !== snapshot) return@withContext
                if (lateSwap != null && snapshot.pendingLabel != null) {
                    setDestinationLabel(snapshot.pendingLabel.label)
                }
                val composed = _validSpend.value == true && makeTx()
                if (!composed) {
                    if (lateSwap != null) {
                        destinationLabelDraft = null
                        snapshot.pendingLabel?.let { PendingDestinationLabel.arm(this@SendViewModel, it) }
                    }
                    // makeTx refuses before replacing the snapshot, so
                    // the reviewed bytes are still the ones the user
                    // reviewed. The form has to name that same address.
                    restoreFormDestination(previousForm)
                    _offerReview.value = OfferReviewState.UNAVAILABLE
                    return@withContext
                }
                buildTxDiagram()
                // #730: the new offer is judged against the next
                // coordinator emission, whatever phase it is in.
                lastOfferSequence = null
                _offerReview.value = OfferReviewState.CURRENT
            }
        }
    }

    /**
     * #873: To was edited by hand into a non-empty partial or invalid
     * address. The picked own destination no longer matches what To
     * shows, so drop its walk record and bump the generation: a
     * re-walk already running, or a later sync or push, can no longer
     * swap To or prepare a spend for it. The destination itself is
     * left alone; the screen keeps Compose disabled until To is a
     * valid address or is cleared.
     */
    fun disarmOwnFreshnessForPartialEdit() {
        if (ownWalkRecord == null) return
        ownDestinationJob?.cancel()
        destinationGeneration++
        clearOwnFreshness()
    }

    private fun clearOwnFreshness() {
        ownWalkRecord = null
        _destinationFreshness.value = null
        // #873: the advisory belongs to the swapped address; any change
        // of destination drops it.
        _autoSwapAdvisory.value = null
    }

    private class LateBatchSwap(
        val rowId: Long,
        val reviewedAddress: String,
        val status: DestinationSwapStatus.AutoSwapped,
        val offer: ReviewedOffer?,
    )

    /** The Deposit account chosen by the shared rule, if it is still eligible. */
    private fun lateSwapTarget(status: DestinationSwapStatus.AutoSwapped): PubKeyModel? {
        val params = SentinelState.getNetworkParam() ?: return null
        val col = readOwnOutputCollections().firstOrNull { it.id == status.freshCollectionId } ?: return null
        val pub = col.pubs.firstOrNull { it.pubKey == status.freshPubKey } ?: return null
        val form = try {
            ownScriptFormOf(scriptForAddress(status.originalAddress, params))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (form == null || ownScriptFormOf(pub.type) != form) return null
        if (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey))) return null
        if (pubIsCrossNetwork(pub, SentinelState.isTestNet())) return null
        return pub
    }

    private fun lateReviewedOffer(status: DestinationSwapStatus.AutoSwapped): ReviewedOffer? {
        val pub = lateSwapTarget(status) ?: return null
        val holders = readOwnOutputCollections().flatMap { c ->
            c.pubs.filter { it.pubKey == pub.pubKey }.map { c.id to it }
        }
        return ReviewedOffer(
            collectionId = status.freshCollectionId,
            address = status.originalAddress,
            pubKey = pub.pubKey,
            type = pub.type,
            start = holders.maxOfOrNull { it.second.account_index } ?: pub.account_index,
            // Use the Deposit counter, as the shared rule does. The
            // original may belong to a Whirlpool account or change chain.
            index = null,
            historyKeys = holders.map { it.first to it.second.pubKey }.distinct(),
            exclude = setOf(status.originalAddress),
        )
    }

    internal fun hasLateBatchReview(): Boolean = reviewedPsbt?.lateBatch?.isNotEmpty() == true

    internal fun isLateBatchAdvisoryOnly(): Boolean {
        val snapshot = reviewedPsbt ?: return false
        return _batchStaleAdvisory.value?.affectedRows.orEmpty().all { it.rowId in snapshot.lateBatch.keys }
    }

    private fun lateBatchStaleRows(snapshot: ReviewedPsbt): List<BatchStaleRow> {
        val rows = _batchState.value?.rows.orEmpty()
        return snapshot.lateBatch.values.mapNotNull { late ->
            val offer = late.offer ?: return@mapNotNull null
            val idx = rows.indexOfFirst { it.id == late.rowId }
            if (idx < 0) return@mapNotNull null
            BatchStaleRow(
                rowId = late.rowId,
                ordinal = idx + 1,
                collectionId = offer.collectionId,
                collectionName = late.status.freshCollectionLabel,
                pubKey = offer.pubKey,
                usedAddress = late.reviewedAddress,
                usedIndex = late.status.originalIndex,
            )
        }.sortedBy { it.ordinal }
    }

    private fun recordLateBatchSwap(
        snapshot: ReviewedPsbt,
        rowId: Long,
        addr: String,
        status: DestinationSwapStatus.AutoSwapped,
    ) {
        val idx = _batchState.value?.rows.orEmpty().indexOfFirst { it.id == rowId }
        if (idx < 0) return
        val reviewed = snapshot.batchPaymentAddresses?.getOrNull(idx)
        val offer = if (reviewed != null && sameScriptSafe(reviewed, addr, SentinelState.getNetworkParam())) {
            lateReviewedOffer(status)
        } else null
        snapshot.lateBatch[rowId] = LateBatchSwap(rowId, addr, status, offer)
        publishLateBatchAdvisory(snapshot)
        if (_offerReview.value == OfferReviewState.CHECKING && recomposeJob?.isActive == true) return
        _offerReview.value = if (snapshot.lateBatch.values.any { it.offer != null }) {
            OfferReviewState.STALE
        } else {
            OfferReviewState.UNAVAILABLE
        }
    }

    private fun publishLateBatchAdvisory(snapshot: ReviewedPsbt) {
        val previous = _batchStaleAdvisory.value?.affectedRows.orEmpty()
            .filter { it.rowId !in snapshot.lateBatch.keys }
        val combined = (previous + lateBatchStaleRows(snapshot)).sortedBy { it.ordinal }
        _batchStaleAdvisory.value = if (combined.isEmpty()) null else BatchStaleAdvisory(combined)
    }

    private fun batchHeldAddresses(rowId: Long): Set<String> {
        val result = HashSet<String>()
        _batchState.value?.let { result.addAll(it.heldOwnAddresses(excludingRowId = rowId)) }
        result.addAll(OwnAddressReservations.heldByOthers(self = ownAddressClaim, selfMulti = batchAddressClaim))
        return result
    }

    private fun batchAddressTaken(rowId: Long, candidate: String): Boolean {
        val params = SentinelState.getNetworkParam()
        return batchHeldAddresses(rowId).any { sameScriptSafe(it, candidate, params) }
    }

    /**
     * Replace a frozen batch review after late reuse findings. The review
     * changes only when the new transaction is composed; failure leaves
     * the original reviewed bytes and destinations in place.
     */
    private fun recomposeLateBatchReview(snapshot: ReviewedPsbt) {
        if (_offerReview.value != OfferReviewState.STALE) return
        if (recomposeJob?.isActive == true) return
        val entries = snapshot.lateBatch.values.toList().filter { it.offer != null }
        if (entries.isEmpty()) {
            _offerReview.value = OfferReviewState.UNAVAILABLE
            return
        }
        _offerReview.value = OfferReviewState.CHECKING
        val activeIsTestnet = SentinelState.isTestNet()
        val params = SentinelState.getNetworkParam()
        recomposeJob = viewModelScope.launch(Dispatchers.Default) {
            val excluded = HashSet<String>()
            while (true) {
                val initial = withContext(Dispatchers.Main) {
                    if (reviewedPsbt !== snapshot) null else _batchState.value
                }
                if (initial == null) return@launch
                initial.rows.forEach { if (it.address.isNotBlank()) excluded.add(it.address) }
                val chosen = LinkedHashMap<Long, FreshWalk.Found>()
                var failed = false
                for (entry in entries) {
                    val offer = entry.offer!!
                    val pub = lateSwapTarget(entry.status)
                    val holders = readOwnOutputCollections().flatMap { c ->
                        c.pubs.filter { it.pubKey == offer.pubKey }.map { c.id to it }
                    }
                    val result = try {
                        if (pub == null) null else walkOwnFresh(
                            pub,
                            holders.maxOfOrNull { it.second.account_index } ?: pub.account_index,
                            holders.map { it.first to it.second.pubKey }.distinct(),
                            excluded + offer.address,
                            activeIsTestnet,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "batch recompose walk failed")
                        null
                    }
                    val found = (result?.first as? FreshWalk.Found)?.takeIf { result?.second == true }
                    if (found == null) {
                        failed = true
                        break
                    }
                    chosen[entry.rowId] = found
                    excluded.add(found.address)
                }

                // 0 = stop, 1 = retry, 2 = applied
                val outcome = withContext(Dispatchers.Main) {
                    if (reviewedPsbt !== snapshot) return@withContext 0
                    val latest = _batchState.value
                    if (failed || latest == null || !latest.isBatchMode) {
                        _offerReview.value = OfferReviewState.UNAVAILABLE
                        return@withContext 0
                    }
                    OwnAddressReservations.commit {
                        var next: BatchSendState = latest
                        var collision = false
                        for (entry in entries) {
                            val found = chosen.getValue(entry.rowId)
                            val row = next.rows.firstOrNull { it.id == entry.rowId }
                            val pub = lateSwapTarget(entry.status)
                            if (row == null || row.address != entry.reviewedAddress || pub == null) {
                                return@commit -1
                            }
                            if (next.rows.any { it.id != entry.rowId && sameScriptSafe(it.address, found.address, params) } ||
                                OwnAddressReservations.heldByOthers(
                                    self = ownAddressClaim, selfMulti = batchAddressClaim,
                                ).any { sameScriptSafe(it, found.address, params) }
                            ) {
                                collision = true
                            }
                            val status = entry.status
                            next = BatchReducer.applyAutoSwap(
                                state = next,
                                rowId = entry.rowId,
                                freshAddress = found.address,
                                freshIndex = found.index,
                                freshDerivationPath = com.samourai.sentinel.util.receivePathFor(
                                    pub.copy(account_index = found.index), activeIsTestnet,
                                ),
                                collectionId = status.freshCollectionId,
                                collectionName = status.freshCollectionLabel,
                                pubKey = status.freshPubKey,
                                originalIndex = status.originalIndex,
                                reason = if (status.reason == DestinationSwapReason.DUPLICATE_OWN) {
                                    BatchSwapReason.DUPLICATE_OWN
                                } else BatchSwapReason.USED,
                                sameCollectionAsFrom = selectedCollectionId() == status.freshCollectionId,
                                farAheadWarning = (found.index - (entry.offer?.start ?: 0)) >
                                    BatchReducer.FAR_AHEAD_GAP_THRESHOLD,
                                originalChain = status.originalChain,
                                originalWhirlpool = status.originalWhirlpool,
                                originalCollectionId = status.originalCollectionId,
                                originalCollectionName = status.originalCollectionLabel,
                                detailReason = status.reason,
                            )
                            if (next.rows.firstOrNull { it.id == entry.rowId }?.address != found.address) {
                                return@commit -1
                            }
                            if (status.freshness != FreshnessState.CONFIRMED) {
                                next = next.copy(rows = next.rows.map {
                                    if (it.id == entry.rowId) {
                                        it.copy(freshnessUnconfirmed = status.freshCollectionLabel)
                                    } else it
                                })
                            }
                        }
                        if (collision) {
                            return@commit 1
                        }
                        _batchState.value = next
                        2
                    }.let { state ->
                        when (state) {
                            -1 -> {
                                _offerReview.value = OfferReviewState.UNAVAILABLE
                                0
                            }
                            2 -> {
                                if (prepareSpend()) 2 else {
                                    _batchState.value = latest
                                    _offerReview.value = OfferReviewState.UNAVAILABLE
                                    0
                                }
                            }
                            else -> state
                        }
                    }
                }
                if (outcome == 1) continue
                if (outcome != 2) return@launch

                job?.join()
                withContext(Dispatchers.Main) {
                    // If the review closed, leave the already requested
                    // fresh destinations in the form.
                    if (reviewedPsbt !== snapshot) return@withContext
                    val composed = _validSpend.value == true && makeTx()
                    if (!composed) {
                        _batchState.value = initial
                        prepareSpend()
                        _offerReview.value = OfferReviewState.UNAVAILABLE
                        return@withContext
                    }
                    buildTxDiagram()
                    lastOfferSequence = null
                    val replacement = reviewedPsbt!!
                    val remaining = snapshot.lateBatch.values.filter { late ->
                        entries.none { it === late }
                    }
                    entries.forEach { pendingBatchOwnOldAddresses.remove(it.rowId) }
                    val otherStale = _batchStaleAdvisory.value?.affectedRows.orEmpty()
                        .filter { row -> entries.none { it.rowId == row.rowId } && row.rowId !in snapshot.lateBatch.keys }
                    _offerReview.value = OfferReviewState.CURRENT
                    _batchStaleAdvisory.value =
                        if (otherStale.isEmpty()) null else BatchStaleAdvisory(otherStale)
                    remaining.forEach { replacement.lateBatch[it.rowId] = it }
                    if (remaining.isNotEmpty()) {
                        publishLateBatchAdvisory(replacement)
                        _offerReview.value = if (remaining.any { it.offer != null }) {
                            OfferReviewState.STALE
                        } else OfferReviewState.UNAVAILABLE
                    }
                }
                return@launch
            }
        }
    }

    /**
     * The form destination as it was before a recompose attempt
     * rewrote it. Restored when that attempt does not land a new
     * review, so the fields stay on the address the reviewed
     * transaction pays.
     */
    private class HeldFormDestination(
        val destination: Destination,
        val address: String,
        val walkedIndex: Int?,
        val fromSwap: Boolean,
        val walk: OwnWalkRecord?,
        val freshness: FreshnessNote?,
        val reuse: ReuseCard?,
        val swapStatus: DestinationSwapStatus?,
    )

    private fun restoreFormDestination(held: HeldFormDestination) {
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        destination = held.destination
        address = held.address
        destinationWalkedIndex = held.walkedIndex
        lastConfirmedFromSwap = held.fromSwap
        ownWalkRecord = held.walk
        _destinationFreshness.value = held.freshness
        _reusedAddress.value = held.reuse
        _destinationSwapStatus.value = held.swapStatus
    }

    /**
     * #729: a sync round started or ended. The swap card re-reads its
     * verdict and preview in place, and an own destination that was not
     * confirmed gets its note refreshed or, once every key has synced,
     * the same walk again: the note clears only when that walk lands
     * on the very address already in To. If it does not, the address
     * may have been used since the pick, and the note says so.
     */
    private fun refreshFreshnessNotes() {
        refreshReuseCard()
        val record = ownWalkRecord ?: return
        val current = destination as? Destination.Own
        if (current == null || !current.verified || current.freshAddress != record.address) {
            clearOwnFreshness()
            return
        }
        val collection = readOwnOutputCollections().firstOrNull { it.id == record.collectionId }
        val label = collection?.collectionLabel.orEmpty()
        val lastSync = lastGoodSyncOf(record.pubKeys)
        val state = currentFreshnessState(record.pubKeys)
        if (state != FreshnessState.CONFIRMED) {
            _destinationFreshness.value = freshnessNoteFor(state, label, lastSync)
            return
        }
        val activeIsTestnet = SentinelState.isTestNet()
        val generation = record.generation
        viewModelScope.launch(Dispatchers.Default) {
            val holders = readOwnOutputCollections().flatMap { c ->
                c.pubs.filter { it.pubKey == record.pub.pubKey }
            }
            val livePub = holders.firstOrNull() ?: record.pub
            val from = maxOf(record.start, holders.maxOfOrNull { it.account_index } ?: 0)
            val (walk, verified) = try {
                walkOwnFresh(livePub, from, record.historyKeys, record.exclude, activeIsTestnet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "own destination freshness re-check failed")
                return@launch
            }
            // The keys may have gone stale again while the walk ran.
            val after = currentFreshnessState(record.pubKeys)
            withContext(Dispatchers.Main) {
                if (generation != destinationGeneration || ownWalkRecord !== record) return@withContext
                val found = (walk as? FreshWalk.Found)?.takeIf { verified }
                val same = found?.address == record.address
                when {
                    after != FreshnessState.CONFIRMED ->
                        _destinationFreshness.value = freshnessNoteFor(after, label, lastSync)
                    // #844: the re-walk landed on the very address in To, so
                    // the note clears - but the record stays armed for the
                    // next terminal SYNCED ([wakeFormFreshness]).
                    same -> _destinationFreshness.value = null
                    // #873: before a PSBT is composed, a verified next fresh
                    // address replaces the used one in To, with a short
                    // advisory. A composed PSBT is never touched: the review
                    // keeps its own non-blocking warning.
                    found != null && found.address != record.address && reviewedPsbt == null &&
                        found.address !in OwnAddressReservations.heldByOthers(ownAddressClaim) ->
                        autoSwapUsedOwnDestination(record, found, label)
                    else -> _destinationFreshness.value =
                        freshnessNoteFor(FreshnessState.CHANGED, label, lastSync)
                }
            }
        }
    }

    /**
     * #873: move a picked own destination that was used since the pick
     * to the verified fresh address [found] the re-walk landed on. The
     * destination fields are set directly, never through the setters,
     * and only while no PSBT is under review. The walk record follows
     * the new address, so the next refresh confirms it instead of
     * flagging it. Amount, fee and source stay as they are;
     * [prepareSpend] re-reads the form against the new destination.
     */
    private fun autoSwapUsedOwnDestination(record: OwnWalkRecord, found: FreshWalk.Found, label: String) {
        if (reviewedPsbt != null) return
        destination = Destination.Own(record.collectionId, record.pub.pubKey, found.address, true)
        address = found.address
        destinationWalkedIndex = found.index
        // The label beside To belongs to this same collection, as with a swap.
        lastConfirmedFromSwap = true
        ownWalkRecord = OwnWalkRecord(
            record.generation, record.collectionId, record.pub, found.address, record.start,
            record.historyKeys, record.exclude, record.pubKeys,
        )
        _destinationFreshness.value = null
        warmOwnOutputScan(found.address)
        prepareSpend()
        val previous = _destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped
        _destinationSwapStatus.value = DestinationSwapStatus.AutoSwapped(
            originalAddress = previous?.originalAddress ?: record.address,
            originalCollectionId = previous?.originalCollectionId ?: record.collectionId,
            originalCollectionLabel = previous?.originalCollectionLabel ?: label,
            originalChain = previous?.originalChain ?: 0,
            originalIndex = previous?.originalIndex,
            originalWhirlpool = previous?.originalWhirlpool,
            freshAddress = found.address,
            freshCollectionId = record.collectionId,
            freshCollectionLabel = label,
            freshPubKey = record.pub.pubKey,
            freshIndex = found.index,
            reason = DestinationSwapReason.USED_SINCE_SELECTED,
            fromBip21Request = previous?.fromBip21Request == true,
            freshness = currentFreshnessState(record.pubKeys),
            lastGoodSync = lastGoodSyncOf(record.pubKeys),
        )
        _autoSwapAdvisory.value = label
        _destinationNotice.value = R.string.send_freshness_autoswapped
    }

    /**
     * #873: a full sync round ended. Re-read the reviewed offer's
     * evidence and publish STALE or CURRENT on the review card, the
     * same verdict a terminal inbound refresh publishes. Unreadable
     * evidence changes nothing. Never blocks, never touches the
     * reviewed bytes.
     */
    private fun recheckReviewedOfferAfterRound() {
        val offer = reviewedPsbt?.offer ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val stale = reviewedOfferStale(offer)
            withContext(Dispatchers.Main) {
                if (reviewedPsbt?.offer !== offer) return@withContext
                // #873: a recompose tap is in flight and owns the
                // CHECKING state; let it publish its own outcome.
                if (recomposeJob?.isActive == true) return@withContext
                when (stale) {
                    null -> Unit
                    true -> _offerReview.value = OfferReviewState.STALE
                    false -> _offerReview.value = OfferReviewState.CURRENT
                }
            }
        }
    }

    /** #635: the notice is shown once; consuming clears it. */
    fun consumeDestinationNotice() {
        _destinationNotice.value = null
    }

    /**
     * #635: the address the destination resolves to right now - the
     * fresh receive address for an own destination, the typed string
     * for an external one, null when the field should stay clear. The
     * screen's To field reads it when the verdict notice lands.
     */
    fun destinationAddress(): String? = when (val d = destination) {
        is Destination.Own -> d.freshAddress
        is Destination.External -> d.address.ifBlank { null }
    }

    override fun onCleared() {
        // #679: the bus observer is process-lived, this ViewModel is not.
        SyncStateBus.syncState.removeObserver(syncStateObserver)
        // #729: a ViewModel that goes away takes its armed label with it.
        PendingDestinationLabel.disarm(this)
        OwnAddressReservations.unregister(ownAddressClaim)
        OwnAddressReservations.unregister(batchAddressClaim)
        batchRowCheckJobs.values.forEach { it.cancel() }
        batchRowCheckJobs.clear()
        super.onCleared()
    }

    /**
     * #730: the automatic offer this review pays, or null when the
     * destination is not a verified own-collection pick. Frozen
     * next to the reviewed bytes at [makeTx]: the pub's type and
     * counter are read from the collection store, and historyKeys
     * names every import of the key, so a duplicate import cannot
     * hide a payment from a later staleness re-check. A store that
     * cannot be read leaves no offer - no opinion, nothing blocked.
     */
    private fun reviewedOffer(): ReviewedOffer? {
        val own = destination as? Destination.Own ?: return null
        if (!own.verified || own.freshAddress != address) return null
        return try {
            val holders = readOwnOutputCollections().flatMap { c ->
                c.pubs.filter { it.pubKey == own.pubKey }.map { c.id to it }
            }
            val pub = holders.firstOrNull()?.second ?: return null
            ReviewedOffer(
                collectionId = own.collectionId,
                address = own.freshAddress,
                pubKey = own.pubKey,
                type = pub.type,
                start = pub.account_index,
                index = destinationWalkedIndex,
                historyKeys = holders.map { it.first to it.second.pubKey }.distinct(),
                exclude = emptySet(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "reviewed offer: collection store unreadable")
            null
        }
    }

    /**
     * #844: an inbound refresh finished for a collection this open
     * form has an opinion about - the picked own destination's walk
     * record, or the reuse card's target. A terminal SYNCED with a
     * new sequence re-reads that opinion in place through
     * [refreshFreshnessNotes]. QUEUED, SYNCING and FAILED changed no
     * evidence, so they are skipped. The refreshes this reacts to are
     * push- and view-triggered coordinator rounds, which never post to
     * [SyncStateBus] - without this wake the form's freshness notes
     * would wait for the next full sync round.
     */
    private fun wakeFormFreshness(
        states: Map<String, InboundCollectionRefreshCoordinator.State>,
    ) {
        val record = ownWalkRecord
        val cardTarget = _reusedAddress.value?.verdict?.target?.collectionId
        val batchCols = _batchState.value?.takeIf { it.isBatchMode }?.rows
            ?.mapNotNull { it.ownCollectionId }.orEmpty()
        val relevant = (listOfNotNull(record?.collectionId, cardTarget) + batchCols).distinct()
        var refresh = false
        for (id in relevant) {
            val state = states[id] ?: continue
            if (state.phase != InboundCollectionRefreshCoordinator.Phase.SYNCED) continue
            if (lastFormSequences[id] == state.sequence) continue
            lastFormSequences[id] = state.sequence
            refresh = true
        }
        if (refresh) {
            refreshFreshnessNotes()
            recheckBatchAfterSync()
        }
    }

    /**
     * #730: an inbound refresh of the reviewed offer's collection
     * moved. QUEUED and SYNCING suspend the review on the checking
     * note (the tables may be half-rewritten); a terminal phase
     * reads the evidence as it now stands and publishes STALE or
     * CURRENT. Unreadable evidence publishes nothing - the state
     * the review shows stands, the failure is logged, and the next
     * phase change retries. No state here ever blocks anything.
     */
    private fun onInboundStates(
        states: Map<String, InboundCollectionRefreshCoordinator.State>,
    ) {
        // #844: the wake runs with or without a review; the review
        // path below keeps its own sequence discipline.
        wakeFormFreshness(states)
        val offer = reviewedPsbt?.offer ?: return
        val state = states[offer.collectionId] ?: return
        if (state.sequence == lastOfferSequence) return
        lastOfferSequence = state.sequence
        val phase = state.phase
        if (phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
            phase == InboundCollectionRefreshCoordinator.Phase.SYNCING
        ) {
            _offerReview.postValue(OfferReviewState.CHECKING)
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            val stale = reviewedOfferStale(offer)
            withContext(Dispatchers.Main) {
                if (reviewedPsbt?.offer !== offer) return@withContext
                offerStateAfterInboundRefresh(phase, stale)?.let { _offerReview.value = it }
            }
        }
    }

    /**
     * #730: is the reviewed offer's address used as the evidence
     * now stands? The same doors the fresh walk trusts: the synced
     * history of every import of the key, the handed-out labels,
     * the recently-paid list, and the stored receive counter. Null
     * when any of it cannot be read - no opinion, never a guess.
     */
    private suspend fun reviewedOfferStale(offer: ReviewedOffer): Boolean? = try {
        val history = HashSet<String>()
        for ((collectionId, pubKey) in offer.historyKeys.distinct()) {
            txDao.getAllForPub(collectionId, pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNullTo(history) { it.addr }
        }
        val labelled = labelRepository.labelledAddrRefs()
        val params = SentinelState.getNetworkParam()
        if (params == null) {
            Timber.e("reviewed offer staleness: no network parameters")
            null
        } else {
            val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
            val counter = readOwnOutputCollections()
                .flatMap { it.pubs }
                .firstOrNull { it.pubKey == offer.pubKey }
                ?.account_index
            reviewedOfferIsStale(
                address = offer.address,
                index = offer.index,
                counter = counter,
                usedAddresses = history,
                isLabelled = { it in labelled },
                isRecentlyPaid = { RecentlyPaidOwnAddresses.containsAddress(network, it, params) },
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "reviewed offer staleness check failed")
        null
    }


    // =========================================================================
    // #722: Batched Send compose screen & opt-in small-change folding
    // =========================================================================

    private fun clearSmallChangeAcceptance() {
        acceptedFoldedFeeSats = null
        val cur = _smallChangeOffer.value
        if (cur != null && cur.accepted) {
            _smallChangeOffer.postValue(cur.copy(accepted = false))
        }
    }

    private fun publishBalanceAndSmallChange(hasMax: Boolean) {
        val inputsTotal = transactionComposer.getComposedInputTotalSats() ?: return
        val fee = transactionComposer.getComposedFeeSats() ?: return
        val change = transactionComposer.getComposedChangeSats() ?: 0L
        val payments = transactionComposer.getComposedPayments()?.sumOf { it.amountSats }
            ?: transactionComposer.getComposedAmountSats() ?: 0L
        val folded = transactionComposer.getComposedFoldedSmallChangeSats()
        _balanceCheck.postValue(
            BatchBalanceCheck(
                inputsSats = inputsTotal,
                paymentsSats = payments,
                changeSats = change,
                feeSats = fee,
                foldedSmallChangeSats = folded,
            )
        )
        val feeNoChange = transactionComposer.getComposedFeeNoChangeSats() ?: fee
        val maxCeiling = transactionComposer.getComposedMaxFeeCeilingNoChangeSats() ?: Long.MAX_VALUE
        val changeType = transactionComposer.getComposedChangeAddressType()
        val offerChange = folded ?: change
        val rawOffer = SmallChange.evaluate(
            changeSats = offerChange,
            changeType = changeType,
            feeRateSatPerVb = SmallChange.satPerVbFromPerKb(FeeUtil.getInstance().suggestedFee.defaultPerKB.toLong()),
            inputsTotalSats = inputsTotal,
            paymentsTotalSats = payments,
            feeNoChangeSats = feeNoChange,
            maxAllowedFeeNoChangeSats = maxCeiling,
            hasMaxPayment = hasMax,
            accepted = folded != null && acceptedFoldedFeeSats != null,
        )
        val pendingFold = pendingDraftFoldedFeeSats
        val offer = if (pendingFold != null) {
            pendingDraftFoldedFeeSats = null
            if (rawOffer != null && rawOffer.foldedFeeSats == pendingFold) {
                rawOffer
            } else {
                acceptedFoldedFeeSats = null
                rawOffer?.copy(accepted = false)
            }
        } else {
            rawOffer
        }
        _smallChangeOffer.postValue(offer)
    }

    private fun publishDustSmallChangeOffer(e: TransactionComposer.DustChangeCandidate) {
        val offer = SmallChange.evaluate(
            changeSats = e.changeSats,
            changeType = e.changeType,
            feeRateSatPerVb = SmallChange.satPerVbFromPerKb(FeeUtil.getInstance().suggestedFee.defaultPerKB.toLong()),
            inputsTotalSats = e.inputTotalSats,
            paymentsTotalSats = e.paymentsTotalSats,
            feeNoChangeSats = e.feeNoChangeSats,
            maxAllowedFeeNoChangeSats = e.maxFeeCeilingNoChangeSats,
            hasMaxPayment = false,
            accepted = false,
        )
        val pendingFold = pendingDraftFoldedFeeSats
        if (pendingFold != null) {
            pendingDraftFoldedFeeSats = null
            if (offer == null || offer.foldedFeeSats != pendingFold) {
                acceptedFoldedFeeSats = null
            }
        }
        _smallChangeOffer.postValue(offer)
        _balanceCheck.postValue(
            BatchBalanceCheck(
                inputsSats = e.inputTotalSats,
                paymentsSats = e.paymentsTotalSats,
                changeSats = e.changeSats,
                feeSats = e.inputTotalSats - e.paymentsTotalSats - e.changeSats,
                foldedSmallChangeSats = null,
            )
        )
    }

    /** User explicitly opted in to fold small change into the miner fee. */
    fun acceptSmallChangeFold() {
        val offer = _smallChangeOffer.value ?: return
        invalidateReviewedSnapshot()
        acceptedFoldedFeeSats = offer.foldedFeeSats
        _smallChangeOffer.value = offer.copy(accepted = true)
        prepareSpend()
    }

    /** User tapped Undo on a small-change fold, restoring the change output and original fee. */
    fun undoSmallChangeFold() {
        invalidateReviewedSnapshot()
        acceptedFoldedFeeSats = null
        _smallChangeOffer.value = _smallChangeOffer.value?.copy(accepted = false)
        prepareSpend()
    }

    /**
     * Transition from the uncluttered single-payment screen into batch mode.
     * Seeds Payment 1 with the current single-payment values and adds Payment 2.
     */
    fun enterBatchMode(currentLabel: String = "") {
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val own = destination as? Destination.Own
        // Carry the single-send card state into the first batch row.
        val singleStatus = _destinationSwapStatus.value
        val carriedSwap = (singleStatus as? DestinationSwapStatus.AutoSwapped)?.takeIf { it.freshAddress == address.trim() }?.let {
            BatchRowSwapInfo(
                originalAddress = it.originalAddress,
                originalIndex = it.originalIndex,
                originalCollectionId = it.originalCollectionId,
                originalCollectionName = it.originalCollectionLabel,
                reason = if (it.reason == DestinationSwapReason.DUPLICATE_OWN) BatchSwapReason.DUPLICATE_OWN else BatchSwapReason.USED,
                detailReason = it.reason,
                originalChain = it.originalChain,
                originalWhirlpool = it.originalWhirlpool,
                freshCollectionName = it.freshCollectionLabel,
                fromBip21Request = it.fromBip21Request,
            )
        }
        val carriedKept = singleStatus as? DestinationSwapStatus.KeptOriginal
        val carriedWarning = (singleStatus as? DestinationSwapStatus.WarningOnly)
            ?.takeIf { it.kind != DestinationWarningKind.EXTERNAL_USED && it.address == address.trim() }
        val seedRow = BatchPaymentRow(
            id = 1L,
            swapInfo = carriedSwap,
            keptUsedAddress = carriedKept?.originalAddress ?: keptUsedAddress,
            keptSwapInfo = carriedKept?.let {
                BatchRowSwapInfo(
                    originalAddress = it.originalAddress,
                    originalIndex = it.originalIndex,
                    originalCollectionId = it.originalCollectionId,
                    originalCollectionName = it.originalCollectionLabel,
                    reason = BatchSwapReason.USED,
                    detailReason = it.reason,
                    originalChain = it.originalChain,
                    originalWhirlpool = it.originalWhirlpool,
                    fromBip21Request = it.fromBip21Request,
                )
            },
            keptViaReentry = carriedKept?.keptViaReentry ?: false,
            externalUsedInRecords = (singleStatus as? DestinationSwapStatus.WarningOnly)?.kind == DestinationWarningKind.EXTERNAL_USED,
            batchWarning = carriedWarning,
            fromBip21Request = singleFromBip21Request,
            address = address.trim(),
            amountSats = if (enteredAmountSats > 0L) enteredAmountSats else null,
            label = currentLabel.trim().ifEmpty { destinationLabelDraft?.label.orEmpty() },
            isMax = spendAll,
            ownCollectionId = own?.collectionId,
            ownCollectionName = own?.let { id ->
                readOwnOutputCollections().firstOrNull { it.id == id.collectionId }?.collectionLabel
            },
            ownPubKey = own?.pubKey,
            ownReceiveIndex = destinationWalkedIndex,
            ownVerified = own?.verified == true,
            invalidAddress = address.isNotBlank() && !FormatsUtil.isValidBitcoinAddress(address),
            wrongNetwork = address.isNotBlank() && isWrongNetworkAddress(address),
        )
        val initial = BatchSendState(rows = listOf(seedRow), nextRowId = 2L)
        val next = BatchReducer.addPayment(initial)
        _batchState.value = next
        prepareSpend()
    }

    fun addBatchPayment() {
        val current = _batchState.value ?: return
        if (!current.canAddPayment) return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = BatchReducer.addPayment(current)
        prepareSpend()
    }

    internal fun removeBatchPayment(rowId: Long): BatchUndoSnapshot.RemovedRow? {
        val current = _batchState.value ?: return null
        val (next, undo) = BatchReducer.removePayment(current, rowId)
        if (undo == null) return null
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        batchRowCheckJobs.remove(rowId)?.cancel()
        _batchState.value = next
        if (!next.isBatchMode) {
            val sole = next.rows.first()
            address = sole.address
            enteredAmountSats = sole.amountSats ?: 0L
            spendAll = sole.isMax
            destination = if (sole.ownCollectionId != null && sole.ownPubKey != null) {
                Destination.Own(sole.ownCollectionId, sole.ownPubKey, sole.address, sole.ownVerified)
            } else {
                Destination.External(sole.address)
            }
            // Carry the remaining row's card state back to single send.
            _destinationSwapStatus.value = batchRowSwapStatus(sole)
            keptUsedAddress = sole.keptUsedAddress
            singleFromBip21Request = sole.fromBip21Request
            lastConfirmedFromSwap = sole.swapInfo != null || sole.keptUsedAddress != null
            _batchValidation.value = null
            _batchMaxComputedSats.value = null
        }
        prepareSpend()
        return undo
    }

    internal fun undoRemoveBatchPayment(snapshot: BatchUndoSnapshot.RemovedRow) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val restored = BatchReducer.undoRemove(current, snapshot)
        _batchState.value = restored
        val restoredRow = restored.rows.firstOrNull { it.id == snapshot.row.id }
        if (restoredRow != null && restoredRow.ownCollectionId != null && restoredRow.ownPubKey != null) {
            val held = current.heldOwnAddresses()
            if (restoredRow.address in held) {
                resolveFreshAddressForBatchRow(
                    rowId = restoredRow.id,
                    collectionId = restoredRow.ownCollectionId,
                    pubKeyStr = restoredRow.ownPubKey,
                    reason = BatchSwapReason.RESTORED_TAKEN,
                    originalIndex = restoredRow.ownReceiveIndex,
                )
            }
        }
        prepareSpend()
    }

    fun toggleBatchRowMax(rowId: Long) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = BatchReducer.toggleMax(current, rowId)
        prepareSpend()
    }

    fun setBatchRowAmount(rowId: Long, amountSats: Long?) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = BatchReducer.setRowAmount(current, rowId, amountSats)
        prepareSpend()
    }

    fun setBatchRowLabel(rowId: Long, label: String) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        _batchState.value = BatchReducer.setRowLabel(current, rowId, label)
    }

    internal fun setBatchRowAddress(
        rowId: Long,
        rawAddress: String,
        source: BatchEntrySource,
    ) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val trimmed = rawAddress.trim()
        val valid = trimmed.isNotEmpty() && FormatsUtil.isValidBitcoinAddress(trimmed)
        val wrongNet = trimmed.isNotEmpty() && isWrongNetworkAddress(trimmed)
        val params = SentinelState.getNetworkParam()
        val next = BatchReducer.setRowAddress(
            state = current,
            rowId = rowId,
            rawAddress = trimmed,
            source = source,
            isValidAddress = valid,
            isWrongNetwork = wrongNet,
            sameScript = { a, b -> sameScriptSafe(a, b, params) },
        )
        _batchState.value = next
        prepareSpend()
        val updatedRow = next.rows.firstOrNull { it.id == rowId } ?: return
        if (valid && !wrongNet && !updatedRow.handEditPausedAutoSwap) {
            inspectBatchRowAddressAsync(rowId, updatedRow.address)
        }
    }

    fun setBatchRowOwnDestination(rowId: Long, collectionId: String, pub: PubKeyModel) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        val collectionName = readOwnOutputCollections()
            .firstOrNull { it.id == collectionId }?.collectionLabel
        val fromId = selectedCollectionId()
        val nextRows = current.rows.map { row ->
            if (row.id == rowId) {
                row.copy(
                    entrySource = BatchEntrySource.PICKED,
                    ownCollectionId = collectionId,
                    ownCollectionName = collectionName,
                    ownPubKey = pub.pubKey,
                    ownVerified = false,
                    sameCollectionAsFrom = (fromId != null && fromId == collectionId),
                    swapInfo = null,
                    keptUsedAddress = null,
                    keptViaReentry = false,
                    handEditPausedAutoSwap = false,
                    invalidAddress = false,
                    wrongNetwork = false,
                    restoreNote = null,
                )
            } else row
        }
        _batchState.value = current.copy(rows = nextRows)
        resolveFreshAddressForBatchRow(
            rowId = rowId,
            collectionId = collectionId,
            pubKeyStr = pub.pubKey,
            reason = null,
            originalIndex = null,
        )
    }

    fun undoBatchRowSwap(rowId: Long) {
        val current = _batchState.value ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = BatchReducer.undoRowSwap(current, rowId)
        prepareSpend()
    }

    fun useFreshAfterKeepForBatchRow(rowId: Long) {
        val current = _batchState.value ?: return
        val row = current.rows.firstOrNull { it.id == rowId } ?: return
        val colId = row.ownCollectionId ?: return
        val pubKey = row.ownPubKey ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        resolveFreshAddressForBatchRow(
            rowId = rowId,
            collectionId = colId,
            pubKeyStr = pubKey,
            reason = null,
            originalIndex = row.ownReceiveIndex,
            clearKept = true,
        )
    }

    fun mergeBatchExternalDuplicates(scriptKey: String) {
        val current = _batchState.value ?: return
        val params = SentinelState.getNetworkParam()
        val (next, _) = BatchReducer.mergeExternalDuplicates(current, scriptKey) { addr ->
            scriptKeySafe(addr, params)
        }
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = next
        prepareSpend()
    }

    fun undoBatchMerge() {
        val current = _batchState.value ?: return
        val undo = current.lastMergeUndo ?: return
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        _batchState.value = BatchReducer.undoMerge(current, undo)
        prepareSpend()
    }

    /**
     * #722: re-check batch own-collection addresses after a sync finishes.
     *
     * Before Compose (reviewedPsbt == null): automatically swaps every
     * affected own-collection row to a distinct verified fresh address,
     * leaving rows with an explicit keep override or hand-edit pause
     * untouched.
     *
     * After Compose (reviewedPsbt != null): never modifies the built
     * transaction silently; publishes one combined [BatchStaleAdvisory]
     * naming every affected own-collection payment.
     */
    private fun recheckBatchAfterSync() {
        val state = _batchState.value ?: return
        if (!state.isBatchMode) return
        val params = SentinelState.getNetworkParam() ?: return
        val collections = readOwnOutputCollections()
        val snapshot = reviewedPsbt
        if (snapshot == null) {
            val candidates = state.rows.filter { row ->
                row.ownCollectionId != null &&
                    row.ownPubKey != null &&
                    row.address.isNotBlank() &&
                    !row.handEditPausedAutoSwap &&
                    row.keptUsedAddress == null
            }
            if (candidates.isEmpty()) return
            viewModelScope.launch(Dispatchers.Default) {
                for (row in candidates) {
                    val used = isAddressUsedInLocalRecords(row.address, params, collections)
                    withContext(Dispatchers.Main) {
                        val cur = _batchState.value?.rows?.firstOrNull { it.id == row.id } ?: return@withContext
                        if (cur.address != row.address || cur.keptUsedAddress != null || cur.handEditPausedAutoSwap) {
                            return@withContext
                        }
                        if (used) {
                            resolveFreshAddressForBatchRow(
                                rowId = cur.id,
                                collectionId = cur.ownCollectionId ?: return@withContext,
                                pubKeyStr = cur.ownPubKey ?: return@withContext,
                                reason = BatchSwapReason.USED,
                                originalIndex = cur.ownReceiveIndex,
                            )
                        } else if (cur.freshnessUnconfirmed != null) {
                            updateBatchRow(cur.id) { it.copy(freshnessUnconfirmed = null) }
                            prepareSpend()
                        }
                    }
                }
            }
        } else {
            val reviewedAddrs = snapshot.batchPaymentAddresses ?: return
            val ownRows = state.rows.mapIndexedNotNull { idx, row ->
                val addr = reviewedAddrs.getOrNull(idx) ?: return@mapIndexedNotNull null
                val colId = row.ownCollectionId ?: return@mapIndexedNotNull null
                val pubKey = row.ownPubKey ?: return@mapIndexedNotNull null
                if (row.keptUsedAddress != null && sameScriptSafe(row.keptUsedAddress, addr, params)) {
                    return@mapIndexedNotNull null
                }
                Triple(idx + 1, row, Triple(colId, pubKey, addr))
            }
            if (ownRows.isEmpty()) return
            viewModelScope.launch(Dispatchers.Default) {
                val stale = mutableListOf<BatchStaleRow>()
                for ((ordinal, row, info) in ownRows) {
                    val (colId, pubKey, addr) = info
                    if (isAddressUsedInLocalRecords(addr, params, collections)) {
                        stale += BatchStaleRow(
                            rowId = row.id,
                            ordinal = ordinal,
                            collectionId = colId,
                            collectionName = row.ownCollectionName ?: colId,
                            pubKey = pubKey,
                            usedAddress = addr,
                            usedIndex = row.ownReceiveIndex,
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    if (reviewedPsbt !== snapshot) return@withContext
                    val combined = stale.filter { it.rowId !in snapshot.lateBatch.keys } + lateBatchStaleRows(snapshot)
                    _batchStaleAdvisory.value =
                        if (combined.isNotEmpty()) BatchStaleAdvisory(combined.sortedBy { it.ordinal }) else null
                }
            }
        }
    }

    /**
     * Recompose all affected own-collection batch rows after a post-compose
     * sync showed their addresses became used (State 14), leaving any rows
     * where the user chose to keep the original untouched.
     */
    fun recomposeBatchWithFreshAddresses() {
        val snapshot = reviewedPsbt
        if (snapshot != null && snapshot.lateBatch.isNotEmpty()) {
            recomposeLateBatchReview(snapshot)
            return
        }
        val advisory = _batchStaleAdvisory.value ?: return
        _batchStaleAdvisory.value = null
        invalidateReviewedSnapshot()
        clearSmallChangeAcceptance()
        for (stale in advisory.affectedRows) {
            resolveFreshAddressForBatchRow(
                rowId = stale.rowId,
                collectionId = stale.collectionId,
                pubKeyStr = stale.pubKey,
                reason = BatchSwapReason.USED,
                originalIndex = stale.usedIndex,
            )
        }
    }

    private fun selectedCollectionId(): String? = currentSourceCollectionId

    private fun isPostmixSourceAccount(): Boolean = try {
        val key = currentSourcePubKey?.pubKey ?: return false
        val xpub = com.samourai.wallet.util.XPUB(key)
        xpub.decode()
        (xpub.child + HARDENED_ACCOUNT_OFFSET) == TransactionComposer.POSTMIX_ACCOUNT_INDEX
    } catch (_: Exception) {
        false
    }

    private fun isPostmixIncompatibleBatchAddress(addr: String): Boolean = try {
        !FormatsUtil.isValidBech32(addr.trim())
    } catch (_: Exception) {
        false
    }

    private fun sameScriptSafe(a: String, b: String, params: org.bitcoinj.core.NetworkParameters?): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        if (params == null) return false
        val ka = scriptKeySafe(a, params) ?: return false
        val kb = scriptKeySafe(b, params) ?: return false
        return ka == kb
    }

    private fun scriptKeySafe(addr: String, params: org.bitcoinj.core.NetworkParameters?): String? {
        if (params == null) return addr.trim().lowercase()
        return try {
            ownScriptKey(scriptForAddress(addr.trim(), params))
        } catch (_: Exception) {
            addr.trim().lowercase()
        }
    }

    private fun inspectBatchRowAddressAsync(rowId: Long, addr: String) {
        batchRowCheckJobs.remove(rowId)?.cancel()
        val params = SentinelState.getNetworkParam() ?: return
        val collections = readOwnOutputCollections()
        val activeIsTestnet = SentinelState.isTestNet()
        val fromId = selectedCollectionId()
        batchRowCheckJobs[rowId] = viewModelScope.launch(Dispatchers.Default) {
            val script = try {
                scriptForAddress(addr, params)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            val matches: List<OwnOutputMatch> = try {
                if (collections.isEmpty()) emptyList() else identifyPaymentCollections(
                    destination = addr,
                    params = params,
                    collections = collections,
                    activeIsTestnet = activeIsTestnet,
                    pickedCollectionId = null,
                    checkCancelled = { },
                )[ownScriptKey(script)].orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val stateNow = _batchState.value ?: return@launch
            val rowNow = stateNow.rows.firstOrNull { it.id == rowId } ?: return@launch
            if (rowNow.address != addr) return@launch

            val histories = HashMap<Pair<String, String>, Set<String>>()
            for (match in matches) {
                val key = match.collectionId to match.pubKey
                if (key in histories) continue
                histories[key] = txDao.getAllForPub(match.collectionId, match.pubKey)
                    .flatMap { tx -> tx.out }
                    .mapNotNull { it.addr }
                    .toSet()
            }
            val labelled = labelRepository.labelledAddrRefs()
            val network = RecentlyPaidOwnAddresses.networkName(activeIsTestnet)
            val isDuplicateOwn = matches.isNotEmpty() && stateNow.rows.any { other ->
                other.id != rowId && sameScriptSafe(other.address, addr, params)
            }
            val extUsed = if (matches.isEmpty()) isAddressUsedInLocalRecords(addr, params, collections) else false
            val keptThis = rowNow.keptUsedAddress != null &&
                sameScriptSafe(rowNow.keptUsedAddress, addr, params)
            val keptKey = if (keptThis) scriptKeySafe(rowNow.keptUsedAddress!!, params) else null
            val exclude = HashSet<String>().apply {
                addAll(stateNow.heldOwnAddresses(excludingRowId = rowId))
                addAll(OwnAddressReservations.heldByOthers(self = ownAddressClaim, selfMulti = batchAddressClaim))
            }
            // One shared rule for every batch row, the same one single send uses.
            var currentStatus = evaluateDestinationReuse(
                address = addr,
                script = script,
                matches = matches,
                collections = collections,
                activeIsTestnet = activeIsTestnet,
                historyOf = { colId, pubKey -> histories[colId to pubKey].orEmpty() },
                isLabelled = { it in labelled },
                isRecentlyPaid = { RecentlyPaidOwnAddresses.containsAddress(network, it, params) },
                isExternalUsed = { extUsed },
                syncStateOf = { currentFreshnessState(it) },
                lastSyncOf = { lastGoodSyncOf(it) },
                walkFresh = { target, ex ->
                    val (walk, verified) = walkOwnFresh(target.pub, target.start, target.historyKeys, ex + exclude, activeIsTestnet)
                    val foundWalk = (walk as? FreshWalk.Found)?.takeIf { verified }
                    if (foundWalk != null) FreshWalkOutcome.Found(foundWalk.address, foundWalk.index)
                    else FreshWalkOutcome.Unavailable
                },
                duplicateOfOtherPayment = isDuplicateOwn,
                keptScriptKey = keptKey,
                scriptKeyOf = { scriptKeySafe(it, params) },
                fromBip21Request = rowNow.fromBip21Request,
            )
            val first = matches.firstOrNull()
            var retryExcluded: Set<String> = emptySet()
            while (true) {
                var retry = false
                var needsPrepare = false
                withContext(Dispatchers.Main) {
                    coroutineContext.ensureActive()
                    val status = currentStatus
                    try {
                        OwnAddressReservations.commit {
                            val latest = _batchState.value ?: return@withContext
                            val rowLatest = latest.rows.firstOrNull { it.id == rowId } ?: return@withContext
                            if (rowLatest.address != addr) return@withContext
                            if (reviewedPsbt != null && status is DestinationSwapStatus.AutoSwapped) {
                                // Edge case 8: Compose already froze the form; warn on review instead.
                                val keptNow = rowLatest.keptUsedAddress != null &&
                                    sameScriptSafe(rowLatest.keptUsedAddress, addr, params)
                                if (!rowLatest.handEditPausedAutoSwap && !keptThis && !keptNow) {
                                    recordLateBatchSwap(reviewedPsbt!!, rowId, addr, status as DestinationSwapStatus.AutoSwapped)
                                }
                                return@withContext
                            }
                            when (status) {
                                is DestinationSwapStatus.AutoSwapped -> {
                                    if (rowLatest.handEditPausedAutoSwap || keptThis) return@withContext
                                    if (batchAddressTaken(rowLatest.id, status.freshAddress)) {
                                        retryExcluded = retryExcluded + status.freshAddress
                                        retry = true
                                        return@commit
                                    }
                                    val farAhead = false
                                    val freshPub = collections.firstOrNull { it.id == status.freshCollectionId }
                                        ?.pubs?.firstOrNull { it.pubKey == status.freshPubKey }
                                    val path = freshPub?.let {
                                        com.samourai.sentinel.util.receivePathFor(it.copy(account_index = status.freshIndex), activeIsTestnet)
                                    }
                                    val reason = when (status.reason) {
                                        DestinationSwapReason.DUPLICATE_OWN -> BatchSwapReason.DUPLICATE_OWN
                                        else -> BatchSwapReason.USED
                                    }
                                    _batchState.value = BatchReducer.applyAutoSwap(
                                        state = latest,
                                        rowId = rowId,
                                        freshAddress = status.freshAddress,
                                        freshIndex = status.freshIndex,
                                        freshDerivationPath = path,
                                        collectionId = status.freshCollectionId,
                                        collectionName = status.freshCollectionLabel,
                                        pubKey = status.freshPubKey,
                                        originalIndex = status.originalIndex,
                                        reason = reason,
                                        sameCollectionAsFrom = (fromId != null && fromId == status.freshCollectionId),
                                        farAheadWarning = farAhead,
                                        originalChain = status.originalChain,
                                        originalWhirlpool = status.originalWhirlpool,
                                        originalCollectionId = status.originalCollectionId,
                                        originalCollectionName = status.originalCollectionLabel,
                                        detailReason = status.reason,
                                    )
                                    if (status.freshness != FreshnessState.CONFIRMED) {
                                        updateBatchRow(rowId) { it.copy(freshnessUnconfirmed = status.freshCollectionLabel) }
                                    }
                                    val oldBatchEntry = pendingBatchOwnOldAddresses.remove(rowId)
                                    if (oldBatchEntry != null) {
                                        appendDraftRestoreChange(DraftRestoreChange.PaymentAddressSwapped(oldBatchEntry.second))
                                    }
                                }
                                is DestinationSwapStatus.KeptOriginal -> {
                                    updateBatchRow(rowId) {
                                        it.copy(
                                            keptUsedAddress = status.originalAddress,
                                            keptViaReentry = it.keptViaReentry || status.keptViaReentry,
                                            keptSwapInfo = it.keptSwapInfo ?: it.swapInfo ?: BatchRowSwapInfo(
                                                originalAddress = status.originalAddress,
                                                originalIndex = status.originalIndex,
                                                originalCollectionId = status.originalCollectionId,
                                                originalCollectionName = status.originalCollectionLabel,
                                                reason = BatchSwapReason.USED,
                                                detailReason = status.reason,
                                                originalChain = status.originalChain,
                                                originalWhirlpool = status.originalWhirlpool,
                                                fromBip21Request = status.fromBip21Request,
                                            ),
                                            ownCollectionId = first?.collectionId ?: it.ownCollectionId,
                                            ownCollectionName = first?.let { m -> collections.firstOrNull { c -> c.id == m.collectionId }?.collectionLabel } ?: it.ownCollectionName,
                                            ownPubKey = first?.pubKey ?: it.ownPubKey,
                                            ownVerified = true,
                                        )
                                    }
                                }
                                is DestinationSwapStatus.WarningOnly -> {
                                    updateBatchRow(rowId) {
                                        if (status.kind == DestinationWarningKind.EXTERNAL_USED) {
                                            it.copy(externalUsedInRecords = true)
                                        } else {
                                            it.copy(
                                                ownCollectionId = first?.collectionId,
                                                ownCollectionName = first?.let { m -> collections.firstOrNull { c -> c.id == m.collectionId }?.collectionLabel },
                                                ownPubKey = first?.pubKey,
                                                ownReceiveIndex = first?.index,
                                                ownVerified = true,
                                                sameCollectionAsFrom = (fromId != null && fromId == first?.collectionId),
                                                batchWarning = status,
                                            )
                                        }
                                    }
                                }
                                DestinationSwapStatus.Unchanged -> {
                                    if (first != null) {
                                        updateBatchRow(rowId) {
                                            it.copy(
                                                ownCollectionId = first.collectionId,
                                                ownCollectionName = collections.firstOrNull { c -> c.id == first.collectionId }?.collectionLabel,
                                                ownPubKey = first.pubKey,
                                                ownReceiveIndex = first.index,
                                                ownVerified = true,
                                                sameCollectionAsFrom = (fromId != null && fromId == first.collectionId),
                                                batchWarning = null,
                                            )
                                        }
                                    } else {
                                        updateBatchRow(rowId) { it.copy(externalUsedInRecords = false) }
                                    }
                                }
                            }
                            needsPrepare = true
                        }
                    } finally {
                        if (needsPrepare) prepareSpend()
                    }
                }
                if (!retry) break
                val previousSwap = currentStatus as? DestinationSwapStatus.AutoSwapped ?: break
                val pub = lateSwapTarget(previousSwap)
                val holders = readOwnOutputCollections().flatMap { c ->
                    c.pubs.filter { it.pubKey == previousSwap.freshPubKey }.map { c.id to it }
                }
                val held = withContext(Dispatchers.Main) { batchHeldAddresses(rowId) }
                val keys = holders.map { it.first to it.second.pubKey }.distinct()
                val result = try {
                    if (pub == null) null else walkOwnFresh(
                        pub,
                        holders.maxOfOrNull { it.second.account_index } ?: pub.account_index,
                        keys,
                        exclude + held + retryExcluded + addr,
                        activeIsTestnet,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "batch swap retry failed")
                    null
                }
                val found = (result?.first as? FreshWalk.Found)?.takeIf { result?.second == true }
                currentStatus = if (found != null && pub != null) {
                    val pubKeys = (keys.map { it.second } + pub.pubKey).distinct()
                    previousSwap.copy(
                        freshAddress = found.address,
                        freshIndex = found.index,
                        freshness = currentFreshnessState(pubKeys),
                        lastGoodSync = lastGoodSyncOf(pubKeys),
                    )
                } else {
                    DestinationSwapStatus.WarningOnly(
                        address = addr,
                        kind = DestinationWarningKind.NO_FRESH_ADDRESS,
                        collectionLabels = listOf(previousSwap.originalCollectionLabel),
                        whirlpool = previousSwap.originalWhirlpool,
                        chain = previousSwap.originalChain,
                        index = previousSwap.originalIndex,
                    )
                }
            }
        }
    }

    private suspend fun isAddressUsedInLocalRecords(
        addr: String,
        params: org.bitcoinj.core.NetworkParameters,
        collections: List<PubKeyCollection>,
    ): Boolean {
        val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
        if (RecentlyPaidOwnAddresses.containsAddress(network, addr, params)) return true
        return try {
            val labelled = labelRepository.labelledAddrRefs()
            if (addr in labelled || addr.lowercase() in labelled) return true
            collections.any { c ->
                c.pubs.any { p ->
                    txDao.getAllForPub(c.id, p.pubKey).any { tx ->
                        tx.out.any { out -> out.addr.equals(addr, ignoreCase = true) }
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveFreshAddressForBatchRow(
        rowId: Long,
        collectionId: String,
        pubKeyStr: String,
        reason: BatchSwapReason?,
        originalIndex: Int?,
        clearKept: Boolean = false,
    ) {
        batchRowCheckJobs.remove(rowId)?.cancel()
        val collections = readOwnOutputCollections()
        val col = collections.firstOrNull { it.id == collectionId } ?: return
        var pub = col.pubs.firstOrNull { it.pubKey == pubKeyStr } ?: return
        var collectionId = collectionId
        // Whirlpool accounts and single watched addresses never supply a fresh
        // address. Walk the Deposit account of the same type instead, and when
        // there is none, leave the row as it is and warn.
        if (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey))) {
            val form = ownScriptFormOf(pub.type)
            val deposit = form?.let { depositFor(col, pub, it, SentinelState.isTestNet()) }
            if (deposit == null) {
                if (reason != null) {
                    updateBatchRow(rowId) {
                        it.copy(
                            cannotSwapReason = if (pub.type == AddressTypes.ADDRESS) {
                                "This is a single watched address, so there is no fresh address to swap in."
                            } else {
                                "No Deposit account of this address type, so there is no fresh address to swap in."
                            },
                        )
                    }
                    prepareSpend()
                }
                return
            }
            pub = deposit
        }
        val pubKeyStr = pub.pubKey
        val colName = col.collectionLabel.ifBlank { col.id }
        val fromId = selectedCollectionId()
        val stateNow = _batchState.value ?: return
        val exclude = HashSet<String>().apply {
            addAll(stateNow.heldOwnAddresses(excludingRowId = rowId))
            addAll(OwnAddressReservations.heldByOthers(self = ownAddressClaim, selfMulti = batchAddressClaim))
        }
        val holders = collections.flatMap { c ->
            c.pubs.filter { it.pubKey == pubKeyStr }.map { c.id to it }
        }
        val startIndex = holders.maxOfOrNull { it.second.account_index } ?: pub.account_index
        val historyKeys = holders.map { it.first to it.second.pubKey }
        val activeIsTestnet = SentinelState.isTestNet()

        batchRowCheckJobs[rowId] = viewModelScope.launch(Dispatchers.Default) {
            var retryExcluded: Set<String> = emptySet()
            var retryHeld: Set<String> = emptySet()
            while (true) {
                val (walk, verified) = walkOwnFresh(
                    pub = pub,
                    start = startIndex,
                    historyKeys = historyKeys,
                    exclude = exclude + retryExcluded + retryHeld,
                    activeIsTestnet = activeIsTestnet,
                )
                var retry = false
                var needsPrepare = false
                withContext(Dispatchers.Main) {
                    try {
                        OwnAddressReservations.commit {
                            coroutineContext.ensureActive()
                            val latest = _batchState.value ?: return@withContext
                            if (walk is FreshWalk.Found && batchAddressTaken(rowId, walk.address)) {
                                if (latest.rows.none { it.id == rowId }) return@commit
                                retryExcluded = retryExcluded + walk.address
                                retryHeld = batchHeldAddresses(rowId)
                                retry = true
                                return@commit
                            }
                            when (walk) {
                                is FreshWalk.Found -> {
                                    val farAhead = (walk.index - startIndex) > BatchReducer.FAR_AHEAD_GAP_THRESHOLD
                                    val path = com.samourai.sentinel.util.receivePathFor(
                                        pub.copy(account_index = walk.index),
                                        activeIsTestnet,
                                    )
                                    var nextState = when {
                                        reason != null -> BatchReducer.applyAutoSwap(
                                            state = latest,
                                            rowId = rowId,
                                            freshAddress = walk.address,
                                            freshIndex = walk.index,
                                            freshDerivationPath = path,
                                            collectionId = collectionId,
                                            collectionName = colName,
                                            pubKey = pubKeyStr,
                                            originalIndex = originalIndex,
                                            reason = reason,
                                            sameCollectionAsFrom = (fromId != null && fromId == collectionId),
                                            farAheadWarning = farAhead,
                                        )
                                        clearKept -> BatchReducer.useFreshAfterKeep(
                                            state = latest,
                                            rowId = rowId,
                                            freshAddress = walk.address,
                                            freshIndex = walk.index,
                                            freshDerivationPath = path,
                                            farAheadWarning = farAhead,
                                        )
                                        else -> latest.copy(
                                            rows = latest.rows.map { r ->
                                                if (r.id == rowId) {
                                                    r.copy(
                                                        address = walk.address,
                                                        ownCollectionId = collectionId,
                                                        ownCollectionName = colName,
                                                        ownPubKey = pubKeyStr,
                                                        ownReceiveIndex = walk.index,
                                                        ownDerivationPath = path,
                                                        ownVerified = verified,
                                                        sameCollectionAsFrom = (fromId != null && fromId == collectionId),
                                                        farAheadWarning = farAhead,
                                                        invalidAddress = false,
                                                        wrongNetwork = false,
                                                    )
                                                } else r
                                            }
                                        )
                                    }
                                    val oldBatchEntry = pendingBatchOwnOldAddresses.remove(rowId)
                                    if (reason == null && !clearKept && oldBatchEntry != null && verified) {
                                        val rowBefore = nextState.rows.firstOrNull { it.id == rowId }
                                        val origin = rowBefore?.restoredSwapOrigin
                                        if (oldBatchEntry.first != walk.address) {
                                            // Restored own row moved on because its address was used while away.
                                            nextState = BatchReducer.applyAutoSwap(
                                                state = nextState,
                                                rowId = rowId,
                                                freshAddress = walk.address,
                                                freshIndex = walk.index,
                                                freshDerivationPath = path,
                                                collectionId = collectionId,
                                                collectionName = colName,
                                                pubKey = pubKeyStr,
                                                originalIndex = rowBefore?.ownReceiveIndex,
                                                reason = BatchSwapReason.RESTORED_TAKEN,
                                                sameCollectionAsFrom = (fromId != null && fromId == collectionId),
                                                farAheadWarning = farAhead,
                                            ).let { st ->
                                                st.copy(rows = st.rows.map { r ->
                                                    if (r.id == rowId && r.swapInfo != null && origin == null) {
                                                        r.copy(swapInfo = r.swapInfo.copy(
                                                            originalAddress = oldBatchEntry.first,
                                                            reason = BatchSwapReason.RESTORED_TAKEN,
                                                        ))
                                                    } else r
                                                })
                                            }
                                            appendDraftRestoreChange(DraftRestoreChange.PaymentAddressSwapped(oldBatchEntry.second))
                                        } else if (origin != null && rowBefore != null) {
                                            // Still the fresh address from an earlier swap: show that card again.
                                            nextState = nextState.copy(rows = nextState.rows.map { r ->
                                                if (r.id == rowId) r.copy(swapInfo = origin, restoredSwapOrigin = null) else r
                                            })
                                        }
                                    }
                                    _batchState.value = nextState
                                    needsPrepare = true
                                }
                                is FreshWalk.Exhausted -> {
                                    updateBatchRow(rowId) {
                                        it.copy(
                                            // When swapping an already-entered address, warn only instead of blocking Compose.
                                            ownVerified = reason != null && it.address.isNotBlank(),
                                            cannotSwapReason = "No unused address found within 100 indexes.",
                                        )
                                    }
                                    needsPrepare = true
                                }
                            }
                        }
                    } finally {
                        if (needsPrepare) prepareSpend()
                    }
                }
                if (!retry) break
            }
        }
    }

    private fun updateBatchRow(rowId: Long, transform: (BatchPaymentRow) -> BatchPaymentRow) {
        val current = _batchState.value ?: return
        _batchState.value = current.copy(
            rows = current.rows.map { if (it.id == rowId) transform(it) else it }
        )
    }

    // =========================================================================
    // #763: Session draft capture, restore with revalidation, and quick clear
    // =========================================================================

    private fun appendDraftRestoreChange(change: DraftRestoreChange) {
        val current = _draftRestoreChanges.value.orEmpty()
        if (change !in current) {
            _draftRestoreChanges.value = current + change
        }
    }

    private fun revalidatePendingDraftCoins() {
        val pinned = pendingDraftPinnedOutpoints ?: return
        pendingDraftPinnedOutpoints = null
        when (DraftCoinRevalidation.evaluate(pinned, utxos) { UtxoMetaUtil.has(it) }) {
            DraftCoinRevalidation.Outcome.NONE_PINNED -> Unit
            DraftCoinRevalidation.Outcome.ALL_AVAILABLE -> {
                _pinnedOutpoints.value = pinned
            }
            DraftCoinRevalidation.Outcome.SOME_UNAVAILABLE -> {
                _pinnedOutpoints.value = emptySet()
                appendDraftRestoreChange(DraftRestoreChange.SomeCoinsUnavailable)
            }
            DraftCoinRevalidation.Outcome.ALL_UNAVAILABLE -> {
                _pinnedOutpoints.value = emptySet()
                appendDraftRestoreChange(DraftRestoreChange.AllCoinsUnavailable)
            }
        }
    }

    internal fun captureDraft(
        sourceCollectionId: String,
        sourceCollectionName: String,
        singleLabel: String,
        feeChoice: DraftFeeChoice,
    ): SendDraft {
        val fromKey = currentSourcePubKey?.pubKey.orEmpty()
        val fromLabel = currentSourcePubKey?.label.orEmpty()
        val pinned = _pinnedOutpoints.value ?: emptySet()
        return if (isBatchMode()) {
            val rows = _batchState.value?.rows.orEmpty()
            val payments = rows.map { r ->
                val ownTarget = if (r.ownCollectionId != null && r.ownPubKey != null) {
                    DraftOwnTarget(
                        collectionId = r.ownCollectionId,
                        collectionName = r.ownCollectionName,
                        pubKey = r.ownPubKey,
                        lastAddress = r.address.ifBlank { null },
                    )
                } else {
                    null
                }
                DraftPayment(
                    address = r.address,
                    amountSats = r.amountSats,
                    isMax = r.isMax,
                    label = r.label,
                    entrySource = r.entrySource,
                    ownTarget = ownTarget,
                    keptUsedAddress = r.keptUsedAddress,
                    keptViaReentry = r.keptViaReentry,
                    swappedFromAddress = (r.swapInfo ?: r.keptSwapInfo ?: r.restoredSwapOrigin)?.originalAddress,
                    fromBip21Request = r.fromBip21Request || (r.swapInfo?.fromBip21Request == true),
                    batchRowId = r.id,
                )
            }
            SendDraft(
                sourceCollectionId = sourceCollectionId,
                sourceCollectionName = sourceCollectionName,
                fromPubKey = fromKey,
                fromPubLabel = fromLabel,
                isBatchMode = true,
                payments = payments,
                feeChoice = feeChoice,
                pinnedOutpoints = pinned,
                acceptedFoldedFeeSats = acceptedFoldedFeeSats,
                psbtExportedOrShared = psbtExportedOrShared,
            )
        } else {
            val own = destination as? Destination.Own
            val ownTarget = own?.let {
                val colName = try {
                    collectionRepository.findById(it.collectionId)?.collectionLabel
                } catch (_: Exception) {
                    null
                }
                DraftOwnTarget(
                    collectionId = it.collectionId,
                    collectionName = colName,
                    pubKey = it.pubKey,
                    lastAddress = it.freshAddress.ifBlank { null },
                )
            }
            val singlePayment = DraftPayment(
                address = address,
                amountSats = if (spendAll) preMaxAmountSats else enteredAmountSats.takeIf { it > 0L },
                isMax = spendAll,
                label = singleLabel,
                entrySource = if (own != null) BatchEntrySource.PICKED else BatchEntrySource.TYPED,
                ownTarget = ownTarget,
                keptUsedAddress = keptUsedAddress,
                swappedFromAddress = (_destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped)?.originalAddress
                    ?: (_destinationSwapStatus.value as? DestinationSwapStatus.KeptOriginal)?.originalAddress
                        ?.takeIf { keptUsedAddress == null },
                fromBip21Request = singleFromBip21Request ||
                    (_destinationSwapStatus.value as? DestinationSwapStatus.AutoSwapped)?.fromBip21Request == true,
            )
            SendDraft(
                sourceCollectionId = sourceCollectionId,
                sourceCollectionName = sourceCollectionName,
                fromPubKey = fromKey,
                fromPubLabel = fromLabel,
                isBatchMode = false,
                payments = listOf(singlePayment),
                feeChoice = feeChoice,
                pinnedOutpoints = pinned,
                acceptedFoldedFeeSats = acceptedFoldedFeeSats,
                psbtExportedOrShared = psbtExportedOrShared,
            )
        }
    }

    /**
     * #763: restore a session draft by replaying intent through normal validation.
     * Always invalidates any reviewed snapshot first.
     */
    internal fun restoreDraft(draft: SendDraft) {
        invalidateReviewedSnapshot()
        job?.cancel()
        ownDestinationJob?.cancel()
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        batchRowCheckJobs.values.forEach { it.cancel() }
        batchRowCheckJobs.clear()
        pendingSingleOwnOldAddress = null
        pendingBatchOwnOldAddresses.clear()
        _draftRestoreChanges.value = emptyList()
        _reusedAddress.value = null
        _destinationSwapStatus.value = DestinationSwapStatus.Unchanged
        _autoSwapAdvisory.value = null
        clearOwnFreshness()

        psbtExportedOrShared = draft.psbtExportedOrShared
        if (draft.psbtExportedOrShared) {
            appendDraftRestoreChange(DraftRestoreChange.AlreadyPreparedForSigning)
        }
        acceptedFoldedFeeSats = draft.acceptedFoldedFeeSats
        pendingDraftFoldedFeeSats = draft.acceptedFoldedFeeSats

        if (draft.pinnedOutpoints.isNotEmpty()) {
            pendingDraftPinnedOutpoints = draft.pinnedOutpoints
            if (lastRawUtxos.isNotEmpty()) {
                revalidatePendingDraftCoins()
            }
        } else {
            pendingDraftPinnedOutpoints = null
            _pinnedOutpoints.value = emptySet()
        }

        if (draft.isBatchMode) {
            address = ""
            destination = Destination.External("")
            enteredAmountSats = 0L
            amountSats = 0L
            preMaxAmountSats = null
            spendAll = false
            _spendAllSentSats.value = null
            keptUsedAddress = null

            val fromId = currentSourceCollectionId
            val savedIds = draft.payments.map { it.batchRowId }
            val keepIds = savedIds.all { it != null && it > 0L } && savedIds.toSet().size == savedIds.size
            val rows = draft.payments.mapIndexed { idx, p ->
                val rowId = if (keepIds) p.batchRowId!! else (idx + 1).toLong()
                BatchPaymentRow(
                    id = rowId,
                    address = p.address,
                    amountSats = p.amountSats,
                    label = p.label,
                    isMax = p.isMax,
                    entrySource = p.entrySource,
                    ownCollectionId = p.ownTarget?.collectionId,
                    ownCollectionName = p.ownTarget?.collectionName,
                    ownPubKey = p.ownTarget?.pubKey,
                    sameCollectionAsFrom = (fromId != null && fromId == p.ownTarget?.collectionId),
                    keptUsedAddress = p.keptUsedAddress,
                    keptViaReentry = p.keptViaReentry,
                    fromBip21Request = p.fromBip21Request,
                    restoredSwapOrigin = p.swappedFromAddress?.takeIf { p.keptUsedAddress == null }?.let { origin ->
                        BatchRowSwapInfo(
                            originalAddress = origin,
                            originalIndex = null,
                            originalCollectionId = p.ownTarget?.collectionId,
                            originalCollectionName = p.ownTarget?.collectionName,
                            reason = BatchSwapReason.RESTORED_TAKEN,
                            fromBip21Request = p.fromBip21Request,
                        )
                    },
                )
            }
            _batchState.value = BatchSendState(
                rows = rows,
                nextRowId = (rows.maxOfOrNull { it.id } ?: 0L) + 1L,
            )
            draft.payments.forEachIndexed { idx, p ->
                val row = rows[idx]
                val ownTarget = p.ownTarget
                if (ownTarget != null && p.keptUsedAddress == null) {
                    val col = try { collectionRepository.findById(ownTarget.collectionId) } catch (_: Exception) { null }
                    val pub = col?.pubs?.firstOrNull { it.pubKey == ownTarget.pubKey }
                    if (pub != null) {
                        if (!ownTarget.lastAddress.isNullOrBlank()) {
                            pendingBatchOwnOldAddresses[row.id] = ownTarget.lastAddress to row.displayName(idx + 1)
                        }
                        setBatchRowOwnDestination(row.id, ownTarget.collectionId, pub)
                    } else if (p.address.isNotBlank()) {
                        inspectBatchRowAddressAsync(row.id, p.address)
                    }
                } else if (p.address.isNotBlank()) {
                    inspectBatchRowAddressAsync(row.id, p.address)
                }
            }
            // Restoring an own-wallet destination clears the fold as an edit would.
            // Keep the saved acceptance until the recomposed transaction checks it.
            acceptedFoldedFeeSats = draft.acceptedFoldedFeeSats
            pendingDraftFoldedFeeSats = draft.acceptedFoldedFeeSats
            prepareSpend()
        } else {
            _batchState.value = BatchSendState()
            _batchValidation.value = null
            _batchMaxComputedSats.value = null
            _batchStaleAdvisory.value = null

            val payment = draft.payments.firstOrNull() ?: DraftPayment()
            keptUsedAddress = payment.keptUsedAddress
            preMaxAmountSats = payment.amountSats
            spendAll = payment.isMax
            _spendAllSentSats.value = null
            enteredAmountSats = payment.amountSats ?: 0L
            amountSats = enteredAmountSats

            val ownTarget = payment.ownTarget
            if (ownTarget != null && payment.keptUsedAddress == null) {
                val col = try { collectionRepository.findById(ownTarget.collectionId) } catch (_: Exception) { null }
                val pub = col?.pubs?.firstOrNull { it.pubKey == ownTarget.pubKey }
                if (pub != null) {
                    pendingSingleOwnOldAddress = ownTarget.lastAddress?.takeIf { it.isNotBlank() }
                    pendingSingleSwapOrigin = payment.swappedFromAddress
                    pendingSingleFromBip21 = payment.fromBip21Request
                    if (pub.type == AddressTypes.ADDRESS || !isPlainAccount(accountNumberOf(pub.pubKey))) {
                        // Check the saved account against its collection before
                        // restoring: Whirlpool and watched addresses never supply
                        // a fresh address.
                        pendingSingleOwnOldAddress = pendingSingleOwnOldAddress
                            ?: payment.address.takeIf { it.isNotBlank() }
                        val deposit = depositForOwnDestination(col, pub)
                        startRedirectedOwnWalk(ownTarget.collectionId, pub, col, deposit)
                    } else {
                        setOwnDestination(ownTarget.collectionId, pub)
                    }
                } else {
                    setDestinationAddress(payment.address)
                }
            } else {
                setDestinationAddress(payment.address)
            }
            // Restore Max & small-change acceptance after setDestinationAddress cleared acceptance.
            if (payment.isMax) {
                spendAll = true
            }
            acceptedFoldedFeeSats = draft.acceptedFoldedFeeSats
            pendingDraftFoldedFeeSats = draft.acceptedFoldedFeeSats
            prepareSpend()
        }
    }

    /**
     * #763: immediately clear the compose form, release all own-address
     * reservations, drop any small-change fold or coin pins, and
     * invalidate any reviewed snapshot.
     */
    internal fun clearComposeForm() {
        invalidateReviewedSnapshot()
        job?.cancel()
        ownDestinationJob?.cancel()
        recomposeJob?.cancel()
        ownOutputWarmJob?.cancel()
        ownOutputWarmJob = null
        ownOutputWarmAddress = null
        batchRowCheckJobs.values.forEach { it.cancel() }
        batchRowCheckJobs.clear()

        address = ""
        destination = Destination.External("")
        enteredAmountSats = 0L
        amountSats = 0L
        preMaxAmountSats = null
        spendAll = false
        _spendAllSentSats.value = null
        keptUsedAddress = null
        psbtExportedOrShared = false
        destinationLabelDraft = null
        _reusedAddress.value = null
        _destinationSwapStatus.value = DestinationSwapStatus.Unchanged
        _autoSwapAdvisory.value = null
        clearOwnFreshness()

        pendingDraftPinnedOutpoints = null
        _pinnedOutpoints.value = emptySet()
        _pinnedTotal.value = null

        acceptedFoldedFeeSats = null
        pendingDraftFoldedFeeSats = null
        _smallChangeOffer.value = null
        _balanceCheck.value = null

        _batchState.value = BatchSendState()
        _batchValidation.value = null
        _batchMaxComputedSats.value = null
        _batchStaleAdvisory.value = null

        pendingSingleOwnOldAddress = null
        pendingBatchOwnOldAddresses.clear()
        _draftRestoreChanges.value = emptyList()

        prepareSpend()
    }

    private fun prepareBatchSpend(): Boolean {
        selectedUtxos.clear()
        val generation = ++spendGeneration
        verdictHeld = false

        val selection = CoinSelection.resolve(
            _pinnedOutpoints.value ?: emptySet(),
            utxos
        ) { UtxoMetaUtil.has(it) }
        _pinnedTotal.postValue((selection as? CoinSelection.Resolution.Pinned)?.totalSats)

        val state = _batchState.value ?: return block(SpendBlocker.BATCH_INCOMPLETE)
        val params = SentinelState.getNetworkParam()
        val isPostmix = isPostmixSourceAccount()

        val summary = BatchReducer.validate(
            state = state,
            isPostmixSource = isPostmix,
            isPostmixIncompatibleAddress = { isPostmixIncompatibleBatchAddress(it) },
            scriptKeyOf = { scriptKeySafe(it, params) },
            hasChangeOutput = !state.hasMax && acceptedFoldedFeeSats == null,
            smallChangeFolded = acceptedFoldedFeeSats != null,
        )
        _batchValidation.postValue(summary)

        if (summary.tenPaymentNeedsMax) {
            return block(SpendBlocker.BATCH_TEN_NEEDS_MAX)
        }
        if (summary.postmixRefusedRowIds.isNotEmpty()) {
            return block(SpendBlocker.BATCH_POSTMIX_UNSUPPORTED)
        }
        // Duplicate destinations warn and offer optional merge; they do not block Compose.
        if (summary.hasBlockingIssue) {
            return block(SpendBlocker.BATCH_INCOMPLETE)
        }
        if (!dojoPaired()) {
            return block(SpendBlocker.NO_DOJO)
        }
        if (utxos.isEmpty() || spendableSats() <= 0L) {
            return block(SpendBlocker.NO_FUNDS)
        }
        if (feeInvalid) {
            return block(SpendBlocker.INVALID_FEE)
        }

        val fixedSum = state.rows.filterNot { it.isMax }.sumOf { it.amountSats ?: 0L }
        val explicitInputs: List<Utxo>? = when (selection) {
            is CoinSelection.Resolution.Auto -> null
            is CoinSelection.Resolution.Blocked -> return block(SpendBlocker.SELECTION_BLOCKED)
            is CoinSelection.Resolution.Missing -> {
                if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
                    verdictHeld = true
                    _validSpend.postValue(false)
                    _minerFee.postValue("")
                    _composing.postValue(false)
                    return false
                }
                return block(SpendBlocker.SELECTION_MISSING)
            }
            is CoinSelection.Resolution.Pinned -> {
                if (fixedSum > selection.totalSats) {
                    return block(SpendBlocker.SELECTION_INSUFFICIENT)
                }
                selection.utxos
            }
        }
        if (explicitInputs == null && fixedSum > spendableSats()) {
            return block(SpendBlocker.INSUFFICIENT_FUNDS)
        }

        val payments = state.rows.map { row ->
            TransactionComposer.Payment(
                address = row.address.trim(),
                amountSats = if (row.isMax) 0L else (row.amountSats ?: 0L),
                spendAll = row.isMax,
            )
        }
        val request = BatchComposeRequest(
            payments = payments,
            paymentLabels = state.rows.map { it.label.trim() },
            explicitInputs = explicitInputs,
            selectedFee = selectedFee,
            acceptedFoldedFeeSats = acceptedFoldedFeeSats,
        )
        batchLastRequest = request

        job?.let { if (it.isActive) it.cancel() }
        _validSpend.value = false
        _composing.value = true
        block(SpendBlocker.COMPOSING)

        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val selectable = ArrayList<Utxo>(
                    utxosSelectableForSend(request.explicitInputs ?: utxos)
                        .filter { utxo -> !UtxoMetaUtil.has(utxo) }
                )
                val isValid = transactionComposer.composePayments(
                    inputUtxos = selectable,
                    payments = request.payments,
                    inputFee = request.selectedFee,
                    explicitSelection = request.explicitInputs != null,
                    acceptedFoldedFeeSats = request.acceptedFoldedFeeSats,
                )
                val composed = transactionComposer.getComposedPayments()
                val fee = transactionComposer.getComposedFeeSats()
                val maxSent = composed?.firstOrNull { it.spendAll }?.amountSats
                withContext(Dispatchers.Main) {
                    if (generation != spendGeneration) return@withContext
                    _composing.postValue(false)
                    if (SyncRoundSignal.isRoundInFlight) {
                        verdictHeld = true
                        _validSpend.postValue(false)
                        _minerFee.postValue("")
                        _roundNotice.postValue(R.string.send_syncing_input_note)
                        return@withContext
                    }
                    _roundNotice.postValue(null)
                    _batchMaxComputedSats.postValue(if (isValid) maxSent else null)
                    _minerFee.postValue(if (isValid && fee != null) formatFee(fee) else "")
                    _validSpend.postValue(isValid)
                    if (isValid) {
                        _spendBlocker.postValue(SpendBlocker.NONE)
                        publishBalanceAndSmallChange(hasMax = state.hasMax)
                    } else {
                        _spendBlocker.postValue(SpendBlocker.CANNOT_COMPOSE)
                        _balanceCheck.postValue(null)
                        _smallChangeOffer.postValue(null)
                    }
                }
            } catch (e: TransactionComposer.FeeLimitException) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(SpendBlocker.FEE_LIMIT_EXCEEDED)
                }
            } catch (e: TransactionComposer.ChangeIsDestinationException) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(SpendBlocker.CHANGE_IS_DESTINATION)
                }
            } catch (e: TransactionComposer.DuplicateDestinationException) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(SpendBlocker.BATCH_DUPLICATE_DESTINATION)
                }
            } catch (e: TransactionComposer.InsufficientSelectionException) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(SpendBlocker.SELECTION_INSUFFICIENT)
                }
            } catch (e: TransactionComposer.PrevTxException) {
                val reason = if (e.dojoUnreachable) SpendBlocker.DOJO_UNREACHABLE else SpendBlocker.PREV_TX_UNVERIFIED
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(reason)
                }
            } catch (e: com.samourai.sentinel.api.ApiService.ApiNotConfigured) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) block(SpendBlocker.NO_DOJO)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Batch compose failed")
                val dust = transactionComposer.getLastDustChangeCandidate()
                viewModelScope.launch(Dispatchers.Main) {
                    if (generation == spendGeneration) {
                        if (dust != null) {
                            publishDustSmallChangeOffer(dust)
                            block(SpendBlocker.CHANGE_IS_DUST)
                        } else {
                            block(SpendBlocker.CANNOT_COMPOSE)
                        }
                    }
                }
            }
        }
        return true
    }

    private companion object BatchVmConstants {
        const val HARDENED_ACCOUNT_OFFSET = 2147483648L
    }

    private class ReviewedPsbt(
        val bytes: ByteArray,
        val outpoints: Set<String>,
        val destination: String,
        /** #729: the label armed for this review, shown by the diagram until a broadcast stores it. */
        val pendingLabel: PendingDestinationLabel.Entry?,
        /** #730: the automatic offer this review pays, when the destination is a verified own pick. */
        val offer: ReviewedOffer?,
        /** #722: every payment address of a reviewed batch, captured with its bytes. */
        val batchPaymentAddresses: List<String>? = null,
    ) {
        /** Late reuse findings change only the advisory attached to these frozen bytes. */
        var lateSwap: DestinationSwapStatus.AutoSwapped? = null
        var lateOffer: ReviewedOffer? = null
        val lateBatch = LinkedHashMap<Long, LateBatchSwap>()
        /** #722: per-payment compose ordinals and labels for the shuffled review diagram. */
        var batchPayments: List<BatchPaymentDiagramInfo>? = null
        /** #722: exact small-change amount folded into the miner fee after explicit opt-in. */
        var foldedSmallChangeSats: Long? = null
    }
}

/**
 * #702/#704: true when [reason] must stay silent because a sync round
 * is still in flight and its table writes will re-land the verdict.
 * The pool-derived verdicts are held - the compose refusal and the
 * no-funds and insufficient-funds reads of the pool it is rewriting.
 * Every form error and every honest refusal, NO_DOJO included, speaks.
 */
internal fun shouldBeQuiet(reason: SendViewModel.SpendBlocker, roundInFlight: Boolean): Boolean {
    if (!roundInFlight) return false
    return reason == SendViewModel.SpendBlocker.CANNOT_COMPOSE ||
        reason == SendViewModel.SpendBlocker.NO_FUNDS ||
        reason == SendViewModel.SpendBlocker.INSUFFICIENT_FUNDS
}

/**
 * #612: the spendable total of [pool], the coins compose would be given.
 * A do-not-spend mark only removes a coin that is in [pool], so a mark on
 * a coin that has since been spent no longer lowers the figure.
 */
internal fun spendableTotal(pool: List<Utxo>, isBlocked: (Utxo) -> Boolean): Long =
    pool.filter { !isBlocked(it) }.sumOf { it.value ?: 0L }

/** #729: how often one walk may be redone because another screen took its address first. */
private const val MAX_WALK_RETRIES = 3
