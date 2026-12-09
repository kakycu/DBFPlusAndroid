package com.dbfplus.android.mysql

import com.dbfplus.android.ui.Errors

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

/** Columna de una tabla MySQL, con lo necesario para editar y validar. */
class MySqlColumn(
    val name: String,
    val typeLabel: String,
    val dataType: String,
    val size: Long?,
    val decimals: Int?,
    val nullable: Boolean,
    val autoIncrement: Boolean,
    val primaryKey: Boolean
) {
    var validationRule: String? = null

    val isBlob: Boolean
        get() = dataType.contains("blob", true) || dataType.contains("binary", true)

    val isNumeric: Boolean
        get() = dataType.contains("int", true) || dataType.contains("decimal", true) ||
            dataType.contains("numeric", true) || dataType.contains("float", true) ||
            dataType.contains("double", true) || dataType.contains("real", true)

    val hint: String
        get() = buildString {
            append(name)
            if (typeLabel.isNotBlank()) append("  (").append(typeLabel).append(")")
            if (autoIncrement) append("  · automático")
        }

    /**
     * Valida el texto segun el tipo de la columna y sus limites declarados.
     * Devuelve null si es aceptable.
     */
    fun validationError(value: String): String? {
        val v = value.trim()
        val t = dataType.lowercase()
        if (v.isEmpty()) return if (!nullable && !autoIncrement) "obligatorio (NOT NULL)" else null
        return when {
            isBlob -> null
            t == "tinyint" && typeLabel.contains("(1)") ->
                if (v !in listOf("0", "1")) "usa 0 o 1" else null
            t == "bit" || t == "boolean" || t == "bool" ->
                if (v !in listOf("0", "1")) "usa 0 o 1" else null
            t.contains("int") ->
                if (v.toLongOrNull() == null) "debe ser un número entero" else null
            t == "decimal" || t == "numeric" -> {
                val n = v.replace(",", ".")
                if (n.toDoubleOrNull() == null) {
                    "debe ser numérico"
                } else {
                    val dot = n.indexOf('.')
                    val used = if (dot >= 0) n.length - dot - 1 else 0
                    when {
                        decimals != null && decimals > 0 && used > decimals ->
                            "máximo $decimals decimales"
                        decimals == 0 && used > 0 -> "solo enteros"
                        else -> null
                    }
                }
            }
            isNumeric -> if (v.replace(",", ".").toDoubleOrNull() == null) "debe ser numérico" else null
            t == "date" -> dateError(v)
            t == "datetime" || t == "timestamp" -> datetimeError(v)
            t == "time" -> if (!Regex("^\\d{2}:\\d{2}:\\d{2}$").matches(v)) {
                "usa HH:MM:SS (formato phpMyAdmin)"
            } else null
            t == "year" -> if (!Regex("^\\d{4}$").matches(v)) "usa un año de 4 dígitos" else null
            t == "enum" || t == "set" -> null
            size != null && size > 0 && value.length > size ->
                "máximo $size caracteres"
            else -> null
        }
    }

    private fun dateError(value: String): String? {
        val parts = when {
            Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(value) -> value.split("-")
            else -> return "usa AAAA-MM-DD (formato phpMyAdmin)"
        }
        val year = parts[0].toIntOrNull() ?: 0
        val month = parts[1].toIntOrNull() ?: 0
        val day = parts[2].toIntOrNull() ?: 0
        return if (year < 1000 || month !in 1..12 || day !in 1..31) "fecha inválida" else null
    }

    private fun datetimeError(value: String): String? {
        val cut = value.indexOfFirst { it == ' ' || it == 'T' }
        val datePart = if (cut > 0) value.substring(0, cut) else value
        val timePart = if (cut > 0) value.substring(cut + 1) else ""
        dateError(datePart)?.let { return it }
        if (timePart.isEmpty()) return "falta la hora (HH:MM:SS)"
        if (!Regex("^\\d{2}:\\d{2}:\\d{2}$").matches(timePart)) return "usa HH:MM:SS (formato phpMyAdmin)"
        val pieces = timePart.split(":")
        val hour = pieces[0].toIntOrNull() ?: -1
        val minute = pieces[1].toIntOrNull() ?: -1
        val second = pieces.getOrNull(2)?.toIntOrNull() ?: 0
        return if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) "hora inválida" else null
    }
}

/** Fila leida de una tabla MySQL, con sus valores originales. */
class MySqlRow(val values: Map<String, String?>)

data class QueryResult(val columns: List<String>, val rows: List<List<String>>)

data class ImportResult(val imported: Int, val skipped: Int)

/**
 * Cliente JDBC para MySQL o MariaDB. Las credenciales se piden en cada
 * conexion y no se guardan en el dispositivo.
 */
