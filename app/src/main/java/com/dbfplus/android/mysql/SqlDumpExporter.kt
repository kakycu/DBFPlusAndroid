package com.dbfplus.android.mysql

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.sql.ResultSet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Progreso de la exportacion de un volcado SQL. */
data class SqlDumpExportProgress(
    val percent: Int,
    val table: String,
    val tableIndex: Int,
    val tableCount: Int,
    val rowsWritten: Long
)

/** Resumen de una exportacion SQL. */
data class SqlDumpExportResult(
    val tables: Int,
    val rows: Long,
    val cancelled: Boolean
)

/**
 * Genera volcados SQL con la misma estructura que `backup_db.php`:
 *
 *  - Cabecera phpMyAdmin, SET de charset, SQL_MODE, zona horaria y transaccion.
 *  - CREATE TABLE solo con columnas (los indices y restricciones se agregan
 *    despues con ALTER TABLE, para que el orden de las tablas no importe).
 *  - INSERT con TODOS los registros reales (no solo la pagina visible).
 *  - Bloque final de indices, AUTO_INCREMENT y claves foraneas + COMMIT.
 *  - Las columnas generadas/virtuales se omiten en los INSERT.
 *
 * Se escribe en streaming para no cargar bases grandes en memoria.
 */
object SqlDumpExporter {

    private const val ROWS_PER_INSERT = 100
    private const val PROGRESS_ROW_INTERVAL = 200

    private data class TableObject(
        val name: String,
        val isView: Boolean
    )

    private data class ExportColumn(
        val name: String,
        val typeLabel: String,
        val baseType: String,
        val generated: Boolean,
        val autoIncrement: Boolean
    ) {
        val isNumeric: Boolean
            get() = baseType in setOf(
                "tinyint", "smallint", "mediumint", "int", "integer",
                "bigint", "decimal", "numeric", "float", "double", "real", "year"
            )

        val isBinary: Boolean
            get() = baseType in setOf(
                "bit", "binary", "varbinary", "tinyblob", "blob", "mediumblob",
                "longblob", "geometry", "point", "linestring", "polygon",
                "multipoint", "multilinestring", "multipolygon", "geometrycollection"
            )

        val isTemporal: Boolean
            get() = baseType in setOf("date", "datetime", "timestamp", "time")
    }

    private data class TableStructure(
        val createSql: String,
        val indexes: List<String>,
        val constraints: List<String>,
        val autoIncrementValue: Long?
    )

    private data class AutoIncrementInfo(
        val column: String,
        val typeLabel: String,
        val value: Long
    )

    /** Nombre sugerido, parecido al que genera el respaldo PHP del sistema. */
    fun suggestFileName(database: String): String {
        val safe = database
            .replace(Regex("[^A-Za-z0-9_\\-]"), "_")
            .trim('_')
            .ifBlank { "base" }
        val stamp = SimpleDateFormat("hhmmssa-ddMMyyyy", Locale.US).format(Date())
        return "Backup_${safe}_$stamp.sql"
    }

