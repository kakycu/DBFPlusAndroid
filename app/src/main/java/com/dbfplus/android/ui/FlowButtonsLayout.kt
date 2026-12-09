package com.dbfplus.android.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * Fila de botones que se adapta al ancho disponible: mantiene los botones en
 * horizontal y solo baja a una segunda linea cuando de verdad no caben.
 * Asi los textos no tienen que encogerse hasta ser ilegibles.
 */
class FlowButtonsLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {

    private val horizontalSpacing = UiKit.dp(context, 8)
    private val verticalSpacing = UiKit.dp(context, 8)
    private val rows = ArrayList<MutableList<View>>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) -
            paddingLeft - paddingRight).coerceAtLeast(0)
        rows.clear()
        val currentRow = ArrayList<View>()
        var rowWidth = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            measureChild(
                child,
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            )
            val childWidth = child.measuredWidth
            val needed = if (currentRow.isEmpty()) childWidth
            else rowWidth + horizontalSpacing + childWidth
            if (currentRow.isNotEmpty() && needed > available) {
                rows.add(currentRow.toMutableList())
                currentRow.clear()
                rowWidth = 0
            }
            rowWidth = if (currentRow.isEmpty()) childWidth
            else rowWidth + horizontalSpacing + childWidth
            currentRow.add(child)
        }
        if (currentRow.isNotEmpty()) rows.add(currentRow)

        var height = paddingTop + paddingBottom
        var maxRowWidth = 0
        rows.forEachIndexed { index, row ->
            var width = 0
            var rowHeight = 0
            row.forEachIndexed { i, child ->
                if (i > 0) width += horizontalSpacing
                width += child.measuredWidth
                rowHeight = maxOf(rowHeight, child.measuredHeight)
            }
            maxRowWidth = maxOf(maxRowWidth, width)
            height += rowHeight
            if (index < rows.lastIndex) height += verticalSpacing
        }

        val measuredWidth = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(widthMeasureSpec)
            MeasureSpec.AT_MOST -> minOf(MeasureSpec.getSize(widthMeasureSpec), maxRowWidth + paddingLeft + paddingRight)
            else -> maxRowWidth + paddingLeft + paddingRight
        }
        val measuredHeight = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> minOf(MeasureSpec.getSize(heightMeasureSpec), height)
            else -> height
        }
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var y = paddingTop
        rows.forEach { row ->
            var rowWidth = 0
            var rowHeight = 0
            row.forEachIndexed { i, child ->
                if (i > 0) rowWidth += horizontalSpacing
                rowWidth += child.measuredWidth
                rowHeight = maxOf(rowHeight, child.measuredHeight)
            }
            // Alineados a la derecha, como los dialogos clasicos de Android.
            var x = width - paddingRight - rowWidth
            row.forEach { child ->
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + horizontalSpacing
            }
            y += rowHeight + verticalSpacing
        }
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
}
