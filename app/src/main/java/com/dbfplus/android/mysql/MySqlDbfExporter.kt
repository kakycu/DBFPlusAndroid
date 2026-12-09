package com.dbfplus.android.mysql

import com.dbfplus.android.ui.Errors

import com.dbfplus.android.dbf.CodePages
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.dbf.DbfTable
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Formato DBF de destino para la exportacion desde MySQL. */
data class DbfExportFormat(val label: String, val version: Int)

/** Progreso de una exportacion a DBF (una o varias tablas). */
data class DbfExportProgress(
    val table: String,
    val tableIndex: Int,
    val tableCount: Int,
    val rowsWritten: Long,
    val totalRows: Long,
    val percent: Int
)

/** Resultado de una exportacion a DBF. */
class DbfExportResult(
    val tables: Int,
    val rows: Long,
    val files: List<File>,
    val skippedColumns: List<String>
)

/**
 * Convierte tablas MySQL/MariaDB a DBF en los dialectos clasicos:
 * dBASE III, dBASE IV, FoxPro 2.x y Visual FoxPro.
 *
 * Los datos se leen por lotes con [MySqlClient.streamRows], de modo que una
 * tabla con cientos de miles de filas no tiene que caber entera en memoria.
 * Las columnas BLOB/binarias se omiten (DBF no las representa de forma
 * portable) y los textos de mas de 254 caracteres se guardan en un campo memo
 * (.DBT/.FPT) que acompaña al .DBF.
 */
object MySqlDbfExporter {

    /** Formatos ofrecidos en la interfaz. */
    val FORMATS: List<DbfExportFormat> = listOf(
        DbfExportFormat("dBASE III Plus (memo .DBT)", 0x03),
        DbfExportFormat("dBASE IV (memo .DBT)", 0x8B),
        DbfExportFormat("FoxPro 2.x (memo .FPT)", 0xF5),
        DbfExportFormat("Visual FoxPro (memo .FPT)", 0x30)
    )

    private const val BATCH_ROWS = 500
    private const val MAX_FIELDS = 255
    private const val MAX_RECORD_BYTES = 65_000
    private const val MAX_TEXT_LENGTH = 254

    private val FPT_VERSIONS = setOf(0x30, 0x31, 0x32, 0xF5, 0xFB, 0xFE)

    /** Nombres de tabla que ya se usaron, para no pisar archivos. */
    private val USED_FILE_BASE = HashSet<String>()

    /**
     * True si la tabla necesita un archivo memo para no perder texto largo.
     * La pantalla lo usa para decidir entre guardar un .DBF suelto o un ZIP.
     */
    fun needsMemo(columns: List<MySqlColumn>, format: DbfExportFormat): Boolean =
        columns.any { !it.isBlob && isMemoColumn(it) }

    /** Nombre sugerido para el .dbf o .zip de una tabla. */
    fun suggestFileName(table: String): String = "${safeFileBase(table)}.dbf"

    /** Nombre sugerido para el ZIP con todas las tablas. */
    fun suggestArchiveName(database: String): String =
        "${safeFileBase(database.ifBlank { "base" })}-dbf.zip"

    /** Nombre sugerido para el ZIP de una sola tabla (cuando necesita memo). */
    fun suggestTableArchiveName(table: String): String =
        "${safeFileBase(table)}-dbf.zip"

