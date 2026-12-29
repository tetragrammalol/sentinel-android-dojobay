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
    private var loadedEnd = -1
    private var evidence: BrowserEvidence? = null
    private var freshness = FreshnessState.NOT_SYNCED
    private var lastGoodSync = 0L
    private var generation = 0
    private var job: Job? = null
    private var evidenceKeys: List<String> = emptyList()
    private var holderIds: List<String> = emptyList()

    fun start(collectionId: String, preferredPubKey: String?) {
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

    /** Re-reads the collection, the local evidence and the rows already loaded. */
    fun refresh() {
        val id = collectionId ?: return
        collectionRepository.findById(id)?.let { collection = it }
        val testnet = SentinelState.isTestNet()
        val previous = pubs.getOrNull(selected)?.pubKey
        pubs = collection?.pubs?.filter { browserPubEligible(it, testnet) }.orEmpty()
        selected = pubs.indexOfFirst { it.pubKey == previous }.coerceAtLeast(0)
        reload(keepLoaded = true)
    }

    fun loadMore() {
        val pub = pubs.getOrNull(selected) ?: return
        val nextEnd = browserNextPageEnd(loadedEnd) ?: return
        val gen = generation
        val from = loadedEnd + 1
        job = viewModelScope.launch(Dispatchers.Default) {
            val current = evidence ?: return@launch
            val state = freshnessOfKeys()
            val more = deriveRows(pub, from, nextEnd, current, state)
            withContext(Dispatchers.Main) {
                if (gen != generation) return@withContext
                rows = rows + more
                loadedEnd = nextEnd
                freshness = state
                publish(loading = false)
            }
        }
    }

    private fun reload(keepLoaded: Boolean = false) {
        job?.cancel()
        val gen = ++generation
        val pub = pubs.getOrNull(selected)
        val target = if (keepLoaded && loadedEnd >= 0) loadedEnd else null
        if (!keepLoaded) {
            rows = emptyList()
            loadedEnd = -1
        }
        publish(loading = pub != null)
        if (pub == null) return
        val coll = collection ?: return
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val loaded = loadEvidence(coll, pub)
                val end = target ?: if (pub.type == AddressTypes.ADDRESS) 0 else browserInitialEnd(counterOf(pub))
                val fresh = if (pub.type == AddressTypes.ADDRESS) {
                    listOf(browserStandaloneRow(pub.pubKey, loaded.first, loaded.second))
                } else {
                    deriveRows(pub, 0, end, loaded.first, loaded.second)
                }
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    evidence = loaded.first
                    freshness = loaded.second
                    lastGoodSync = lastGoodSyncOf(evidenceKeys)
                    rows = fresh
                    loadedEnd = end
                    publish(loading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No address or key material in the log, only the failure kind.
                Timber.w("Receive address browser read failed: %s", e.javaClass.simpleName)
                withContext(Dispatchers.Main) {
                    if (gen != generation) return@withContext
                    freshness = FreshnessState.FAILED
                    publish(loading = false, readFailed = true)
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
            readFailed = readFailed,
        )
    }
}