    /** Exporta todas las tablas y vistas de la base abierta (backup completo). */
    fun writeAll(
        client: MySqlClient,
        output: OutputStream,
        database: String,
        onProgress: (SqlDumpExportProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): SqlDumpExportResult {
        val objects = loadObjects(client)
        if (objects.isEmpty()) {
            throw IllegalStateException("La base de datos no tiene tablas")
        }
        return write(
            client = client,
            output = output,
            database = database,
            objects = objects,
            includeDatabaseStatements = true,
            onProgress = onProgress,
            isCancelled = isCancelled
        )
    }

    /** Exporta una sola tabla (o vista) de la base abierta. */
    fun writeTable(
        client: MySqlClient,
        output: OutputStream,
        database: String,
        table: String,
        onProgress: (SqlDumpExportProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): SqlDumpExportResult {
        val objects = loadObjects(client).filter { it.name == table }
        if (objects.isEmpty()) {
            throw IllegalStateException("La tabla «$table» no existe")
        }
        return write(
            client = client,
            output = output,
            database = database,
            objects = objects,
            includeDatabaseStatements = false,
            onProgress = onProgress,
            isCancelled = isCancelled
        )
    }

    private fun write(
        client: MySqlClient,
        output: OutputStream,
        database: String,
        objects: List<TableObject>,
        includeDatabaseStatements: Boolean,
        onProgress: (SqlDumpExportProgress) -> Unit,
        isCancelled: () -> Boolean
    ): SqlDumpExportResult {
        // Primero las tablas y al final las vistas, para que una vista pueda
        // referenciar tablas ya creadas al reimportar el volcado.
        val ordered = objects.sortedWith(compareBy({ it.isView }, { it.name.lowercase() }))
        val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8), 64 * 1024)
        var tables = 0
        var rows = 0L
        var index = 0

        val indexBlocks = ArrayList<Pair<String, List<String>>>()
        val autoIncrementBlocks = ArrayList<Pair<String, AutoIncrementInfo>>()
        val constraintBlocks = ArrayList<Pair<String, List<String>>>()

        onProgress(SqlDumpExportProgress(0, "", 0, ordered.size, 0))
        writeHeader(writer, client, database, includeDatabaseStatements)
        writer.write("SET FOREIGN_KEY_CHECKS = 0;\n\n")

        for (obj in ordered) {
            if (isCancelled()) {
                writer.write("\nSET FOREIGN_KEY_CHECKS = 1;\n")
                writer.flush()
                return SqlDumpExportResult(tables, rows, true)
            }
            index++

            if (obj.isView) {
                writer.write("--\n-- Estructura de vista para `${obj.name}`\n--\n\n")
                writer.write("DROP VIEW IF EXISTS ${MySqlClient.quote(obj.name)};\n")
                val create = showCreate(client, obj)
                writer.write(create)
                writer.write(if (create.trimEnd().endsWith(";")) "\n\n" else ";\n\n")
                onProgress(
                    SqlDumpExportProgress(
                        percent = percent(index, ordered.size, 0.0),
                        table = obj.name,
                        tableIndex = index,
                        tableCount = ordered.size,
                        rowsWritten = rows
                    )
                )
                continue
            }

            val rawCreate = showCreate(client, obj)
            val columns = loadColumns(client, obj.name)
            val structure = splitCreate(obj.name, rawCreate)

            writer.write("-- --------------------------------------------------------\n\n")
            writer.write("--\n-- Estructura de tabla para la tabla `${obj.name}`\n--\n\n")
            writer.write("DROP TABLE IF EXISTS ${MySqlClient.quote(obj.name)};\n")
            writer.write(structure.createSql)
            writer.write("\n\n")

            val rowCount = runCatching { client.rowCount(obj.name) }.getOrDefault(0L)
            val tableRows = writeData(writer, client, obj.name, columns) { written ->
                if (written % PROGRESS_ROW_INTERVAL == 0L) {
                    val fraction = if (rowCount > 0) {
                        written.toDouble() / rowCount.toDouble()
                    } else {
                        0.0
                    }
                    onProgress(
                        SqlDumpExportProgress(
                            percent = percent(index - 1, ordered.size, fraction),
                            table = obj.name,
                            tableIndex = index,
                            tableCount = ordered.size,
                            rowsWritten = rows + written
                        )
                    )
                }
            }
            rows += tableRows
            tables++

            if (structure.indexes.isNotEmpty()) {
                indexBlocks.add(obj.name to structure.indexes)
            }
            if (structure.constraints.isNotEmpty()) {
                constraintBlocks.add(obj.name to structure.constraints)
            }
            val autoColumn = columns.firstOrNull { it.autoIncrement }
            if (autoColumn != null) {
                autoIncrementBlocks.add(
                    obj.name to AutoIncrementInfo(
                        column = autoColumn.name,
                        typeLabel = autoColumn.typeLabel,
                        value = structure.autoIncrementValue ?: 1L
                    )
                )
            }

            onProgress(
                SqlDumpExportProgress(
                    percent = percent(index, ordered.size, 0.0),
                    table = obj.name,
                    tableIndex = index,
                    tableCount = ordered.size,
                    rowsWritten = rows
                )
            )
        }

        writeIndexes(writer, indexBlocks)
        writeAutoIncrement(writer, autoIncrementBlocks)
        writeConstraints(writer, constraintBlocks)

        writer.write("COMMIT;\n\n")
        writer.write("/*!40101 SET CHARACTER_SET_CLIENT=@OLD_CHARACTER_SET_CLIENT */;\n")
        writer.write("/*!40101 SET CHARACTER_SET_RESULTS=@OLD_CHARACTER_SET_RESULTS */;\n")
        writer.write("/*!40101 SET COLLATION_CONNECTION=@OLD_COLLATION_CONNECTION */;\n")
        writer.write("\nSET FOREIGN_KEY_CHECKS = 1;\n")
        writer.flush()

        onProgress(SqlDumpExportProgress(100, "", ordered.size, ordered.size, rows))
        return SqlDumpExportResult(tables, rows, false)
    }