    /**
     * Exporta [table] al archivo [target] (normalmente en la cache de la app)
     * y devuelve los archivos creados: el .DBF y, si hace falta, el .DBT/.FPT.
     */
    fun exportTable(
        client: MySqlClient,
        table: String,
        target: File,
        format: DbfExportFormat,
        includeColumnMap: Boolean = false,
        onProgress: (DbfExportProgress) -> Unit = {}
    ): DbfExportResult {
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()

        val definition = definitionFor(client.columns(table), format)
        if (definition.mapping.isEmpty()) {
            throw IllegalStateException(
                "La tabla «$table» no tiene columnas que se puedan exportar a DBF"
            )
        }

        val version = if (definition.hasMemo) memoVersion(format.version) else format.version
        val dbf = DbfTable.create(target, definition.fields, version, CodePages.DEFAULT)
        var written = 0L
        try {
            val total = runCatching { client.rowCount(table) }.getOrDefault(0L)
            val batch = ArrayList<Map<Int, String>>(BATCH_ROWS)

            fun flush() {
                if (batch.isEmpty()) return
                dbf.appendRecords(batch)
                written += batch.size
                batch.clear()
                val percent = if (total > 0) {
                    ((written * 100) / total).toInt().coerceIn(0, 99)
                } else {
                    0
                }
                onProgress(
                    DbfExportProgress(
                        table = table,
                        tableIndex = 1,
                        tableCount = 1,
                        rowsWritten = written,
                        totalRows = total,
                        percent = percent
                    )
                )
            }

            client.streamRows(table, definition.mapping.map { it.column }) { row ->
                batch.add(valuesFor(row, definition))
                if (batch.size >= BATCH_ROWS) flush()
            }
            flush()
            dbf.flush()

            onProgress(
                DbfExportProgress(
                    table = table,
                    tableIndex = 1,
                    tableCount = 1,
                    rowsWritten = written,
                    totalRows = total,
                    percent = 100
                )
            )
        } finally {
            dbf.close()
        }

        val files = ArrayList<File>()
        files.add(target)
        val memo = memoFileFor(target, version)
        if (memo != null && memo.exists()) files.add(memo)

        if (includeColumnMap) {
            val dir = target.parentFile ?: target.absoluteFile.parentFile
            dir?.mkdirs()
            val mapFile = File(dir, "${target.nameWithoutExtension}_map.txt")
            mapFile.writeText(
                buildString {
                    appendLine("# Mapeo de columnas: MySQL -> DBF")
                    appendLine("# Tabla: $table")
                    appendLine("# Formato DBF: ${format.label}")
                    appendLine()
                    definition.mapping.forEach { m ->
                        appendLine("${m.column.name} -> ${m.field.name}")
                    }
                    if (definition.skipped.isNotEmpty()) {
                        appendLine()
                        appendLine("# Columnas omitidas:")
                        definition.skipped.forEach { appendLine("# $it") }
                    }
                },
                Charsets.UTF_8
            )
            files.add(mapFile)
        }

        return DbfExportResult(
            tables = 1,
            rows = written,
            files = files,
            skippedColumns = definition.skipped
        )
    }

    /**
     * Exporta todas las tablas y vistas de la base abierta a [directory].
     * Devuelve todos los archivos generados (.DBF y memos).
     */
    fun exportAll(
        client: MySqlClient,
        directory: File,
        format: DbfExportFormat,
        includeColumnMap: Boolean = false,
        onProgress: (DbfExportProgress) -> Unit = {}
    ): DbfExportResult {
        directory.mkdirs()
        val tables = client.tables()
        if (tables.isEmpty()) {
            throw IllegalStateException("La base de datos no tiene tablas")
        }

        synchronized(USED_FILE_BASE) { USED_FILE_BASE.clear() }

        val files = ArrayList<File>()
        val skipped = ArrayList<String>()
        var totalRows = 0L

        tables.forEachIndexed { index, name ->
            val target = File(directory, "${uniqueFileBase(name)}.dbf")
            try {
                val result = exportTable(client, name, target, format, includeColumnMap) { progress ->
                    val overall = ((index * 100 + progress.percent) / tables.size).coerceIn(0, 100)
                    onProgress(
                        DbfExportProgress(
                            table = name,
                            tableIndex = index + 1,
                            tableCount = tables.size,
                            rowsWritten = totalRows + progress.rowsWritten,
                            totalRows = 0,
                            percent = overall
                        )
                    )
                }
                totalRows += result.rows
                files.addAll(result.files)
                result.skippedColumns.forEach { skipped.add("$name.$it") }
            } catch (e: Throwable) {
                skipped.add("$name (error: ${Errors.humanize(e)})")
            }
        }

        if (files.isEmpty()) {
            throw IllegalStateException("No se pudo exportar ninguna tabla")
        }

        return DbfExportResult(
            tables = tables.size,
            rows = totalRows,
            files = files,
            skippedColumns = skipped
        )
    }

