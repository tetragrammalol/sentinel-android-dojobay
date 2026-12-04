package com.samourai.sentinel.test

import android.app.Activity
import org.robolectric.android.controller.ActivityController

/**
 * Activities a Robolectric test builds, destroyed again in its tearDown.
 *
 * An activity that is never destroyed stays reachable after its test:
 * attached RecyclerViews stay in the main thread's GapWorker, and
 * lifecycle observers stay on process-wide LiveData (Tor state, sync
 * bus). Robolectric frees a theme's native memory only once its Java
 * theme is collected, so each leaked screen pins several hundred KB and
 * the unit suite ran out of test heap. Call [closeAll] first in
 * tearDown, while Koin and the test database are still up.
 */
class LiveActivities {
    private val controllers = mutableListOf<ActivityController<out Activity>>()

    fun <T : Activity> track(controller: ActivityController<T>): ActivityController<T> {
        controllers += controller
        return controller
    }

    /** Pauses, stops and destroys every tracked activity still alive, newest first. */
    fun closeAll() {
        controllers.asReversed().forEach { it.close() }
        controllers.clear()
    }
}
