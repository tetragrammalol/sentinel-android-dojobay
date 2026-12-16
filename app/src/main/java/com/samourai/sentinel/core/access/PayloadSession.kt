package com.samourai.sentinel.core.access

import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * #787. The idle lock pauses payload work, waits until no payload read
 * or write is using the in-memory key, then clears that key. A fresh
 * unlock calls [resume] and the paused work may run again.
 *
 * Clearing is skipped when a newer key has been installed, so a lock
 * that is still waiting cannot wipe the key a successful unlock just
 * put in place.
 */
class PayloadSession {

    interface Job {
        val name: String
        fun pauseForIdleLock()
        fun resumeAfterUnlock()
    }

    @Volatile
    var isPaused: Boolean = false
        private set

    private val operations = AtomicInteger(0)
    private val monitor = Object()
    private val jobs = CopyOnWriteArrayList<Job>()
    private val ioDepth = ThreadLocal<Int>()
    private val bypass = ThreadLocal<Int>()
    private var generation = 0

    @Volatile
    private var refreshPending = false

    private val lockThread: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "payload-session-lock").apply { isDaemon = true }
    }

    fun register(job: Job) {
        jobs.removeAll { it.name == job.name }
        jobs.add(job)
    }

    fun unregister(job: Job) {
        jobs.remove(job)
    }

    /**
     * Count one payload read or write. Nested calls on the same thread
     * share that count, so a rewrite that encrypts and then reads the
     * result back holds the key for the whole replacement.
     *
     * Returns false when the session is paused. The caller must not
     * touch payload files in that case.
     */
    fun enter(): Boolean {
        val depth = ioDepth.get() ?: 0
        if (depth > 0) {
            ioDepth.set(depth + 1)
            return true
        }
        synchronized(monitor) {
            if (isPaused && !bypassed()) return false
            operations.incrementAndGet()
            ioDepth.set(1)
            return true
        }
    }

    fun exit() {
        val depth = ioDepth.get() ?: 0
        if (depth > 1) {
            ioDepth.set(depth - 1)
            return
        }
        ioDepth.remove()
        synchronized(monitor) {
            if (operations.decrementAndGet() < 0) operations.set(0)
            monitor.notifyAll()
        }
    }

    /**
     * Payload IO on this thread is the unlock path. It may run while
     * the session is paused, and it holds [enter] so the key is not
     * cleared until it finishes.
     */
    fun <T> allowingPayloadIo(block: () -> T): T {
        bypass.set((bypass.get() ?: 0) + 1)
        try {
            return block()
        } finally {
            val left = (bypass.get() ?: 1) - 1
            if (left <= 0) bypass.remove() else bypass.set(left)
        }
    }

    /**
     * Pause new payload IO, tell registered jobs to stop, and clear
     * secrets once nothing is inside [enter]. Returns without waiting
     * when a payload IO is still in progress; the clear runs when it
     * leaves. A second lock does not cancel a clear that is already
     * waiting.
     */
    fun lock(clear: () -> Unit) {
        val gen = markPaused()
        scheduleClear(gen, clear)
    }

    /** Test seam: block until the clear has run or [waitMs] elapses. */
    fun lockBlocking(waitMs: Long, clear: () -> Unit): Boolean {
        val gen = markPaused()
        val deadline = System.currentTimeMillis() + waitMs
        synchronized(monitor) {
            while (operations.get() > 0 && generation == gen && isPaused &&
                System.currentTimeMillis() < deadline
            ) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                monitor.wait(left)
            }
            if (generation == gen && isPaused && operations.get() == 0) {
                clear()
                return true
            }
            return false
        }
    }

    /**
     * A non-null key was installed. A clear that was queued for the
     * previous key must not wipe this one.
     */
    fun noteKeyInstalled() {
        synchronized(monitor) {
            generation++
            monitor.notifyAll()
        }
    }

    fun noteRefreshPending() {
        refreshPending = true
    }

    fun consumeRefreshPending(): Boolean {
        val pending = refreshPending
        refreshPending = false
        return pending
    }

    fun resume() {
        val listeners: List<Job>
        synchronized(monitor) {
            generation++
            isPaused = false
            listeners = jobs.toList()
            monitor.notifyAll()
        }
        for (job in listeners) {
            try {
                job.resumeAfterUnlock()
            } catch (e: Throwable) {
                Timber.w("payload resume listener failed: %s", e.javaClass.simpleName)
            }
        }
    }

    /**
     * Back to the state a new process starts in. Registered jobs stay:
     * they belong to objects that outlive one test's secrets.
     */
    fun resetState() {
        synchronized(monitor) {
            generation++
            isPaused = false
            operations.set(0)
            refreshPending = false
            monitor.notifyAll()
        }
        ioDepth.remove()
        bypass.remove()
    }

    private fun markPaused(): Int {
        val gen: Int
        val notify: List<Job>
        synchronized(monitor) {
            if (!isPaused) {
                isPaused = true
                generation++
            }
            gen = generation
            notify = jobs.toList()
        }
        for (job in notify) {
            try {
                job.pauseForIdleLock()
            } catch (e: Throwable) {
                Timber.w("payload pause listener failed: %s", e.javaClass.simpleName)
            }
        }
        return gen
    }

    private fun bypassed(): Boolean = (bypass.get() ?: 0) > 0

    private fun scheduleClear(gen: Int, clear: () -> Unit) {
        val busy = synchronized(monitor) { operations.get() > 0 }
        if (!busy && clearIfCurrent(gen, clear)) return
        // A write can begin in the gap after the idle check. Wait for it.
        // A newer key bumps [generation], so this clear will not wipe it.
        lockThread.execute {
            synchronized(monitor) {
                while (operations.get() > 0 && generation == gen && isPaused) {
                    monitor.wait(1_000)
                }
                if (generation == gen && isPaused && operations.get() == 0) {
                    clear()
                }
            }
        }
    }

    /** Re-check under the monitor so a key installed since [gen] is kept. */
    private fun clearIfCurrent(gen: Int, clear: () -> Unit): Boolean {
        synchronized(monitor) {
            if (generation == gen && isPaused && operations.get() == 0) {
                clear()
                return true
            }
            return false
        }
    }
}

/**
 * Raised when payload files must not be read or written because the
 * idle lock has dropped the in-memory key. This is not a damaged file.
 * Callers wait for a fresh unlock instead of reporting corruption.
 */
class PayloadLockedException : Exception("Wallet data is locked until unlock")

/** #787: a paused session does not read payload files. */
internal enum class PayloadIoDecision { RUN, WAIT_FOR_UNLOCK }

internal fun payloadIoDecision(paused: Boolean): PayloadIoDecision =
    if (paused) PayloadIoDecision.WAIT_FOR_UNLOCK else PayloadIoDecision.RUN

/** #787: a locked session does not draw decrypted wallet data. */
internal fun shouldDisplayWalletSurface(payloadPaused: Boolean): Boolean = !payloadPaused
