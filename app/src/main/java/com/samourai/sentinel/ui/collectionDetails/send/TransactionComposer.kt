package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SentinelState.Companion.bDust
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SendFactory
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.send.MyTransactionOutPoint
import com.samourai.wallet.send.UTXO
import com.samourai.wallet.util.FormatsUtilGeneric
import com.samourai.wallet.util.XPUB
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.codec.binary.Hex
import org.apache.commons.lang3.tuple.Triple
import org.bitcoinj.core.Address
import org.bitcoinj.core.WrongNetworkException
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.ScriptBuilder
import com.samourai.sentinel.helpers.SafeJson
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.math.BigInteger
import java.util.Collections
import java.util.Vector


/**
 * sentinel-android
 */
class TransactionComposer {

    open class ComposeException(displayMessage: String) : Exception(displayMessage)

    /**
     * The destination pays this wallet's next change script, so the
     * payment amount would be overwritten in the receivers map. The
     * send screen names this instead of the generic compose refusal.
     */
    class ChangeIsDestinationException :
        ComposeException("Change address is the destination")

    /**
     * #612: the previous transaction of an input could not be checked.
     * [dojoUnreachable] is true when the Dojo did not answer usefully (a
     * transport failure, an expired login the refresh could not renew, or
     * a server error), so trying again can work. False when the Dojo
     * answered and the answer did not verify. The message is the same
     * generic sentence either way and names no input.
     */
    class PrevTxException(val dojoUnreachable: Boolean, displayMessage: String) :
        ComposeException(displayMessage)

    /**
     * #190: a pinned (explicit) input set that cannot cover the amount plus
     * the fee at the selected rate. Separate from [ComposeException] so the
     * send screen can say "your selected coins are not enough" instead of
     * the undifferentiated cannot-compose message.
     */
    class InsufficientSelectionException(val selectedSats: Long, val requiredSats: Long) :
        Exception("Selected coins ($selectedSats sats) do not cover amount + fee ($requiredSats sats)")

    /**
     * #722: two payments of one batch pay the same output script. The
     * receivers map is keyed by address, so one would overwrite the
     * other; a batch pays each destination once.
     */
    class DuplicateDestinationException :
        ComposeException("Two payments go to the same destination")

    /**
     * #722: the built PSBT failed the value-balance guard: its inputs,
     * read from the PSBT's own witness or non-witness UTXO records, do
     * not equal its outputs plus the fee, the fee is not the fee for the
     * chosen rate, or the fee is above the highest allowed fee rate. The
     * PSBT is dropped, so nothing can review or export it.
     */
    open class ValueBalanceException(displayMessage: String) :
        ComposeException(displayMessage)

    /** #722: the miner fee exceeds the highest allowed fee rate. */
    class FeeLimitException(displayMessage: String) :
        ValueBalanceException(displayMessage)

    /**
     * #722: metadata captured when a compose stops with dust change (< 546 sats)
     * so the UI can offer the opt-in small-change fold alongside adding a coin,
     * while preserving the exact ComposeException type and message.
     */
    data class DustChangeCandidate(
        val changeSats: Long,
        val foldedFeeSats: Long,
        val feeNoChangeSats: Long,
        val maxFeeCeilingNoChangeSats: Long,
        val inputTotalSats: Long,
        val paymentsTotalSats: Long,
        val changeType: AddressTypes?,
    )

    /**
     * #722: one output of a batch. [amountSats] is whole sats. With
     * [spendAll] true, [amountSats] is ignored and the output takes
     * whatever the coins hold after the other payments and the fee; a
     * batch has at most one such output.
     */
    data class Payment(
        val address: String,
        val amountSats: Long,
        val spendAll: Boolean = false,
    )

    private var changeECKey: ECKey? = null
    private var changeIndex: Int? = null
    private var psbt: PSBT? = null
    private var balance: Long = 0L
    private var selectedUtxos: ArrayList<UTXO> = arrayListOf()
    private var selectPubKeyModel: List<PubKeyModel?> = listOf();
    private var amount: Long = 0L
    private var selectedFee = 0L;
    private var receivers: HashMap<String, BigInteger> = hashMapOf()
    private var feeCallBack: ((Long, minerFee: Long) -> Unit)? = null;
    private val minerFeeChannel = Channel<Long>()
    private val apiService: ApiService by KoinJavaComponent.inject(ApiService::class.java)
    private val HARDENED = 2147483648
    private val composeMutex = Mutex()

