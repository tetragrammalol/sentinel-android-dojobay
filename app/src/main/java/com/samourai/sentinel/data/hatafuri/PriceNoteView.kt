package com.samourai.sentinel.data.hatafuri

import android.view.View
import android.widget.TextView
import com.samourai.sentinel.R

/**
 * #921: paints the quiet price note the same way on every surface.
 * The note is text only: it never disables or blocks anything.
 */
fun TextView.showPriceNote(note: HatafuriPriceNote.Note, fiatVisible: Boolean) {
    val res = when (note) {
        HatafuriPriceNote.Note.NONE -> null
        HatafuriPriceNote.Note.OUT_OF_DATE -> R.string.price_may_be_out_of_date
        HatafuriPriceNote.Note.USD_ONLY -> R.string.price_hatafuri_usd_only
    }
    if (res == null || !fiatVisible) {
        text = ""
        visibility = View.GONE
    } else {
        setText(res)
        visibility = View.VISIBLE
    }
}
