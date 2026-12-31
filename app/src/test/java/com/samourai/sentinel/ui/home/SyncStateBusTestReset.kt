package com.samourai.sentinel.ui.home

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import kotlinx.coroutines.Job
import org.robolectric.Shadows.shadowOf

/**
 * #682: SyncStateBus lives for the whole test process, but Robolectric drops
 * main-looper callbacks at the end of each test. If a postValue callback is
 * dropped, LiveData keeps its pending value and never schedules another
 * post, so every later update is lost. Setting the value directly does not
 * clear that pending value. Discard only this bus's leftover callback and
 * start from Idle. Other LiveData callbacks are left alone.
 */
internal fun resetSyncStateBus() {
    val main = Looper.getMainLooper()
    shadowOf(main).idle()
    val bus = SyncStateBus.syncState
    fun field(name: String): Any? =
        LiveData::class.java.getDeclaredField(name).apply { isAccessible = true }.get(
            if (name == "NOT_SET") null else bus,
        )

    val runnable = field("mPostValueRunnable") as Runnable
    val lock = field("mDataLock")!!
    val pending = LiveData::class.java.getDeclaredField("mPendingData").apply { isAccessible = true }
    val notSet = field("NOT_SET")

    val arch = Class.forName("androidx.arch.core.executor.ArchTaskExecutor")
    val executor = arch.getMethod("getInstance").invoke(null)
    val defaultExecutor = arch.getDeclaredField("mDefaultTaskExecutor")
        .apply { isAccessible = true }.get(executor)
    val handlerField = defaultExecutor.javaClass.getDeclaredField("mMainHandler")
        .apply { isAccessible = true }
    val handlerLock = defaultExecutor.javaClass.getDeclaredField("mLock")
        .apply { isAccessible = true }.get(defaultExecutor)

    synchronized(lock) {
        synchronized(handlerLock) {
            val cached = handlerField.get(defaultExecutor) as Handler?
            cached?.removeCallbacks(runnable)
            // Later posts must go to the looper of the current test.
            if (cached != null && cached.looper !== main) {
                handlerField.set(defaultExecutor, null)
            }
        }
        pending.set(bus, notSet)
    }
    bus.value = SyncState.Idle
}

/** Wait for a cleared ViewModel's cancelled work before resetting the bus it writes to. */
internal fun awaitViewModelStopped(vm: ViewModel?) {
    if (vm == null) return
    val job = vm.viewModelScope.coroutineContext[Job] ?: return
    val deadline = System.currentTimeMillis() + 5_000
    while (!job.isCompleted && System.currentTimeMillis() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
    check(job.isCompleted) { "ViewModel work did not stop during test cleanup" }
}