    private fun percent(index: Int, total: Int, fraction: Double): Int {
        if (total <= 0) return 100
        val value = (index + fraction.coerceIn(0.0, 1.0)) / total * 100.0
        return value.toInt().coerceIn(0, 99)
    }

    private fun writeHeader(
        writer: BufferedWriter,
        client: MySqlClient,
        database: String,
        includeDatabaseStatements: Boolean
    ) {
        val version = client.serverVersion()
        val date = SimpleDateFormat("dd-MM-yyyy 'a las' hh:mm:ss a", Locale.US)
            .format(Date())
        writer.write("-- phpMyAdmin SQL Dump\n")
        writer.write("-- https://www.phpmyadmin.net/\n")
        writer.write("--\n")
        writer.write("-- Generado por: DBFPlus Android\n")
        if (version.isNotBlank()) {
            writer.write("-- Version del servidor: $version\n")
        }
        writer.write("-- Fecha de generacion: $date\n")
        writer.write("--\n")
        writer.write("-- Base de datos: ${MySqlClient.quote(database)}\n")
        writer.write("--\n\n")
        writer.write("SET SQL_MODE = \"NO_AUTO_VALUE_ON_ZERO\";\n")
        writer.write("START TRANSACTION;\n")
        writer.write("SET time_zone = \"+00:00\";\n\n\n")
        writer.write("/*!40101 SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT */;\n")
        writer.write("/*!40101 SET @OLD_CHARACTER_SET_RESULTS=@@CHARACTER_SET_RESULTS */;\n")
        writer.write("/*!40101 SET @OLD_COLLATION_CONNECTION=@@COLLATION_CONNECTION */;\n")
        writer.write("/*!40101 SET NAMES utf8mb4 */;\n\n")
        if (includeDatabaseStatements) {
            writer.write("DROP DATABASE IF EXISTS ${MySqlClient.quote(database)};\n")
            writer.write(
                "CREATE DATABASE ${MySqlClient.quote(database)} " +
                    "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;\n"
            )
            writer.write("USE ${MySqlClient.quote(database)};\n\n")
        }
        writer.write("--\n-- Base de datos: ${MySqlClient.quote(database)}\n--\n\n")
    }

    /**
     * Copia el comportamiento de backup_db.php: separa columnas, indices y
     * restricciones del SHOW CREATE TABLE original.
     */
    private fun splitCreate(table: String, rawCreate: String): TableStructure {
        val columns = ArrayList<String>()
        val indexes = ArrayList<String>()
        val constraints = ArrayList<String>()
        var engineInfo = ""
        var autoIncrementValue: Long? = null

        rawCreate.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach

            val isEngineLine = trimmed.startsWith(") ENGINE", true) ||
                trimmed.startsWith(")ENGINE", true)
            if (isEngineLine) {
                Regex("(?i)AUTO_INCREMENT=(\\d+)").find(trimmed)?.let {
                    autoIncrementValue = it.groupValues[1].toLongOrNull()
                }
                // Se quita AUTO_INCREMENT=... porque se agrega al final.
                engineInfo = Regex("(?i)\\s+AUTO_INCREMENT=\\d+")
                    .replace(trimmed, "")
                    .removePrefix(")")
                return@forEach
            }

            when {
                trimmed.startsWith("PRIMARY KEY", true) ||
                    trimmed.startsWith("UNIQUE KEY", true) ||
                    trimmed.startsWith("KEY ", true) ||
                    trimmed.startsWith("FULLTEXT KEY", true) ||
                    trimmed.startsWith("SPATIAL KEY", true) -> {
                    indexes.add(trimmed.trimEnd(','))
                }
                trimmed.startsWith("CONSTRAINT", true) ||
                    trimmed.startsWith("CHECK ", true) -> {
                    constraints.add(trimmed.trimEnd(','))
                }
                trimmed.startsWith("`") -> {
                    // El AUTO_INCREMENT se agrega al final con MODIFY.
                    columns.add(
                        Regex("(?i)\\s+AUTO_INCREMENT")
                            .replace(trimmed, "")
                            .trimEnd(',')
                    )
                }
            }
        }

