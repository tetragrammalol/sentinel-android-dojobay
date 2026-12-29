package com.samourai.sentinel.ui.settings

import android.app.Activity
import android.content.Intent
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.PrefsUtil

/**
 * #208: the confirmed network switch, shared by the Network page and the
 * Dojo setup sheet's failure page (#223). Order matters: flag first, then
 * Dojo removal, then Tor stop, then the task relaunch - erase-all's recipe
 * minus the nuke. The process survives the relaunch, so the async pref
 * write and the async payload delete both land. enableTor is deliberately
 * untouched: SentinelApplication.setUpTor re-starts Tor on the next launch
 * whenever the user's own toggle is on.
 */
fun applyConfirmedNetworkSwitch(
    activity: Activity,
    prefsUtil: PrefsUtil,
    dojoUtility: DojoUtility,
    targetIsTestnet: Boolean,
) {
    // The process survives the relaunch; drop in-memory skips so
    // the other network (and a later switch back) starts clean.
    RecentlyPaidOwnAddresses.reset()
    prefsUtil.testnet = targetIsTestnet
    dojoUtility.clearDojo()
    SentinelTorManager.stop()
    activity.startActivity(Intent(activity.applicationContext, HomeActivity::class.java).apply {
        // #528: CLEAR_TASK is ignored unless NEW_TASK is set too.
        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
    })
    activity.finish()
}
