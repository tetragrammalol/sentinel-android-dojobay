package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.Utxo
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * #763: session-only in-memory cached draft transaction.
 *
 * One draft for the entire app, tied to its source collection and never
 * persisted to disk, preferences, Room or Android saved instance state.
 * Records only user intent (never derived addresses as commitments,
 * never reservations, never composed PSBT bytes, never saved labels).
 */

internal enum class DraftFeePreset {
    LOW,
    NORMAL,
    HIGH,
}

internal sealed interface DraftFeeChoice {
    data class Preset(val preset: DraftFeePreset) : DraftFeeChoice
    data class SliderRate(val satPerVb: Float) : DraftFeeChoice
    data class Custom(val rawText: String, val satPerVb: Double?) : DraftFeeChoice
}

internal data class DraftOwnTarget(
    val collectionId: String,
    val collectionName: String?,
    val pubKey: String,
    /** Address shown when the user stepped away, so restore can tell if it was used while away. */
    val lastAddress: String?,
)

internal data class DraftPayment(
    val address: String = "",
    /**
     * Fixed/typed amount in sats, or null when empty.
     * Remembered even while [isMax] is true so turning Max off restores it.
     */
    val amountSats: Long? = null,
    val isMax: Boolean = false,
    val label: String = "",
    val entrySource: BatchEntrySource = BatchEntrySource.TYPED,
    val ownTarget: DraftOwnTarget? = null,
    val keptUsedAddress: String? = null,
    val keptViaReentry: Boolean = false,
    val swappedFromAddress: String? = null,
    val fromBip21Request: Boolean = false,
    /** Keeps the payment's identity across recreation, so a pending scan returns to the same row. */
    val batchRowId: Long? = null,
) {
    fun hasContent(): Boolean =
        address.isNotBlank() ||
            (amountSats != null && amountSats > 0L) ||
            label.isNotBlank() ||
            ownTarget != null
}

internal data class SendDraft(
    val sourceCollectionId: String,
    val sourceCollectionName: String,
    val fromPubKey: String,
    val fromPubLabel: String,
    val isBatchMode: Boolean,
    val payments: List<DraftPayment>,
    val feeChoice: DraftFeeChoice = DraftFeeChoice.Preset(DraftFeePreset.NORMAL),
    val pinnedOutpoints: Set<String> = emptySet(),
    val acceptedFoldedFeeSats: Long? = null,
    val psbtExportedOrShared: Boolean = false,
) {
    /**
     * True when the user entered something worth keeping as a draft.
     * An empty form never overwrites an existing draft in another collection.
     */
    fun hasMeaningfulContent(): Boolean {
        if (payments.any { it.hasContent() }) return true
        if (pinnedOutpoints.isNotEmpty()) return true
        return when (feeChoice) {
            is DraftFeeChoice.Preset -> feeChoice.preset != DraftFeePreset.NORMAL
            is DraftFeeChoice.SliderRate -> true
            is DraftFeeChoice.Custom -> true
        }
    }

    /** True when the Clear button at the top of Send should be shown. */
    fun hasClearableContent(): Boolean = hasMeaningfulContent() || isBatchMode
}

internal sealed interface DraftRestoreChange {
    object AlreadyPreparedForSigning : DraftRestoreChange
    object SomeCoinsUnavailable : DraftRestoreChange
    object AllCoinsUnavailable : DraftRestoreChange
    data class PaymentAddressSwapped(val displayName: String) : DraftRestoreChange
    object SingleDestinationSwapped : DraftRestoreChange
}

internal object DraftCoinRevalidation {

    enum class Outcome {
        NONE_PINNED,
        ALL_AVAILABLE,
        SOME_UNAVAILABLE,
        ALL_UNAVAILABLE,
    }

    fun evaluate(
        pinnedOutpoints: Set<String>,
        pool: List<Utxo>,
        isBlocked: (Utxo) -> Boolean,
    ): Outcome {
        if (pinnedOutpoints.isEmpty()) return Outcome.NONE_PINNED
        val availableKeys = pool.asSequence()
            .filterNot(isBlocked)
            .map { CoinSelection.keyOf(it) }
            .toHashSet()
        var availableCount = 0
        for (outpoint in pinnedOutpoints) {
            if (outpoint in availableKeys) availableCount++
        }
        return when (availableCount) {
            pinnedOutpoints.size -> Outcome.ALL_AVAILABLE
            0 -> Outcome.ALL_UNAVAILABLE
            else -> Outcome.SOME_UNAVAILABLE
        }
    }
}

internal object SendDraftStore {

    enum class WipeReason {
        LOCK,
        BROADCAST,
        RESET,
    }

    fun interface WipeListener {
        fun onWiped(reason: WipeReason, generation: Long)
    }

    private val lock = Any()
    @Volatile
    private var currentDraft: SendDraft? = null
    private var scopeRef: WeakReference<Any>? = null
    private val generation = AtomicLong(0L)
    private val listeners: MutableSet<WipeListener> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<WipeListener, Boolean>()))

    /**
     * Bind the store to the owning Application instance. In production there is
     * one Application per process; in tests each test gets a fresh Application,
     * so switching scopes drops any draft left over from an earlier test.
     */
    fun bindScope(scope: Any) {
        synchronized(lock) {
            val prev = scopeRef
            if (prev != null && prev.get() !== scope) {
                currentDraft = null
            }
            scopeRef = WeakReference(scope)
        }
    }

    fun currentGeneration(): Long = generation.get()

    fun current(): SendDraft? = synchronized(lock) { currentDraft }

    /**
     * Save [draft] only if [expectedGeneration] matches the current wipe
     * generation (so a Send screen tearing down after a lock or broadcast
     * cannot re-save a wiped draft) and [draft] has meaningful content.
     */
    fun save(draft: SendDraft, expectedGeneration: Long): Boolean {
        if (!draft.hasMeaningfulContent()) return false
        synchronized(lock) {
            if (generation.get() != expectedGeneration) return false
            currentDraft = draft
            return true
        }
    }

    fun clear() {
        synchronized(lock) {
            currentDraft = null
        }
    }

    fun clearForCollection(collectionId: String) {
        synchronized(lock) {
            if (currentDraft?.sourceCollectionId == collectionId) {
                currentDraft = null
            }
        }
    }

    /** Called when the wallet locks (idle lock, screen off, lock in place). */
    fun wipeOnLock() {
        wipeAndNotify(WipeReason.LOCK)
    }

    /** Called when a transaction is broadcast from Sentinel. */
    fun clearOnBroadcast() {
        wipeAndNotify(WipeReason.BROADCAST)
    }

    /** Called on network switch, wallet erase, or backup restore. */
    fun wipeAndReset() {
        wipeAndNotify(WipeReason.RESET)
    }

    private fun wipeAndNotify(reason: WipeReason) {
        val nextGen: Long
        synchronized(lock) {
            currentDraft = null
            nextGen = generation.incrementAndGet()
        }
        val snapshot = synchronized(listeners) { listeners.toList() }
        for (listener in snapshot) {
            try {
                listener.onWiped(reason, nextGen)
            } catch (_: Throwable) {
                // One listener failing must never stop wiping the rest.
            }
        }
    }

    fun registerWipeListener(listener: WipeListener): WipeListener {
        listeners.add(listener)
        return listener
    }

    fun unregisterWipeListener(listener: WipeListener) {
        listeners.remove(listener)
    }

    fun resetForTest() {
        synchronized(lock) {
            currentDraft = null
            scopeRef = null
            generation.set(0L)
        }
        synchronized(listeners) {
            listeners.clear()
        }
    }
}
