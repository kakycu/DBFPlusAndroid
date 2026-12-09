package com.dbfplus.android.io

import com.dbfplus.android.dbf.DbfTable
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter

/** Exporta la tabla completa (incluidos los registros marcados como borrados no). */
object CsvExporter {

    fun export(table: DbfTable, out: OutputStream) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("\uFEFF") // BOM para que Excel abra bien los acentos
        w.write(table.fields.joinToString(";") { escape(it.name) })
        w.write("\r\n")
        for (i in 0 until table.recordCount) {
            if (table.isDeleted(i)) continue
            val rec = table.readRecord(i)
            val line = StringBuilder()
            table.fields.forEachIndexed { idx, f ->
                if (idx > 0) line.append(';')
                line.append(escape(table.text(rec, f)))
            }
            w.write(line.toString())
            w.write("\r\n")
        }
        w.flush()
    }

    private fun escape(v: String): String {
        val needs = v.contains(';') || v.contains('"') || v.contains('\n') || v.contains('\r')
        val s = v.replace("\"", "\"\"")
        return if (needs) "\"$s\"" else s
    }
}