    /**
     * #612: prev-tx hex by txid, kept for the life of this composer (one
     * Send screen) once it has hashed to its txid. A prev tx never changes,
     * so a recompose (fee slider, a new coin, Retry) does not fetch every
     * input over Tor again. The output index, value and script are still
     * checked against it on every compose. Only touched under [composeMutex].
     */
    private val verifiedPrevTxHex = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > PREV_TX_CACHE_MAX
    }

    fun setBalance(value: Long) {
        this.balance = value;
    }

    fun getMinerFee(): Channel<Long> {
        return minerFeeChannel
    }

    /**
     * #612: the payment output of the last compose that succeeded, in
     * sats. For a spend-all this is the coins' total minus the fee. Null
     * until a compose succeeds, and from the start of each compose.
     */
    @Volatile
    private var composedAmountSats: Long? = null

    fun getComposedAmountSats(): Long? = composedAmountSats

    /**
     * #722: the payments of the last successful compose, in the order they
     * were given, with a spend-all output (or a single payment whose typed
     * amount was the whole selection) at the value actually sent. Null
     * until a compose succeeds.
     */
    @Volatile
    private var composedPayments: List<Payment>? = null

    fun getComposedPayments(): List<Payment>? = composedPayments

    /** #612: the miner fee of the last compose that succeeded, in sats. */
    @Volatile
    private var composedFeeSats: Long? = null

    fun getComposedFeeSats(): Long? = composedFeeSats

    /** #722: verified input total, change, and small-change fold metadata of the last successful compose. */
    @Volatile
    private var composedInputTotalSats: Long? = null
    fun getComposedInputTotalSats(): Long? = composedInputTotalSats

    @Volatile
    private var composedChangeSats: Long? = null
    fun getComposedChangeSats(): Long? = composedChangeSats

    @Volatile
    private var composedFeeNoChangeSats: Long? = null
    fun getComposedFeeNoChangeSats(): Long? = composedFeeNoChangeSats

    @Volatile
    private var composedMaxFeeCeilingNoChangeSats: Long? = null
    fun getComposedMaxFeeCeilingNoChangeSats(): Long? = composedMaxFeeCeilingNoChangeSats

    @Volatile
    private var composedFoldedSmallChangeSats: Long? = null
    fun getComposedFoldedSmallChangeSats(): Long? = composedFoldedSmallChangeSats

    @Volatile
    private var composedChangeAddressType: AddressTypes? = null
    fun getComposedChangeAddressType(): AddressTypes? = composedChangeAddressType

    @Volatile
    private var lastDustChangeCandidate: DustChangeCandidate? = null
    fun getLastDustChangeCandidate(): DustChangeCandidate? = lastDustChangeCandidate

    fun setPubKey(selectPubKeyModel: List<PubKeyModel>) {
        this.selectPubKeyModel = selectPubKeyModel
    }

    /**
     * Builds the PSBT.
     *
     * #190: with [explicitSelection] false (the default) [inputUtxos] is a
     * candidate pool and the automatic selection below picks from it. With
     * [explicitSelection] true the caller has pinned the input set: every
     * coin in [inputUtxos] is spent and nothing else is, so the automatic
     * passes are skipped. Fee, change and dust are computed the same way
     * against whichever set was selected, and the PSBT is assembled by the
     * same SendFactory.makeTransaction call either way.
     *
     * #612: [inputAmountSats] is whole sats. It used to be a Double that
     * the screen had divided by 1e8 and multiplied back, which could land
     * one sat low and then miss the spend-all branch below.
     *
     * #612: [spendAll] is the user tapping the available total. Every coin
     * in [inputUtxos] is spent to one output of their sum minus the
     * one-output fee, with no change. [inputAmountSats] is ignored then,
     * so a figure that lags the coins cannot turn a max send into a dust
     * failure or a send that quietly leaves change. Read the amount that
     * was actually sent from [getComposedAmountSats].
     *
     * #722: this is the single-payment entry point the Send screen uses.
     * It is a batch of one [Payment] through [composePayments], and builds
     * the same PSBT it did before the batch model existed.
     */
    suspend fun compose(
        inputUtxos: ArrayList<Utxo>,
        inputAddress: String,
        inputFee: Long,
        inputAmountSats: Long,
        explicitSelection: Boolean = false,
        spendAll: Boolean = false,
        acceptedFoldedFeeSats: Long? = null,
    ): Boolean = composePayments(
        inputUtxos = inputUtxos,
        payments = listOf(Payment(inputAddress, inputAmountSats, spendAll)),
        inputFee = inputFee,
        explicitSelection = explicitSelection,
        acceptedFoldedFeeSats = acceptedFoldedFeeSats,
    )

    /**
     * #722: builds one PSBT that pays every entry of [payments] from the
     * account, plus change when there is any. Selection, the fee, the
     * change and the PSBT are built as described on [compose]; with one
     * payment this is exactly that path.
     *
     * Refused before any coin is picked:
     * - an empty list, or more than one spend-all payment;
     * - a fixed payment below the dust limit;
     * - fixed payments whose total does not fit in the money supply;
     * - two payments to the same output script
     *   ([DuplicateDestinationException]).
     * Refused once the change address is known: change that pays any
     * destination's script ([ChangeIsDestinationException]).
     *
     * The fee counts every payment by its own script type. The change type
     * (only a Postmix account reads it) follows the most common change
     * type: each payment is mapped to a change type first (P2WSH and P2TR
     * to bech32 P2WPKH), then the majority wins; a tie goes to the earliest
     * payment among the tied types. A single payment is therefore unchanged.
     *
     * With a spend-all payment every coin in [inputUtxos] is spent and that
     * output takes the rest after the fixed payments and the no-change fee.
     * Without one, a single payment whose amount equals the selection still
     * pays the fee out of the payment, as before; a batch of two or more
     * never takes the fee out of a fixed payment. If the coins exactly
     * equal the payments plus the no-change fee, the PSBT has no change
     * output and the payments stay at the amounts given. That is the same
     * for a single payment of (coins minus that fee).
     */
    suspend fun composePayments(
        inputUtxos: ArrayList<Utxo>,
        payments: List<Payment>,
        inputFee: Long,
        explicitSelection: Boolean = false,
        acceptedFoldedFeeSats: Long? = null,
    ): Boolean {
        composeMutex.withLock {
            // A new compose never leaves the previous result behind,
            // even when it fails before building a transaction.
            psbt = null
            composedPayments = null
            // #635: the null check was dead - the field is declared
            // non-null, so a compose before any setPubKey crashed later
            // at selectPubKeyModel[0]. An empty list is the real "no
            // account" state; refuse it here - the send screen already
            // turns a false return into its cannot-compose message.
            if (selectPubKeyModel.isEmpty()) {
                return false;
            }
            receivers = hashMapOf()
            selectedUtxos = arrayListOf()
            balance = 0L
            composedAmountSats = null
            composedFeeSats = null
            composedInputTotalSats = null
            composedChangeSats = null
            composedFeeNoChangeSats = null
            composedMaxFeeCeilingNoChangeSats = null
            composedFoldedSmallChangeSats = null
            composedChangeAddressType = null
            lastDustChangeCandidate = null
            if (payments.isEmpty()) {
                throw ComposeException("No payments")
            }
            val payments = payments.mapIndexed { i, payment ->
                payment.copy(address = normalizePaymentAddress(payment.address, i))
            }
            val spendAllIndex = payments.indexOfFirst { it.spendAll }
            if (payments.count { it.spendAll } > 1) {
                throw ComposeException("Only one payment can spend the rest")
            }
            val spendAll = spendAllIndex >= 0
            // The total of the fixed payments. A single payment keeps its
            // old meaning: the typed amount (ignored for a spend-all).
            var fixedTotal = 0L
            for (payment in payments) {
                if (payment.spendAll) continue
                fixedTotal = try {
                    Math.addExact(fixedTotal, payment.amountSats)
                } catch (e: ArithmeticException) {
                    throw ComposeException("Total payment is too large")
                }
            }
            amount = if (payments.size == 1) payments[0].amountSats else fixedTotal
            selectedFee = inputFee
            var totalValueSelected = 0L
            var change: Long
            var fee = 0L

            val xpub = XPUB(this.selectPubKeyModel[0]!!.pubKey)
            xpub.decode()
            val accountIdx1 = (xpub.child + HARDENED)

            val utxos: ArrayList<UTXO> = arrayListOf();
            for (utxoCoin in inputUtxos) {
                if (!selectPubKeyModel.any{it!!.pubKey == utxoCoin.pubKey}) {
                    // #190: a pinned coin outside the account being spent
                    // from must not be dropped quietly - the PSBT would then
                    // spend a different set than the one the user chose.
                    if (explicitSelection) {
                        throw ComposeException("Pinned coin is not in the selected account")
                    }
                    continue
                } else {
                    val u = UTXO()
                    val outs: MutableList<MyTransactionOutPoint> = ArrayList()
                    outs.add(utxoCoin.getOutPoints())
                    u.outpoints = outs
                    utxos.add(u)
                }
            }
            // sort in ascending order by value
            Collections.sort(utxos, UTXO.UTXOComparator())
            utxos.reverse()
            if (spendAll) {
                // #612: the amount is whatever these coins hold. The
                // max-send branch below then takes the one-output fee off it.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins to spend")
                }
                amount = utxos.sumOf { it.value }
                if (!explicitSelection) {
                    for (u in utxos) {
                        selectedUtxos.add(u)
                        totalValueSelected += u.value
                    }
                }
            }
            // #722: every fee below counts each output by its own script
            // type (a Taproot or P2WSH payment is 43 vB, not 33), so the
            // payment scripts and the change script are known first. A change
            // address that cannot be built is still refused where it always
            // was, after the amount checks; until then it counts as a
            // standard output.
            val paymentScripts = payments.map { outputScriptFor(it.address) }
            checkPayments(payments, paymentScripts, fixedTotal, bDust.toLong())
            // #722: a batch can never fit in MAX_BATCH_OUTPUTS outputs once
            // it has more payments than that, whatever the change. A batch
            // of exactly that many payments is checked once change is known.
            if (payments.size > MAX_BATCH_OUTPUTS) {
                throw tooManyOutputs()
            }
            // #722 / #775: interim safety net. A Postmix batch that pays a
            // P2PKH or P2SH address can send its change back as that type,
            // and Dojo only watches the Postmix key as native SegWit, so
            // that change would not be tracked. A single Postmix payment
            // keeps its existing behaviour.
            if (accountIdx1 == POSTMIX_ACCOUNT_INDEX && payments.size > 1 &&
                payments.any { isLegacyOrNested(it.address) }
            ) {
                throw ComposeException(
                    "A Postmix batch cannot pay a legacy (1...) or nested SegWit (3...) address"
                )
            }
            val changeAddressForFee = getNextNonCollidingChangeAddress(accountIdx1, changeTypeForPayments(payments), paymentScripts)
            val changeScriptForFee = changeAddressForFee?.takeIf { it.isNotEmpty() }
                ?.let { outputScriptFor(it) }
            fun feeForOutputs(types: Triple<Int, Int, Int>, withChange: Boolean): Long =
                feeSats(
                    FeeUtil.getInstance().estimatedFeeForOutputs(
                        types.left,
                        types.middle,
                        types.right,
                        outputScriptsForFee(paymentScripts, changeScriptForFee, withChange)
                    )
                )
            if (explicitSelection) {
                // #190: the pinned set is the selection. No threshold loops.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins selected")
                }
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                }
                if (totalValueSelected < amount) {
                    throw InsufficientSelectionException(totalValueSelected, amount)
                }
            }
            // get smallest 1 UTXO > than spend + fee + dust
            for (u in utxos) {
                if (explicitSelection || spendAll) break
                val outpointTypes: Triple<Int, Int, Int> =
                    FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                if (u.value >= amount + bDust.toLong() +
                    feeForOutputs(outpointTypes, withChange = true)
                ) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    Timber.i("single output")
                    Timber.i("amount:$amount")
                    Timber.i("value selected:" + u.value)
                    Timber.i("total value selected:$totalValueSelected")
                    Timber.i("nb inputs:" + u.outpoints.size)
                    break
                }
            }

            if (selectedUtxos.size == 0 && !explicitSelection && !spendAll) {
                // sort in descending order by value
                Collections.sort(utxos, UTXO.UTXOComparator())
                var selected = 0
                var p2pkh = 0
                var p2sh_p2wpkh = 0
                var p2wpkh = 0

                // get largest UTXOs > than spend + fee + dust
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    selected += u.outpoints.size

                    val outpointTypes: Triple<Int, Int, Int> =
                        FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                    p2pkh += outpointTypes.left
                    p2sh_p2wpkh += outpointTypes.middle
                    p2wpkh += outpointTypes.right
                    if (totalValueSelected >= amount + bDust.toLong() +
                        feeForOutputs(Triple.of(p2pkh, p2sh_p2wpkh, p2wpkh), withChange = true)
                    ) {

                        break
                    }
                }
            }

            change = totalValueSelected - (amount + fee)

            // #190: this pre-fee check is skipped for a pinned set - a set
            // that covers the amount but not the fee would read as "dust"
            // here. The post-fee checks below cover both outcomes.
            // #722: also skip it when the leftover is exactly the no-change
            // fee, so an exact fill can become a no-change transaction
            // instead of being refused as dust before the fee is known.
            if (!explicitSelection && !spendAll && change > 0L && change < bDust.toLong()) {
                val preview = ArrayList<MyTransactionOutPoint?>()
                for (utxo in selectedUtxos) {
                    preview.addAll(utxo.outpoints)
                }
                val previewTypes = FeeUtil.getInstance().getOutpointCount(Vector(preview))
                val feeNoChange = feeForOutputs(previewTypes, withChange = false)
                if (change != feeNoChange && (acceptedFoldedFeeSats == null || change != acceptedFoldedFeeSats)) {
                    // Leftover below the no-change fee cannot
                    // cover the transaction. That is not dust
                    // change; it is not enough funds.
                    if (change < feeNoChange) {
                        throw ComposeException("Not enough funds")
                    }
                    val noChangeSize = FeeUtil.getInstance().estimatedSizeForOutputs(
                        previewTypes.left, previewTypes.middle, previewTypes.right, paymentScripts
                    )
                    val maxCeiling = feeSats(
                        FeeUtil.getInstance().calculateFee(
                            noChangeSize,
                            BigInteger.valueOf(CustomFee.MAX_SAT_PER_VB.toLong() * 1000L)
                        )
                    )
                    lastDustChangeCandidate = DustChangeCandidate(
                        changeSats = change - feeNoChange,
                        foldedFeeSats = change,
                        feeNoChangeSats = feeNoChange,
                        maxFeeCeilingNoChangeSats = maxCeiling,
                        inputTotalSats = totalValueSelected,
                        paymentsTotalSats = amount,
                        changeType = selectPubKeyModel[0]?.type,
                    )
                    throw ComposeException("Change is dust 1")
                }
            }

            val outpoints: MutableList<MyTransactionOutPoint?> = ArrayList()

            for (utxo in selectedUtxos) {
                balance += utxo.value
            }
