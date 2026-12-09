package com.dbfplus.android.io

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.database.sqlite.SQLiteDatabase
import android.graphics.pdf.PdfDocument
import android.text.TextPaint
import android.text.TextUtils
import java.io.BufferedWriter
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tabla neutral que puede venir de un DBF, de SQLite o de cualquier otra
 * fuente. Los exportadores de [DataExport] trabajan solo con esta estructura,
 * de modo que no dependen del motor de origen.
 *
 * [numeric] indica, columna a columna, si el contenido debe tratarse como
 * numero (INTEGER/DOUBLE en SQL, celdas numericas en Excel, etc.).
 */
data class DataTable(
    val title: String,
    val columns: List<String>,
    val rows: List<List<String>>,
    val numeric: BooleanArray = BooleanArray(columns.size)
)

/** Formatos que entiende el motor generico de exportacion. */
enum class DataFormat(val label: String, val extension: String, val mime: String) {
    CSV_SEMICOLON("CSV (separado por ;)", "csv", "text/csv"),
    CSV_COMMA("CSV (separado por ,)", "csv", "text/csv"),
    XLSX(
        "Excel moderno (.xlsx)",
        "xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    ),
    XLS("Excel 2003 (SpreadsheetML)", "xls", "application/vnd.ms-excel"),
    HTML("Página HTML", "html", "text/html"),
    XML("XML", "xml", "application/xml"),
    JSON("JSON", "json", "application/json"),
    RTF("RTF (Word / Writer)", "rtf", "application/rtf"),
    SQL("SQL (CREATE + INSERT)", "sql", "application/sql"),
    PDF("PDF", "pdf", "application/pdf")
}

/**
 * Motor de exportacion generico. Escribe sobre el [OutputStream] del llamador
 * y no lo cierra (salvo que el propio formato necesite finalizar un ZIP, en
 * cuyo caso se usa un envoltorio que solo hace flush).
 */
object DataExport {

    private const val XML_HEADER =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"

    private val INTEGER_NUMBER = Regex("^[+-]?\\d+$")
    private val DECIMAL_NUMBER =
        Regex("^[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)(?:[eE][+-]?\\d+)?$")
    private val COMMA_NUMBER = Regex("^[+-]?\\d+,\\d+$")

    // ------------------------------------------------------------------ API

    fun write(
        data: DataTable,
        out: OutputStream,
        format: DataFormat,
        includeHeaders: Boolean = true
    ) {
        when (format) {
            DataFormat.CSV_SEMICOLON -> csv(data, out, ';', includeHeaders)
            DataFormat.CSV_COMMA -> csv(data, out, ',', includeHeaders)
            DataFormat.XLSX -> xlsx(data, out, includeHeaders)
            DataFormat.XLS -> xls(data, out, includeHeaders)
            DataFormat.HTML -> html(data, out, includeHeaders)
            DataFormat.XML -> xml(data, out)
            DataFormat.JSON -> json(data, out)
            DataFormat.RTF -> rtf(data, out, includeHeaders)
            DataFormat.SQL -> sql(data, out)
            DataFormat.PDF -> pdf(data, out, includeHeaders)
        }
    }

