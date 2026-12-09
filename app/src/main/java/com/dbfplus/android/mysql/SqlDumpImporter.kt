package com.dbfplus.android.mysql

import com.dbfplus.android.ui.Errors

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** Progreso de una importacion de volcado SQL. */
data class SqlDumpProgress(
    val percent: Int,
    val processed: Int,
    val total: Int,
    val step: String,
    val table: String? = null
)

/** Resumen de una importacion de volcado SQL. */
data class SqlDumpImportResult(
    val executed: Int,
    val failed: Int,
    val tables: Int,
    val skippedDatabaseStatements: Int,
    val sourceDatabase: String?,
    val errors: List<String>,
    val importedRows: Long = 0L,
    val insertStatements: Int = 0,
    val cancelled: Boolean = false
)

/**
 * Importa volcados de phpMyAdmin/MySQL en la base de datos ya abierta.
 *
 * Replica la logica de `restore_db.php`:
 *  - Acepta archivos .sql y .zip (toma el primer .sql del ZIP).
 *  - Desactiva FOREIGN_KEY_CHECKS y usa SQL_MODE = NO_AUTO_VALUE_ON_ZERO.
 *  - Separa sentencias respetando cadenas, comentarios condicionales y DELIMITER.
 *  - Informa progreso, sentencias procesadas, filas insertadas y errores.
 *  - Se detiene si el usuario lo pide o si MySQL devuelve un paquete demasiado
 *    grande / conexion perdida.
 *
 * Los DROP DATABASE / CREATE DATABASE / USE se omiten a proposito: la app ya
 * esta conectada a una base y no debe borrarla ni cambiar de base por sorpresa.
 * Las tablas del volcado se recrean (DROP TABLE + CREATE TABLE) para que la
 * importacion sea repetible y no choque con una importacion anterior.
 */
object SqlDumpImporter {

    private const val MAX_ERRORS = 50

    /** Tamaño máximo aceptado, igual que restore_db.php (300 MB). */
    private const val MAX_BYTES = 300L * 1024L * 1024L

    /** Lee un .sql o el primer .sql dentro de un .zip, detectando su encoding. */
    fun readText(input: InputStream): String {
        val bytes = readLimited(input, MAX_BYTES)
        if (bytes.isEmpty()) return ""

        if (isZip(bytes)) {
            val sqlBytes = extractSqlFromZip(bytes)
                ?: throw IllegalArgumentException(
                    "El archivo ZIP no contiene ningún archivo .sql"
                )
            return decode(sqlBytes)
        }
        return decode(bytes)
    }