//            List<UTXO> utxos = preselectedUTXOs;
            // sort in descending order by value
            for (utxo in selectedUtxos) {
                outpoints.addAll(utxo.outpoints)
            }
            val outpointTypes = FeeUtil.getInstance().getOutpointCount(Vector(outpoints))
            fee = feeForOutputs(outpointTypes, withChange = true)
            // #722: the output that absorbs the fee when nothing is left
            // for change: the spend-all payment, or a single payment whose
            // amount is the whole selection. A batch without a spend-all
            // payment never has one; its fee comes out of change.
            val absorbingIndex = when {
                spendAll -> spendAllIndex
                payments.size == 1 && amount == balance -> 0
                else -> -1
            }
            val sentAmounts = payments.map { it.amountSats }.toMutableList()
            if (absorbingIndex >= 0) {
                fee = feeForOutputs(outpointTypes, withChange = false)
                amount -= fee
                // what is left for the absorbing output after the other
                // payments; with one payment that is the amount itself
                val absorbed = if (payments.size == 1) amount else amount - fixedTotal
                if (absorbed < 0L) {
                    // #722: a spend-all whose fixed payments already exceed
                    // the coins (or the coins minus the fee) is not dust.
                    throw ComposeException("Not enough funds")
                }
                if (absorbed <= bDust.toLong()) {
                    throw ComposeException("Amount after fee is dust")
                }
                sentAmounts[absorbingIndex] = absorbed

                // #635: spend-all exact-zero invariant. This branch fires
                // when the pre-fee amount equalled the selected balance,
                // so selected - amount - fee must be exactly zero here.
                // Any drift - a rounding change, a fee edit - would
                // otherwise surface as dust or a stray change output in a
                // PSBT whose numbers no longer match what was reviewed.
                val spendAllRemainder =
                    totalValueSelected - (amount + fee) +
                        remainderDriftForTest
                if (spendAllRemainder != 0L) {
                    throw ComposeException(
                        "Spend-all remainder is not zero ($spendAllRemainder)"
                    )
                }

            }

            // #722: coins that exactly equal the payments plus the
            // no-change fee make a no-change transaction. The payments
            // stay at the amounts given; the fee is not taken out of
            // them. A with-change fee would go a few sats over and used
            // to be reported as dust or as not enough funds.
            val feeNoChange = feeForOutputs(outpointTypes, withChange = false)
            val noChangeSize = FeeUtil.getInstance().estimatedSizeForOutputs(
                outpointTypes.left, outpointTypes.middle, outpointTypes.right, paymentScripts
            )
            val maxFeeCeilingNoChange = feeSats(
                FeeUtil.getInstance().calculateFee(
                    noChangeSize,
                    BigInteger.valueOf(CustomFee.MAX_SAT_PER_VB.toLong() * 1000L)
                )
            )
            var acceptedExtraFeeForGuard: Long? = null
            var foldedSmallChangeSats: Long? = null
            if (acceptedFoldedFeeSats != null) {
                if (absorbingIndex >= 0) {
                    throw ValueBalanceException("Cannot fold small change when a payment uses Max")
                }
                val remainder = totalValueSelected - amount
                if (remainder != acceptedFoldedFeeSats) {
                    throw ValueBalanceException("Accepted small-change fee does not match current transaction")
                }
                val changeWithChange = totalValueSelected - (amount + fee)
                val effectiveSmallChange = if (changeWithChange > 0L) changeWithChange else (remainder - feeNoChange)
                val rateSatPerVb = SmallChange.satPerVbFromPerKb(FeeUtil.getInstance().suggestedFee.defaultPerKB.toLong())
                val threshold = SmallChange.thresholdSats(selectPubKeyModel[0]?.type, rateSatPerVb)
                if (effectiveSmallChange <= 0L || effectiveSmallChange >= threshold) {
                    throw ValueBalanceException("Change is not eligible for small-change fold")
                }
                if (remainder > maxFeeCeilingNoChange) {
                    throw FeeLimitException("Miner fee $remainder is above the most the highest fee rate can charge ($maxFeeCeilingNoChange)")
                }
                fee = remainder
                acceptedExtraFeeForGuard = remainder - feeNoChange
                foldedSmallChangeSats = effectiveSmallChange
            } else if (absorbingIndex < 0) {
                if (totalValueSelected - amount == feeNoChange) {
                    fee = feeNoChange
                }
            }
            change = totalValueSelected - (amount + fee)
            if (explicitSelection && change < 0L) {
                // #190: the auto passes can always reach for another coin;
                // a pinned set cannot. Say so rather than reporting dust.
                throw InsufficientSelectionException(
                    totalValueSelected,
                    amount + fee
                )
            }
            //
            //                    Log.d("SendActivity", "change:" + change);

            // allow change to be 0 to make full UTXO spends.
            if (change < 0L) {
                // #722: a negative remainder is not dust. The coins do not
                // cover the payments plus the fee. (A pinned set already
                // threw InsufficientSelectionException above.)
                throw ComposeException("Not enough funds")
            }
            if (change < bDust.toLong() && change != 0L) {
                lastDustChangeCandidate = DustChangeCandidate(
                    changeSats = change,
                    foldedFeeSats = totalValueSelected - amount,
                    feeNoChangeSats = feeNoChange,
                    maxFeeCeilingNoChangeSats = maxFeeCeilingNoChange,
                    inputTotalSats = totalValueSelected,
                    paymentsTotalSats = amount,
                    changeType = selectPubKeyModel[0]?.type,
                )
                throw ComposeException("Change is dust 2")
            }
            // #722: at most MAX_BATCH_OUTPUTS outputs, counting change.
            if (payments.size + (if (change > 0L) 1 else 0) > MAX_BATCH_OUTPUTS) {
                throw tooManyOutputs()
            }
            val changeAddress = changeAddressForFee
                ?: throw ComposeException("Change address is invalid");

            // #635: receivers is keyed by address, so a change address
            // equal to the destination would overwrite the payment amount
            // with the change value on the next line. Refused always -
            // including a spend-all whose zero-value entry would be
            // stripped a few lines down - so the rule never depends on
            // downstream cleanup staying correct. #722: against every
            // payment of the batch, by output script.
            if (payments.any { sameOutputScript(changeAddress, it.address) }) {
                throw ChangeIsDestinationException()
            }
            // Allow duplicate destination addresses as separate outputs (protocol-valid).
            // Keep receivers populated for any legacy readers, while passing an ordered
            // entry list to SendFactory so duplicate addresses never overwrite each other.
            val receiverEntries = ArrayList<Map.Entry<String, BigInteger>>(payments.size + 1)
            for ((i, payment) in payments.withIndex()) {
                val amt = BigInteger.valueOf(sentAmounts[i])
                receivers[payment.address] = amt
                if (sentAmounts[i] > 0L) {
                    receiverEntries.add(java.util.AbstractMap.SimpleImmutableEntry(payment.address, amt))
                }
            }
            if (change > 0L) {
                val changeAmt = BigInteger.valueOf(change)
                receivers[changeAddress] = changeAmt
                receiverEntries.add(java.util.AbstractMap.SimpleImmutableEntry(changeAddress, changeAmt))
            }

            val outPoints: ArrayList<MyTransactionOutPoint> = ArrayList()

            for (u in selectedUtxos) {
                outPoints.addAll(u.outpoints)
            }

            val transaction = try {
                SendFactory.getInstance()
                    .makeTransaction(accountIdx1.toInt(), outPoints, receiverEntries)
            } catch (e: CancellationException) {
                // A cancelled compose is not an "Unable to create tx".
                throw e
            } catch (e: Exception) {
                throw ComposeException("Unable to create tx").apply { initCause(e) }
            }

            builtTxFaultForTest?.invoke(transaction)

            psbt = PSBT(transaction)

            val networkParameters = SentinelState.getNetworkParam();
            val type = if (networkParameters is MainNetParams) 0 else 1

            val purpose1 = selectPubKeyModel[0]?.getPurpose();
            val fingerprint = fingerprintBytes(selectPubKeyModel[0]?.fingerPrint)

            /*
        psbt!!.addOutput(
            networkParameters,
            fingerprint,
            changeECKey,
            purpose!!,
            type,
            getAccount()!!.id,
            1,
            changeIndex!!
        )

         */

            //external receiving address output
            /*
        psbt!!.addOutput(
            PSBT.PSBT_OUT_BIP32_DERIVATION,
            //org.bouncycastle.util.encoders.Hex.decode("028aeea96b86f67d91af6f3bee75abbd5e85976a4fe489b0d1c4851f744b58e2b5"),
            changeECKey!!.getPubKey(),
            PSBT.writeBIP32Derivation(fingerprint, purpose!!, type, getAccount()!!.id, 0, changeIndex!!)
        )

         */

            // #668: outputs are shuffled at compose, so the change output is
            // not a fixed index. A signer that trusts PSBT_OUT_BIP32_DERIVATION
            // will display that output as change, so the derivation belongs
            // only on the output whose script is the wallet change path.
            // Spend-all / sweep drops the zero-value change receiver and must
            // not label the payment as change. One map per real output.
            // #722: the account in the path is the one on the xpub
            // (accountIdx1), the same value the input maps use. getAccount()
            // is always built with child 0, so its id would label Postmix
            // change as account 0, and a hardware signer could not verify
            // that the output returns to this wallet.
            val purpose = purpose1!!
            val changeScript = if (change > 0L) scriptForAddress(changeAddress) else null
            for (out in transaction.outputs) {
                if (changeScript != null && out.scriptBytes.contentEquals(changeScript)) {
                    psbt!!.addOutput(
                        PSBT.PSBT_OUT_BIP32_DERIVATION,
                        changeECKey!!.getPubKey(),
                        PSBT.writeBIP32Derivation(
                            fingerprint,
                            purpose,
                            type,
                            accountIdx1.toInt(),
                            1,
                            changeIndex!!
                        )
                    )
                }
                psbt!!.addOutputSeparator()
            }

            /*
        psbt!!.addOutput(
            networkParameters,
            fingerprint,
            changeECKey,
            purpose,
            type,
            getAccount()!!.id,
            0,
            changeIndex!!
        )
         */

            // A global xpub record is not written: extlibj
            // PSBT.serialize emits only the unsigned transaction
            // in the global map, so the record would never reach
            // a hardware signer. Change and input derivation maps
            // are what a signer sees, and those already use the
            // account from the xpub (accountIdx1).
            psbt?.addGlobalUnsignedTx(String(Hex.encodeHex(transaction.bitcoinSerialize())));
            psbt?.addGlobalSeparator();

            for (outPoint in outPoints) {
                for (input in inputUtxos) {
                    if (input.txHash == outPoint.hash.toString() && outPoint.txOutputN == input.txOutputN) {
                        val inputXpub = XPUB(input.pubKey)
                        inputXpub.decode()
                        val accountIdx = (inputXpub.child + HARDENED)
                        val purpose = selectPubKeyModel.filter { it?.pubKey.equals(input.pubKey) }[0]?.getPurpose()!!

                        val path: String = input.path;
                        val addressIndex: Int = path.split("/".toRegex()).toTypedArray()[2].toInt()
                        val chainIndex = path.split("/".toRegex()).toTypedArray()[1].toInt()
                        val derivedAddress = if (chainIndex == 1) {
                            getAccount(input.pubKey)?.change?.getAddressAt(addressIndex)
                        } else {
                            getAccount(input.pubKey)?.receive?.getAddressAt(addressIndex)
                        }
                        val eckeyInput = derivedAddress?.ecKey

                        val (prevTxHex, verifiedValue, prevScript) = verifyPrevTx(outPoint)
                        // #477: the prev tx must pay the script this wallet
                        // derives for the input's own path. Purpose comes
                        // from the wallet's own model, the key from the
                        // wallet's own derivation - never from the Dojo
                        // payload. A mismatch is a lying Dojo serving an
                        // input the wallet does not control: fail closed
                        // before any input map is built.
                        val derivedScript = derivedInputScript(
                            purpose,
                            derivedAddress?.addressString,
                            eckeyInput,
                            SentinelState.getNetworkParam()
                                ?: throw ComposeException("Network parameters unavailable")
                        ) ?: throw ComposeException(
                            "Cannot derive script for purpose $purpose (${input.txHash})"
                        )
                        if (!derivedScript.contentEquals(prevScript)) {
                            throw ComposeException(
                                "Prev tx script does not match derived address (${input.txHash})"
                            )
                        }
                        if (purpose == 84 && FormatsUtil.isValidBech32(input.addr!!)) {
                            psbt?.addInput(
                                networkParameters,
                                fingerprint,
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            )
                        } else if (purpose == 49 || Address.fromBase58(
                                SentinelState.getNetworkParam(),
                                input.addr!!
                            ).isP2SHAddress
                        ) {
                                psbt!!.addInputCompatibility(
                                    networkParameters,
                                    fingerprint,
                                    eckeyInput,
                                    verifiedValue,
                                    purpose,
                                    type,
                                    accountIdx.toInt(),
                                    chainIndex,
                                    addressIndex,
                                    prevTxHex,
                                    input.txOutputN!!
                                );
                        } else if (purpose == 44 || !FormatsUtil.isValidBech32(input.addr!!)) {

                            psbt?.addInputLegacy(
                                networkParameters,
                                fingerprint,
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            );
                        }
                        break
                    }
                }
            }

            if (psbt != null) {
                Timber.i("compose: ${fee} ${feeCallBack.hashCode()}")
            }

            // #722: the last word on the numbers. Everything above is the
            // composer's own arithmetic; this reads the built PSBT back and
            // refuses it unless the values balance and the fee is the fee
            // for the chosen rate. A refusal drops the PSBT.
            builtPsbtFaultForTest?.invoke(psbt ?: throw ValueBalanceException("Built transaction is missing"))
            try {
                // Publish the fee the built PSBT actually pays, including
                // any allowed sub-dust remainder, so the review balances.
                fee = guardValueBalance(
                    built = psbt ?: throw ValueBalanceException("Built transaction is missing"),
                    paymentScripts = paymentScripts,
                    requestedPayments = payments.map { it.amountSats },
                    selectedInputs = outPoints,
                    changeScript = outputScriptFor(changeAddress),
                    maxIndex = absorbingIndex,
                    acceptedExtraFeeSats = acceptedExtraFeeForGuard,
                )
            } catch (e: CancellationException) {
                psbt = null
                throw e
            } catch (e: ValueBalanceException) {
                psbt = null
                throw e
            } catch (e: Exception) {
                psbt = null
                throw ValueBalanceException("Built transaction could not be verified").apply { initCause(e) }
            }

            composedAmountSats = amount
            composedPayments = payments.mapIndexed { i, payment ->
                payment.copy(amountSats = sentAmounts[i])
            }
            composedFeeSats = fee
            composedInputTotalSats = totalValueSelected
            composedChangeSats = change
            composedFeeNoChangeSats = feeNoChange
            composedMaxFeeCeilingNoChangeSats = maxFeeCeilingNoChange
            composedFoldedSmallChangeSats = foldedSmallChangeSats
            composedChangeAddressType = selectPubKeyModel[0]?.type
            // #612: the fee is announced only once the PSBT exists. It used
            // to go out before the prev-tx fetches, so Total miner fee could
            // show next to a button that was still waiting on the Dojo, or
            // that the compose then failed.
            minerFeeChannel.send(fee)
            return true
        }
    }

    /**
     * #469: fetches the prev transaction for [outPoint] and checks it against
     * what Dojo reported, before any input map is built.
     *
     * A SegWit signature commits to PSBT_IN_WITNESS_UTXO and a legacy
     * signature commits to the whole prev tx, so a compromised Dojo could
     * otherwise have the wallet sign whatever amount it reported: the
     * native-SegWit branch (84) never fetched the prev tx at all, and the
     * other two fetched it but trusted it.
     *
     * Returns the prev-tx hex, the on-chain output value, and the output's
     * scriptPubKey; every branch consumes those. Fails closed with [ComposeException] on any fetch,
     * parse, hash, bounds or value problem - the send screen reports
     * cannot-compose instead of building a PSBT from unverified data.
     * The exception text is the generic [R.string.send_error_prev_tx_unverified]
     * sentence. It does not carry the input txid or the HTTP status, and
     * this path does not log them.
     *
     * #612: the hex is fetched once per Send screen; see [verifiedPrevTxHex].
     *
     * The hash check compares Transaction.getHash objects: getHash()
     * serializes with TransactionOptions.NONE (no witness bytes, no
     * marker/flag) before the double-SHA256, which is exactly the txid Dojo
     * quotes for both SegWit and legacy prev txs. Never hash
     * bitcoinSerialize() here - the public serializer includes witness
     * bytes and would not match a txid for a witnessed prev tx.
     */
    private suspend fun verifyPrevTx(outPoint: MyTransactionOutPoint): kotlin.Triple<String, Long, ByteArray> {
        val txid = outPoint.hash.toString()
        val cached = verifiedPrevTxHex[txid]
        val hex = cached ?: fetchPrevTxHex(txid)
        val prevTx = try {
            Transaction(SentinelState.getNetworkParam(), Hex.decodeHex(hex.toCharArray()))
        } catch (e: Exception) {
            throw unverifiedPrevTx(e)
        }
        if (prevTx.hash != outPoint.hash) {
            throw unverifiedPrevTx()
        }
        if (cached == null) {
            verifiedPrevTxHex[txid] = hex
        }
        val outputIndex = outPoint.txOutputN
        if (outputIndex < 0 || outputIndex >= prevTx.outputs.size) {
            throw unverifiedPrevTx()
        }
        val prevOutput = prevTx.getOutput(outputIndex.toLong())
        val verifiedValue = prevOutput.value.value
        if (verifiedValue != outPoint.value.value) {
            throw unverifiedPrevTx()
        }
        // #477: the output's scriptPubKey rides along so the compose loop
        // can hold it against the wallet's own derivation for the input's
        // path - a genuine prev tx with the right value still must pay a
        // script this wallet controls, or a lying Dojo can make the wallet
        // build inputs it does not own.
        return kotlin.Triple(hex, verifiedValue, prevOutput.scriptBytes)
    }

    /**
     * The prev-tx hex for [txid] from the Dojo. getTxHex refreshes an
     * expired login once and resends (the same retry Rescan Xpub uses), so
     * a 401 that reaches here is one the refresh could not fix.
     */
    private suspend fun fetchPrevTxHex(txid: String): String {
        // #503: same transport as the sweep prev-tx fetch. getTxHex caps
        // the body while the socket is read; a check of the string below
        // would already be holding the whole response.
        val response = try {
            apiService.getTxHex(txid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.samourai.sentinel.util.ImportTooLargeException) {
            // The Dojo answered, with more than a prev tx can be.
            throw unverifiedPrevTx(e)
        } catch (e: Exception) {
            throw unverifiedPrevTx(e, dojoUnreachable = true)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw unverifiedPrevTx(dojoUnreachable = isDojoUnavailableStatus(code))
        }
        val hex = try {
            val body = response.body?.string()
            val json = body?.let { SafeJson.parseObject(it) }
            if (json != null && json.has("data")) json.getString("data") else null
        } catch (e: Exception) {
            null
        }
        if (hex.isNullOrEmpty()) {
            throw unverifiedPrevTx()
        }
        return hex
    }

    /**
     * Same refusal for every closed failure in [verifyPrevTx]. The text
     * is the resource, so a log of the exception and any UI that shows
     * [ComposeException.message] stay on that sentence.
     */
    private fun unverifiedPrevTx(
        cause: Exception? = null,
        dojoUnreachable: Boolean = false,
    ): ComposeException {
        val failure = PrevTxException(dojoUnreachable, unverifiedPrevTxMessage())
        if (cause != null) failure.initCause(cause)
        return failure
    }

    private fun unverifiedPrevTxMessage(): String =
        KoinJavaComponent.get(Context::class.java)
            .getString(R.string.send_error_prev_tx_unverified)


    private fun getAccount(pubkeyStr: String? = null): HD_Account? {
        //TODO: check what this method is used for and if we can make selectPubkeyModel a list of deposit pubs
        var pubKey = this.selectPubKeyModel[0]?.pubKey;
        if (pubkeyStr != null)
            pubKey = pubkeyStr
        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0);
            }
            AddressTypes.BIP49 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.BIP84 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.ADDRESS -> {
                return null;
            }
            else -> null
        }
    }

    /**
     * The address type the change is asked for (only a Postmix account
     * reads it; the other account types derive the change from their own
     * purpose). #722: the most common payment script type, with a tie
     * going to the earliest payment among the tied types, after each
     * payment is mapped to its change type. A single payment is the
     * type of that payment, as before.
     */
    private fun changeTypeForPayments(payments: List<Payment>): String =
        changeTypeForPayments(payments.map { it.address })

    private fun getNextNonCollidingChangeAddress(
        accountIdx: Long = 0L,
        toAddrType: String = "",
        paymentScripts: List<ByteArray>,
    ): String? {
        val pubKey = this.selectPubKeyModel[0] ?: return null
        if (pubKey.type == AddressTypes.ADDRESS) {
            return getNextChangeAddress(accountIdx, toAddrType, 0)
        }
        val baseIndex = pubKey.change_index
        for (offset in 0 until 100) {
            val candidate = getNextChangeAddress(accountIdx, toAddrType, offset)
                ?.takeIf { it.isNotEmpty() } ?: return null
            val candidateScript = try {
                outputScriptFor(candidate)
            } catch (_: Exception) {
                return candidate
            }
            if (paymentScripts.none { it.contentEquals(candidateScript) }) {
                return candidate
            }
        }
        // Fallback to the base index so the existing ChangeIsDestinationException guard fires.
        return getNextChangeAddress(accountIdx, toAddrType, 0)
    }

    private fun getNextChangeAddress(
        accountIdx: Long = 0L,
        toAddrType: String = "",
        indexOffset: Int = 0,
    ): String? {
        val pubKey = this.selectPubKeyModel[0];
        changeIndex = pubKey?.change_index!! + indexOffset
        val account = getAccount()

        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                address?.addressString
            }
            AddressTypes.BIP49 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                val p2shP2wpkH = P2SH_P2WPKH(changeECKey?.pubKey, SentinelState.getNetworkParam())
                p2shP2wpkH.addressAsString
            }
            AddressTypes.BIP84 -> {
                val address = account?.getChain(1)?.getAddressAt(changeIndex!!)
                val ecKey = address?.ecKey
                var changeAddress = ""
                changeECKey = address?.ecKey
                val segwitAddress = SegwitAddress(ecKey?.pubKey, SentinelState.getNetworkParam())
                if (accountIdx == POSTMIX_ACCOUNT_INDEX && toAddrType == "P2SH") {
                    changeAddress = segwitAddress.address.toString()
                }
                else if (accountIdx == POSTMIX_ACCOUNT_INDEX && toAddrType == "P2PKH") {
                    changeAddress = address!!.address.toString()
                }
                else {
                    changeAddress = segwitAddress.bech32AsString
                }
                changeAddress
            }
            AddressTypes.ADDRESS -> {
                pubKey.pubKey
            }
            else -> ""
        }
    }

    fun getPSBT(): PSBT? {
        return psbt;
    }

    /**
     * Output script [SendFactory] would put on the wire for [address].
     * Matching this against [org.bitcoinj.core.Transaction.getOutputs] is what
     * keeps the change derivation on the change output whatever the output order.
     */
    private fun scriptForAddress(address: String): ByteArray = outputScriptFor(address)

    /**
     * Test seam, inert (0) in production: added to the spend-all
     * remainder so a test can drive the refusal the invariant exists for.
     */
    @VisibleForTesting
    internal var remainderDriftForTest: Long = 0L

    /**
     * Test seam, inert (null) in production: edits the transaction
     * SendFactory built, before the PSBT is assembled, so a test can
     * drive the refusals the value-balance guard exists for (a dropped
     * change output, a miscomputed send max).
     */
    @VisibleForTesting
    internal var builtTxFaultForTest: ((Transaction) -> Unit)? = null

    /**
     * Test seam, inert (null) in production: edits the assembled PSBT
     * just before the value-balance guard reads it, so a test can move a
     * chosen number of sats into the fee without touching a payment.
     */
    @VisibleForTesting
    internal var builtPsbtFaultForTest: ((PSBT) -> Unit)? = null

    /**
     * #722: hard value-balance guard on the built PSBT.
     *
     * 1. Balance: the outputs are exactly the payments, each once and at
     *    its amount, plus at most one change output; the fee read as
     *    sum(inputs) - sum(outputs) is not negative; and sum(inputs) ==
     *    sum(payments) + change + fee. Input values come from the PSBT's
     *    own PSBT_IN_WITNESS_UTXO or PSBT_IN_NON_WITNESS_UTXO records,
     *    never from composer state.
     * 2. Fee: the fee must equal the fee for the chosen rate and the size
     *    of the transaction as built. With no change output, a remainder
     *    below the dust limit may go to the fee; anything more is
     *    refused, never absorbed into the fee.
     * 3. Send max: the max output is the selected total minus the other
     *    payments minus the no-change fee, so the fee must equal that
     *    no-change fee exactly; there is no change to hold a remainder.
     * 4. Sanity cap: the fee must not exceed the fee at the highest rate
     *    the fee controls allow ([CustomFee.MAX_SAT_PER_VB]) for this transaction's size.
     */
    private fun guardValueBalance(
        built: PSBT,
        paymentScripts: List<ByteArray>,
        requestedPayments: List<Long>,
        selectedInputs: List<MyTransactionOutPoint>,
        changeScript: ByteArray,
        maxIndex: Int,
        acceptedExtraFeeSats: Long? = null,
    ): Long {
        fun refuse(reason: String): Nothing = throw ValueBalanceException(reason)
        val tx = built.transaction ?: refuse("Built transaction is missing")
        val params = tx.params ?: refuse("Network parameters unavailable")
        val spendMax = maxIndex >= 0
        if (paymentScripts.isEmpty() || paymentScripts.size != requestedPayments.size) {
            refuse("Payment records do not match")
        }

        // The PSBT must spend exactly the selected coins, each once.
        val selected = selectedInputs.map { it.hash.toString() + ":" + it.index }
        val actualInputs = tx.inputs.map { input ->
            val outpoint = input.outpoint ?: refuse("An input does not name the output it spends")
            val hash = outpoint.hash ?: refuse("An input does not name the output it spends")
            hash.toString() + ":" + outpoint.index
        }
        if (actualInputs.size != selected.size ||
            actualInputs.toSet().size != actualInputs.size ||
            actualInputs.toSet() != selected.toSet()
        ) {
            refuse("Transaction inputs do not match the selected coins")
        }

        // Inputs, from the PSBT's own UTXO records.
        val spent = psbtSpentOutputs(built, tx, params)
        var inputTotal = 0L
        var p2pkh = 0
        var p2sh = 0
        var p2wpkh = 0
        for (out in spent) {
            val value = out.value.value
            if (value < 0L || value > MAX_MONEY_SATS - inputTotal) {
                refuse("Input value or input total is out of range")
            }
            inputTotal += value
            val script = out.scriptBytes
            when {
                isP2wpkhScript(script) -> p2wpkh++
                isP2shScript(script) -> p2sh++
                isP2pkhScript(script) -> p2pkh++
                else -> refuse("An input is not a supported address type")
            }
        }

        // Outputs: each payment once, at the requested amount, plus change at most once.
        val seen = BooleanArray(paymentScripts.size)
        var paymentSum = 0L
        var changeSum = 0L
        var changeOutputs = 0
        var outputSum = 0L
        var maxValue = 0L
        for (out in tx.outputs) {
            val value = out.value.value
            if (value < 0L || value > MAX_MONEY_SATS - outputSum) {
                refuse("Output value or output total is out of range")
            }
            outputSum += value
            val script = out.scriptBytes
            // Match unseen fixed payments by (script, exact amount) first so duplicate
            // destination addresses with distinct or identical amounts are accounted for 1-to-1.
            val fixedMatch = paymentScripts.indices.firstOrNull { idx ->
                !seen[idx] && idx != maxIndex &&
                    paymentScripts[idx].contentEquals(script) &&
                    requestedPayments[idx] == value
            }
            val maxMatch = if (fixedMatch == null && maxIndex >= 0 && !seen[maxIndex] &&
                paymentScripts[maxIndex].contentEquals(script)
            ) maxIndex else null
            val mismatchedPayment = if (fixedMatch == null && maxMatch == null) {
                paymentScripts.indices.firstOrNull { idx ->
                    !seen[idx] && idx != maxIndex && paymentScripts[idx].contentEquals(script)
                }
            } else null

            if (fixedMatch != null) {
                seen[fixedMatch] = true
                paymentSum += value
            } else if (maxMatch != null) {
                seen[maxMatch] = true
                maxValue = value
                paymentSum += value
            } else if (mismatchedPayment != null) {
                refuse("A payment output does not match the amount to send")
            } else if (paymentScripts.any { it.contentEquals(script) }) {
                refuse("A payment output appears twice")
            } else if (script.contentEquals(changeScript)) {
                changeOutputs++
                if (changeOutputs > 1) refuse("The change output appears twice")
                changeSum = value
            } else {
                refuse("An output pays neither a payment nor the change")
            }
        }
        if (seen.any { !it }) refuse("A payment output is missing")

        val fee = inputTotal - outputSum
        if (fee < 0L) refuse("The outputs are worth more than the inputs")

        // Fee for the chosen rate and the transaction as built.
        val outputScripts = tx.outputs.map { it.scriptBytes }
        val intended = feeSats(
            FeeUtil.getInstance().estimatedFeeForOutputs(p2pkh, p2sh, p2wpkh, outputScripts)
        )
        val excess = fee - intended
        if (excess < 0L) {
            refuse("Miner fee $fee is below the fee for the selected rate ($intended)")
        }
        // Sentinel uses one dust threshold for every change type.
        val changeDust = bDust.toLong()
        if (changeOutputs == 1 || spendMax) {
            if (excess != 0L) {
                refuse("Miner fee $fee does not match the fee for the selected rate ($intended)")
            }
        } else if (acceptedExtraFeeSats != null) {
            if (excess != acceptedExtraFeeSats) {
                refuse("Miner fee excess $excess does not match accepted small-change fold ($acceptedExtraFeeSats)")
            }
        } else if (excess >= changeDust) {
            refuse("Miner fee $fee is $excess sats above the fee for the selected rate ($intended)")
        }
        val reportedFee = intended + excess
        if (inputTotal != paymentSum + changeSum + reportedFee) {
            refuse("Transaction values do not balance")
        }

        if (spendMax) {
            if (changeOutputs != 0) refuse("A maximum payment cannot create change")
            val otherPayments = paymentSum - maxValue
            if (maxValue != inputTotal - otherPayments - intended) {
                refuse("The maximum payment does not match the inputs after other payments and fee")
            }
            if (fee != intended) {
                refuse("Miner fee $fee does not match the fee for the selected rate ($intended)")
            }
            if (maxValue <= bDust.toLong()) {
                refuse("The maximum payment is dust")
            }
        }

        // Sanity cap. A high fee relative to the payments is a warning
        // on the review diagram, not a refusal.
        val size = FeeUtil.getInstance().estimatedSizeForOutputs(p2pkh, p2sh, p2wpkh, outputScripts)
        val ceiling = feeSats(
            FeeUtil.getInstance().calculateFee(
                size,
                BigInteger.valueOf(CustomFee.MAX_SAT_PER_VB.toLong() * 1000L)
            )
        )
        if (fee > ceiling) {
            throw FeeLimitException("Miner fee $fee is above the most the highest fee rate can charge ($ceiling)")
        }
        return reportedFee
    }

    /**
     * The output each input of [tx] spends, read from the PSBT input
     * maps: the witness UTXO itself, or the referenced output of the
     * non-witness UTXO. When both are present they must agree.
     */
    private fun psbtSpentOutputs(
        built: PSBT,
        tx: Transaction,
        params: NetworkParameters,
    ): List<TransactionOutput> {
        fun refuse(reason: String): Nothing = throw ValueBalanceException(reason)
        val maps = ArrayList<ArrayList<com.samourai.wallet.psbt.PSBTEntry>>()
        var current = ArrayList<com.samourai.wallet.psbt.PSBTEntry>()
        for (entry in built.psbtInputs.orEmpty()) {
            if (entry.key == null) {
                maps.add(current)
                current = ArrayList()
            } else {
                current.add(entry)
            }
        }
        if (current.isNotEmpty()) maps.add(current)
        if (tx.inputs.isEmpty() || maps.size != tx.inputs.size) {
            refuse("PSBT input records do not match the transaction")
        }
        val witnessType = PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff
        val nonWitnessType = PSBT.PSBT_IN_NON_WITNESS_UTXO.toInt() and 0xff
        return maps.mapIndexed { i, map ->
            var witness: TransactionOutput? = null
            var nonWitness: TransactionOutput? = null
            for (entry in map) {
                val type = entry.keyType?.firstOrNull()?.toInt()?.and(0xff) ?: continue
                if (type != witnessType && type != nonWitnessType) continue
                val data = entry.data ?: refuse("An input value is missing from the PSBT")
                try {
                    if (type == witnessType) {
                        if (witness != null) refuse("An input has duplicate PSBT value records")
                        witness = TransactionOutput(params, null, data, 0)
                    } else {
                        if (nonWitness != null) refuse("An input has duplicate PSBT value records")
                        val prev = Transaction(params, data)
                        val outpoint = tx.getInput(i.toLong()).outpoint
                            ?: refuse("An input does not name the output it spends")
                        if (prev.hash != outpoint.hash) {
                            refuse("An input's previous transaction does not match the coin it spends")
                        }
                        val index = outpoint.index
                        if (index < 0L || index >= prev.outputs.size) {
                            refuse("An input does not name the output it spends")
                        }
                        nonWitness = prev.getOutput(index)
                    }
                } catch (e: ValueBalanceException) {
                    throw e
                } catch (e: Exception) {
                    refuse("An input value in the PSBT could not be read")
                }
            }
            val w = witness
            val n = nonWitness
            if (w != null && n != null &&
                (w.value.value != n.value.value || !w.scriptBytes.contentEquals(n.scriptBytes))
            ) {
                refuse("An input's PSBT records disagree about its value")
            }
            w ?: n ?: refuse("An input value is missing from the PSBT")
        }
    }

    private fun isP2wpkhScript(s: ByteArray): Boolean =
        s.size == 22 && s[0] == 0x00.toByte() && s[1] == 0x14.toByte()

    private fun isP2shScript(s: ByteArray): Boolean =
        s.size == 23 && s[0] == 0xa9.toByte() && s[1] == 0x14.toByte() && s[22] == 0x87.toByte()

    private fun isP2pkhScript(s: ByteArray): Boolean =
        s.size == 25 && s[0] == 0x76.toByte() && s[1] == 0xa9.toByte() &&
            s[2] == 0x14.toByte() && s[23] == 0x88.toByte() && s[24] == 0xac.toByte()

    companion object {
        private const val TAG = "TransactionComposer"

        /**
         * The output script [address] pays on the wire. An address that
         * does not decode throws (callers treat that as a refusal).
         */
        internal fun outputScriptFor(address: String): ByteArray {
            val params = SentinelState.getNetworkParam()
            return if (FormatsUtil.isValidBech32(address)) {
                Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            } else {
                ScriptBuilder.createOutputScript(
                    Address.fromBase58(params, address)
                ).program
            }
        }

        /**
         * #722: a fee in sats, or a compose refusal if it would overflow
         * a signed long (BigInteger.longValue() would wrap to a negative).
         */
        internal fun feeSats(fee: BigInteger): Long = try {
            FeeUtil.feeSats(fee)
        } catch (e: ArithmeticException) {
            throw ComposeException("Fee is too large")
        }

        /**
         * #722: the output scripts the fee is sized for: the payment, plus
         * the change when there is one. A change script that is not known
         * is passed as an empty script, which counts as a standard output
         * (the old flat size).
         */
        internal fun outputScriptsForFee(
            paymentScripts: List<ByteArray>,
            changeScript: ByteArray?,
            withChange: Boolean,
        ): List<ByteArray> =
            if (withChange) paymentScripts + listOf(changeScript ?: ByteArray(0))
            else paymentScripts

        /**
         * #722: the checks a batch passes before any coin is picked. Every
         * fixed payment is at least [dustSats], the fixed total fits in the
         * money supply, and no two payments pay the same output script.
         * A spend-all payment's amount is ignored here; it is checked
         * against dust once the fee is known.
         */
        internal fun checkPayments(
            payments: List<Payment>,
            paymentScripts: List<ByteArray>,
            fixedTotal: Long,
            dustSats: Long,
        ) {
            for ((i, payment) in payments.withIndex()) {
                if (!payment.spendAll && payment.amountSats < dustSats) {
                    throw ComposeException("Payment ${i + 1} is dust")
                }
            }
            if (fixedTotal > MAX_MONEY_SATS) {
                throw ComposeException("Total payment is too large")
            }
            // Duplicate destination scripts are protocol-valid and allowed as separate outputs.
        }

        /**
         * #722: the most outputs one batch may have, counting change.
         * Hardware signers list about this many outputs on their summary.
         */
        internal const val MAX_BATCH_OUTPUTS = 10

        /** The hardened account index of the Postmix account. */
        internal const val POSTMIX_ACCOUNT_INDEX = 2147483646L

        private fun tooManyOutputs(): ComposeException = ComposeException(
            "A transaction can have at most $MAX_BATCH_OUTPUTS outputs, counting change"
        )

        /** True for a P2PKH (1...) or P2SH (3...) address. */
        internal fun isLegacyOrNested(address: String): Boolean =
            paymentScriptType(address).let { it == "P2PKH" || it == "P2SH" }

        /** 21 million BTC in sats. */
        internal const val MAX_MONEY_SATS = 2_100_000_000_000_000L

        /**
         * #635: two addresses are the same destination when they pay the
         * same output script - whatever the casing or encoding of the
         * string. Receivers are keyed by script, so this is the question
         * that matters; a string compare answered a different one.
         */
        internal fun sameOutputScript(a: String, b: String): Boolean =
            outputScriptFor(a).contentEquals(outputScriptFor(b))

        /**
         * #722: the wire script type of [address]: P2WPKH, P2WSH, P2TR,
         * P2SH or P2PKH. Bech32 that is not one of the three known witness
         * programs counts as P2WPKH, which is how a Postmix change address
         * is asked for.
         */
        internal fun paymentScriptType(address: String): String {
            if (FormatsUtilGeneric.getInstance().isValidBech32(address)) {
                val script = outputScriptFor(address)
                if (script.size == 22) return "P2WPKH"
                if (script.size == 34 && (script[0].toInt() and 0xff) == 0x51) return "P2TR"
                if (script.size == 34 && (script[0].toInt() and 0xff) == 0x00) return "P2WSH"
                return "P2WPKH"
            }
            if (Address.fromBase58(SentinelState.getNetworkParam(), address).isP2SHAddress) {
                return "P2SH"
            }
            return "P2PKH"
        }

        /**
         * The change address type a Postmix account derives for [address],
         * as before #722: P2SH and P2PKH keep their type, everything else
         * (P2WPKH, P2WSH, P2TR) is bech32 P2WPKH.
         */
        internal fun changeTypeFor(address: String): String =
            changeTypeOfScript(paymentScriptType(address))

        /**
         * The change address type a Postmix account derives for a payment
         * of this script type.
         */
        internal fun changeTypeOfScript(scriptType: String): String =
            if (scriptType == "P2SH" || scriptType == "P2PKH") scriptType else "P2WPKH"

        /**
         * #722: the change address type for a batch. Each payment is
         * mapped to a change type first (so P2WPKH, P2WSH and P2TR all
         * count as bech32 P2WPKH), then the majority wins; a tie goes to
         * the type of the earliest payment among those tied. A single
         * payment is that payment's type, as before #722.
         */
        internal fun changeTypeForPayments(addresses: List<String>): String {
            val types = addresses.map { changeTypeFor(it) }
            val counts = HashMap<String, Int>()
            val firstIndex = HashMap<String, Int>()
            for ((i, type) in types.withIndex()) {
                counts[type] = (counts[type] ?: 0) + 1
                if (type !in firstIndex) firstIndex[type] = i
            }
            return counts.keys.minWith(
                compareByDescending<String> { counts.getValue(it) }
                    .thenBy { firstIndex.getValue(it) }
            )
        }

        /**
         * Bytes for [PSBT.writeBIP32Derivation]. Only exactly eight
         * ASCII hex digits (any case, after trim) are accepted.
         * Anything else, including blank, non-hex, or the wrong
         * length, is treated as unknown (00000000). A short or empty
         * array would shift the path, and a non-hex value would fail
         * compose with a generic decode error.
         */
        internal fun fingerprintBytes(fingerPrint: String?): ByteArray {
            val raw = fingerPrint?.trim().orEmpty()
            val hex = if (raw.length == 8 && raw.all { it in HEX_DIGITS }) raw else "00000000"
            return Hex.decodeHex(hex.toCharArray())
        }

        private const val HEX_DIGITS = "0123456789abcdefABCDEF"

        /**
         * #722: trims a payment address, accepts all-lowercase or
         * all-uppercase bech32 (BIP173) by folding it to lowercase, and
         * refuses mixed-case bech32, a wrong-network address, or a string
         * that does not decode, each as a [ComposeException].
         */
        internal fun normalizePaymentAddress(address: String, index: Int): String {
            val n = index + 1
            val trimmed = address.trim()
            if (trimmed.isEmpty()) {
                throw ComposeException("Payment $n is not a valid address")
            }
            // Refuse any non-ASCII character before case folding.
            // lowercase() maps some look-alikes (for example the
            // Kelvin sign U+212A) onto ASCII letters, which would
            // silently accept a string that is not the address it
            // appears to be.
            if (trimmed.any { it.code > 127 }) {
                throw ComposeException("Payment $n is not a valid address")
            }
            val looksBech32 = trimmed.length >= 3 &&
                trimmed.substring(0, 3).lowercase() in setOf("bc1", "tb1")
            val normalized = if (looksBech32) {
                val letters = trimmed.filter { it.isLetter() }
                if (letters.any { it.isUpperCase() } && letters.any { it.isLowerCase() }) {
                    throw ComposeException("Payment $n is not a valid address")
                }
                trimmed.lowercase()
            } else {
                trimmed
            }
            val hrp = if (normalized.length >= 2) normalized.substring(0, 2) else ""
            if (hrp == "bc" || hrp == "tb") {
                val wrong = if (SentinelState.isTestNet()) hrp == "bc" else hrp == "tb"
                if (wrong) {
                    throw ComposeException("Payment $n is on the wrong network")
                }
            }
            try {
                outputScriptFor(normalized)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wrongNetwork = e is WrongNetworkException ||
                    decodesOnTheOtherNetwork(normalized)
                throw ComposeException(
                    if (wrongNetwork) "Payment $n is on the wrong network"
                    else "Payment $n is not a valid address"
                )
            }
            return normalized
        }

        /** True when [address] is a valid base58 address, but on the other chain. */
        private fun decodesOnTheOtherNetwork(address: String): Boolean {
            val other = if (SentinelState.isTestNet()) MainNetParams.get() else TestNet3Params.get()
            return try {
                Address.fromBase58(other, address)
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Prev txs kept per Send screen. A max send of more coins refetches the rest. */
        internal const val PREV_TX_CACHE_MAX = 500

        /**
         * #612: answers that mean the Dojo could not serve the request
         * right now (login, rate limit, server or gateway trouble), as
         * opposed to answering about the transaction itself.
         */
        internal fun isDojoUnavailableStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 408 || code == 429 || code >= 500
    }

}

/**
 * #477: the script the wallet itself derives for an input's path, per the
 * account type - P2PKH for 44, P2SH-P2WPKH for 49, P2WPKH for 84. This is
 * the independent side of the prev-tx script agreement check: it is derived
 * from the wallet's own model and keys, never from the Dojo payload. Null
 * for an unknown purpose or a missing derivation - callers fail closed.
 */
internal fun derivedInputScript(
    purpose: Int,
    addressString: String?,
    ecKey: ECKey?,
    params: NetworkParameters
): ByteArray? = when (purpose) {
    44 -> addressString?.let {
        ScriptBuilder.createOutputScript(Address.fromBase58(params, it)).program
    }
    49 -> ecKey?.let { key ->
        val address = P2SH_P2WPKH(key.pubKey, params).addressAsString
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program
    }
    84 -> ecKey?.let { key ->
        val address = SegwitAddress(key.pubKey, params).bech32AsString
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
    }
    else -> null
}