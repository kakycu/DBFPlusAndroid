package com.dbfplus.android.ui

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.dbfplus.android.R
import com.google.android.material.color.MaterialColors

/** Grilla de filas ya materializadas desde un cursor SQLite. */
class SqliteGridAdapter(
    private val columns: List<String>,
    private val alignments: IntArray,
    private val widths: IntArray,
    private val indexWidth: Int,
    private val rowHeight: Int,
    private val onClick: (Int) -> Unit,
    private val onLongClick: (Int) -> Unit
) : RecyclerView.Adapter<SqliteGridAdapter.VH>() {

    private var rows: List<List<String>> = emptyList()
    private var rowIds: LongArray = LongArray(0)
    private var selected = -1

    fun submit(newRows: List<List<String>>, newRowIds: LongArray) {
        rows = newRows
        rowIds = newRowIds
        if (selected >= rows.size) selected = -1
        notifyDataSetChanged()
    }

    fun setSelected(position: Int) {
        selected = position
        notifyDataSetChanged()
    }

    fun selectedPosition(): Int = selected

    fun rowAt(position: Int): List<String>? = rows.getOrNull(position)

    fun rowIdAt(position: Int): Long = rowIds.getOrNull(position) ?: -1L

    override fun getItemCount(): Int = rows.size

    inner class VH(val row: LinearLayout, val index: TextView, val cells: List<TextView>) :
        RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val row = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_row, parent, false) as LinearLayout
        row.layoutParams = row.layoutParams.apply { height = rowHeight }
        val ctx = parent.context
        val density = ctx.resources.displayMetrics.density

        val surface = MaterialColors.getColor(row, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(row, com.google.android.material.R.attr.colorSurfaceVariant)
        val onSurface = MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurface)
        val onVariant = MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurfaceVariant)

        val idx = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(indexWidth, ViewGroup.LayoutParams.MATCH_PARENT)
            gravity = Gravity.CENTER
            textSize = 9f
            setTextColor(onVariant)
            setBackgroundColor(ColorUtils.blendARGB(surface, variant, 0.55f))
        }
        row.addView(idx)

        val cells = ArrayList<TextView>(columns.size)
        columns.forEachIndexed { i, _ ->
            val cell = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(widths[i], ViewGroup.LayoutParams.MATCH_PARENT)
                gravity = alignments.getOrElse(i) { Gravity.START or Gravity.CENTER_VERTICAL }
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(onSurface)
            }
            row.addView(cell)
            cells.add(cell)
        }

        row.setOnClickListener {
            val position = (it.tag as? Int) ?: return@setOnClickListener
            if (position !in rows.indices) return@setOnClickListener
            setSelected(position)
            onClick(position)
        }
        row.setOnLongClickListener {
            val position = (it.tag as? Int) ?: return@setOnLongClickListener false
            if (position !in rows.indices) return@setOnLongClickListener false
            setSelected(position)
            onLongClick(position)
            true
        }
        return VH(row, idx, cells)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.row.tag = position
        val isSelected = position == selected
        val surface = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorSurfaceVariant)
        val primary = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorPrimary)
        val onSurface = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorOnSurface)
        val onVariant = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorOnSurfaceVariant)

        holder.row.setBackgroundColor(
            when {
                isSelected -> ColorUtils.blendARGB(surface, primary, 0.22f)
                position % 2 == 0 -> surface
                else -> ColorUtils.blendARGB(surface, variant, 0.45f)
            }
        )
        val id = rowIds.getOrNull(position) ?: -1L
        holder.index.text = if (id >= 0) id.toString() else (position + 1).toString()
        holder.index.setTextColor(onVariant)

        val row = rows[position]
        holder.cells.forEachIndexed { i, cell ->
            cell.text = row.getOrElse(i) { "" }
            cell.setTextColor(onSurface)
        }
    }
}
