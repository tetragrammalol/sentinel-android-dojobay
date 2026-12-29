package com.samourai.sentinel.ui.collectionDetails.send

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.samourai.sentinel.R

/**
 * #701 follow-up: give the two side columns a single exact height - the
 * compact natural height of the taller side - so the review card never
 * grows toward the viewport.
 *
 * The review sheet's ScrollView uses fillViewport, so a wrap_content
 * body with only a minimumHeight and match_parent columns can be
 * measured against the viewport and grow the card until the PSBT QR
 * is pushed off the first screen. This helper never uses minimumHeight
 * and never reads laid-out [View.getHeight] values. It measures each
 * row with an UNSPECIFIED height spec (and a temporary wrap_content
 * layout param, so an earlier weighted band cannot feed back) and
 * writes [LinearLayout.LayoutParams.height] to that compact target.
 * Calling [apply] twice is therefore idempotent.
 *
 * #729: rows keep their natural heights - the old equal bands (each
 * side's count times its tallest row) left a row grown by collection
 * chips floating its neighbours in empty space. The body is the taller
 * side's total; the shorter side is centered in it. The connector
 * arms land on each row's first line, measured here and handed to
 * [TxDiagramLinks.setAnchors].
 */
internal object TxDiagramColumnLayout {

    /** #729: one row's natural height and the y of its first line's center within it. */
    data class RowMetrics(val height: Int, val firstLineCenter: Int)

