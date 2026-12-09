package com.dbfplus.android.io

import com.dbfplus.android.dbf.DbfTable
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.Charset

/** Formatos de exportacion disponibles en el dialogo "Exportar". */
enum class ExportFormat(val label: String, val extension: String, val mime: String) {
    CSV("CSV (separado por ;)", "csv", "text/csv"),
    CSV_COMMA("CSV (separado por ,)", "csv", "text/csv"),
    XLS("Excel 2003 (SpreadsheetML)", "xls", "application/vnd.ms-excel"),
    XLSX(
        "Excel moderno (.xlsx)",
        "xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    ),
    HTML("Página HTML", "html", "text/html"),
    XML("XML", "xml", "application/xml"),
    JSON("JSON", "json", "application/json"),
    RTF("RTF (Word / Writer)", "rtf", "application/rtf"),
    SQL("SQL (CREATE + INSERT)", "sql", "application/sql"),
    SQLITE("Base SQLite (.db3)", "db3", "application/octet-stream"),
    PDF("PDF", "pdf", "application/pdf"),
    DBF("Copia DBF", "dbf", "application/octet-stream")
}

/**
 * Exportadores de texto. Todos escriben sobre un OutputStream y respetan
 * el orden de las columnas de la tabla.
 */
object Exporters {

    fun export(
        table: DbfTable,
        indices: IntArray,
        out: OutputStream,
        format: ExportFormat,
        includeHeaders: Boolean,
        cacheDir: java.io.File? = null
    ) {
        when (format) {
            ExportFormat.CSV -> csv(table, indices, out, ';', includeHeaders)
            ExportFormat.CSV_COMMA -> csv(table, indices, out, ',', includeHeaders)
            ExportFormat.XLS -> xls(table, indices, out, includeHeaders)
            ExportFormat.XLSX -> DataExport.write(
                toData(table, indices, includeHeaders),
                out,
                DataFormat.XLSX,
                includeHeaders
            )
            ExportFormat.HTML -> html(table, indices, out, includeHeaders)
            ExportFormat.XML -> xml(table, indices, out)
            ExportFormat.JSON -> json(table, indices, out)
            ExportFormat.RTF -> rtf(table, indices, out, includeHeaders)
            ExportFormat.SQL -> sql(table, indices, out)
            ExportFormat.SQLITE -> DataExport.writeSqlite(
                toData(table, indices, includeHeaders),
                out,
                cacheDir ?: throw IllegalStateException("Falta el directorio temporal")
            )
            ExportFormat.PDF -> DataExport.write(
                toData(table, indices, includeHeaders),
                out,
                DataFormat.PDF,
                includeHeaders
            )
            ExportFormat.DBF -> out.write(table.bytes())
        }
    }

    /**
     * Convierte una tabla DBF en [DataTable] para reutilizar el motor generico
     * de exportacion. [indices] son los registros visibles y se omiten los
     * marcados como borrados. [includeHeaders] se mantiene por simetria con
     * [export]; los nombres de campo viajan siempre en [DataTable.columns]
     * porque los formatos los necesitan para calcular anchos y tipos.
     */
    @Suppress("UNUSED_PARAMETER")
    fun toData(table: DbfTable, indices: IntArray, includeHeaders: Boolean = true): DataTable {
        val fields = table.fields
        val columns = fields.map { it.name }
        val numeric = BooleanArray(fields.size) { index ->
            fields[index].type.uppercaseChar() in charArrayOf('N', 'F', 'I', 'B', 'Y')
        }
        val dataRows = ArrayList<List<String>>()
        for (index in indices) {
            if (index !in 0 until table.recordCount) continue
            if (table.isDeleted(index)) continue
            val record = table.readRecord(index)
            dataRows.add(fields.map { table.text(record, it) })
        }
        return DataTable(table.fileName, columns, dataRows, numeric)
    }

