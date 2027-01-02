package com.samourai.sentinel.ui.collectionDetails.send

import java.util.Collections
import java.util.WeakHashMap

/**
 * #729/#722: the fresh own addresses other open Send screens are about
 * to pay. Each screen's form registers a [Holder] (single payment) or
 * [MultiHolder] (batch payments); its addresses are read live, so a
 * screen that clears or changes a row, or is cleared itself
 * ([unregister]), stops holding the address immediately.
 *
 * The fresh-address walk skips whatever the other holders hold, so two
 * screens composing at the same moment do not land on the same address.
 * In memory only, nothing is persisted, and it never blocks anything:
 * it only moves a walk on to the next index.
 */
internal object OwnAddressReservations {

    internal class Holder(val address: () -> String?)
    internal class MultiHolder(val addresses: () -> Set<String>)

    private val holders: MutableSet<Holder> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Holder, Boolean>())
    )

    private val multiHolders: MutableSet<MultiHolder> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<MultiHolder, Boolean>())
    )

    /** Held weakly: keep the returned holder in the owner for as long as it should count. */
    fun register(address: () -> String?): Holder = Holder(address).also { holders.add(it) }

    /** Register a multi-row (batch) holder returning all reserved own addresses on this screen. */
    fun registerMany(addresses: () -> Set<String>): MultiHolder =
        MultiHolder(addresses).also { multiHolders.add(it) }

    fun unregister(holder: Holder) {
        holders.remove(holder)
    }

    fun unregister(holder: MultiHolder) {
        multiHolders.remove(holder)
    }

    /** What every holder except [self] and [selfMulti] holds right now. */
    fun heldByOthers(self: Holder? = null, selfMulti: MultiHolder? = null): Set<String> {
        val result = HashSet<String>()
        val singleSnap = synchronized(holders) { holders.toList() }
        for (h in singleSnap) {
            if (h === self) continue
            val addr = h.address()
            if (!addr.isNullOrEmpty()) result.add(addr)
        }
        val multiSnap = synchronized(multiHolders) { multiHolders.toList() }
        for (m in multiSnap) {
            if (m === selfMulti) continue
            for (addr in m.addresses()) {
                if (addr.isNotEmpty()) result.add(addr)
            }
        }
        return result
    }
    /** Serialize checking and publishing fresh addresses across Send screens. */
    inline fun <T> commit(action: () -> T): T = synchronized(this) { action() }

}
