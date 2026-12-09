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
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.color.MaterialColors

/**
 * Grid de datos: una fila por registro y una celda por columna visible.
 * Solo se leen los registros que RecyclerView necesita pintar.
 */
class GridAdapter(
    private val table: DbfTable,
    private val fieldIndices: IntArray,
    private val widths: IntArray,
    private val indexWidth: Int,
    private val rowHeight: Int,
    private val onClick: (Int) -> Unit,
    private val onLongClick: (Int) -> Unit
) : RecyclerView.Adapter<GridAdapter.VH>() {

    private var indices: IntArray = IntArray(0)
    private var selected: Int = -1

    // Cache acotada de registros ya leidos. Al desplazar la grilla se evitan
    // seek/read repetidos al archivo; se limpia al cambiar el filtro.
    private val recordCache = LinkedHashMap<Int, ByteArray>(64, 0.75f, true)
    private var cacheBytes = 0

    fun submit(newIndices: IntArray) {
        indices = newIndices
        recordCache.clear()
        cacheBytes = 0
        notifyDataSetChanged()
    }

    fun recordAt(position: Int): Int? = indices.getOrNull(position)

    fun positionOf(recordIndex: Int): Int = indices.indexOf(recordIndex)

    fun snapshot(): IntArray = indices.copyOf()

    fun setSelected(recordIndex: Int) {
        selected = recordIndex
        notifyDataSetChanged()
    }

    fun selectedRecord(): Int = selected

    private fun cachedRecord(recordIndex: Int): ByteArray? {
        recordCache[recordIndex]?.let { return it }
        val rec = try {
            table.readRecord(recordIndex)
        } catch (e: Exception) {
            return null
        }
        recordCache[recordIndex] = rec
        cacheBytes += rec.size
        val it = recordCache.entries.iterator()
        while (cacheBytes > 4 * 1024 * 1024 && it.hasNext()) {
            val entry = it.next()
            cacheBytes -= entry.value.size
            it.remove()
        }
        return rec
    }

    override fun getItemCount(): Int = indices.size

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

        val cells = ArrayList<TextView>(fieldIndices.size)
        fieldIndices.forEachIndexed { i, fieldIndex ->
            val field = table.fields[fieldIndex]
            val cell = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(widths[i], ViewGroup.LayoutParams.MATCH_PARENT)
                gravity = UiKit.gravityForDbfType(field.type)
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
            indices.getOrNull(position)?.let { record ->
                setSelected(record)
                onClick(record)
            }
        }
        row.setOnLongClickListener {
            val position = (it.tag as? Int) ?: return@setOnLongClickListener false
            val record = indices.getOrNull(position) ?: return@setOnLongClickListener false
            setSelected(record)
            onLongClick(record)
            true
        }

        return VH(row, idx, cells)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.row.tag = position
        val recordIndex = indices[position]
        val isSelected = recordIndex == selected

        val surface = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorSurfaceVariant)
        val error = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorError)
        val primary = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorPrimary)
        val onSurface = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorOnSurface)
        val onVariant = MaterialColors.getColor(holder.row, com.google.android.material.R.attr.colorOnSurfaceVariant)

        val record = try {
            cachedRecord(recordIndex)
        } catch (e: Exception) {
            null
        }
        val deleted = record != null && (record[0].toInt() and 0xFF) == 0x2A

        holder.row.setBackgroundColor(
            when {
                deleted -> ColorUtils.blendARGB(surface, error, 0.16f)
                isSelected -> ColorUtils.blendARGB(surface, primary, 0.22f)
                position % 2 == 0 -> surface
                else -> ColorUtils.blendARGB(surface, variant, 0.45f)
            }
        )
        holder.index.text = (recordIndex + 1).toString()
        holder.index.setTextColor(if (deleted) error else onVariant)

        if (record == null) {
            holder.cells.forEach { it.text = "" }
            return
        }
        fieldIndices.forEachIndexed { i, fieldIndex ->
            if (i >= holder.cells.size) return@forEachIndexed
            val field = table.fields.getOrNull(fieldIndex) ?: return@forEachIndexed
            holder.cells[i].text = try {
                table.text(record, field)
            } catch (e: Exception) {
                ""
            }
            holder.cells[i].setTextColor(if (deleted) error else onSurface)
        }
    }
}