        val createSql = buildString {
            append("CREATE TABLE ").append(MySqlClient.quote(table)).append(" (\n  ")
            append(columns.joinToString(",\n  "))
            append("\n)")
            append(engineInfo)
            append(";")
        }
        return TableStructure(createSql, indexes, constraints, autoIncrementValue)
    }

    private fun writeIndexes(
        writer: BufferedWriter,
        blocks: List<Pair<String, List<String>>>
    ) {
        if (blocks.isEmpty()) return
        writer.write("--\n-- Índices para tablas volcadas\n--\n\n")
        for ((table, indexes) in blocks) {
            writer.write("--\n-- Índices de la tabla `${table}`\n--\n")
            writer.write("ALTER TABLE ${MySqlClient.quote(table)}\n")
            writer.write(indexes.joinToString(",\n") { "  ADD $it" })
            writer.write(";\n\n")
        }
    }

    private fun writeAutoIncrement(
        writer: BufferedWriter,
        blocks: List<Pair<String, AutoIncrementInfo>>
    ) {
        if (blocks.isEmpty()) return
        writer.write("--\n-- AUTO_INCREMENT de las tablas volcadas\n--\n\n")
        for ((table, info) in blocks) {
            writer.write("--\n-- AUTO_INCREMENT de la tabla `${table}`\n--\n")
            writer.write("ALTER TABLE ${MySqlClient.quote(table)}\n")
            writer.write(
                "  MODIFY `${info.column}` ${info.typeLabel} NOT NULL AUTO_INCREMENT, " +
                    "AUTO_INCREMENT=${info.value};\n\n"
            )
        }
    }

    private fun writeConstraints(
        writer: BufferedWriter,
        blocks: List<Pair<String, List<String>>>
    ) {
        if (blocks.isEmpty()) return
        writer.write("--\n-- Restricciones para tablas volcadas\n--\n\n")
        for ((table, constraints) in blocks) {
            writer.write("--\n-- Filtros para la tabla `${table}`\n--\n")
            writer.write("ALTER TABLE ${MySqlClient.quote(table)}\n")
            writer.write(constraints.joinToString(",\n") { "  ADD $it" })
            writer.write(";\n\n")
        }
    }

    private fun loadObjects(client: MySqlClient): List<TableObject> {
        val objects = ArrayList<TableObject>()
        client.rawConnection().createStatement().use { st ->
            st.executeQuery("SHOW FULL TABLES").use { rs ->
                val meta = rs.metaData
                var typeColumn = 2
                for (i in 1..meta.columnCount) {
                    if (meta.getColumnName(i).equals("Table_type", true)) {
                        typeColumn = i
                        break
                    }
                }
                while (rs.next()) {
                    val name = rs.getString(1) ?: continue
                    val type = rs.getString(typeColumn) ?: ""
                    objects.add(TableObject(name, type.equals("VIEW", true)))
                }
            }
        }
        return objects
    }

    private fun showCreate(client: MySqlClient, obj: TableObject): String {
        val sql = if (obj.isView) {
            "SHOW CREATE VIEW ${MySqlClient.quote(obj.name)}"
        } else {
            "SHOW CREATE TABLE ${MySqlClient.quote(obj.name)}"
        }
        client.rawConnection().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                if (!rs.next()) {
                    throw IllegalStateException(
                        "No se pudo leer la estructura de «${obj.name}»"
                    )
                }
                return rs.getString(2)
                    ?: throw IllegalStateException(
                        "El servidor no devolvio la estructura de «${obj.name}»"
                    )
            }
        }
    }

    private fun loadColumns(client: MySqlClient, table: String): List<ExportColumn> {
        val columns = ArrayList<ExportColumn>()
        client.rawConnection().createStatement().use { st ->
            st.executeQuery("SHOW FULL COLUMNS FROM ${MySqlClient.quote(table)}").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("Field") ?: continue
                    val type = rs.getString("Type").orEmpty()
                    val extra = rs.getString("Extra").orEmpty()
                    val baseType = type.substringBefore('(')
                        .substringBefore(' ')
                        .lowercase(Locale.US)
                    val generated = extra.contains("generated", true) ||
                        extra.contains("virtual", true) ||
                        extra.contains("persistent", true)
                    columns.add(
                        ExportColumn(
                            name = name,
                            typeLabel = type,
                            baseType = baseType,
                            generated = generated,
                            autoIncrement = extra.contains("auto_increment", true)
                        )
                    )
                }
            }
        }
        return columns
    }

    /**
     * Escribe los INSERT de una tabla. Devuelve las filas escritas.
     * Las columnas generadas/virtuales se omiten: MySQL las calcula solo.
     */
    private fun writeData(
        writer: BufferedWriter,
        client: MySqlClient,
        table: String,
        columns: List<ExportColumn>,
        onRows: (Long) -> Unit
    ): Long {
        if (columns.isEmpty()) return 0L

        var rows = 0L
        client.rawConnection().createStatement().use { st ->
            st.executeQuery("SELECT * FROM ${MySqlClient.quote(table)}").use { rs ->
                val meta = rs.metaData
                val exportColumns = ArrayList<ExportColumn>()
                val indices = ArrayList<Int>()
                for (i in 1..meta.columnCount) {
                    val name = meta.getColumnName(i)
                    val column = columns.firstOrNull { it.name == name } ?: continue
                    if (column.generated) continue
                    exportColumns.add(column)
                    indices.add(i)
                }
                if (exportColumns.isEmpty()) return 0L

                val columnList = exportColumns.joinToString(", ") {
                    MySqlClient.quote(it.name)
                }
                var batch = 0
                var insertOpen = false

                while (rs.next()) {
                    if (!insertOpen) {
                        writer.write(
                            "INSERT INTO ${MySqlClient.quote(table)} ($columnList) VALUES\n"
                        )
                        insertOpen = true
                    }
                    if (batch > 0) writer.write(",\n")
                    writer.write("(")
                    exportColumns.forEachIndexed { position, column ->
                        if (position > 0) writer.write(", ")
                        writer.write(literal(rs, indices[position], column))
                    }
                    writer.write(")")
                    batch++
                    rows++
                    onRows(rows)
                    if (batch >= ROWS_PER_INSERT) {
                        writer.write(";\n")
                        batch = 0
                        insertOpen = false
                    }
                }
                if (insertOpen) writer.write(";\n")
                if (rows > 0) writer.write("\n")
            }
        }
        return rows
    }

    private fun literal(rs: ResultSet, index: Int, column: ExportColumn): String {
        if (column.isBinary) {
            val bytes = rs.getBytes(index) ?: return "NULL"
            val hex = StringBuilder(bytes.size * 2 + 2)
            hex.append("0x")
            bytes.forEach { byte ->
                val value = byte.toInt() and 0xFF
                hex.append(HEX[value ushr 4])
                hex.append(HEX[value and 0x0F])
            }
            return hex.toString()
        }

        val value = rs.getString(index)
        if (value == null || rs.wasNull()) return "NULL"
        // Connector/J devuelve TIME/DATETIME/TIMESTAMP con un ".0" final cuando
        // no hay fraccion de segundo; se quita para no ensuciar el dump.
        val clean = if (column.isTemporal) value.replace(Regex("\\.0+$"), "") else value
        return if (column.isNumeric) {
            if (clean.isBlank()) "NULL" else clean
        } else {
            sqlStringLiteral(clean)
        }
    }

    /** Escapa un texto como literal SQL de MySQL (modo con backslash). */
    internal fun sqlStringLiteral(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('\'')
        value.forEach { ch ->
            when (ch) {
                '\u0000' -> builder.append("\\0")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\\' -> builder.append("\\\\")
                '\'' -> builder.append("\\'")
                '"' -> builder.append("\\\"")
                '\u001A' -> builder.append("\\Z")
                else -> builder.append(ch)
            }
        }
        builder.append('\'')
        return builder.toString()
    }

    private val HEX = "0123456789ABCDEF".toCharArray()
}