    /**
     * Crea una base SQLite real (.db3) y la copia al [out]. Se necesita un
     * directorio temporal porque SQLite trabaja sobre archivos, no sobre
     * flujos de salida.
     */
    fun writeSqlite(data: DataTable, out: OutputStream, cacheDir: File) {
        cacheDir.mkdirs()
        val temp = File.createTempFile("dbfplus_export_", ".db3", cacheDir)
        val usedColumns = HashSet<String>()
        val columns = data.columns.mapIndexed { i, raw ->
            uniqueIdentifier(raw.ifBlank { "columna_${i + 1}" }, usedColumns)
        }
        val tableName = uniqueIdentifier(
            data.title.substringBeforeLast('.').ifBlank { "tabla" },
            HashSet()
        )
        try {
            temp.delete()
            val db = SQLiteDatabase.openOrCreateDatabase(temp, null)
            try {
                try { db.disableWriteAheadLogging() } catch (_: Exception) { }
                db.beginTransaction()
                try {
                    val defs = columns.mapIndexed { i, name ->
                        val type = if (data.numeric.getOrElse(i) { false }) "REAL" else "TEXT"
                        "\"$name\" $type"
                    }
                    db.execSQL("CREATE TABLE \"$tableName\" (${defs.joinToString(", ")})")
                    val sql = "INSERT INTO \"$tableName\" VALUES (" +
                        columns.joinToString(", ") { "?" } + ")"
                    val stmt = db.compileStatement(sql)
                    try {
                        for (row in data.rows) {
                            columns.indices.forEach { i ->
                                val value = row.getOrNull(i)?.trim().orEmpty()
                                when {
                                    value.isEmpty() -> stmt.bindNull(i + 1)
                                    data.numeric.getOrElse(i) { false } ->
                                        stmt.bindDouble(i + 1, value.replace(',', '.').toDoubleOrNull() ?: 0.0)
                                    else -> stmt.bindString(i + 1, value)
                                }
                            }
                            stmt.executeInsert()
                            stmt.clearBindings()
                        }
                    } finally {
                        stmt.close()
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } finally {
                db.close()
            }
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                try { File(temp.absolutePath + suffix).delete() } catch (_: Exception) { }
            }
            temp.inputStream().use { it.copyTo(out) }
        } finally {
            try { temp.delete() } catch (_: Exception) { }
        }
    }

    private fun uniqueIdentifier(raw: String, used: MutableSet<String>): String {
        val base = raw.trim()
            .replace(Regex("[^\\p{L}\\p{N}_]"), "_")
            .ifBlank { "columna" }
            .let { if (it.first().isDigit()) "_$it" else it }
        var name = base
        var n = 2
        while (!used.add(name.lowercase(Locale.ROOT))) {
            name = "${base}_$n"
            n++
        }
        return name
    }

    // ------------------------------------------------------------------ CSV

    private fun csv(data: DataTable, out: OutputStream, separator: Char, headers: Boolean) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        // BOM: Excel en Windows abre correctamente los acentos.
        writer.write("\uFEFF")
        if (headers && data.columns.isNotEmpty()) {
            writer.write(data.columns.joinToString(separator.toString()) { escapeCsv(it, separator) })
            writer.write("\r\n")
        }
        for (row in data.rows) {
            val line = StringBuilder()
            for (c in data.columns.indices) {
                if (c > 0) line.append(separator)
                line.append(escapeCsv(row.getOrElse(c) { "" }, separator))
            }
            writer.write(line.toString())
            writer.write("\r\n")
        }
        writer.flush()
    }

    private fun escapeCsv(value: String, separator: Char): String {
        val needsQuotes = value.indexOf(separator) >= 0 ||
            value.indexOf('"') >= 0 ||
            value.indexOf('\n') >= 0 ||
            value.indexOf('\r') >= 0
        val escaped = value.replace("\"", "\"\"")
        return if (needsQuotes) "\"$escaped\"" else escaped
    }

    // ------------------------------------------------------------ XLSX real

    private fun xlsx(data: DataTable, out: OutputStream, headers: Boolean) {
        val zip = ZipOutputStream(NonClosingOutputStream(out))
        try {
            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            put("[Content_Types].xml", contentTypesXml())
            put("_rels/.rels", rootRelsXml())
            put("xl/workbook.xml", workbookXml(sheetName(data.title)))
            put("xl/_rels/workbook.xml.rels", workbookRelsXml())
            put("xl/styles.xml", stylesXml())
            put("xl/worksheets/sheet1.xml", sheetXml(data, headers))
        } finally {
            // Cierra el ZIP (escribe el directorio central) sin cerrar el
            // stream que nos presto el llamador.
            zip.close()
        }
    }

    private fun contentTypesXml(): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
          <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
          <Default Extension="xml" ContentType="application/xml"/>
          <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
          <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
          <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
        </Types>
    """.trimIndent()

    private fun rootRelsXml(): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
        </Relationships>
    """.trimIndent()

    private fun workbookXml(sheet: String): String = buildString {
        append(XML_HEADER).append('\n')
        append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
        append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">")
        append("<sheets><sheet name=\"").append(escXml(sheet))
        append("\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>")
    }