    /** Escribe los archivos indicados dentro de un ZIP (sin cerrar [out]). */
    fun writeZip(files: List<File>, out: OutputStream) {
        val buffered = BufferedOutputStream(out)
        val zip = ZipOutputStream(buffered)
        try {
            files.forEach { file ->
                if (!file.isFile) return@forEach
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
            zip.finish()
            buffered.flush()
            out.flush()
        } finally {
            try {
                zip.close()
            } catch (_: Exception) {
            }
            try {
                buffered.flush()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------- definicion

    private enum class Kind { TEXT, NUMERIC, DATE, DATETIME, LOGICAL }

    private class ColumnMap(
        val column: MySqlColumn,
        val field: DbfField,
        val kind: Kind
    )

    private class Definition(
        val mapping: List<ColumnMap>,
        val fields: List<DbfField>,
        val hasMemo: Boolean,
        val skipped: List<String>
    )

    private fun definitionFor(
        columns: List<MySqlColumn>,
        format: DbfExportFormat
    ): Definition {
        val mapping = ArrayList<ColumnMap>()
        val skipped = ArrayList<String>()
        val usedNames = HashSet<String>()
        var recordLength = 1
        var hasMemo = false

        for (column in columns) {
            if (column.isBlob) {
                skipped.add("${column.name} (tipo ${column.dataType} binario)")
                continue
            }
            if (mapping.size >= MAX_FIELDS) {
                skipped.add("${column.name} (límite de $MAX_FIELDS campos)")
                continue
            }

            val name = uniqueFieldName(column.name, usedNames)
            val mapped = mapColumn(column, name, format.version) ?: continue
            if (recordLength + mapped.field.length > MAX_RECORD_BYTES) {
                skipped.add("${column.name} (sin espacio en el registro DBF)")
                continue
            }
            recordLength += mapped.field.length
            if (mapped.field.type.uppercaseChar() == 'M') hasMemo = true
            mapping.add(mapped)
        }

        return Definition(
            mapping = mapping,
            fields = mapping.map { it.field },
            hasMemo = hasMemo,
            skipped = skipped
        )
    }

    private fun mapColumn(column: MySqlColumn, name: String, version: Int): ColumnMap? {
        val type = column.dataType.lowercase(Locale.ROOT)
        val maxNumeric = if (version in FPT_VERSIONS) 20 else 19

        return when {
            type == "tinyint" && column.typeLabel.contains("(1)") ->
                ColumnMap(column, DbfField(name, 'L', 1), Kind.LOGICAL)

            type == "bit" || type == "boolean" || type == "bool" ->
                ColumnMap(column, DbfField(name, 'L', 1), Kind.LOGICAL)

            type in INTEGER_TYPES -> {
                val length = when (type) {
                    "tinyint" -> 4
                    "smallint" -> 6
                    "mediumint" -> 9
                    "bigint" -> 20
                    else -> 11
                }.coerceAtMost(maxNumeric)
                ColumnMap(column, DbfField(name, 'N', length, 0), Kind.NUMERIC)
            }

            type == "decimal" || type == "numeric" || type == "dec" || type == "fixed" -> {
                val (precision, scale) = parseSize(column.typeLabel)
                    ?: Pair(18, column.decimals ?: 0)
                val length = (precision + if (scale > 0) 2 else 1)
                    .coerceIn(4, maxNumeric)
                val decimals = scale.coerceIn(0, (length - 2).coerceAtLeast(0))
                ColumnMap(column, DbfField(name, 'N', length, decimals), Kind.NUMERIC)
            }

            type == "float" || type == "double" || type == "real" -> {
                val decimals = (column.decimals ?: 6).coerceIn(0, 15)
                ColumnMap(column, DbfField(name, 'N', maxNumeric, decimals), Kind.NUMERIC)
            }

            type == "date" -> ColumnMap(column, DbfField(name, 'D', 8), Kind.DATE)

            type == "datetime" || type == "timestamp" -> {
                if (version in FPT_VERSIONS) {
                    ColumnMap(column, DbfField(name, 'T', 8), Kind.DATETIME)
                } else {
                    ColumnMap(column, DbfField(name, 'C', 19), Kind.DATETIME)
                }
            }

            type == "time" -> ColumnMap(column, DbfField(name, 'C', 8), Kind.TEXT)

            type == "year" -> ColumnMap(column, DbfField(name, 'N', 4, 0), Kind.NUMERIC)

            else -> {
                if (isMemoColumn(column)) {
                    val memoLength = if (version in FPT_VERSIONS) 4 else 10
                    ColumnMap(column, DbfField(name, 'M', memoLength), Kind.TEXT)
                } else {
                    val length = (column.size ?: MAX_TEXT_LENGTH.toLong())
                        .coerceIn(1, MAX_TEXT_LENGTH.toLong())
                        .toInt()
                    ColumnMap(column, DbfField(name, 'C', length), Kind.TEXT)
                }
            }
        }
    }

    private fun isMemoColumn(column: MySqlColumn): Boolean {
        val type = column.dataType.lowercase(Locale.ROOT)
        if (type in MEMO_TYPES) return true
        val size = column.size
        return size != null && size > MAX_TEXT_LENGTH
    }

    // ------------------------------------------------------------------ datos

    private fun valuesFor(row: MySqlRow, definition: Definition): Map<Int, String> {
        val values = HashMap<Int, String>(definition.mapping.size)
        definition.mapping.forEachIndexed { index, mapped ->
            values[index] = formatValue(row.values[mapped.column.name], mapped)
        }
        return values
    }

    private fun formatValue(raw: String?, mapped: ColumnMap): String {
        if (raw == null) return ""
        val value = raw.trimEnd()
        return when (mapped.kind) {
            Kind.LOGICAL -> when (value.trim().lowercase(Locale.ROOT)) {
                "1", "t", "true", "y", "yes", "si", "sí" -> "T"
                "0", "f", "false", "n", "no" -> "F"
                "" -> ""
                else -> "?"
            }
            Kind.NUMERIC -> normalizeNumber(value, mapped.field)
            Kind.DATE -> {
                if (value.isBlank() || value.startsWith("0000-00-00")) "" else value.take(10)
            }
            Kind.DATETIME -> {
                if (value.isBlank() || value.startsWith("0000-00-00")) {
                    ""
                } else if (mapped.field.type.uppercaseChar() == 'T') {
                    value
                } else {
                    value.take(19).replace('T', ' ')
                }
            }
            Kind.TEXT -> value
        }
    }

    private fun normalizeNumber(value: String, field: DbfField): String {
        val text = value.trim().replace(",", ".")
        if (text.isEmpty()) return ""
        val number = try {
            BigDecimal(text)
        } catch (e: Exception) {
            return text
        }
        var decimals = field.decimals.coerceIn(0, 15)
        var formatted = number.setScale(decimals, RoundingMode.HALF_UP).toPlainString()
        while (formatted.length > field.length && decimals > 0) {
            decimals--
            formatted = number.setScale(decimals, RoundingMode.HALF_UP).toPlainString()
        }
        if (formatted.length > field.length) {
            // Numeros enormes: redondear a los digitos que caben.
            val digits = (field.length - 1).coerceAtLeast(1)
            formatted = number.round(MathContext(digits)).toPlainString()
        }
        return formatted
    }

    // ----------------------------------------------------------- nombres/util

    private fun uniqueFieldName(raw: String, used: MutableSet<String>): String {
        var base = raw.uppercase(Locale.ROOT)
            .replace(Regex("[^A-Z0-9_]"), "_")
            .trim('_')
            .ifBlank { "CAMPO" }
            .take(10)
        if (base.isEmpty()) base = "CAMPO"
        var name = base
        var n = 2
        while (!used.add(name)) {
            val suffix = n.toString()
            name = base.take((10 - suffix.length).coerceAtLeast(1)) + suffix
            n++
        }
        return name
    }

    private fun safeFileBase(raw: String): String {
        return raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_', '.')
            .ifBlank { "tabla" }
            .take(60)
    }

    private fun uniqueFileBase(raw: String): String {
        val base = safeFileBase(raw)
        return synchronized(USED_FILE_BASE) {
            var candidate = base
            var n = 2
            while (!USED_FILE_BASE.add(candidate.lowercase(Locale.ROOT))) {
                candidate = "${base.take(56)}_$n"
                n++
            }
            candidate
        }
    }

    private fun memoVersion(version: Int): Int = when (version) {
        0x03 -> 0x83
        0x04 -> 0x8B
        else -> version
    }

    private fun memoFileFor(dbf: File, version: Int): File? {
        if (version !in FPT_VERSIONS && version != 0x83 && version != 0x8B) return null
        val base = dbf.absolutePath.substringBeforeLast('.')
        val extension = if (version in FPT_VERSIONS) "fpt" else "dbt"
        return File("$base.$extension")
    }

    private fun parseSize(typeLabel: String): Pair<Int, Int>? {
        val open = typeLabel.indexOf('(')
        val close = typeLabel.indexOf(')', open + 1)
        if (open < 0 || close < 0) return null
        val parts = typeLabel.substring(open + 1, close).split(',')
        val precision = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
        val scale = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
        return precision to scale
    }

    private val INTEGER_TYPES = setOf(
        "tinyint", "smallint", "mediumint", "int", "integer", "bigint"
    )

    private val MEMO_TYPES = setOf(
        "tinytext", "text", "mediumtext", "longtext", "json"
    )
}
