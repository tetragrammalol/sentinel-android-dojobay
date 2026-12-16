package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.StreetModeDisplay

/**
 * #643: the two amounts the sweep preview shows, the balance of the
 * unspent outputs and the cost of the sweep transaction. Street mode
 * masks the balance through [StreetModeDisplay], the same mask the
 * send surfaces use. The miner fee stays visible: it does not reveal
 * the wallet balance or the amount being swept, and the user checks
 * it before sweeping. The sat/vB rate is not an amount and stays
 * visible. With street mode off the readouts are unchanged.
 */
internal object SweepPreviewAmounts {

    fun balanceText(sats: Long, streetMode: Boolean): String =
        if (StreetModeDisplay.masks(streetMode, StreetModeDisplay.Surface.BALANCE)) {
            BalanceDisplayFormatter.format(sats, BalanceDisplayMode.MASKED)
        } else {
            "${MonetaryUtil.getInstance().getBTCDecimalFormat(sats)} BTC"
        }

    fun costText(feeSats: Long, streetMode: Boolean): String =
        if (StreetModeDisplay.masks(streetMode, StreetModeDisplay.Surface.MINER_FEE)) {
            BalanceDisplayFormatter.format(feeSats, BalanceDisplayMode.MASKED)
        } else {
            "$feeSats sats"
        }
}