    /**
     * Lee como máximo [maxBytes]. Evita que un archivo enorme agote la memoria
     * del teléfono y muestra el mismo límite de 300 MB que la web.
     */
    private fun readLimited(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException(
                    "El archivo supera el tamaño máximo permitido de 300 MB"
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() ||
                bytes[2] == 0x07.toByte()) &&
            (bytes[3] == 0x04.toByte() || bytes[3] == 0x06.toByte() ||
                bytes[3] == 0x08.toByte())

    private fun extractSqlFromZip(bytes: ByteArray): ByteArray? {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var fallback: ByteArray? = null
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name
                    if (name.endsWith(".sql", true)) {
                        return readLimited(zip, MAX_BYTES)
                    }
                    if (fallback == null && name.endsWith(".txt", true)) {
                        fallback = readLimited(zip, MAX_BYTES)
                    }
                }
                entry = zip.nextEntry
            }
            return fallback
        }
    }

    private fun decode(bytes: ByteArray): String {
        var offset = 0
        var charset = Charsets.UTF_8
        when {
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> offset = 3
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> {
                charset = Charsets.UTF_16LE
                offset = 2
            }
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> {
                charset = Charsets.UTF_16BE
                offset = 2
            }
        }

        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(
                ByteBuffer.wrap(bytes, offset, bytes.size - offset)
            ).toString()
        } catch (_: Exception) {
            // Volcados antiguos de Windows suelen venir en CP1252.
            val fallback = runCatching { Charset.forName("windows-1252") }
                .getOrDefault(Charsets.ISO_8859_1)
            String(bytes, offset, bytes.size - offset, fallback)
        }
    }

    fun import(
        client: MySqlClient,
        sql: String,
        onProgress: (SqlDumpProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): SqlDumpImportResult {
        onProgress(SqlDumpProgress(0, 0, 0, "Analizando archivo SQL…"))
        val statements = parseStatements(sql)
        val total = statements.size

        var executed = 0
        var failed = 0
        var tables = 0
        var skippedDatabaseStatements = 0
        var importedRows = 0L
        var insertStatements = 0
        var sourceDatabase: String? = null
        var cancelled = false
        val errors = ArrayList<String>()

        runCatching { client.execute("SET FOREIGN_KEY_CHECKS=0") }
        // Fijamos el charset de la conexion a UTF-8 para que los acentos y ñ
        // del volcado no se corrompan al insertar, sin importar el SET NAMES
        // que traiga el archivo (que se ignora mas abajo).
        runCatching { client.execute("SET NAMES utf8") }
        runCatching { client.execute("SET CHARACTER SET utf8") }
        runCatching { client.execute("SET SESSION sql_mode='NO_AUTO_VALUE_ON_ZERO'") }
        try {
            var lastTable: String? = null
            for ((index, statement) in statements.withIndex()) {
                if (isCancelled()) {
                    cancelled = true
                    break
                }

                val first = statement.trimStart()
                if (isDatabaseStatement(first)) {
                    skippedDatabaseStatements++
                    if (sourceDatabase == null) sourceDatabase = databaseName(first)
                    if (shouldReport(index, total, null, lastTable)) {
                        onProgress(
                            SqlDumpProgress(
                                percent = percent(index, total),
                                processed = index + 1,
                                total = total,
                                step = "Omitiendo sentencia de base de datos",
                                table = null
                            )
                        )
                    }
                    lastTable = null
                    continue
                }

                // Los volcados traen SET NAMES / SET CHARACTER SET que cambian el
                // charset de la sesion y corrompen los acentos si no coinciden
                // con la conexion (UTF-8). Se omiten: ya fijamos UTF-8 al inicio.
                if (isCharsetStatement(first)) {
                    skippedDatabaseStatements++
                    continue
                }

                val tableName = statementTable(first)
                val step = describeStep(first, tableName)
                if (shouldReport(index, total, tableName, lastTable)) {
                    onProgress(
                        SqlDumpProgress(
                            percent = percent(index, total),
                            processed = index + 1,
                            total = total,
                            step = step,
                            table = tableName
                        )
                    )
                }

                try {
                    // Recrea la tabla para que reimportar el mismo volcado no
                    // falle por "table already exists" ni duplique registros.
                    if (first.startsWith("CREATE TABLE", true)) {
                        createTableName(first)?.let { name ->
                            runCatching {
                                client.execute(
                                    "DROP TABLE IF EXISTS ${MySqlClient.quote(name)}"
                                )
                            }
                        }
                    }

                    val affected = client.execute(statement)
                    executed++
                    if (first.startsWith("CREATE TABLE", true)) tables++
                    if (isInsertStatement(first)) {
                        insertStatements++
                        if (affected > 0) importedRows += affected
                    }
                } catch (e: Throwable) {
                    failed++
                    val message = cleanMessage(e)
                    if (errors.size < MAX_ERRORS) {
                        errors.add("${summarize(first)}: $message")
                    }
                    // Igual que restore_db.php: si el paquete es enorme o la
                    // conexion se perdio, no tiene sentido seguir intentando.
                    if (message.contains("packet", true) ||
                        message.contains("gone away", true)
                    ) {
                        errors.add(
                            "CRÍTICO: Paquete demasiado grande. Hay que aumentar " +
                                "max_allowed_packet en el servidor MySQL."
                        )
                        break
                    }
                }
                lastTable = tableName
            }
        } finally {
            runCatching { client.execute("COMMIT") }
            runCatching { client.execute("SET FOREIGN_KEY_CHECKS=1") }
            runCatching { client.execute("SET SESSION sql_mode=@@GLOBAL.sql_mode") }
        }

        onProgress(
            SqlDumpProgress(
                percent = 100,
                processed = total,
                total = total,
                step = if (cancelled) "Importación detenida" else "Importación finalizada"
            )
        )

        return SqlDumpImportResult(
            executed = executed,
            failed = failed,
            tables = tables,
            skippedDatabaseStatements = skippedDatabaseStatements,
            sourceDatabase = sourceDatabase,
            errors = errors,
            importedRows = importedRows,
            insertStatements = insertStatements,
            cancelled = cancelled
        )
    }

    private fun percent(processed: Int, total: Int): Int {
        if (total <= 0) return 0
        return ((processed + 1) * 100 / total).coerceIn(0, 100)
    }

    private fun shouldReport(
        index: Int,
        total: Int,
        table: String?,
        lastTable: String?
    ): Boolean =
        index == 0 || index == total - 1 || index % 25 == 0 || table != lastTable

    /**
     * Separa las sentencias respetando cadenas, comentarios y la directiva
     * DELIMITER (necesaria en volcados con triggers o procedimientos).
     */
    fun parseStatements(sql: String): List<String> {
        val statements = ArrayList<String>()
        val buffer = StringBuilder()
        val n = sql.length
        var i = 0
        var delimiter = ";"
        var quote = '\u0000'
        var lineComment = false
        var blockComment = false
        var lineStart = true

        fun flush() {
            val statement = buffer.toString().trim()
            if (statement.isNotEmpty()) statements.add(statement)
            buffer.setLength(0)
        }

        while (i < n) {
            val c = sql[i]

            if (lineComment) {
                if (c == '\n') {
                    lineComment = false
                    lineStart = true
                }
                i++
                continue
            }

            if (blockComment) {
                if (c == '*' && i + 1 < n && sql[i + 1] == '/') {
                    blockComment = false
                    i += 2
                } else {
                    i++
                }
                continue
            }

            if (quote != '\u0000') {
                buffer.append(c)
                if (c == '\\' && quote != '`' && i + 1 < n) {
                    buffer.append(sql[i + 1])
                    i += 2
                    continue
                }
                if (c == quote) quote = '\u0000'
                i++
                continue
            }

            // Comentarios de linea estilo MySQL.
            if (c == '#') {
                lineComment = true
                i++
                continue
            }
            if (c == '-' && i + 1 < n && sql[i + 1] == '-' &&
                (i + 2 >= n || sql[i + 2].isWhitespace())
            ) {
                lineComment = true
                i += 2
                continue
            }

            if (c == '/' && i + 1 < n && sql[i + 1] == '*') {
                val conditional = i + 2 < n && sql[i + 2] == '!'
                val end = sql.indexOf("*/", i + 2)
                if (conditional && end >= 0) {
                    // /*!40101 SET NAMES ... */ se conserva porque MySQL lo
                    // ejecuta como sentencia condicional de version.
                    buffer.append(sql, i, end + 2)
                    i = end + 2
                    lineStart = false
                } else {
                    blockComment = true
                    i += 2
                }
                continue
            }

            // DELIMITER solo se reconoce al inicio de una linea y fuera de
            // cualquier sentencia en curso.
            if (lineStart && buffer.isBlank()) {
                var j = i
                while (j < n && (sql[j] == ' ' || sql[j] == '\t')) j++
                if (sql.regionMatches(j, "DELIMITER", 0, 9, ignoreCase = true) &&
                    (j + 9 >= n || sql[j + 9].isWhitespace())
                ) {
                    var k = j + 9
                    while (k < n && sql[k] != '\n') k++
                    val newDelimiter = sql.substring(j + 9, k).trim()
                    if (newDelimiter.isNotEmpty()) delimiter = newDelimiter
                    i = if (k < n) k + 1 else k
                    lineStart = true
                    continue
                }
            }

            if (sql.startsWith(delimiter, i)) {
                flush()
                i += delimiter.length
                lineStart = false
                continue
            }

            when (c) {
                '\'', '"', '`' -> {
                    quote = c
                    buffer.append(c)
                }
                '\n' -> {
                    buffer.append(c)
                    lineStart = true
                    i++
                    continue
                }
                else -> buffer.append(c)
            }

            if (c != ' ' && c != '\t' && c != '\r') lineStart = false
            i++
        }

        flush()
        return statements
    }

    private fun isDatabaseStatement(statement: String): Boolean {
        val s = statement.trimStart()
        return s.startsWith("DROP DATABASE", true) ||
            s.startsWith("CREATE DATABASE", true) ||
            s.startsWith("USE ", true) ||
            s.equals("USE", true)
    }

    /**
     * Detecta sentencias que cambian el charset de la sesion (SET NAMES,
     * SET CHARACTER SET, SET CHARSET y sus variantes condicionales /*! */).
     * Se omiten para mantener la conexion en UTF-8 y no corromper acentos.
     */
    private fun isCharsetStatement(statement: String): Boolean {
        val s = statement.lowercase().replace(Regex("/\\*!?\\d*\\s*"), "").trimStart()
        return s.startsWith("set names") ||
            s.startsWith("set character set") ||
            s.startsWith("set charset") ||
            s.contains("set names") ||
            s.contains("set character set") ||
            s.contains("character_set_client") ||
            s.contains("character_set_results") ||
            s.contains("collation_connection")
    }

    private val TABLE_REGEX = Regex(
        "^(?:INSERT\\s+INTO|REPLACE\\s+INTO|UPDATE|DELETE\\s+FROM|" +
            "CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?|" +
            "DROP\\s+TABLE(?:\\s+IF\\s+EXISTS)?|TRUNCATE(?:\\s+TABLE)?|" +
            "ALTER\\s+TABLE)\\s+(`(?:[^`]|``)+`|[A-Za-z0-9_$]+)",
        RegexOption.IGNORE_CASE
    )

    private fun statementTable(statement: String): String? {
        val match = TABLE_REGEX.find(statement.trimStart()) ?: return null
        return unquote(match.groupValues[1])
    }

    private fun describeStep(statement: String, table: String?): String {
        val s = statement.trimStart()
        return when {
            s.startsWith("CREATE TABLE", true) ->
                "Creando estructura: ${table ?: "tabla"}"
            s.startsWith("DROP TABLE", true) ->
                "Eliminando tabla: ${table ?: "tabla"}"
            s.startsWith("ALTER TABLE", true) ->
                "Alterando tabla: ${table ?: "tabla"}"
            s.startsWith("INSERT INTO", true) || s.startsWith("REPLACE INTO", true) ->
                "Importando datos: ${table ?: "tabla"}"
            table != null -> "Procesando tabla: $table"
            else -> "Procesando sentencia"
        }
    }

    private fun isInsertStatement(statement: String): Boolean {
        val s = statement.trimStart()
        return s.startsWith("INSERT INTO", true) || s.startsWith("REPLACE INTO", true)
    }

    private fun databaseName(statement: String): String? {
        val patterns = listOf(
            Regex(
                "^\\s*USE\\s+(`(?:[^`]|``)+`|[A-Za-z0-9_$]+)",
                RegexOption.IGNORE_CASE
            ),
            Regex(
                "^\\s*(?:CREATE|DROP)\\s+DATABASE(?:\\s+IF\\s+EXISTS)?\\s+" +
                    "(`(?:[^`]|``)+`|[A-Za-z0-9_$]+)",
                RegexOption.IGNORE_CASE
            )
        )
        for (pattern in patterns) {
            val match = pattern.find(statement) ?: continue
            return unquote(match.groupValues[1])
        }
        return null
    }

    private fun createTableName(statement: String): String? {
        val match = Regex(
            "^\\s*CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" +
                "(`(?:[^`]|``)+`|[A-Za-z0-9_$]+)",
            RegexOption.IGNORE_CASE
        ).find(statement) ?: return null
        return unquote(match.groupValues[1])
    }

    private fun unquote(identifier: String): String =
        identifier.trim().removeSurrounding("`").replace("``", "`")

    private fun summarize(statement: String): String {
        val flat = statement.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= 110) flat else flat.take(107) + "…"
    }

    /** Limpia los errores PDO/MySQL como lo hace restore_clean_error(). */
    private fun cleanMessage(error: Throwable): String =
        Errors.humanize(error)
            .replace(Regex(":\\s*<<[^>]*>>:\\s*"), ": ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(300)
}