class MySqlClient(
    private val host: String,
    private val port: Int,
    private val database: String,
    private val user: String,
    private val password: String,
    private val useSsl: Boolean = false
) : AutoCloseable {

    private var connection: Connection? = null

    val isConnected: Boolean get() = connection?.isClosed == false

    fun connect() {
        try {
            Class.forName("com.mysql.jdbc.Driver")
        } catch (t: Throwable) {
            throw IllegalStateException(
                "No se pudo cargar el controlador MySQL en el teléfono: ${Errors.humanize(t)}", t
            )
        }
        DriverManager.setLoginTimeout(10)
        val url = buildString {
            append("jdbc:mysql://").append(host).append(':').append(port).append('/')
            append(database)
            if (useSsl) {
                // Muchos servidores de internet exigen TLS; no verificamos el
                // certificado del hosting compartido.
                append("?useSSL=true&verifyServerCertificate=false")
            } else {
                append("?useSSL=false")
            }
            append("&useUnicode=true&characterEncoding=UTF-8")
            append("&characterSetResults=UTF-8")
            append("&connectTimeout=10000&socketTimeout=25000")
        }
        connection = DriverManager.getConnection(url, user, password)
        connection?.autoCommit = true
    }

    override fun close() {
        runCatching { connection?.close() }
        connection = null
    }

    private fun conn(): Connection = connection ?: throw IllegalStateException("Sin conexión")

    /** Acceso JDBC para el exportador de volcados (mismo paquete). */
    internal fun rawConnection(): Connection = conn()

    /** Version del servidor MySQL/MariaDB, usada en la cabecera del volcado. */
    fun serverVersion(): String = runCatching {
        conn().createStatement().use { st ->
            st.executeQuery("SELECT VERSION()").use { rs ->
                if (rs.next()) rs.getString(1).orEmpty() else ""
            }
        }
    }.getOrDefault("")

    fun tables(): List<String> {
        val list = ArrayList<String>()
        conn().createStatement().use { st ->
            st.executeQuery("SHOW FULL TABLES").use { rs ->
                while (rs.next()) list.add(rs.getString(1))
            }
        }
        return list
    }

    /** Indica si un objeto de la base abierta es una vista (no una tabla). */
    fun isView(name: String): Boolean {
        conn().prepareStatement(
            "SELECT TABLE_TYPE FROM information_schema.TABLES " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
        ).use { ps ->
            ps.setString(1, database)
            ps.setString(2, name)
            ps.executeQuery().use { rs ->
                return rs.next() && "VIEW".equals(rs.getString(1), ignoreCase = true)
            }
        }
    }

    fun columns(table: String): List<MySqlColumn> {
        val sql = """
            SELECT COLUMN_NAME, COLUMN_TYPE, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH,
                   NUMERIC_SCALE, IS_NULLABLE, EXTRA, COLUMN_KEY
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?
            ORDER BY ORDINAL_POSITION
        """.trimIndent()
        val list = ArrayList<MySqlColumn>()
        conn().prepareStatement(sql).use { ps ->
            ps.setString(1, database)
            ps.setString(2, table)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val maxLength = rs.getLong(4).takeIf { !rs.wasNull() }
                    val scale = rs.getInt(5).takeIf { !rs.wasNull() }
                    list.add(
                        MySqlColumn(
                            name = rs.getString(1) ?: "",
                            typeLabel = rs.getString(2) ?: "",
                            dataType = rs.getString(3) ?: "",
                            size = maxLength,
                            decimals = scale,
                            nullable = (rs.getString(6) ?: "NO").equals("YES", true),
                            autoIncrement = (rs.getString(7) ?: "").contains("auto_increment", true),
                            primaryKey = (rs.getString(8) ?: "").equals("PRI", true)
                        )
                    )
                }
            }
        }
        return list
    }

    /**
     * Recorre una tabla sin cargarla completa en memoria.
     *
     * [selected] permite leer solo las columnas indicadas (por ejemplo para
     * no traer BLOB al exportar). Si es null se leen todas.
     */
    fun streamRows(
        table: String,
        selected: List<MySqlColumn>? = null,
        onRow: (MySqlRow) -> Unit
    ) {
        val cols = selected ?: columns(table)
        if (cols.isEmpty()) return
        val projection = cols.joinToString(", ") { quote(it.name) }
        conn().createStatement().use { st ->
            st.executeQuery("SELECT $projection FROM ${quote(table)}").use { rs ->
                while (rs.next()) onRow(readRow(rs, cols))
            }
        }
    }

    fun rowCount(table: String): Long {
        conn().createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM ${quote(table)}").use { rs ->
                return if (rs.next()) rs.getLong(1) else 0L
            }
        }
    }

    /**
     * Lee las filas de una tabla o vista.
     *
     * [limit] se deja en null para traer TODOS los registros: antes había un
     * tope fijo de 300 y las tablas grandes solo mostraban 300 filas (y las
     * exportaciones CSV/JSON también se recortaban). El visor ya usa
     * RecyclerView, así que puede mostrar miles de filas sin problema.
     */
    fun rows(table: String, limit: Int? = null): List<MySqlRow> {
        val cols = columns(table)
        val list = ArrayList<MySqlRow>()
        val sql = buildString {
            append("SELECT * FROM ").append(quote(table))
            if (limit != null && limit > 0) append(" LIMIT ").append(limit)
        }
        conn().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                while (rs.next()) list.add(readRow(rs, cols))
            }
        }
        return list
    }

    /**
     * Lee una fila aplicando el mismo criterio de normalización que el resto
     * de consultas (fechas sin el ".0" del controlador).
     */
    private fun readRow(
        rs: java.sql.ResultSet,
        cols: List<MySqlColumn>
    ): MySqlRow {
        val map = LinkedHashMap<String, String?>()
        cols.forEach { col ->
            map[col.name] = try {
                normalizeTemporal(col.dataType, rs.getString(col.name))
            } catch (e: Exception) {
                null
            }
        }
        return MySqlRow(map)
    }

    fun insert(table: String, cols: List<MySqlColumn>, values: Map<String, String?>) {
        val editable = cols.filter { !it.autoIncrement }
        if (editable.isEmpty()) {
            conn().createStatement().use { it.executeUpdate("INSERT INTO ${quote(table)} () VALUES ()") }
            return
        }
        val names = editable.joinToString(", ") { quote(it.name) }
        val marks = editable.joinToString(", ") { "?" }
        conn().prepareStatement("INSERT INTO ${quote(table)} ($names) VALUES ($marks)").use { ps ->
            editable.forEachIndexed { index, col ->
                val value = values[col.name]
                if (value.isNullOrEmpty()) ps.setNull(index + 1, java.sql.Types.VARCHAR)
                else ps.setString(index + 1, value)
            }
            ps.executeUpdate()
        }
    }

    fun update(
        table: String,
        cols: List<MySqlColumn>,
        original: Map<String, String?>,
        values: Map<String, String?>
    ) {
        val editable = cols.filter { !it.autoIncrement && !it.isBlob }
        if (editable.isEmpty()) return
        val set = editable.joinToString(", ") { "${quote(it.name)} = ?" }
        val keyCols = keyColumns(cols)
        val where = keyCols.joinToString(" AND ") { "${quote(it.name)} <=> ?" }
        conn().prepareStatement(
            "UPDATE ${quote(table)} SET $set WHERE $where LIMIT 1"
        ).use { ps ->
            var index = 1
            editable.forEach { col -> ps.setString(index++, values[col.name] ?: "") }
            keyCols.forEach { col -> ps.setString(index++, original[col.name]) }
            ps.executeUpdate()
        }
    }

    fun delete(table: String, cols: List<MySqlColumn>, original: Map<String, String?>) {
        val keyCols = keyColumns(cols)
        val where = keyCols.joinToString(" AND ") { "${quote(it.name)} <=> ?" }
        conn().prepareStatement(
            "DELETE FROM ${quote(table)} WHERE $where LIMIT 1"
        ).use { ps ->
            keyCols.forEachIndexed { index, col -> ps.setString(index + 1, original[col.name]) }
            ps.executeUpdate()
        }
    }

    /** Si no hay clave primaria se usa la fila completa para identificarla. */
    private fun keyColumns(cols: List<MySqlColumn>): List<MySqlColumn> {
        val pk = cols.filter { it.primaryKey }
        return if (pk.isNotEmpty()) pk else cols
    }

    fun query(sql: String): QueryResult {
        val cols = ArrayList<String>()
        val data = ArrayList<List<String>>()
        conn().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val meta = rs.metaData
                for (i in 1..meta.columnCount) cols.add(meta.getColumnName(i))
                while (rs.next()) {
                    val row = ArrayList<String>()
                    for (i in 1..meta.columnCount) {
                        val value = rs.getString(i)
                        val normalized = normalizeTemporal(meta.getColumnTypeName(i) ?: "", value)
                        row.add(normalized ?: "NULL")
                    }
                    data.add(row)
                }
            }
        }
        return QueryResult(cols, data)
    }

    /**
     * Ejecuta una sentencia y devuelve las filas afectadas cuando el
     * controlador las informa (INSERT/UPDATE/DELETE). Para DDL devuelve 0.
     */
    fun execute(sql: String): Int {
        // execute() admite tanto DDL/DML como sentencias que devuelven filas.
        conn().createStatement().use { st ->
            val hasResultSet = st.execute(sql)
            return if (hasResultSet) 0 else st.updateCount.coerceAtLeast(0)
        }
    }

    /**
     * Connector/J 5.1 devuelve DATE/DATETIME/TIMESTAMP/TIME con un ".0" final
     * cuando no hay fraccion de segundo. Se quita para mostrar y editar el
     * formato limpio de MySQL (AAAA-MM-DD HH:MM:SS).
     */
    private fun normalizeTemporal(type: String, value: String?): String? {
        if (value == null) return null
        val t = type.lowercase()
        if (t.startsWith("date") || t.startsWith("time")) {
            return value.replace(Regex("\\.0+$"), "")
        }
        return value
    }

    fun toJson(table: String): String {
        val cols = columns(table)
        val data = rows(table)
        val sb = StringBuilder()
        sb.append("[\n")
        data.forEachIndexed { idx, row ->
            sb.append("  {")
            cols.forEachIndexed { ci, col ->
                val v = row.values[col.name] ?: "null"
                val escaped = v.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append("\"${col.name}\":\"$escaped\"")
                if (ci < cols.size - 1) sb.append(",")
            }
            sb.append("}")
            if (idx < data.size - 1) sb.append(",")
            sb.append("\n")
        }
        sb.append("]")
        return sb.toString()
    }

    fun toSqlDump(table: String): String {
        val cols = columns(table)
        // Sin limite: el volcado debe llevar todos los registros reales.
        val data = rows(table, Int.MAX_VALUE)
        val sb = StringBuilder()
        sb.appendLine("-- MySQL dump for table `$table`")
        sb.appendLine("-- Generated by DBFPlus Android")
        sb.appendLine()
        sb.appendLine("DROP TABLE IF EXISTS `$table`;")
        sb.appendLine()
        sb.append("CREATE TABLE `$table` (")
        cols.forEachIndexed { i, col ->
            sb.append("\n  `${col.name}` ${col.typeLabel}")
            if (col.primaryKey) sb.append(" PRIMARY KEY")
            if (col.autoIncrement) sb.append(" AUTO_INCREMENT")
            if (!col.nullable) sb.append(" NOT NULL")
            if (i < cols.size - 1) sb.append(",")
        }
        sb.appendLine("\n);")
        sb.appendLine()
        if (data.isNotEmpty()) {
            sb.appendLine("INSERT INTO `$table` (${cols.joinToString(", ") { "`${it.name}`" }}) VALUES")
            data.forEachIndexed { idx, row ->
                sb.append("  (${cols.joinToString(", ") { col ->
                    val v = row.values[col.name]
                    if (v == null) {
                        "NULL"
                    } else {
                        SqlDumpExporter.sqlStringLiteral(v)
                    }
                }})")
                if (idx < data.size - 1) sb.append(",")
                sb.appendLine()
            }
            sb.appendLine(";")
        }
        return sb.toString()
    }

    fun importCsv(table: String, input: java.io.InputStream): ImportResult {
        val cols = columns(table)
        val reader = java.io.BufferedReader(java.io.InputStreamReader(input, Charsets.UTF_8))
        val header = reader.readLine()?.split(",")?.map { it.trim().removeSurrounding("\"") } ?: emptyList()
        var imported = 0
        var skipped = 0
        reader.forEachLine { line ->
            val values = line.split(",").map { it.trim().removeSurrounding("\"") }
            val valueMap = LinkedHashMap<String, String?>()
            header.forEachIndexed { i, colName ->
                val col = cols.find { it.name.equals(colName, true) }
                if (col != null && i < values.size) {
                    valueMap[col.name] = values[i]
                }
            }
            if (valueMap.isNotEmpty()) {
                try {
                    insert(table, cols, valueMap)
                    imported++
                } catch (e: Exception) {
                    skipped++
                }
            }
        }
        return ImportResult(imported, skipped)
    }

    fun toCsv(table: String): String {
        val cols = columns(table)
        val builder = StringBuilder()
        builder.append(cols.joinToString(",") { csv(it.name) }).append("\r\n")
        streamRows(table, cols) { row ->
            builder.append(cols.joinToString(",") { csv(row.values[it.name]) }).append("\r\n")
        }
        return builder.toString()
    }

    private fun csv(value: String?): String {
        val text = value ?: ""
        return "\"" + text.replace("\"", "\"\"") + "\""
    }

    companion object {
        fun quote(identifier: String): String = "`" + identifier.replace("`", "``") + "`"
    }
}
