package com.samourai.sentinel.data.hatafuri

import android.content.Context
import com.samourai.sentinel.R

/** #921: display name for a stored price source key. Stored keys do not change. */
internal fun priceSourceLabel(context: Context, key: String): String = when (key) {
    "coingecko.com" -> context.getString(R.string.price_source_coingecko)
    "cryptocompare.com" -> context.getString(R.string.price_source_cryptocompare)
    "cex.io" -> context.getString(R.string.price_source_cexio)
    HatafuriPriceNote.HATAFURI_KEY -> context.getString(R.string.price_source_hatafuri)
    else -> key
}
