package com.dbfplus.android.io

import com.dbfplus.android.ui.Errors

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.pdf.PrintedPdfDocument
import android.text.TextUtils
import com.dbfplus.android.dbf.DbfTable
import java.io.FileOutputStream

/** Adaptador de impresion: dibuja la tabla visible en un PDF paginado. */
class TablePrintAdapter(
    private val context: Context,
    private val table: DbfTable,
    private val fieldIndices: IntArray,
    private val title: String
) : PrintDocumentAdapter() {

    private var attributes: PrintAttributes? = null

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?
    ) {
        attributes = newAttributes
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }
        val info = PrintDocumentInfo.Builder("${title.removeSuffix(".dbf")}.pdf")
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .build()
        callback.onLayoutFinished(info, true)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback
    ) {
        val attrs = attributes
        if (attrs == null) {
            callback.onWriteFailed("Sin atributos de impresión")
            return
        }
        val pdf = PrintedPdfDocument(context, attrs)
        try {
            val rect = pdf.pageContentRect
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 8f
                color = 0xFF000000.toInt()
            }
            val headPaint = Paint(textPaint).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            textPaint.typeface = Typeface.MONOSPACE
            val rowHeight = 13f
            val rowsPerPage = ((rect.height() - rowHeight * 2) / rowHeight).toInt().coerceAtLeast(1)
            val columns = fieldIndices.size.coerceAtLeast(1)
            val colWidth = rect.width().toFloat() / columns
            val fieldNames = fieldIndices.map { table.fields.getOrNull(it)?.name ?: "" }

            var pageIndex = 0
            var row = 0
            do {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onWriteCancelled()
                    return
                }
                val page = pdf.startPage(pageIndex)
                val canvas = page.canvas
                var y = rect.top + rowHeight

                // Encabezado de columnas
                fieldNames.forEachIndexed { i, name ->
                    val x = rect.left + i * colWidth
                    drawClipped(canvas, name, x + 2, y, colWidth - 4, headPaint)
                }
                y += rowHeight + 2

                val end = minOf(row + rowsPerPage, table.recordCount)
                while (row < end) {
                    val rec = try { table.readRecord(row) } catch (e: Exception) { null }
                    if (rec != null) {
                        fieldIndices.forEachIndexed { i, fieldIndex ->
                            val f = table.fields.getOrNull(fieldIndex) ?: return@forEachIndexed
                            val x = rect.left + i * colWidth
                            drawClipped(canvas, table.text(rec, f), x + 2, y, colWidth - 4, textPaint)
                        }
                        y += rowHeight
                    }
                    row++
                }

                // Pie
                val footer = "${title}  ·  página ${pageIndex + 1}"
                canvas.drawText(footer, rect.left.toFloat(), (rect.bottom - 2).toFloat(), textPaint)
                pdf.finishPage(page)
                pageIndex++
            } while (row < table.recordCount)

            FileOutputStream(destination.fileDescriptor).use { pdf.writeTo(it) }
            callback.onWriteFinished(arrayOf(PageRange(0, pageIndex - 1)))
        } catch (e: Exception) {
            callback.onWriteFailed(Errors.humanize(e))
        } finally {
            pdf.close()
        }
    }

    private fun drawClipped(
        canvas: android.graphics.Canvas,
        text: String,
        x: Float,
        y: Float,
        width: Float,
        paint: Paint
    ) {
        val safeWidth = width.coerceAtLeast(4f)
        val textPaint = if (paint is android.text.TextPaint) paint else android.text.TextPaint(paint)
        val value = TextUtils.ellipsize(text, textPaint, safeWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(value, x, y, paint)
    }
}