    private fun workbookRelsXml(): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
        </Relationships>
    """.trimIndent()

    private fun stylesXml(): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
          <fonts count="2">
            <font><sz val="11"/><name val="Calibri"/><family val="2"/></font>
            <font><b/><sz val="11"/><name val="Calibri"/><family val="2"/></font>
          </fonts>
          <fills count="2">
            <fill><patternFill patternType="none"/></fill>
            <fill><patternFill patternType="gray125"/></fill>
          </fills>
          <borders count="1">
            <border><left/><right/><top/><bottom/><diagonal/></border>
          </borders>
          <cellStyleXfs count="1">
            <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
          </cellStyleXfs>
          <cellXfs count="2">
            <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
            <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
          </cellXfs>
          <cellStyles count="1">
            <cellStyle name="Normal" xfId="0" builtinId="0"/>
          </cellStyles>
        </styleSheet>
    """.trimIndent()

    private fun sheetXml(data: DataTable, headers: Boolean): String {
        val sb = StringBuilder(16 * 1024)
        sb.append(XML_HEADER).append('\n')
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
        // Panel congelado en la fila 2 (la fila 1 queda como encabezado).
        sb.append("<sheetViews><sheetView workbookViewId=\"0\">")
        sb.append("<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>")
        sb.append("</sheetView></sheetViews>")
        sb.append("<sheetFormatPr defaultRowHeight=\"15\"/>")

        val widths = columnWidths(data)
        if (widths.isNotEmpty()) {
            sb.append("<cols>")
            widths.forEachIndexed { index, width ->
                val n = index + 1
                sb.append("<col min=\"").append(n).append("\" max=\"").append(n)
                    .append("\" width=\"").append(formatDecimal(width))
                    .append("\" customWidth=\"1\"/>")
            }
            sb.append("</cols>")
        }

        sb.append("<sheetData>")
        var rowNumber = 1
        if (headers && data.columns.isNotEmpty()) {
            sb.append("<row r=\"").append(rowNumber).append("\">")
            data.columns.forEachIndexed { c, name ->
                sb.append("<c r=\"").append(columnLetter(c)).append(rowNumber)
                    .append("\" s=\"1\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                    .append(escXml(name)).append("</t></is></c>")
            }
            sb.append("</row>")
            rowNumber++
        }

        for (row in data.rows) {
            sb.append("<row r=\"").append(rowNumber).append("\">")
            for (c in data.columns.indices) {
                val value = row.getOrElse(c) { "" }
                val reference = columnLetter(c) + rowNumber
                val isNumeric = c < data.numeric.size && data.numeric[c]
                val number = if (isNumeric) plainNumber(value) else null
                when {
                    number != null ->
                        sb.append("<c r=\"").append(reference).append("\"><v>")
                            .append(number).append("</v></c>")
                    value.isEmpty() ->
                        sb.append("<c r=\"").append(reference).append("\"/>")
                    else ->
                        sb.append("<c r=\"").append(reference)
                            .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                            .append(escXml(value)).append("</t></is></c>")
                }
            }
            sb.append("</row>")
            rowNumber++
        }

        sb.append("</sheetData></worksheet>")
        return sb.toString()
    }

    /** Letra de columna de Excel: 0 -> A, 25 -> Z, 26 -> AA. */
    private fun columnLetter(index: Int): String {
        var n = index + 1
        val sb = StringBuilder()
        while (n > 0) {
            val remainder = (n - 1) % 26
            sb.append(('A'.code + remainder).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    /** Ancho aproximado en caracteres, acotado para que la hoja sea legible. */
    private fun columnWidths(data: DataTable): FloatArray {
        val widths = FloatArray(data.columns.size)
        for (c in data.columns.indices) {
            var maxLength = data.columns[c].length.coerceAtMost(80)
            for (row in data.rows) {
                val length = row.getOrElse(c) { "" }.length
                if (length > maxLength) maxLength = length
            }
            widths[c] = (maxLength + 2).coerceIn(8, 60).toFloat()
        }
        return widths
    }

    // ------------------------------------------------------- Excel 2003 XML

    private fun xls(data: DataTable, out: OutputStream, headers: Boolean) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        writer.write("<?mso-application progid=\"Excel.Sheet\"?>\n")
        writer.write("<Workbook xmlns=\"urn:schemas-microsoft-com:office:spreadsheet\" ")
        writer.write("xmlns:ss=\"urn:schemas-microsoft-com:office:spreadsheet\" ")
        writer.write("xmlns:x=\"urn:schemas-microsoft-com:office:excel\">\n")
        writer.write("<Styles>")
        writer.write("<Style ss:ID=\"Default\" ss:Name=\"Normal\">")
        writer.write("<Font ss:FontName=\"Calibri\" ss:Size=\"11\"/></Style>")
        writer.write("<Style ss:ID=\"h\">")
        writer.write("<Font ss:FontName=\"Calibri\" ss:Size=\"11\" ss:Bold=\"1\"/></Style>")
        writer.write("</Styles>\n")
        writer.write("<Worksheet ss:Name=\"")
        writer.write(escXml(sheetName(data.title)))
        writer.write("\"><Table>\n")

        for (c in data.columns.indices) {
            var maxLength = data.columns[c].length.coerceAtMost(60)
            for (row in data.rows) {
                val length = row.getOrElse(c) { "" }.length
                if (length > maxLength) maxLength = length
            }
            val width = (maxLength * 7 + 12).coerceIn(50, 400)
            writer.write("<Column ss:Index=\"${c + 1}\" ss:AutoFitWidth=\"0\" ss:Width=\"$width\"/>\n")
        }

        if (headers && data.columns.isNotEmpty()) {
            writer.write("<Row>")
            for (name in data.columns) {
                writer.write("<Cell ss:StyleID=\"h\"><Data ss:Type=\"String\">")
                writer.write(escXml(name))
                writer.write("</Data></Cell>")
            }
            writer.write("</Row>\n")
        }

        for (row in data.rows) {
            writer.write("<Row>")
            for (c in data.columns.indices) {
                val value = row.getOrElse(c) { "" }
                val isNumeric = c < data.numeric.size && data.numeric[c]
                val number = if (isNumeric) plainNumber(value) else null
                when {
                    number != null ->
                        writer.write("<Cell><Data ss:Type=\"Number\">$number</Data></Cell>")
                    value.isEmpty() ->
                        writer.write("<Cell/>")
                    else -> {
                        writer.write("<Cell><Data ss:Type=\"String\">")
                        writer.write(escXml(value))
                        writer.write("</Data></Cell>")
                    }
                }
            }
            writer.write("</Row>\n")
        }

        writer.write("</Table></Worksheet></Workbook>")
        writer.flush()
    }

    // ----------------------------------------------------------------- HTML

    private fun html(data: DataTable, out: OutputStream, headers: Boolean) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        val title = data.title.ifBlank { "Tabla" }
        writer.write("<!DOCTYPE html>\n<html lang=\"es\"><head><meta charset=\"utf-8\">")
        writer.write("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        writer.write("<title>${escHtml(title)}</title>")
        writer.write(
            "<style>" +
                "body{font-family:system-ui,'Segoe UI',Arial,sans-serif;margin:24px;color:#20242b}" +
                "h1{font-size:20px;margin:0 0 4px}" +
                ".meta{color:#667085;font-size:12px;margin-bottom:16px}" +
                "table{border-collapse:collapse;font-size:13px}" +
                "th,td{border:1px solid #98a2b3;padding:5px 8px;text-align:left;vertical-align:top}" +
                "th{background:#e6ecf5;font-weight:600}" +
                "tbody tr:nth-child(even) td{background:#f7f9fc}" +
                ".num{text-align:right;font-variant-numeric:tabular-nums}" +
                "</style></head><body>"
        )
        writer.write("<h1>${escHtml(title)}</h1>")
        writer.write("<div class=\"meta\">${data.rows.size} fila(s) · ${data.columns.size} columna(s)</div>")

        if (data.columns.isEmpty()) {
            writer.write("<p>La tabla no tiene columnas para mostrar.</p>")
        } else {
            writer.write("<table>")
            if (headers) {
                writer.write("<thead><tr>")
                for (name in data.columns) writer.write("<th>${escHtml(name)}</th>")
                writer.write("</tr></thead>")
            }
            writer.write("<tbody>")
            for (row in data.rows) {
                writer.write("<tr>")
                for (c in data.columns.indices) {
                    val css = if (c < data.numeric.size && data.numeric[c]) " class=\"num\"" else ""
                    writer.write("<td$css>${escHtml(row.getOrElse(c) { "" })}</td>")
                }
                writer.write("</tr>")
            }
            writer.write("</tbody></table>")
        }

        writer.write("</body></html>")
        writer.flush()
    }

    // ------------------------------------------------------------------ XML

    private fun xml(data: DataTable, out: OutputStream) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        writer.write("<tabla nombre=\"${escXml(data.title.ifBlank { "tabla" })}\">\n")

        if (data.columns.isNotEmpty()) {
            val tags = safeTags(data.columns)
            for (row in data.rows) {
                writer.write("  <registro>\n")
                for (c in data.columns.indices) {
                    val tag = tags[c]
                    writer.write("    <$tag>${escXml(row.getOrElse(c) { "" })}</$tag>\n")
                }
                writer.write("  </registro>\n")
            }
        }

        writer.write("</tabla>\n")
        writer.flush()
    }

    /** Convierte nombres de columna en etiquetas XML validas y unicas. */
    private fun safeTags(columns: List<String>): List<String> {
        val used = HashMap<String, Int>()
        return columns.map { original ->
            var tag = original.trim().replace(Regex("[^A-Za-z0-9_.-]"), "_")
            if (tag.isEmpty()) tag = "campo"
            if (tag[0].isDigit() || tag[0] == '.' || tag[0] == '-') tag = "_$tag"
            if (tag.startsWith("xml", ignoreCase = true)) tag = "_$tag"

            val count = (used[tag] ?: 0) + 1
            used[tag] = count
            if (count == 1) tag else "${tag}_$count"
        }
    }

    // ----------------------------------------------------------------- JSON

    private fun json(data: DataTable, out: OutputStream) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        writer.write("[")
        if (data.columns.isNotEmpty()) {
            data.rows.forEachIndexed { rowIndex, row ->
                if (rowIndex > 0) writer.write(",")
                writer.write("\n  {")
                data.columns.forEachIndexed { c, name ->
                    if (c > 0) writer.write(", ")
                    writer.write("\"${jsonEsc(name)}\": ")
                    val value = row.getOrElse(c) { "" }
                    val isNumeric = c < data.numeric.size && data.numeric[c]
                    val number = if (isNumeric) plainNumber(value) else null
                    if (number != null) {
                        writer.write(number)
                    } else {
                        writer.write("\"${jsonEsc(value)}\"")
                    }
                }
                writer.write("}")
            }
            writer.write("\n")
        }
        writer.write("]\n")
        writer.flush()
    }

    // ------------------------------------------------------------------ RTF

    private fun rtf(data: DataTable, out: OutputStream, headers: Boolean) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.US_ASCII))
        writer.write("{\\rtf1\\ansi\\ansicpg1252\\deff0{\\fonttbl{\\f0 Calibri;}}\\f0\\fs18 ")
        writer.write("\\b ${rtfEsc(data.title.ifBlank { "Tabla" })}\\b0\\par\n")

        if (data.columns.isEmpty()) {
            writer.write("(sin columnas)\\par\n}")
            writer.flush()
            return
        }

        if (headers) {
            data.columns.forEachIndexed { c, name ->
                if (c > 0) writer.write("\\tab ")
                writer.write("\\b ${rtfEsc(name)}\\b0")
            }
            writer.write("\\par\n")
        }

        for (row in data.rows) {
            for (c in data.columns.indices) {
                if (c > 0) writer.write("\\tab ")
                writer.write(rtfEsc(row.getOrElse(c) { "" }))
            }
            writer.write("\\par\n")
        }

        writer.write("}")
        writer.flush()
    }

    // ------------------------------------------------------------------ SQL

    private fun sql(data: DataTable, out: OutputStream) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        val tableName = sqlIdentifier(data.title.substringBeforeLast('.').ifBlank { "tabla" })
        writer.write("-- Exportado por DBF Plus Android\n")
        writer.write("-- Tabla: ${data.title.replace('\n', ' ').replace('\r', ' ')}\n")

        if (data.columns.isEmpty()) {
            writer.write("-- La tabla no tiene columnas.\n")
            writer.flush()
            return
        }

        val names = sqlIdentifiers(data.columns)
        writer.write("CREATE TABLE $tableName (\n")
        names.forEachIndexed { c, name ->
            writer.write("  $name ${sqlType(data, c)}")
            if (c < names.lastIndex) writer.write(",")
            writer.write("\n")
        }
        writer.write(");\n")

        for (row in data.rows) {
            writer.write("INSERT INTO $tableName (${names.joinToString(", ")}) VALUES (")
            for (c in data.columns.indices) {
                if (c > 0) writer.write(", ")
                val value = row.getOrElse(c) { "" }
                val isNumeric = c < data.numeric.size && data.numeric[c]
                val number = if (isNumeric) plainNumber(value) else null
                when {
                    number != null -> writer.write(number)
                    isNumeric && value.isBlank() -> writer.write("NULL")
                    else -> writer.write("'${value.replace("'", "''")}'")
                }
            }
            writer.write(");\n")
        }

        writer.flush()
    }

    private fun sqlType(data: DataTable, column: Int): String {
        val isNumeric = column < data.numeric.size && data.numeric[column]
        if (!isNumeric) {
            var maxLength = data.columns[column].length
            for (row in data.rows) {
                val length = row.getOrElse(column) { "" }.length
                if (length > maxLength) maxLength = length
            }
            return "VARCHAR(${maxLength.coerceIn(1, 4000)})"
        }

        var hasValue = false
        var allIntegers = true
        for (row in data.rows) {
            val value = row.getOrElse(column) { "" }.trim()
            if (value.isEmpty()) continue
            hasValue = true
            if (value.toLongOrNull() == null) {
                allIntegers = false
                break
            }
        }
        return if (hasValue && allIntegers) "INTEGER" else "DOUBLE"
    }

    private fun sqlIdentifier(value: String): String {
        var identifier = value.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
        if (identifier.isEmpty()) identifier = "tabla"
        if (identifier[0].isDigit()) identifier = "_$identifier"
        if (identifier.length > 64) identifier = identifier.take(64)
        return identifier
    }

    private fun sqlIdentifiers(columns: List<String>): List<String> {
        val used = HashMap<String, Int>()
        return columns.map { column ->
            val base = sqlIdentifier(column.ifBlank { "columna" })
            val count = (used[base] ?: 0) + 1
            used[base] = count
            if (count == 1) base else "${base}_$count"
        }
    }

    // ------------------------------------------------------------------ PDF

    private fun pdf(data: DataTable, out: OutputStream, headers: Boolean) {
        val document = PdfDocument()
        try {
            val pageWidth = 842
            val pageHeight = 595
            val margin = 24f
            val availableWidth = pageWidth - margin * 2

            val columns = data.columns
            val columnCount = columns.size
            val rowCount = data.rows.size

            // Si hay muchas columnas reducimos la letra hasta 6 pt para que
            // quepan todas sin salirse de la pagina.
            val fontSize = when {
                columnCount == 0 -> 9f
                availableWidth / columnCount < 34f -> 6f
                availableWidth / columnCount < 42f -> 7f
                availableWidth / columnCount < 52f -> 8f
                else -> 9f
            }

            val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 15f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                color = Color.rgb(28, 39, 56)
            }
            val infoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 8.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                color = Color.rgb(90, 100, 115)
            }
            val cellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = fontSize
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                color = Color.rgb(24, 26, 30)
            }
            val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = fontSize
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                color = Color.rgb(22, 37, 61)
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 0.5f
                color = Color.rgb(188, 197, 211)
            }

            val headerFill = Color.rgb(226, 233, 244)
            val alternateFill = Color.rgb(247, 249, 252)
            val cellPadding = if (fontSize <= 7f) 2.5f else 4f

            // Anchos proporcionales al contenido. Para no medir millones de
            // celdas en tablas enormes, la muestra se limita a 500 filas.
            val widths = FloatArray(columnCount)
            if (columnCount > 0) {
                val sampleRows = minOf(rowCount, 500)
                val natural = FloatArray(columnCount)
                for (c in 0 until columnCount) {
                    var maxWidth = headerPaint.measureText(
                        columns[c].replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                    )
                    for (r in 0 until sampleRows) {
                        val value = data.rows[r].getOrElse(c) { "" }
                            .replace('\n', ' ')
                            .replace('\r', ' ')
                            .replace('\t', ' ')
                        if (value.isNotEmpty()) {
                            val measured = cellPaint.measureText(value)
                            if (measured > maxWidth) maxWidth = measured
                        }
                    }
                    natural[c] = (maxWidth + cellPadding * 2).coerceIn(28f, 220f)
                }

                val total = natural.sum()
                if (total <= availableWidth) {
                    natural.copyInto(widths)
                } else {
                    val factor = availableWidth / total
                    for (c in 0 until columnCount) widths[c] = natural[c] * factor
                }
            }

            val titleBaseline = margin + 15f
            val infoBaseline = titleBaseline + 14f
            val tableTop = infoBaseline + 9f
            val rowHeight = maxOf(14f, fontSize * 1.75f + 4f)
            val headerHeight = maxOf(16f, fontSize * 1.8f + 5f)
            val footerBaseline = pageHeight - 10f
            val bottomLimit = pageHeight - margin
            val firstRowTop = if (headers) tableTop + headerHeight else tableTop
            val rowsPerPage = maxOf(1, ((bottomLimit - firstRowTop) / rowHeight).toInt())

            val title = data.title.ifBlank { "Tabla" }
            val dateText = "Generado: " +
                SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())

            var rowIndex = 0
            var pageNumber = 1
            do {
                val page = document.startPage(
                    PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
                )
                try {
                    val canvas = page.canvas

                    drawEllipsized(canvas, title, margin, titleBaseline, availableWidth, titlePaint)
                    canvas.drawText(dateText, margin, infoBaseline, infoPaint)
                    canvas.drawLine(
                        margin, tableTop - 4f,
                        pageWidth - margin, tableTop - 4f,
                        linePaint
                    )

                    var y = tableTop
                    if (columnCount == 0) {
                        canvas.drawText(
                            "La tabla no tiene columnas para mostrar.",
                            margin, tableTop + 14f, cellPaint
                        )
                        // Evita un bucle infinito si hubiera filas sin columnas.
                        rowIndex = rowCount
                    } else {
                        if (headers) {
                            fillPaint.color = headerFill
                            canvas.drawRect(
                                margin, y, margin + availableWidth, y + headerHeight, fillPaint
                            )
                            var x = margin
                            for (c in 0 until columnCount) {
                                val headerValue = columns[c]
                                    .replace('\n', ' ')
                                    .replace('\r', ' ')
                                    .replace('\t', ' ')
                                drawEllipsized(
                                    canvas, headerValue,
                                    x + cellPadding,
                                    y + headerHeight / 2f + fontSize * 0.35f,
                                    widths[c] - cellPadding * 2,
                                    headerPaint
                                )
                                x += widths[c]
                            }
                            canvas.drawLine(
                                margin, y + headerHeight,
                                margin + availableWidth, y + headerHeight, linePaint
                            )
                            x = margin
                            for (c in 0 until columnCount) {
                                canvas.drawLine(x, y, x, y + headerHeight, linePaint)
                                x += widths[c]
                            }
                            canvas.drawLine(
                                margin + availableWidth, y,
                                margin + availableWidth, y + headerHeight, linePaint
                            )
                            y += headerHeight
                        }

                        if (rowCount == 0) {
                            canvas.drawText(
                                "Sin registros.", margin + cellPadding,
                                y + rowHeight, cellPaint
                            )
                        } else {
                            val end = minOf(rowIndex + rowsPerPage, rowCount)
                            var r = rowIndex
                            while (r < end) {
                                if ((r - rowIndex) % 2 == 1) {
                                    fillPaint.color = alternateFill
                                    canvas.drawRect(
                                        margin, y,
                                        margin + availableWidth, y + rowHeight,
                                        fillPaint
                                    )
                                }

                                var x = margin
                                for (c in 0 until columnCount) {
                                    val value = data.rows[r].getOrElse(c) { "" }
                                        .replace('\n', ' ')
                                        .replace('\r', ' ')
                                        .replace('\t', ' ')
                                    drawEllipsized(
                                        canvas, value,
                                        x + cellPadding,
                                        y + rowHeight / 2f + fontSize * 0.35f,
                                        widths[c] - cellPadding * 2,
                                        cellPaint
                                    )
                                    x += widths[c]
                                }

                                // Cuadricula: lineas superior, inferior y verticales.
                                canvas.drawLine(margin, y, margin + availableWidth, y, linePaint)
                                canvas.drawLine(
                                    margin, y + rowHeight,
                                    margin + availableWidth, y + rowHeight, linePaint
                                )
                                x = margin
                                for (c in 0 until columnCount) {
                                    canvas.drawLine(x, y, x, y + rowHeight, linePaint)
                                    x += widths[c]
                                }
                                canvas.drawLine(
                                    margin + availableWidth, y,
                                    margin + availableWidth, y + rowHeight, linePaint
                                )

                                y += rowHeight
                                r++
                            }
                            rowIndex = end
                        }
                    }

                    // Pie de pagina: titulo recortado y numero de pagina.
                    val pageLabel = "Página $pageNumber"
                    val labelWidth = infoPaint.measureText(pageLabel)
                    val footerTitleWidth =
                        (availableWidth - labelWidth - 16f).coerceAtLeast(1f)
                    drawEllipsized(
                        canvas, title, margin, footerBaseline, footerTitleWidth, infoPaint
                    )
                    canvas.drawText(
                        pageLabel,
                        pageWidth - margin - labelWidth,
                        footerBaseline,
                        infoPaint
                    )
                } finally {
                    document.finishPage(page)
                }
                pageNumber++
            } while (rowIndex < rowCount)

            document.writeTo(out)
        } finally {
            document.close()
        }
    }

    private fun drawEllipsized(
        canvas: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        width: Float,
        paint: TextPaint
    ) {
        if (text.isEmpty()) return
        val safeWidth = width.coerceAtLeast(1f)
        val clipped = TextUtils.ellipsize(text, paint, safeWidth, TextUtils.TruncateAt.END)
            .toString()
        canvas.drawText(clipped, x, baseline, paint)
    }

    // ------------------------------------------------------------- utilidades

    /** Escapa texto para XML/HTML y elimina controles no permitidos. */
    private fun escXml(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\n' -> sb.append('\n')
                '\t' -> sb.append('\t')
                '\r' -> Unit // XML normaliza CR; con CRLF queda solo el LF
                else -> if (ch.code < 0x20) sb.append(' ') else sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun escHtml(value: String): String =
        escXml(value).replace("&apos;", "&#39;")

    private fun jsonEsc(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                        .append(java.lang.String.format(Locale.US, "%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    private fun rtfEsc(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when {
                ch == '\\' || ch == '{' || ch == '}' -> sb.append('\\').append(ch)
                ch == '\n' -> sb.append("\\line ")
                ch == '\r' -> Unit
                ch == '\t' -> sb.append("\\tab ")
                ch.code >= 127 -> {
                    // RTF usa valores con signo de 16 bits.
                    val code = if (ch.code > 32767) ch.code - 65536 else ch.code
                    sb.append("\\u").append(code).append('?')
                }
                ch.code < 0x20 -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Devuelve el numero normalizado si [value] es un numero razonable.
     * Acepta punto o coma decimal y notacion cientifica.
     */
    private fun numberText(value: String): String? {
        val text = value.trim()
        if (text.isEmpty()) return null
        val normalized = when {
            INTEGER_NUMBER.matches(text) || DECIMAL_NUMBER.matches(text) -> text
            COMMA_NUMBER.matches(text) -> text.replace(',', '.')
            else -> return null
        }
        if (normalized.toDoubleOrNull() == null) return null
        return normalized
    }

    /** Numero listo para JSON/Excel/SQL, sin ceros sobrantes ni signo +. */
    private fun plainNumber(value: String): String? {
        val number = numberText(value) ?: return null
        return try {
            java.math.BigDecimal(number).stripTrailingZeros().toPlainString()
        } catch (e: Exception) {
            number
        }
    }

    private fun formatDecimal(value: Float): String =
        java.lang.String.format(Locale.US, "%.2f", value)

    /** Nombre de hoja valido para Excel (maximo 31 caracteres y sin simbolos raros). */
    private fun sheetName(title: String): String {
        var name = title.substringBeforeLast('.').trim()
            .replace(Regex("[\\\\/:*?\\[\\]]"), "_")
            .replace(Regex("[\\x00-\\x1F]"), "_")
            .trim('\'')
        if (name.isEmpty()) name = "Tabla"
        if (name.length > 31) name = name.take(31)
        name = name.trim().trim('\'')
        if (name.isEmpty()) name = "Tabla"
        return name
    }

    /** Envoltorio que evita cerrar el OutputStream que pertenece al llamador. */
    private class NonClosingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        override fun close() {
            flush()
        }
    }
}