    private fun rows(table: DbfTable, indices: IntArray, block: (ByteArray) -> Unit) {
        for (i in indices) {
            if (i !in 0 until table.recordCount) continue
            if (table.isDeleted(i)) continue
            block(table.readRecord(i))
        }
    }

    // ------------------------------------------------------------------- CSV

    private fun csv(table: DbfTable, indices: IntArray, out: OutputStream, sep: Char, headers: Boolean) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("\uFEFF")
        if (headers) {
            w.write(table.fields.joinToString(sep.toString()) { escapeCsv(it.name, sep) })
            w.write("\r\n")
        }
        rows(table, indices) { rec ->
            val line = StringBuilder()
            table.fields.forEachIndexed { idx, f ->
                if (idx > 0) line.append(sep)
                line.append(escapeCsv(table.text(rec, f), sep))
            }
            w.write(line.toString())
            w.write("\r\n")
        }
        w.flush()
    }

    private fun escapeCsv(v: String, sep: Char): String {
        val needs = v.contains(sep) || v.contains('"') || v.contains('\n') || v.contains('\r')
        val s = v.replace("\"", "\"\"")
        return if (needs) "\"$s\"" else s
    }

    // ------------------------------------------------------------------- HTML

    private fun html(table: DbfTable, indices: IntArray, out: OutputStream, headers: Boolean) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        w.write("<title>${esc(table.fileName)}</title>")
        w.write("<style>table{border-collapse:collapse;font:13px sans-serif}td,th{border:1px solid #999;padding:4px 7px}th{background:#eee}</style>")
        w.write("</head><body><table>")
        if (headers) {
            w.write("<tr>")
            table.fields.forEach { w.write("<th>${esc(it.name)}</th>") }
            w.write("</tr>")
        }
        rows(table, indices) { rec ->
            w.write("<tr>")
            table.fields.forEach { f -> w.write("<td>${esc(table.text(rec, f))}</td>") }
            w.write("</tr>")
        }
        w.write("</table></body></html>")
        w.flush()
    }

    // -------------------------------------------------------------------- XML

    private fun xml(table: DbfTable, indices: IntArray, out: OutputStream) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<table name=\"${esc(table.fileName)}\">\n")
        rows(table, indices) { rec ->
            w.write("  <record>\n")
            table.fields.forEach { f ->
                w.write("    <${tag(f.name)}>${esc(table.text(rec, f))}</${tag(f.name)}>\n")
            }
            w.write("  </record>\n")
        }
        w.write("</table>\n")
        w.flush()
    }

    // ------------------------------------------------------------------- JSON

    private fun json(table: DbfTable, indices: IntArray, out: OutputStream) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("[")
        var first = true
        rows(table, indices) { rec ->
            if (!first) w.write(",")
            first = false
            w.write("\n  {")
            table.fields.forEachIndexed { idx, f ->
                if (idx > 0) w.write(",")
                w.write("\"${jsonEsc(f.name)}\":\"${jsonEsc(table.text(rec, f))}\"")
            }
            w.write("}")
        }
        w.write("\n]\n")
        w.flush()
    }

    // -------------------------------------------------------------------- RTF

    private fun rtf(table: DbfTable, indices: IntArray, out: OutputStream, headers: Boolean) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.US_ASCII))
        w.write("{\\rtf1\\ansi\\deff0{\\fonttbl{\\f0 Courier New;}}\\f0\\fs18 ")
        if (headers) {
            table.fields.forEachIndexed { i, f ->
                if (i > 0) w.write("\\tab ")
                w.write("\\b ${rtfEsc(f.name)}\\b0")
            }
            w.write("\\par\n")
        }
        rows(table, indices) { rec ->
            table.fields.forEachIndexed { i, f ->
                if (i > 0) w.write("\\tab ")
                w.write(rtfEsc(table.text(rec, f)))
            }
            w.write("\\par\n")
        }
        w.write("}")
        w.flush()
    }

    // -------------------------------------------------------------------- SQL

    private fun sql(table: DbfTable, indices: IntArray, out: OutputStream) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        val name = identifier(table.file.nameWithoutExtension)
        w.write("-- Exportado por DBF Plus Android\n")
        w.write("CREATE TABLE $name (\n")
        table.fields.forEachIndexed { i, f ->
            val type = when (f.type.uppercaseChar()) {
                'N', 'F' -> if (f.decimals > 0) "DECIMAL(${f.length},${f.decimals})" else "INTEGER"
                'I', '+' -> "INTEGER"
                'B', 'Y' -> "DOUBLE"
                'D' -> "DATE"
                'T', '@' -> "TIMESTAMP"
                'L' -> "CHAR(1)"
                'M', 'G', 'P' -> "TEXT"
                else -> "VARCHAR(${f.length})"
            }
            w.write("  ${identifier(f.name)} $type")
            if (i < table.fields.lastIndex) w.write(",")
            w.write("\n")
        }
        w.write(");\n")
        rows(table, indices) { rec ->
            w.write("INSERT INTO $name VALUES (")
            table.fields.forEachIndexed { i, f ->
                if (i > 0) w.write(", ")
                val t = table.text(rec, f)
                val numeric = f.type.uppercaseChar() in charArrayOf('N', 'F', 'I', 'B', 'Y')
                w.write(if (numeric && t.isNotBlank() && t.trim().toDoubleOrNull() != null) t.trim() else "'${t.replace("'", "''")}'")
            }
            w.write(");\n")
        }
        w.flush()
    }

    // ------------------------------------------------------- Excel (XML 2003)

    private fun xls(table: DbfTable, indices: IntArray, out: OutputStream, headers: Boolean) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        w.write("<?mso-application progid=\"Excel.Sheet\"?>\n")
        w.write("<Workbook xmlns=\"urn:schemas-microsoft-com:office:spreadsheet\" ")
        w.write("xmlns:ss=\"urn:schemas-microsoft-com:office:spreadsheet\">\n")
        w.write("<Worksheet ss:Name=\"Tabla\"><Table>\n")
        if (headers) {
            w.write("<Row>")
            table.fields.forEach { w.write("<Cell><Data ss:Type=\"String\">${esc(it.name)}</Data></Cell>") }
            w.write("</Row>\n")
        }
        rows(table, indices) { rec ->
            w.write("<Row>")
            table.fields.forEach { f ->
                val t = table.text(rec, f)
                val numeric = f.type.uppercaseChar() in charArrayOf('N', 'F', 'I', 'B', 'Y') &&
                    t.isNotBlank() && t.trim().toDoubleOrNull() != null
                val type = if (numeric) "Number" else "String"
                w.write("<Cell><Data ss:Type=\"$type\">${esc(if (numeric) t.trim() else t)}</Data></Cell>")
            }
            w.write("</Row>\n")
        }
        w.write("</Table></Worksheet></Workbook>")
        w.flush()
    }

    // ------------------------------------------------------------------ utils

    private fun esc(v: String): String = v
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun jsonEsc(v: String): String = v
        .replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    private fun rtfEsc(v: String): String {
        val sb = StringBuilder()
        for (c in v) {
            when {
                c == '\\' || c == '{' || c == '}' -> sb.append('\\').append(c)
                c.code > 127 -> sb.append("\\u").append(c.code).append('?')
                c == '\n' -> sb.append("\\line ")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun tag(v: String): String {
        val t = v.trim().replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return if (t.isEmpty() || t[0].isDigit()) "_$t" else t
    }

    private fun identifier(v: String): String {
        val t = v.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
        return if (t.isEmpty() || t[0].isDigit()) "_$t" else t
    }

    /** Lee un archivo de texto probando UTF-8 y cayendo a Windows-1252. */
    fun decode(bytes: ByteArray): String {
        var start = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
        return try {
            val dec = Charsets.UTF_8.newDecoder()
            dec.decode(java.nio.ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        } catch (e: Exception) {
            String(bytes, start, bytes.size - start, Charset.forName("windows-1252"))
        }
    }
}
