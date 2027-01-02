package com.samourai.sentinel.ui.collectionDetails.receive

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.OwnAddressReservations
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.collectionDetails.send.addressOfScript
import com.samourai.sentinel.ui.collectionDetails.send.currentFreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.lastGoodSyncOf
import com.samourai.sentinel.ui.collectionDetails.send.worseFreshness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

/** #649: everything the browser screen paints. */
internal data class BrowserScreen(
    val collectionLabel: String,
    val pubs: List<PubKeyModel>,
    val selectedPub: Int,
    val rows: List<BrowserRow>,
    val storedCounter: Int,
    val freshness: FreshnessState,
    val lastGoodSync: Long,
    val loading: Boolean,
    val canLoadMore: Boolean,
    /** True when earlier indices exist before the first loaded row. */
    val canLoadEarlier: Boolean = false,
    /** Set when the local reads failed; rows already shown stay. */
    val readFailed: Boolean = false,
)

/**
 * #649: loads the receive address browser off the main thread, one
 * page at a time. Reads only local data: the synced transactions
 * table, the local labels, the stored receive counter and the sync
 * health already kept in memory. It never writes crypto state and
 * never asks Dojo for anything.
 */
internal class ReceiveAddressBrowserViewModel : ViewModel() {

    private val txDao: TxDao by inject(TxDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val collectionRepository: CollectionRepository by inject(CollectionRepository::class.java)
    private val inbound: InboundCollectionRefreshCoordinator by inject(
        InboundCollectionRefreshCoordinator::class.java,
    )

    private val _screen = MutableLiveData<BrowserScreen>()
    val screen: LiveData<BrowserScreen> = _screen

    private var collectionId: String? = null
    private var collection: PubKeyCollection? = null
    private var pubs: List<PubKeyModel> = emptyList()
    private var selected = 0
    private var rows: List<BrowserRow> = emptyList()
    private var loadedStart = 0
    private var loadedEnd = -1
    private var evidence: BrowserEvidence? = null
    private var freshness = FreshnessState.NOT_SYNCED
    private var lastGoodSync = 0L
    private var generation = 0
    private var job: Job? = null
    private var loading = false
    private var pendingRefresh = false
    private var started = false
    private var evidenceKeys: List<String> = emptyList()
    private var holderIds: List<String> = emptyList()

    /** True once [start] ran; a recreated screen keeps the loaded pages. */
    val isStarted: Boolean get() = started

    fun start(collectionId: String, preferredPubKey: String?) {
        if (started) return
        started = true
        this.collectionId = collectionId
        val found = collectionRepository.findById(collectionId)
        collection = found
        val testnet = SentinelState.isTestNet()
        pubs = found?.pubs?.filter { browserPubEligible(it, testnet) }.orEmpty()
        selected = pubs.indexOfFirst { it.pubKey == preferredPubKey }.coerceAtLeast(0)
        reload()
    }

    fun selectPub(index: Int) {
        if (index !in pubs.indices || index == selected) return
        selected = index
        reload()
    }

    /**
     * Re-reads local evidence after a sync-state change or a resume. A
     * change that arrives while a load is running is not dropped: it is
     * remembered and re-checked as soon as that load finishes.
     */
    fun refresh() {
        if (!started) return
        if (loading) {
            pendingRefresh = true
            return
        }
        refreshNow()
    }

    private fun refreshNow() {
        val id = collectionId ?: return
        collectionRepository.findById(id)?.let { collection = it }
        val testnet = SentinelState.isTestNet()
        val previous = pubs.getOrNull(selected)?.pubKey
        pubs = collection?.pubs?.filter { browserPubEligible(it, testnet) }.orEmpty()
        selected = pubs.indexOfFirst { it.pubKey == previous }.coerceAtLeast(0)
        reload(keepLoaded = true)
    }

    fun loadMore() {
        if (loading) return
        val pub = pubs.getOrNull(selected) ?: return
        if (pub.type == AddressTypes.ADDRESS) return
        val nextEnd = browserNextPageEnd(loadedEnd) ?: return
        val from = loadedEnd + 1
        page(pub, from, nextEnd, before = false)
    }

    /** Loads the page of indices just before the first loaded row. */
    fun loadEarlier() {
        if (loading) return
        val pub = pubs.getOrNull(selected) ?: return
        if (pub.type == AddressTypes.ADDRESS) return
        val previousStart = browserPreviousPageStart(loadedStart) ?: return
        page(pub, previousStart, loadedStart - 1, before = true)
    }

    /**
     * Derives one page and appends it after, or prepends it before, the
     * rows already shown. Only one load runs at a time. Freshness is read
     * before and after derivation, and if it is not confirmed, every
     * Fresh row already shown is lowered to Not confirmed.
     */
    private fun page(pub: PubKeyModel, from: Int, to: Int, before: Boolean) {
        val gen = generation
        loading = true
        publish(loading = true)
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val current = evidence
                if (current == null) {
                    withContext(Dispatchers.Main) {
                        if (gen != generation) return@withContext
                        finish(readFailed = false)
                    }
                    return@launch
                }
                val stateBefore = freshnessOfKeys()
                val derived = deriveRows(pub, from, to, current, stateBefore)
                val state = worseFreshness(stateBefore, freshnessOfKeys())
                val more = if (state == stateBefore) derived else deriveRows(pub, from, to, current, state)
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    val kept = if (state == FreshnessState.CONFIRMED) rows else browserDowngradeFresh(rows)
                    rows = if (before) more + kept else kept + more
                    if (before) loadedStart = from else loadedEnd = to
                    freshness = state
                    finish(readFailed = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No address or key material in the log, only the failure kind.
                Timber.w("Receive address browser page failed: %s", e.javaClass.simpleName)
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    rows = browserDowngradeFresh(rows)
                    freshness = FreshnessState.FAILED
                    finish(readFailed = true)
                }
            }
        }
    }

    /** Marks the current load finished and runs a refresh that arrived meanwhile. */
    private fun finish(readFailed: Boolean) {
        loading = false
        publish(loading = false, readFailed = readFailed)
        if (pendingRefresh) {
            pendingRefresh = false
            refreshNow()
        }
    }

    private fun reload(keepLoaded: Boolean = false) {
        job?.cancel()
        val gen = ++generation
        val pub = pubs.getOrNull(selected)
        val target = if (keepLoaded && loadedEnd >= 0) loadedEnd else null
        if (!keepLoaded) {
            rows = emptyList()
            loadedStart = 0
            loadedEnd = -1
        }
        loading = pub != null && collection != null
        publish(loading = loading)
        if (pub == null) return
        val coll = collection ?: return
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val loaded = loadEvidence(coll, pub)
                val counter = counterOf(pub)
                val standalone = pub.type == AddressTypes.ADDRESS
                val end = target ?: if (standalone) 0 else browserInitialEnd(counter)
                val start = when {
                    standalone -> 0
                    target != null -> loadedStart
                    else -> browserInitialStart(counter)
                }
                val fresh = if (standalone) {
                    listOf(browserStandaloneRow(pub.pubKey, loaded.first, loaded.second))
                } else {
                    deriveSpan(pub, start, end, loaded.first, loaded.second)
                }
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    evidence = loaded.first
                    freshness = loaded.second
                    lastGoodSync = lastGoodSyncOf(evidenceKeys)
                    rows = fresh
                    loadedStart = start
                    loadedEnd = end
                    finish(readFailed = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No address or key material in the log, only the failure kind.
                Timber.w("Receive address browser read failed: %s", e.javaClass.simpleName)
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    rows = browserDowngradeFresh(rows)
                    freshness = FreshnessState.FAILED
                    finish(readFailed = true)
                }
            }
        }
    }

    private fun counterOf(pub: PubKeyModel): Int {
        val holders = collectionRepository.collectionsSnapshot()
            .flatMap { c -> c.pubs.filter { it.pubKey == pub.pubKey } }
        return maxOf(pub.account_index, holders.maxOfOrNull { it.account_index } ?: 0)
    }

    private fun freshnessOfKeys(): FreshnessState {
        val state = currentFreshnessState(evidenceKeys)
        if (state == FreshnessState.SYNCING) return state
        val states = inbound.states.value
        val refreshing = holderIds.any { id ->
            val phase = states[id]?.phase
            phase == InboundCollectionRefreshCoordinator.Phase.QUEUED ||
                phase == InboundCollectionRefreshCoordinator.Phase.SYNCING
        }
        return if (refreshing) FreshnessState.SYNCING else state
    }

    private suspend fun loadEvidence(
        coll: PubKeyCollection,
        pub: PubKeyModel,
    ): Pair<BrowserEvidence, FreshnessState> {
        val holders = collectionRepository.collectionsSnapshot()
            .flatMap { c -> c.pubs.filter { it.pubKey == pub.pubKey }.map { c.id to it.pubKey } }
        val historyKeys = (holders + (coll.id to pub.pubKey)).distinct()
        evidenceKeys = (historyKeys.map { it.second } + pub.pubKey).distinct()
        holderIds = (historyKeys.map { it.first } + coll.id).distinct()
        val before = freshnessOfKeys()
        val history = HashSet<String>()
        for ((cid, key) in historyKeys) {
            txDao.getAllForPub(cid, key)
                .flatMap { tx -> tx.out }
                .mapNotNullTo(history) { it.addr }
        }
        val labelled = labelRepository.labelledAddrRefs()
        val labels = labelRepository.addrLabels()
        val reserved = OwnAddressReservations.heldByOthers(null)
        val params = SentinelState.getNetworkParam()
        val network = RecentlyPaidOwnAddresses.networkName(SentinelState.isTestNet())
        if (params != null) {
            RecentlyPaidOwnAddresses.pruneSeen(network) { script ->
                addressOfScript(script, params)?.let { it in history } == true
            }
        }
        val recentlyPaid: (String) -> Boolean = { address ->
            params != null && RecentlyPaidOwnAddresses.containsAddress(network, address, params)
        }
        val after = freshnessOfKeys()
        val state = if (before == FreshnessState.CONFIRMED) after else before
        return BrowserEvidence(history, labelled, reserved, recentlyPaid, labels) to state
    }

    private fun deriveRows(
        pub: PubKeyModel,
        from: Int,
        to: Int,
        evidence: BrowserEvidence,
        state: FreshnessState,
    ): List<BrowserRow> = browserRows(
        pub = pub,
        testnet = SentinelState.isTestNet(),
        from = from,
        to = to,
        evidence = evidence,
        freshness = state,
        storedCounter = counterOf(pub),
    )

    /** Derives [from]..[to] in batches of at most [BROWSER_MAX_DERIVE] indices. */
    private fun deriveSpan(
        pub: PubKeyModel,
        from: Int,
        to: Int,
        evidence: BrowserEvidence,
        state: FreshnessState,
    ): List<BrowserRow> {
        val out = ArrayList<BrowserRow>()
        var start = from.toLong()
        val end = to.toLong()
        while (start <= end) {
            val stop = minOf(end, start + BROWSER_MAX_DERIVE - 1)
            out += deriveRows(pub, start.toInt(), stop.toInt(), evidence, state)
            start = stop + 1
        }
        return out
    }

    private fun publish(loading: Boolean, readFailed: Boolean = false) {
        val pub = pubs.getOrNull(selected)
        _screen.value = BrowserScreen(
            collectionLabel = collection?.collectionLabel.orEmpty(),
            pubs = pubs,
            selectedPub = selected,
            rows = rows,
            storedCounter = pub?.let { counterOf(it) } ?: 0,
            freshness = freshness,
            lastGoodSync = lastGoodSync,
            loading = loading,
            canLoadMore = pub != null && pub.type != AddressTypes.ADDRESS &&
                loadedEnd >= 0 && browserNextPageEnd(loadedEnd) != null && !loading,
            canLoadEarlier = pub != null && pub.type != AddressTypes.ADDRESS &&
                loadedEnd >= 0 && browserPreviousPageStart(loadedStart) != null && !loading,
            readFailed = readFailed,
        )
    }
}