    /**
     * Sizes [body] to [diagramBodyHeight] of the two columns' natural
     * row heights, gives both columns that exact height with their rows
     * at natural height (the shorter side centered), and hands the
     * rows' first-line centers to [links] when it is a
     * [TxDiagramLinks]. Returns the target height in pixels.
     */
    fun apply(
        body: LinearLayout,
        inputs: LinearLayout,
        outputs: LinearLayout,
        links: View,
        columnWidth: Int,
        outputColumnWidth: Int = columnWidth,
    ): Int {
        val inputMetrics = naturalRowMetrics(inputs, columnWidth)
        val outputMetrics = naturalRowMetrics(outputs, outputColumnWidth)
        val target = diagramBodyHeight(
            inputMetrics.map { it.height },
            outputMetrics.map { it.height },
        )
        body.minimumHeight = 0
        (body.layoutParams as LinearLayout.LayoutParams).height = target
        naturalColumn(inputs, centered = true)
        naturalColumn(outputs, centered = true)
        (links.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.MATCH_PARENT
        (links as? TxDiagramLinks)?.setAnchors(
            diagramArmAnchors(inputMetrics, target),
            diagramArmAnchors(outputMetrics, target),
        )
        body.requestLayout()
        return target
    }

    /** Width a diagram row needs to show its name and amount in full. */
    fun requiredRowWidth(row: View): Int {
        val name = row.findViewById<android.widget.TextView>(R.id.txDiagramRowName) ?: return 0
        val value = row.findViewById<android.widget.TextView>(R.id.txDiagramRowValue) ?: return 0
        val icon = row.findViewById<View>(R.id.txDiagramRowIcon)
        val line = row.findViewById<View>(R.id.txDiagramRowLine)
        fun textWidth(t: android.widget.TextView): Int =
            kotlin.math.ceil(
                android.text.Layout.getDesiredWidth(t.text, t.paint).toDouble()
            ).toInt() + t.compoundPaddingLeft + t.compoundPaddingRight
        val iconWidth = if (icon != null && icon.visibility != View.GONE) {
            icon.layoutParams.width.coerceAtLeast(0)
        } else 0
        return row.paddingLeft + row.paddingRight +
            (line?.paddingLeft ?: 0) + (line?.paddingRight ?: 0) +
            iconWidth + textWidth(name) + textWidth(value) + 2
    }

    /** Width needed for the first line's name alone. */
    fun requiredNameLineWidth(row: View): Int {
        val value = row.findViewById<android.widget.TextView>(R.id.txDiagramRowValue) ?: return 0
        if (value.parent != row.findViewById<View>(R.id.txDiagramRowLine)) return requiredRowWidth(row)
        val valueWidth = kotlin.math.ceil(
            android.text.Layout.getDesiredWidth(value.text, value.paint).toDouble()
        ).toInt() + value.compoundPaddingLeft + value.compoundPaddingRight
        return requiredRowWidth(row) - valueWidth
    }

    /** Like the batch design, put the amount below the name when both
     * cannot share one line. Each text remains a single line. */
    fun setAmountBelowName(row: View, below: Boolean) {
        val outer = row as? LinearLayout ?: return
        val line = row.findViewById<LinearLayout>(R.id.txDiagramRowLine) ?: return
        val value = row.findViewById<android.widget.TextView>(R.id.txDiagramRowValue) ?: return
        val isBelow = value.parent === outer
        if (isBelow == below) return
        (value.parent as android.view.ViewGroup).removeView(value)
        if (below) {
            val icon = row.findViewById<View>(R.id.txDiagramRowIcon)
            val name = row.findViewById<android.widget.TextView>(R.id.txDiagramRowName)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.marginStart = (icon?.layoutParams?.width ?: 0).coerceAtLeast(0) + name.paddingStart
            value.gravity = Gravity.START
            outer.addView(value, 1, lp)
        } else {
            value.gravity = Gravity.END
            line.addView(
                value,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    /** Restore wrap_content when the diagram card is hidden. */
    fun reset(body: LinearLayout) {
        body.minimumHeight = 0
        (body.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.WRAP_CONTENT
    }

    /**
     * Natural wrap_content height of each child in [column], measured
     * at [columnWidth]. Ignores the child's current layout height and
     * any previous weighted band, so an earlier pass cannot feed back
     * into the next [apply].
     */
    fun naturalRowHeights(column: LinearLayout, columnWidth: Int): List<Int> =
        naturalRowMetrics(column, columnWidth).map { it.height }

    /**
     * #729: [naturalRowHeights] plus, per row, the center of its first
     * line (the txDiagramRowLine strip: top padding plus half its
     * height). A row without that strip anchors at its own center.
     */
    fun naturalRowMetrics(column: LinearLayout, columnWidth: Int): List<RowMetrics> {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(columnWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        return (0 until column.childCount).map { index ->
            val row = column.getChildAt(index)
            val lp = row.layoutParams as? LinearLayout.LayoutParams
            val oldHeight = lp?.height
            val oldWeight = lp?.weight
            if (lp != null) {
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.weight = 0f
            }
            row.forceLayout()
            row.measure(widthSpec, heightSpec)
            val height = row.measuredHeight
            val line = row.findViewById<View>(R.id.txDiagramRowLine)
            val center = if (line != null && line !== row) {
                row.paddingTop + line.measuredHeight / 2
            } else {
                height / 2
            }
            if (lp != null && oldHeight != null && oldWeight != null) {
                lp.height = oldHeight
                lp.weight = oldWeight
            }
            RowMetrics(height, center)
        }
    }

    /**
     * #729: [column] at the body's height with every row at its natural
     * height; [centered] centers the stack vertically (the shorter
     * side), the same centering [diagramArmAnchors] assumes.
     */
    fun naturalColumn(column: LinearLayout, centered: Boolean) {
        (column.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.MATCH_PARENT
        column.gravity = if (centered) Gravity.CENTER_VERTICAL else Gravity.TOP
        for (index in 0 until column.childCount) {
            val row = column.getChildAt(index)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /** First-layout fallback: the column wraps its rows. */
    fun wrapColumn(column: LinearLayout) {
        (column.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.WRAP_CONTENT
        column.gravity = Gravity.TOP
        for (index in 0 until column.childCount) {
            val row = column.getChildAt(index)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}

/**
 * #729: where each arm lands on one side: the y of each row's first
 * line, with the rows stacked at their natural heights and the stack
 * centered in [bodyHeight] (integer centering, the same arithmetic
 * LinearLayout's center_vertical gravity uses). A side as tall as the
 * body starts at 0.
 */
internal fun diagramArmAnchors(
    rows: List<TxDiagramColumnLayout.RowMetrics>,
    bodyHeight: Int,
): List<Float> {
    val total = rows.sumOf { it.height }
    var top = ((bodyHeight - total) / 2).coerceAtLeast(0)
    return rows.map { row ->
        val anchor = (top + row.firstLineCenter).toFloat()
        top += row.height
        anchor
    }
}
