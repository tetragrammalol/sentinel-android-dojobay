package com.samourai.sentinel.ui.home

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Keeps the Home card's label and action on one line when they fit.
 * At larger font sizes, or on a narrow screen, the action moves below
 * the label so neither is squeezed or cut off.
 */
class NoDojoCardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var stacked = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (childCount == 2 && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val label = getChildAt(0) as TextView
            val action = getChildAt(1) as TextView
            val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            action.measure(
                MeasureSpec.makeMeasureSpec(available.coerceAtLeast(0), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            val gap = (8 * resources.displayMetrics.density + 0.5f).toInt()
            val labelWidth = android.text.Layout.getDesiredWidth(label.text, label.paint) +
                label.compoundPaddingLeft + label.compoundPaddingRight
            val actionParams = action.layoutParams as LayoutParams
            // The stacked offset is only for alignment; do not let it change
            // whether the two items fit side by side.
            val actionMargins = if (stacked) 0 else actionParams.leftMargin + actionParams.rightMargin
            val needed = labelWidth + gap + action.measuredWidth + actionMargins
            val stack = needed > available
            if (stack != stacked) {
                stacked = stack
                val labelParams = label.layoutParams as LayoutParams
                if (stack) {
                    orientation = VERTICAL
                    gravity = Gravity.START
                    labelParams.width = LayoutParams.MATCH_PARENT
                    labelParams.weight = 0f
                    labelParams.topMargin = gap
                    action.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    // Align the action's text with the label above it.
                    actionParams.marginStart = -action.paddingStart
                } else {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    labelParams.width = 0
                    labelParams.weight = 1f
                    labelParams.topMargin = 0
                    action.gravity = Gravity.CENTER
                    actionParams.marginStart = 0
                }
                // Relative margins are resolved before measuring. Resolve the
                // change now so this same layout pass places the action correctly.
                actionParams.resolveLayoutDirection(layoutDirection)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
