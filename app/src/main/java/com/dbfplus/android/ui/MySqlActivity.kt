package com.dbfplus.android.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dbfplus.android.R
import com.dbfplus.android.mysql.DbfExportFormat
import com.dbfplus.android.mysql.DbfExportResult
import com.dbfplus.android.mysql.MySqlClient
import com.dbfplus.android.mysql.MySqlColumn
import com.dbfplus.android.mysql.MySqlDbfExporter
import com.dbfplus.android.mysql.MySqlRow
import com.dbfplus.android.mysql.QueryResult
import com.dbfplus.android.mysql.SqlDumpExporter
import com.dbfplus.android.mysql.SqlDumpImportResult
import com.dbfplus.android.mysql.SqlDumpImporter
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Explorador de una base MySQL/MariaDB: lista las tablas y permite ver,
 * insertar, editar, borrar y exportar registros. Las credenciales se piden
 * al entrar y solo viven en memoria durante la sesion.
 *
 * Rediseñado para usar grilla RecyclerView (estilo SqliteActivity/TableActivity)
 * con botones en footer, busqueda, exportacion multi-formato y validacion.
 */
class MySqlActivity : AppCompatActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var toolbar: Toolbar
    private lateinit var tableInput: MaterialAutoCompleteTextView
    private lateinit var search: EditText
    private lateinit var status: TextView
    private lateinit var headerRow: LinearLayout
    private lateinit var gridContainer: LinearLayout
    private lateinit var recycler: RecyclerView
    private lateinit var hscroll: HorizontalScrollView

    private var client: MySqlClient? = null
    private var currentTable: String? = null
    private var columns = emptyList<MySqlColumn>()
    private var allRows = emptyList<MySqlRow>()
    private var rows = emptyList<MySqlRow>()
    private var count = 0L
    private var closing = false

    /** Modal "Conectándose al servidor MySQL" mientras se abre la sesión. */
    private var connectDialog: Dialog? = null

    /**
     * Identifica el intento de conexión vigente: al cancelar se incrementa y
     * el intento anterior descarta su resultado (y cierra su cliente).
     */
    @Volatile
    private var connectToken = 0

    // Evita abrir dos conexiones a la vez (por ejemplo al pulsar Reconectar
    // varias veces mientras la primera todavía está en curso).
    @Volatile
    private var connecting = false

    // Progreso de tareas largas (importar / exportar).
    @Volatile
    private var importCancelRequested = false
    private var lastProgressPost = 0L

    private class TaskProgressPanel(
        val root: LinearLayout,
        val bar: LinearProgressIndicator,
        val step: TextView,
        val detail: TextView
    )

    // State persisted across configuration changes / process death.
    private val KEY_CURRENT_TABLE = "currentTable"
    private val KEY_COUNT = "count"
    private val KEY_DBF_FORMAT = "dbfFormatVersion"
    private val KEY_DBF_MAP = "dbfIncludeColumnMap"

    private var host = ""
    private var port = 3306
    private var database = ""
    private var useSsl = false
    private var user = ""
    private var password = ""

    private var loadToken = 0
    private var selectedPosition = -1
    private var sortColumn = -1
    private var sortAscending = true
    private val columnWidthOverrides = HashMap<String, Int>()

    private var tables: List<String> = emptyList()

    /** Formato elegido para la próxima exportación DBF (los launchers son asíncronos). */
    private var pendingDbfFormat: DbfExportFormat? = null
    /** Si la exportación DBF incluirá el archivo de mapeo de columnas. */
    private var pendingIncludeColumnMap: Boolean = false

    // ---- Launchers ----

    private val exportCsv = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val table = currentTable ?: return@registerForActivityResult
        val active = client ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        io.execute {
            try {
                val csv = active.toCsv(table)
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { w ->
                    w.write("\uFEFF")
                    w.write(csv)
                } ?: throw IllegalStateException("sin permiso de escritura")
                runOnUiThread { if (!closing) Notify.ok(this, "Tabla exportada a CSV") }
            } catch (e: Throwable) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo exportar: ${Errors.humanize(e)}") }
            }
        }
    }

    private val exportJson = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val table = currentTable ?: return@registerForActivityResult
        val active = client ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        io.execute {
            try {
                val json = active.toJson(table)
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(json) }
                    ?: throw IllegalStateException("sin permiso de escritura")
                runOnUiThread { if (!closing) Notify.ok(this, "Tabla exportada a JSON") }
            } catch (e: Throwable) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo exportar: ${Errors.humanize(e)}") }
            }
        }
    }

    private val exportSql = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/sql")
    ) { uri ->
        val table = currentTable ?: return@registerForActivityResult
        val active = client ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult

        val panel = createTaskProgressPanel("Preparando volcado de «$table»…")
        val dialog = showTaskProgressDialog("Exportando tabla", panel)
        io.execute {
            try {
                val result = contentResolver.openOutputStream(uri)?.use { out ->
                    SqlDumpExporter.writeTable(
                        client = active,
                        output = out,
                        database = database,
                        table = table,
                        onProgress = { progress ->
                            postTaskProgress(
                                panel = panel,
                                percent = progress.percent,
                                step = "Exportando «${progress.table.ifBlank { table }}»…",
                                detail = "${formatNumber(progress.rowsWritten)} registros",
                                force = progress.percent == 0 || progress.percent >= 100
                            )
                        }
                    )
                } ?: throw IllegalStateException("sin permiso de escritura")

                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        Notify.ok(
                            this,
                            "Tabla exportada: ${formatNumber(result.rows)} registros"
                        )
                    }
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        Notify.error(this, "No se pudo exportar: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    /**
     * Exporta todas las tablas en un unico dump, igual que backup_db.php:
     * estructura real, indices, AUTO_INCREMENT, claves foraneas y todos los
     * registros de la base abierta.
     */
    private val exportSqlAll = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/sql")
    ) { uri ->
        val active = client ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        if (database.isBlank()) return@registerForActivityResult

        val panel = createTaskProgressPanel("Preparando volcado de «$database»…")
        val dialog = showTaskProgressDialog("Exportando base de datos", panel)
        io.execute {
            try {
                val result = contentResolver.openOutputStream(uri)?.use { out ->
                    SqlDumpExporter.writeAll(
                        client = active,
                        output = out,
                        database = database,
                        onProgress = { progress ->
                            val step = if (progress.table.isBlank()) {
                                "Preparando volcado…"
                            } else {
                                "Exportando «${progress.table}»…"
                            }
                            val detail = if (progress.tableCount > 0) {
                                "${progress.tableIndex} de ${progress.tableCount} tablas · " +
                                    "${formatNumber(progress.rowsWritten)} registros"
                            } else {
                                "${formatNumber(progress.rowsWritten)} registros"
                            }
                            postTaskProgress(
                                panel = panel,
                                percent = progress.percent,
                                step = step,
                                detail = detail,
                                force = progress.percent == 0 || progress.percent >= 100
                            )
                        }
                    )
                } ?: throw IllegalStateException("sin permiso de escritura")

                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        Notify.ok(
                            this,
                            "Base exportada: ${result.tables} tablas, " +
                                "${formatNumber(result.rows)} registros"
                        )
                    }
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        Notify.error(this, "No se pudo exportar: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    /**
     * Exporta la tabla actual a un DBF suelto. Si la tabla tiene textos muy
     * largos se guarda un ZIP (véase [showDbfFormatMenu]) porque el .DBF
     * necesita su archivo memo .DBT/.FPT al lado.
     */
    private val exportDbfFile = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val format = pendingDbfFormat
        val table = currentTable
        val active = client
        val includeMap = pendingIncludeColumnMap
        if (format == null) {
            Notify.error(this, "No se seleccionó un formato DBF. Vuelve a intentarlo.")
            return@registerForActivityResult
        }
        if (table == null) {
            Notify.info(this, "Abre una tabla para exportarla")
            return@registerForActivityResult
        }
        if (active == null) {
            Notify.error(this, "Sin conexión. Reconecta e intenta de nuevo.")
            return@registerForActivityResult
        }
        exportTableToDbf(active, table, format, includeMap, uri)
    }

    /** Exporta todas las tablas como un ZIP con un .DBF por tabla. */
    private val exportDbfZip = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val format = pendingDbfFormat
        val active = client
        val includeMap = pendingIncludeColumnMap
        if (format == null) {
            Notify.error(this, "No se seleccionó un formato DBF. Vuelve a intentarlo.")
            return@registerForActivityResult
        }
        if (active == null) {
            Notify.error(this, "Sin conexión. Reconecta e intenta de nuevo.")
            return@registerForActivityResult
        }
        exportAllTablesToDbf(active, format, includeMap, uri)
    }

    private val importCsv = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val table = currentTable ?: return@registerForActivityResult
        val active = client ?: return@registerForActivityResult
        io.execute {
            try {
                val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("sin permiso de lectura")
                val result = active.importCsv(table, input)
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    selectTable(table)
                    Notify.ok(this, "Importados ${result.imported} registros (${result.skipped} omitidos)")
                }
            } catch (e: Throwable) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo importar: ${Errors.humanize(e)}") }
            }
        }
    }

    private val importSql = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val active = client ?: return@registerForActivityResult

        importCancelRequested = false
        lastProgressPost = 0L
        val panel = createTaskProgressPanel("Leyendo archivo…")
        val dialog = showTaskProgressDialog("Importando SQL dump", panel, onCancel = {
            importCancelRequested = true
            panel.step.text = "Deteniendo después de la sentencia actual…"
        })

        io.execute {
            try {
                val text = contentResolver.openInputStream(uri)?.use {
                    SqlDumpImporter.readText(it)
                } ?: throw IllegalStateException("sin permiso de lectura")
                if (text.isBlank()) {
                    throw IllegalStateException(
                        "El archivo está vacío o no contiene sentencias SQL"
                    )
                }

                postTaskProgress(
                    panel = panel,
                    percent = 0,
                    step = "Analizando sentencias SQL…",
                    detail = "${formatNumber(text.length.toLong())} caracteres leídos",
                    force = true
                )

                val result = SqlDumpImporter.import(
                    client = active,
                    sql = text,
                    onProgress = { progress ->
                        val detail = if (progress.total > 0) {
                            "${formatNumber(progress.processed.toLong())} de " +
                                "${formatNumber(progress.total.toLong())} sentencias" +
                                if (!progress.table.isNullOrBlank()) {
                                    " · ${progress.table}"
                                } else {
                                    ""
                                }
                        } else {
                            "Preparando importación…"
                        }
                        postTaskProgress(
                            panel = panel,
                            percent = progress.percent,
                            step = progress.step,
                            detail = detail,
                            force = progress.percent == 0 || progress.percent >= 100
                        )
                    },
                    isCancelled = { importCancelRequested }
                )

                val newTables = active.tables()
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (closing) return@post
                    tables = newTables
                    tableInput.setAdapter(
                        ArrayAdapter(this, android.R.layout.simple_list_item_1, tables)
                    )
                    val keep = currentTable
                    when {
                        keep != null && tables.contains(keep) -> {
                            tableInput.setText(keep, false)
                            selectTable(keep)
                        }
                        tables.isNotEmpty() -> {
                            tableInput.setText(tables.first(), false)
                            selectTable(tables.first())
                        }
                        else -> showTables()
                    }
                    showImportResult(result)
                    if (result.cancelled) {
                        Notify.info(this, "Importación detenida a petición del usuario")
                    }
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        showScrollableMessage(
                            title = "No se pudo importar",
                            text = Errors.oneLine(e),
                            destructive = true
                        )
                    }
                }
            }
        }
    }

    private fun showImportResult(result: SqlDumpImportResult) {
        val details = buildString {
            appendLine("Sentencias ejecutadas: ${formatNumber(result.executed.toLong())}")
            appendLine("Sentencias con error: ${formatNumber(result.failed.toLong())}")
            appendLine("Filas insertadas/actualizadas: ${formatNumber(result.importedRows)}")
            appendLine(
                "Sentencias INSERT/REPLACE: ${formatNumber(result.insertStatements.toLong())}"
            )
            appendLine("Tablas creadas: ${formatNumber(result.tables.toLong())}")
            if (!result.sourceDatabase.isNullOrBlank()) {
                appendLine("Base del volcado: ${result.sourceDatabase}")
                appendLine("Destino: $database")
            }
            if (result.skippedDatabaseStatements > 0) {
                appendLine(
                    "Se omitieron ${result.skippedDatabaseStatements} sentencias de base de datos " +
                        "(DROP/CREATE/USE) para no borrar la base abierta."
                )
            }
            if (result.cancelled) {
                appendLine()
                appendLine("La importación se detuvo antes de terminar.")
            }
            if (result.errors.isNotEmpty()) {
                appendLine()
                appendLine("Errores (${result.errors.size}):")
                result.errors.forEachIndexed { index, error ->
                    appendLine("${index + 1}. $error")
                }
            }
        }.trimEnd()

        showScrollableMessage(
            title = when {
                result.cancelled -> "Importación detenida"
                result.failed > 0 -> "Importación con errores"
                else -> "Importación completada"
            },
            text = details,
            destructive = result.failed > 0
        )
    }

    /** Modal con texto largo y desplazable: nunca deja contenido inaccesible. */
    private fun showScrollableMessage(title: String, text: String, destructive: Boolean) {
        val content = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface
                )
            )
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.15f)
        }
        Modal.show(
            this,
            title,
            content = content,
            positiveText = "Entendido",
            destructive = destructive
        )
    }

    private fun formatNumber(value: Long): String =
        String.format(Locale.US, "%,d", value)

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_mysql)
        pendingToast?.let { msg -> Notify.info(this, msg); pendingToast = null }

        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        port = intent.getIntExtra(EXTRA_PORT, 3306)
        database = intent.getStringExtra(EXTRA_DATABASE).orEmpty()
        user = intent.getStringExtra(EXTRA_USER).orEmpty()
        password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        useSsl = intent.getBooleanExtra(EXTRA_SSL, false)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.overflowIcon?.setTint(android.graphics.Color.WHITE)
        toolbar.title = "MySQL · $database"
        toolbar.subtitle = "$host:$port" + if (useSsl) " · SSL" else ""
        toolbar.setNavigationOnClickListener {
            if (client != null) confirmDisconnect() else finish()
        }

        tableInput = findViewById(R.id.tableInput)
        search = findViewById(R.id.search)
        status = findViewById(R.id.status)
        headerRow = findViewById(R.id.headerRow)
        gridContainer = findViewById(R.id.gridContainer)
        recycler = findViewById(R.id.recycler)
        hscroll = findViewById(R.id.hscroll)

        // La grilla no se muestra hasta que la conexión esté establecida.
        hscroll.visibility = android.view.View.INVISIBLE
        status.text = "Conectando…"

        recycler.layoutManager = LinearLayoutManager(this)

        // Table selector
        tableInput.setOnItemClickListener { _, _, position, _ ->
            tables.getOrNull(position)?.let { name ->
                if (name != currentTable) selectTable(name)
            }
        }

        // Search
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(loadLater)
                handler.postDelayed(loadLater, 350)
            }
        })

        // Footer buttons
        findViewById<MaterialButton>(R.id.btnNew).setOnClickListener { editRow(null) }
        findViewById<MaterialButton>(R.id.btnEdit).setOnClickListener {
            val pos = selectedPosition
            if (pos < 0) Notify.info(this, "Toca un registro para seleccionarlo")
            else editRow(pos)
        }
        findViewById<MaterialButton>(R.id.btnDelete).setOnClickListener {
            val pos = selectedPosition
            if (pos < 0) Notify.info(this, "Toca un registro para seleccionarlo")
            else deleteRow(pos)
        }
        findViewById<MaterialButton>(R.id.btnRefresh).setOnClickListener { refreshTable() }
        findViewById<MaterialButton>(R.id.btnExport).setOnClickListener { showExportMenu() }

        // Top buttons
        findViewById<MaterialButton>(R.id.btnTables).setOnClickListener { showTables() }
        findViewById<MaterialButton>(R.id.btnSql).setOnClickListener { showSqlDialog() }

        restoreInstanceState(savedInstanceState)
        connect()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_TABLE, currentTable)
        outState.putLong(KEY_COUNT, count)
        outState.putInt(KEY_DBF_FORMAT, pendingDbfFormat?.version ?: -1)
        outState.putBoolean(KEY_DBF_MAP, pendingIncludeColumnMap)
    }

    private fun restoreInstanceState(bundle: Bundle?) {
        if (bundle == null) return
        currentTable = bundle.getString(KEY_CURRENT_TABLE)
        count = bundle.getLong(KEY_COUNT, 0L)
        val v = bundle.getInt(KEY_DBF_FORMAT, -1)
        pendingDbfFormat = if (v >= 0) MySqlDbfExporter.FORMATS.firstOrNull { it.version == v } else null
        pendingIncludeColumnMap = bundle.getBoolean(KEY_DBF_MAP, false)
    }

    // ---- Conexion ----

    private fun connect(reconnecting: Boolean = false) {
        if (closing || connecting) return
        if (host.isBlank() || user.isBlank() || database.isBlank()) {
            showConnectError(
                IllegalArgumentException(
                    "Faltan datos de conexión: servidor, base de datos y usuario son obligatorios."
                )
            )
            return
        }
        connecting = true
        connectToken++
        val token = connectToken
        showConnectProgress(reconnecting)
        io.execute {
            var created: MySqlClient? = null
            try {
                val newClient = MySqlClient(host, port, database, user, password, useSsl)
                created = newClient
                newClient.connect()
                val tableList = newClient.tables()
                // Si se canceló (o se salió) mientras se conectaba, el cliente
                // recién abierto se cierra y no se muestra ningún resultado.
                if (token != connectToken || closing) {
                    runCatching { newClient.close() }
                    return@execute
                }
                runCatching { client?.close() }
                client = newClient
                runOnUiThread {
                    dismissConnectProgress()
                    if (closing) return@runOnUiThread
                    hscroll.visibility = android.view.View.VISIBLE
                    tables = tableList
                    val savedTable = currentTable
                    if (savedTable != null && tables.contains(savedTable)) {
                        selectTable(savedTable)
                    } else {
                        currentTable = null
                        showTables()
                    }
                    if (reconnecting) {
                        Notify.ok(this, "Conexión restablecida con $host:$port")
                    }
                }
            } catch (e: Throwable) {
                runCatching { created?.close() }
                runOnUiThread {
                    // Un intento ya cancelado no muestra errores atrasados.
                    if (token != connectToken || closing) return@runOnUiThread
                    dismissConnectProgress()
                    showConnectError(e)
                }
            } finally {
                if (token == connectToken) connecting = false
            }
        }
    }

    /** Vuelve a abrir la conexión con los mismos datos, sin salir de la pantalla. */
    private fun reconnect() {
        if (closing) return
        if (connecting) {
            Notify.info(this, "Ya se está conectando a $host:$port…")
            return
        }
        connect(reconnecting = true)
    }

    /** Modal con spinner animado que tapa la grilla mientras se conecta. */
    private fun showConnectProgress(reconnecting: Boolean) {
        dismissConnectProgress()
        status.text = if (reconnecting) "Reconectando…" else "Conectando…"
        connectDialog = Modal.showProgress(
            this,
            "Conectándose al servidor MySQL",
            if (reconnecting) "Reconectando con $host:$port…"
            else "Estableciendo conexión con $host:$port…",
            cancelText = "Cancelar",
            onCancel = { cancelConnecting() }
        )
    }

    private fun dismissConnectProgress() {
        runCatching { connectDialog?.dismiss() }
        connectDialog = null
    }

    /**
     * Libera la pantalla de inmediato. El intento JDBC no se puede abortar a
     * mitad, pero queda marcado como obsoleto: al terminar, el hilo de fondo
     * cierra su cliente y descarta tablas y errores.
     */
    private fun cancelConnecting() {
        if (closing) return
        connectToken++
        connecting = false
        dismissConnectProgress()
        status.text = "Conexión cancelada"
        Notify.info(this, "Conexión cancelada")
    }

    private fun showConnectError(error: Throwable) {
        dismissConnectProgress()
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val hint = when {
            raw.contains("not allowed to connect", true) ->
                "El servidor no acepta conexiones desde este teléfono. Hay que permitir el " +
                    "usuario desde la red (por ejemplo root@'%' o el usuario de la app) y reiniciar MySQL."
            raw.contains("access denied", true) ->
                "El servidor rechazó el usuario o la contraseña de «$user». Revisa las " +
                    "credenciales y los permisos de esa cuenta sobre «$database»."
            raw.contains("unknown database", true) ->
                "En $host no existe una base llamada «$database». Revisa el nombre o créala."
            raw.contains("communications link failure", true) ||
                raw.contains("connection refused", true) ||
                raw.contains("timed out", true) || raw.contains("connect timed out", true) ||
                raw.contains("no route to host", true) || raw.contains("failed to connect", true) ->
                "No hubo respuesta de $host:$port. Comprueba que el servidor esté encendido, " +
                    "el puerto 3306 abierto y que el teléfono esté en la misma red Wi-Fi."
            raw.contains("public key retrieval", true) || raw.contains("caching_sha2", true) ->
                "El servidor usa una autenticación que necesita conexión cifrada. Cambia el " +
                    "usuario a mysql_native_password o usa un usuario compatible."
            else ->
                "Revisa el servidor, el puerto, la base de datos y las credenciales, y vuelve a intentar."
        }

        Modal.show(
            this,
            "No se pudo conectar",
            "Qué revisar:\n$hint\n\nDetalle técnico:\nMySQL · $host:$port/$database\n" +
                Errors.humanize(error),
            positiveText = "Reintentar",
            negativeText = "Volver",
            onPositive = { connect() },
            onNegative = { finish() }
        )
        status.text = "Error de conexión"
    }

    // ---- Tablas ----

    private fun showTables() {
        currentTable = null
        columns = emptyList()
        rows = emptyList()
        status.text = "Tablas (${tables.size})"
        // Show table list in a simple way - reuse the tableInput dropdown
        if (tables.isEmpty()) {
            Notify.info(this, "La base no tiene tablas")
            return
        }
        // Populate the table selector
        tableInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, tables))
        if (tables.isNotEmpty()) {
            tableInput.setText(tables.first(), false)
            selectTable(tables.first())
        }
    }

    private fun selectTable(name: String) {
        val active = client ?: return
        currentTable = name
        selectedPosition = -1
        sortColumn = -1
        sortAscending = true
        toolbar.subtitle = "$name · $host:$port" + if (useSsl) " · SSL" else ""
        showLoading("Leyendo $name…")
        io.execute {
            try {
                val cols = active.columns(name)
                val data = active.rows(name)
                val total = active.rowCount(name)
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    columns = cols
                    allRows = data
                    count = total
                    applyFilter()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!closing) Notify.error(this, "No se pudo leer la tabla: ${Errors.humanize(e)}")
                }
            }
        }
    }

    // ---- Grilla ----

    private fun buildGrid() {
        val density = resources.displayMetrics.density
        val indexWidth = (46 * density).toInt()
        val rowHeight = (30 * density).toInt()

        val displayColumns = columns.map { it.name }
        val alignments = IntArray(displayColumns.size) { i ->
            val col = columns[i]
            if (col.dataType.contains("INT", true) || col.dataType.contains("DEC", true) ||
                col.dataType.contains("FLOAT", true) || col.dataType.contains("DOUBLE", true)) {
                Gravity.END or Gravity.CENTER_VERTICAL
            } else if (col.dataType.contains("DATE", true) || col.dataType.contains("TIME", true)) {
                Gravity.CENTER
            } else {
                Gravity.START or Gravity.CENTER_VERTICAL
            }
        }

        val widths = IntArray(displayColumns.size) { i ->
            var max = displayColumns[i].length
            for (r in rows.take(50)) {
                val cell = r.values[displayColumns[i]] ?: ""
                max = maxOf(max, cell.length.coerceAtMost(30))
            }
            ((max + 3) * 7 * density).toInt().coerceIn((52 * density).toInt(), (250 * density).toInt())
        }
        displayColumns.forEachIndexed { i, name ->
            columnWidthOverrides[name]?.let { widths[i] = it }
        }

        val total = indexWidth + widths.sum()
        gridContainer.layoutParams = gridContainer.layoutParams.apply { width = total }
        recycler.layoutParams = recycler.layoutParams.apply { width = total }

        headerRow.removeAllViews()
        headerRow.layoutParams = headerRow.layoutParams.apply { width = total }
        val surface = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurfaceVariant)
        headerRow.setBackgroundColor(ColorUtils.blendARGB(surface, variant, 0.6f))

        // Index header
        val idxHeader = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(indexWidth, ViewGroup.LayoutParams.MATCH_PARENT)
            text = "#"
            textSize = 10f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        headerRow.addView(idxHeader)

        // Column headers
        displayColumns.forEachIndexed { i, name ->
            val col = columns[i]
            val arrow = when {
                sortColumn != i -> ""
                sortAscending -> " ▲"
                else -> " ▼"
            }
            val cell = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(widths[i], ViewGroup.LayoutParams.MATCH_PARENT)
                text = "$name$arrow\n${col.dataType}"
                textSize = 9f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = alignments[i]
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                setTextColor(
                    if (sortColumn == i) MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
                    else MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                if (sortColumn == i) {
                    setBackgroundColor(ColorUtils.blendARGB(surface, MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary), 0.18f))
                }
                setOnClickListener { toggleSort(i) }
                setOnLongClickListener {
                    showColumnWidthMenu(name, widths[i])
                    true
                }
            }
            headerRow.addView(cell)
        }

        // Data rows (sorted)
        val sortedRows = if (sortColumn in displayColumns.indices) {
            rows.sortedWith(compareBy { row ->
                val v = row.values[displayColumns[sortColumn]] ?: ""
                if (columns[sortColumn].isNumeric) v.toDoubleOrNull() ?: 0.0 else v
            }).let { if (sortAscending) it else it.reversed() }
        } else rows
        val dataRows = sortedRows.map { row ->
            displayColumns.map { colName ->
                row.values[colName] ?: "NULL"
            }
        }

        val adapter = MySqlGridAdapter(
            columns = displayColumns,
            alignments = alignments,
            widths = widths,
            indexWidth = indexWidth,
            rowHeight = rowHeight,
            onClick = { position ->
                selectedPosition = position
                status.text = "Registro ${position + 1} de ${rows.size}"
            },
            onLongClick = { position ->
                selectedPosition = position
                showRowMenu(position)
            }
        )
        adapter.submit(dataRows)
        recycler.adapter = adapter

        if (selectedPosition in dataRows.indices) {
            adapter.setSelected(selectedPosition)
        }

        val flags = if (columns.any { it.primaryKey }) "" else " · sin PK"
        status.text = "${rows.size} de $count registros$flags"
    }

    // ---- Edicion ----

    private fun editRow(position: Int?) {
        val table = currentTable ?: return
        val active = client ?: return
        val editable = columns.filter { !it.isBlob }
        if (editable.isEmpty()) {
            Notify.info(this, "La tabla solo tiene columnas binarias")
            return
        }

        val row = if (position != null) rows.getOrNull(position) else null

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val twoColumns = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE

        if (!twoColumns) {
            box.addView(UiKit.secondary(this,
                if (row == null) "Los campos vacíos se guardan como NULL. El campo automático se genera solo."
                else "Los campos vacíos se guardan como NULL."
            ))
        }

        val inputs = ArrayList<Triple<MySqlColumn, TextInputLayout, TextInputEditText>>()
        var formRow: LinearLayout? = null
        editable.forEachIndexed { index, col ->
            val current = row?.values?.get(col.name).orEmpty()
            val multiline = !twoColumns && (col.dataType.contains("text", true) ||
                col.dataType.contains("char", true) && current.length > 60)
            val layout = UiKit.input(this, col.hint, current, multiline = multiline)
            if (col.autoIncrement) {
                layout.isEnabled = false
                layout.helperText = "se genera solo"
            }
            // Validation rules
            col.validationRule?.let { rule ->
                layout.helperText = (layout.helperText?.toString() ?: "") +
                    if (rule.isNotEmpty()) " · $rule" else ""
            }
            // Format hint for date/time columns (phpMyAdmin format)
            val t = col.dataType.lowercase()
            val formatHint = when {
                t == "date" -> "formato: AAAA-MM-DD"
                t == "datetime" || t == "timestamp" -> "formato: AAAA-MM-DD HH:MM:SS"
                t == "time" -> "formato: HH:MM:SS"
                t == "year" -> "formato: AAAA"
                else -> null
            }
            if (formatHint != null) {
                layout.helperText = ((layout.helperText?.toString() ?: "") + " · $formatHint").trim(' ', '·')
            }
            if (twoColumns) {
                layout.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    bottomMargin = UiKit.dp(this@MySqlActivity, 6)
                    if (index % 2 == 1) marginStart = UiKit.dp(this@MySqlActivity, 8)
                }
                if (index % 2 == 0) {
                    formRow = LinearLayout(this@MySqlActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    box.addView(formRow)
                }
                formRow?.addView(layout)
            } else {
                box.addView(layout)
            }
            (layout.editText as? TextInputEditText)?.let { inputs.add(Triple(col, layout, it)) }
        }

        var saving = false
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = if (row == null) "Nuevo registro · $table" else "Editar · $table",
            content = UiKit.scroll(this, box),
            positiveText = if (row == null) "Insertar" else "Guardar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                if (saving) return@show
                var invalid = false
                val values = LinkedHashMap<String, String?>()
                inputs.forEach { (col, layout, edit) ->
                    val text = edit.text?.toString().orEmpty()
                    val error = if (col.autoIncrement) null else validateField(col, text)
                    layout.isErrorEnabled = error != null
                    layout.error = error
                    if (error != null) invalid = true
                    values[col.name] = text
                }
                if (invalid) {
                    Notify.error(this, "Revisa los campos marcados")
                } else {
                    saving = true
                    io.execute {
                        try {
                            if (row == null) {
                                active.insert(table, columns, values)
                            } else {
                                active.update(table, columns, row.values, values)
                            }
                            val data = active.rows(table)
                            val total = active.rowCount(table)
                            runOnUiThread {
                                if (closing) return@runOnUiThread
                                allRows = data
                                count = total
                                dialog.dismiss()
                                applyFilter()
                                Notify.ok(this, if (row == null) "Registro insertado" else "Registro actualizado")
                            }
                        } catch (e: Throwable) {
                            saving = false
                            runOnUiThread {
                                if (!closing) Notify.error(this, "No se pudo guardar: ${Errors.humanize(e)}")
                            }
                        }
                    }
                }
            }
        )
    }

    private fun validateField(col: MySqlColumn, text: String): String? {
        // Basic validation rules
        if (col.validationRule == "required" && text.isBlank()) {
            return "Campo obligatorio"
        }
        col.validationRule?.let { rule ->
            if (rule.startsWith("regex:")) {
                val pattern = rule.removePrefix("regex:")
                if (!text.matches(Regex(pattern))) {
                    return "Formato inválido"
                }
            }
            if (rule.startsWith("min:")) {
                val min = rule.removePrefix("min:").toIntOrNull()
                val num = text.toIntOrNull()
                if (min != null && num != null && num < min) {
                    return "Mínimo: $min"
                }
            }
            if (rule.startsWith("max:")) {
                val max = rule.removePrefix("max:").toIntOrNull()
                val num = text.toIntOrNull()
                if (max != null && num != null && num > max) {
                    return "Máximo: $max"
                }
            }
        }
        return col.validationError(text)
    }

    private fun deleteRow(position: Int) {
        val table = currentTable ?: return
        val active = client ?: return
        val row = rows.getOrNull(position) ?: return
        Modal.confirm(
            this,
            "Borrar registro",
            "Se borrará este registro de '$table'. No se puede deshacer.",
            "Borrar",
            destructive = true
        ) {
            io.execute {
                try {
                    active.delete(table, columns, row.values)
                    val data = active.rows(table)
                    val total = active.rowCount(table)
                    runOnUiThread {
                        if (closing) return@runOnUiThread
                        allRows = data
                        count = total
                        selectedPosition = -1
                        applyFilter()
                        Notify.ok(this, "Registro borrado")
                    }
                } catch (e: Throwable) {
                    runOnUiThread {
                        if (!closing) Notify.error(this, "No se pudo borrar: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    private fun showRowMenu(position: Int) {
        val options = listOf(
            "Editar registro",
            "Copiar fila",
            "Borrar registro"
        )
        Modal.choose(
            this,
            "Registro ${position + 1}",
            options,
            "Cancelar",
            icons = listOf(R.drawable.ic_edit, R.drawable.ic_copy, R.drawable.ic_delete)
        ) { which ->
            when (which) {
                0 -> editRow(position)
                1 -> copyRow(position)
                2 -> deleteRow(position)
            }
        }
    }

    private fun copyRow(position: Int) {
        val row = rows.getOrNull(position) ?: return
        val text = columns.joinToString("\t") { col ->
            row.values[col.name] ?: ""
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Fila ${position + 1}", text))
        Notify.ok(this, "Fila copiada")
    }

    private fun showColumnWidthMenu(name: String, current: Int) {
        val density = resources.displayMetrics.density
        val options = listOf("Abrir más (ampliar)", "Cerrar más (reducir)", "Tamaño automático")
        Modal.choose(
            this,
            "Ancho de $name",
            options,
            "Cancelar",
            icons = listOf(
                R.drawable.ic_chevron_right,
                R.drawable.ic_chevron_left,
                R.drawable.ic_columns
            )
        ) { which ->
            val step = (44 * density).toInt()
            val min = (46 * density).toInt()
            val max = (420 * density).toInt()
            when (which) {
                0 -> columnWidthOverrides[name] = (current + step).coerceAtMost(max)
                1 -> columnWidthOverrides[name] = (current - step).coerceAtLeast(min)
                else -> columnWidthOverrides.remove(name)
            }
            buildGrid()
        }
    }

    private fun toggleSort(columnIndex: Int) {
        if (sortColumn == columnIndex) {
            sortAscending = !sortAscending
        } else {
            sortColumn = columnIndex
            sortAscending = true
        }
        buildGrid()
    }

    // ---- Actualizar ----

    private fun refreshTable() {
        val table = currentTable ?: return
        val dialog = Modal.showProgress(
            this,
            "Actualizando",
            "Leyendo datos de '$table'…"
        )
        io.execute {
            try {
                val active = client ?: return@execute
                val cols = active.columns(table)
                val data = active.rows(table)
                val total = active.rowCount(table)
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    columns = cols
                    allRows = data
                    count = total
                    applyFilter()
                    dialog.dismiss()
                    Notify.ok(this, "Tabla actualizada ($total registros)")
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!closing) {
                        dialog.dismiss()
                        Notify.error(this, "No se pudo actualizar: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    // ---- Exportar ----

    private fun showExportMenu() {
        val table = currentTable
        val options = listOf(
            if (table != null) "Tabla actual ($table)" else "Tabla actual",
            "Todas las tablas (dump SQL completo)",
            "Todas las tablas a DBF (ZIP)"
        )
        Modal.choose(
            this,
            "Exportar datos",
            options,
            "Cancelar",
            icons = listOf(
                R.drawable.ic_table,
                R.drawable.ic_export,
                R.drawable.ic_compress
            )
        ) { scope ->
            when (scope) {
                0 -> showCurrentTableExportMenu()
                1 -> exportSqlAll.launch(SqlDumpExporter.suggestFileName(database))
                2 -> showDbfFormatMenu(exportAll = true, includeColumnMap = true)
            }
        }
    }

    private fun showCurrentTableExportMenu() {
        val table = currentTable
        if (table == null) {
            Notify.info(this, "Abre una tabla para exportarla")
            return
        }
        val options = listOf(
            "CSV",
            "JSON",
            "SQL (dump de la tabla)",
            "DBF (dBASE, FoxPro, Visual FoxPro)",
            "DBF con mapeo de columnas (ZIP)",
            "Copiar CSV al portapapeles"
        )
        Modal.choose(
            this,
            "Exportar '$table'",
            options,
            "Cancelar",
            icons = listOf(
                R.drawable.ic_export,
                R.drawable.ic_export,
                R.drawable.ic_terminal,
                R.drawable.ic_table,
                R.drawable.ic_compress,
                R.drawable.ic_copy
            )
        ) { which ->
            when (which) {
                0 -> exportCsv.launch("$table.csv")
                1 -> exportJson.launch("$table.json")
                2 -> exportSql.launch("$table.sql")
                3 -> showDbfFormatMenu(exportAll = false, includeColumnMap = false)
                4 -> showDbfFormatMenu(exportAll = false, includeColumnMap = true)
                5 -> copyAsCsv()
            }
        }
    }

    /** Pregunta el dialecto DBF y lanza la exportación correspondiente. */
    private fun showDbfFormatMenu(exportAll: Boolean, includeColumnMap: Boolean = false) {
        val formats = MySqlDbfExporter.FORMATS
        Modal.choose(
            this,
            "Formato DBF de destino",
            formats.map { it.label },
            "Cancelar",
            icons = List(formats.size) { R.drawable.ic_table }
        ) { which ->
            val format = formats.getOrNull(which) ?: return@choose
            pendingDbfFormat = format
            pendingIncludeColumnMap = includeColumnMap

            val needsZip = includeColumnMap ||
                (if (exportAll) false else MySqlDbfExporter.needsMemo(columns, format))

            if (exportAll || needsZip) {
                val name = if (exportAll) {
                    MySqlDbfExporter.suggestArchiveName(database)
                } else {
                    MySqlDbfExporter.suggestTableArchiveName(currentTable ?: "tabla")
                }
                exportDbfZip.launch(name)
                return@choose
            }

            val table = currentTable ?: run {
                Notify.info(this, "Abre una tabla para exportarla")
                return@choose
            }
            exportDbfFile.launch(MySqlDbfExporter.suggestFileName(table))
        }
    }

    private fun exportTableToDbf(
        active: MySqlClient,
        table: String,
        format: DbfExportFormat,
        includeColumnMap: Boolean,
        uri: Uri
    ) {
        val panel = createTaskProgressPanel("Preparando «$table» para DBF…")
        val dialog = showTaskProgressDialog("Exportando a DBF", panel)
        io.execute {
            val dir = File(cacheDir, "dbf_export_${System.currentTimeMillis()}")
            try {
                dir.mkdirs()
                val target = File(dir, MySqlDbfExporter.suggestFileName(table))
                val result = MySqlDbfExporter.exportTable(active, table, target, format, includeColumnMap) { progress ->
                    postTaskProgress(
                        panel = panel,
                        percent = progress.percent,
                        step = "Exportando «$table» (${format.label})…",
                        detail = "${formatNumber(progress.rowsWritten)} registros",
                        force = progress.percent == 0 || progress.percent >= 100
                    )
                }

                if (result.files.any { !it.name.endsWith(".dbf", ignoreCase = true) }) {
                    throw IllegalStateException(
                        "La tabla necesita un archivo memo (.DBT/.FPT). " +
                            "Vuelve a exportarla para que se guarde como ZIP."
                    )
                }

                contentResolver.openOutputStream(uri)?.use { out ->
                    target.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("sin permiso de escritura")

                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        Notify.ok(
                            this,
                            "Tabla exportada a DBF: ${formatNumber(result.rows)} registros"
                        )
                    }
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        showScrollableMessage(
                            title = "No se pudo exportar a DBF",
                            text = Errors.oneLine(e),
                            destructive = true
                        )
                    }
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun exportAllTablesToDbf(
        active: MySqlClient,
        format: DbfExportFormat,
        includeColumnMap: Boolean,
        uri: Uri
    ) {
        val panel = createTaskProgressPanel("Preparando exportación de la base…")
        val dialog = showTaskProgressDialog("Exportando base a DBF", panel)
        io.execute {
            val dir = File(cacheDir, "dbf_export_${System.currentTimeMillis()}")
            try {
                dir.mkdirs()
                val result = MySqlDbfExporter.exportAll(active, dir, format, includeColumnMap) { progress ->
                    val step = if (progress.table.isBlank()) {
                        "Preparando exportación…"
                    } else {
                        "Exportando «${progress.table}» (${format.label})…"
                    }
                    val detail = if (progress.tableCount > 0) {
                        "${progress.tableIndex} de ${progress.tableCount} tablas · " +
                            "${formatNumber(progress.rowsWritten)} registros"
                    } else {
                        "${formatNumber(progress.rowsWritten)} registros"
                    }
                    postTaskProgress(
                        panel = panel,
                        percent = progress.percent,
                        step = step,
                        detail = detail,
                        force = progress.percent == 0 || progress.percent >= 100
                    )
                }

                if (result.files.isEmpty()) {
                    throw IllegalStateException("No se generó ningún archivo DBF")
                }
                contentResolver.openOutputStream(uri)?.use { out ->
                    MySqlDbfExporter.writeZip(result.files, out)
                    out.flush()
                } ?: throw IllegalStateException("sin permiso de escritura")

                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) showDbfExportResult(result)
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        showScrollableMessage(
                            title = "No se pudo exportar a DBF",
                            text = Errors.oneLine(e),
                            destructive = true
                        )
                    }
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun showDbfExportResult(result: DbfExportResult) {
        if (result.skippedColumns.isEmpty()) {
            Notify.ok(
                this,
                "Exportación DBF completada: ${result.tables} tablas, " +
                    "${formatNumber(result.rows)} registros"
            )
            return
        }
        val summary = buildString {
            appendLine("Tablas exportadas: ${formatNumber(result.tables.toLong())}")
            appendLine("Registros: ${formatNumber(result.rows)}")
            appendLine()
            appendLine(
                "Columnas omitidas (BLOB o sin espacio en el registro): " +
                    result.skippedColumns.size
            )
            result.skippedColumns.take(40).forEach { appendLine("• $it") }
            if (result.skippedColumns.size > 40) {
                appendLine("… y ${result.skippedColumns.size - 40} más")
            }
        }.trimEnd()
        showScrollableMessage("Exportación DBF completada", summary, destructive = false)
    }

    private fun copyAsCsv() {
        val table = currentTable ?: return
        val active = client ?: return
        io.execute {
            try {
                val csv = active.toCsv(table)
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Tabla $table", csv))
                runOnUiThread { if (!closing) Notify.ok(this, "Tabla copiada como CSV") }
            } catch (e: Throwable) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo copiar: ${Errors.humanize(e)}") }
            }
        }
    }

    // ---- SQL Dialog ----

    private fun showSqlDialog() {
        val active = client ?: return
        val input = UiKit.input(this, "Consulta SQL", multiline = true)
        input.editText?.setText("SELECT * FROM ${currentTable ?: "tabla"} LIMIT 100")
        Modal.show(
            this,
            "Consola SQL",
            content = UiKit.scroll(this, input),
            positiveText = "Ejecutar",
            negativeText = "Cerrar",
            onPositive = {
                val sql = input.editText?.text?.toString().orEmpty().trim()
                if (sql.isEmpty()) return@show
                io.execute {
                    try {
                        val result = active.query(sql)
                        runOnUiThread {
                            if (closing) return@runOnUiThread
                            showQueryResultTable(result, sql)
                        }
                    } catch (e: Throwable) {
                        runOnUiThread {
                            if (!closing) Notify.error(this, "Error SQL: ${Errors.humanize(e)}")
                        }
                    }
                }
            }
        )
    }

    // ---- Importar ----

    private fun showImportMenu() {
        val options = listOf(
            "Importar CSV",
            "Importar SQL dump o ZIP (phpMyAdmin)"
        )
        Modal.choose(
            this,
            "Importar datos",
            options,
            "Cancelar",
            icons = listOf(R.drawable.ic_import, R.drawable.ic_import)
        ) { which ->
            when (which) {
                0 -> importCsv.launch(arrayOf("text/*", "text/csv", "application/csv", "*/*"))
                1 -> importSql.launch(
                    arrayOf(
                        "text/*",
                        "text/sql",
                        "application/sql",
                        "application/zip",
                        "application/x-zip-compressed",
                        "*/*"
                    )
                )
            }
        }
    }

    // ---- Eliminar tablas ----

    private fun showDropTablesDialog(preselected: Set<String> = emptySet()) {
        if (closing) return
        val active = client ?: run {
            Notify.info(this, "No hay una conexión activa")
            return
        }
        if (tables.isEmpty()) {
            Notify.info(this, "La base de datos no tiene tablas")
            return
        }

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val onSurface = MaterialColors.getColor(
            window.decorView,
            com.google.android.material.R.attr.colorOnSurface
        )
        val errorColor = MaterialColors.getColor(
            window.decorView,
            com.google.android.material.R.attr.colorError
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        content.addView(TextView(this).apply {
            text = "Se eliminarán las tablas seleccionadas con todos sus datos. " +
                "Esta acción no se puede deshacer."
            textSize = 13f
            setTextColor(errorColor)
            setLineSpacing(0f, 1.15f)
            setPadding(0, 0, 0, dp(10))
        })

        val selectAll = CheckBox(this).apply {
            text = "Seleccionar todas (${tables.size})"
            textSize = 15f
            setTextColor(onSurface)
        }
        content.addView(selectAll)

        val boxes = ArrayList<Pair<String, CheckBox>>()
        tables.forEach { name ->
            val box = CheckBox(this).apply {
                text = name
                textSize = 15f
                setTextColor(onSurface)
                minHeight = dp(40)
                isChecked = name in preselected
            }
            boxes.add(name to box)
            content.addView(box)
        }

        selectAll.setOnCheckedChangeListener { _, checked ->
            boxes.forEach { (_, box) -> box.isChecked = checked }
        }
        boxes.forEach { (_, box) ->
            box.setOnCheckedChangeListener { _, _ ->
                selectAll.isChecked = boxes.all { it.second.isChecked }
            }
        }
        selectAll.isChecked = boxes.all { it.second.isChecked }

        lateinit var dialog: Dialog
        dialog = Modal.show(
            context = this,
            title = "Eliminar tablas de «$database»",
            content = content,
            positiveText = "Eliminar seleccionadas",
            negativeText = "Cancelar",
            destructive = true,
            autoDismiss = false,
            onPositive = {
                val selected = boxes.filter { it.second.isChecked }.map { it.first }
                if (selected.isEmpty()) {
                    Notify.info(this, "Selecciona al menos una tabla")
                } else {
                    runCatching { dialog.dismiss() }
                    confirmDropTables(active, selected)
                }
            }
        )
    }

    /**
     * Segunda confirmacion, como en la web: aviso con Si / No / Cancelar.
     *  - Si: elimina las tablas.
     *  - No: vuelve a la seleccion con las mismas tablas marcadas.
     *  - Cancelar: cierra sin hacer nada.
     */
    private fun confirmDropTables(active: MySqlClient, selected: List<String>) {
        if (closing || selected.isEmpty()) return
        val preview = selected.take(30).joinToString("\n") { "• $it" }
        val extra = if (selected.size > 30) {
            "\n… y ${selected.size - 30} más"
        } else {
            ""
        }
        val warning = TextView(this).apply {
            text = buildString {
                appendLine("¿Seguro que quieres eliminar ${selected.size} tabla(s)?")
                appendLine()
                appendLine(
                    "Se borrarán permanentemente sus datos, índices y relaciones. " +
                        "Esta acción no se puede deshacer."
                )
                appendLine()
                appendLine("Tablas seleccionadas:")
                append(preview).append(extra)
            }.trimEnd()
            textSize = 14f
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface
                )
            )
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
        }

        lateinit var dialog: Dialog
        dialog = Modal.show(
            context = this,
            title = "Advertencia antes de eliminar",
            content = warning,
            positiveText = "Sí, eliminar",
            negativeText = "No",
            neutralText = "Cancelar",
            destructive = true,
            autoDismiss = false,
            onPositive = {
                runCatching { dialog.dismiss() }
                dropTables(active, selected)
            },
            onNegative = {
                runCatching { dialog.dismiss() }
                showDropTablesDialog(selected.toSet())
            },
            onNeutral = {
                runCatching { dialog.dismiss() }
            }
        )
    }

    /** Elimina las tablas o vistas indicadas y actualiza la lista al terminar. */
    private fun dropTables(active: MySqlClient, selected: List<String>) {
        if (closing || selected.isEmpty()) return
        val panel = createTaskProgressPanel("Preparando eliminación de tablas…")
        val dialog = showTaskProgressDialog("Eliminando tablas", panel)

        io.execute {
            val errors = ArrayList<String>()
            val dropped = ArrayList<String>()
            try {
                runCatching { active.execute("SET FOREIGN_KEY_CHECKS=0") }
                try {
                    selected.forEachIndexed { index, name ->
                        postTaskProgress(
                            panel = panel,
                            percent = index * 100 / selected.size,
                            step = "Eliminando «$name»…",
                            detail = "${index + 1} de ${selected.size} tablas",
                            force = index == 0
                        )
                        try {
                            val isView = runCatching { active.isView(name) }.getOrDefault(false)
                            val statement = if (isView) {
                                "DROP VIEW IF EXISTS ${MySqlClient.quote(name)}"
                            } else {
                                "DROP TABLE IF EXISTS ${MySqlClient.quote(name)}"
                            }
                            active.execute(statement)
                            dropped.add(name)
                        } catch (e: Throwable) {
                            errors.add("$name: " + Errors.oneLine(e).take(180))
                        }
                    }
                } finally {
                    runCatching { active.execute("SET FOREIGN_KEY_CHECKS=1") }
                }

                val remaining = runCatching { active.tables() }
                    .getOrElse { tables.filterNot { it in selected } }

                handler.post {
                    runCatching { dialog.dismiss() }
                    if (closing) return@post

                    tables = remaining
                    tableInput.setAdapter(
                        ArrayAdapter(this, android.R.layout.simple_list_item_1, tables)
                    )
                    val keep = currentTable
                    when {
                        keep != null && tables.contains(keep) -> {
                            tableInput.setText(keep, false)
                            selectTable(keep)
                        }
                        tables.isNotEmpty() -> {
                            tableInput.setText(tables.first(), false)
                            selectTable(tables.first())
                        }
                        else -> {
                            currentTable = null
                            columns = emptyList()
                            allRows = emptyList()
                            rows = emptyList()
                            count = 0L
                            selectedPosition = -1
                            status.text = "Tablas (0)"
                            buildGrid()
                        }
                    }

                    val summary = buildString {
                        appendLine("Tablas eliminadas: ${dropped.size} de ${selected.size}")
                        if (dropped.isNotEmpty()) {
                            appendLine()
                            dropped.forEach { appendLine("• $it") }
                        }
                        if (errors.isNotEmpty()) {
                            appendLine()
                            appendLine("No se pudieron eliminar ${errors.size}:")
                            errors.forEachIndexed { i, error -> appendLine("${i + 1}. $error") }
                        }
                    }.trimEnd()

                    showScrollableMessage(
                        title = if (errors.isEmpty()) {
                            "Tablas eliminadas"
                        } else {
                            "Eliminación con errores"
                        },
                        text = summary,
                        destructive = errors.isNotEmpty()
                    )
                }
            } catch (e: Throwable) {
                handler.post {
                    runCatching { dialog.dismiss() }
                    if (!closing) {
                        showScrollableMessage(
                            title = "No se pudieron eliminar las tablas",
                            text = Errors.oneLine(e),
                            destructive = true
                        )
                    }
                }
            }
        }
    }

    // ---- DDL Builder (basico) ----

    private fun showDdlDialog() {
        val table = currentTable ?: return
        val options = listOf(
            "Agregar columna",
            "Renombrar tabla",
            "Agregar índice",
            "Ver estructura (DESCRIBE)"
        )
        Modal.choose(
            this,
            "DDL · $table",
            options,
            "Cancelar",
            icons = listOf(
                R.drawable.ic_new,
                R.drawable.ic_edit,
                R.drawable.ic_columns,
                R.drawable.ic_info
            )
        ) { which ->
            when (which) {
                0 -> showAddColumnDialog(table)
                1 -> showRenameTableDialog(table)
                2 -> showAddIndexDialog(table)
                3 -> showDescribeTable(table)
            }
        }
    }

    private fun showAddColumnDialog(table: String) {
        val nameField = UiKit.input(this, "Nombre de columna")
        val typeField = UiKit.spinner(this, "Tipo", listOf(
            "VARCHAR(255)", "INT", "BIGINT", "DECIMAL(10,2)", "TEXT", "DATE", "DATETIME", "BOOLEAN", "BLOB"
        ))
        val nullableSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Permitir NULL"
            isChecked = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameField)
            addView(typeField)
            addView(nullableSwitch)
        }
        Modal.show(
            this,
            "Agregar columna a $table",
            content = UiKit.scroll(this, box),
            positiveText = "Agregar",
            negativeText = "Cancelar",
            onPositive = {
                val colName = nameField.editText?.text?.toString()?.trim().orEmpty()
                val colType = (typeField.editText as? MaterialAutoCompleteTextView)?.text?.toString()
                    ?: typeField.editText?.text?.toString().orEmpty()
                if (colName.isEmpty()) {
                    Notify.error(this, "Indica el nombre de la columna")
                    return@show
                }
                val nullable = if (nullableSwitch.isChecked) "" else " NOT NULL"
                val sql = "ALTER TABLE `$table` ADD COLUMN `$colName` $colType$nullable"
                executeSql(sql, "Columna '$colName' agregada")
            }
        )
    }

    private fun showRenameTableDialog(table: String) {
        val nameField = UiKit.input(this, "Nuevo nombre", table)
        Modal.show(
            this,
            "Renombrar tabla",
            content = UiKit.scroll(this, nameField),
            positiveText = "Renombrar",
            negativeText = "Cancelar",
            onPositive = {
                val newName = nameField.editText?.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty() || newName == table) return@show
                val sql = "RENAME TABLE `$table` TO `$newName`"
                executeSql(sql, "Tabla renombrada a '$newName'") {
                    currentTable = newName
                    tables = tables.map { if (it == table) newName else it }
                    tableInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, tables))
                    tableInput.setText(newName, false)
                    selectTable(newName)
                }
            }
        )
    }

    private fun showAddIndexDialog(table: String) {
        val colField = UiKit.input(this, "Columna(s) para el índice (separadas por coma)")
        val uniqueSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Índice único"
            isChecked = false
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(colField)
            addView(uniqueSwitch)
        }
        Modal.show(
            this,
            "Agregar índice a $table",
            content = UiKit.scroll(this, box),
            positiveText = "Crear",
            negativeText = "Cancelar",
            onPositive = {
                val cols = colField.editText?.text?.toString()?.trim().orEmpty()
                if (cols.isEmpty()) {
                    Notify.error(this, "Indica al menos una columna")
                    return@show
                }
                val unique = if (uniqueSwitch.isChecked) "UNIQUE " else ""
                val idxName = "idx_${table}_${cols.replace(",", "_").replace(" ", "")}"
                val sql = "CREATE $unique INDEX `$idxName` ON `$table` ($cols)"
                executeSql(sql, "Índice creado")
            }
        )
    }

    private fun showDescribeTable(table: String) {
        val active = client ?: return
        io.execute {
            try {
                val result = active.query("DESCRIBE `$table`")
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    val msg = buildString {
                        result.rows.forEach { row ->
                            appendLine(row.joinToString(" | "))
                        }
                    }
                    Modal.info(this, "Estructura de $table", msg)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}")
                }
            }
        }
    }

    private fun executeSql(sql: String, successMsg: String, onSuccess: (() -> Unit)? = null) {
        val active = client ?: return
        io.execute {
            try {
                active.execute(sql)
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    Notify.ok(this, successMsg)
                    onSuccess?.invoke()
                    currentTable?.let { selectTable(it) }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (!closing) Notify.error(this, "Error SQL: ${Errors.humanize(e)}")
                }
            }
        }
    }

    // ---- Constructor de consultas visual (basico) ----

    private fun showQueryBuilder() {
        val table = currentTable ?: run {
            Notify.info(this, "Selecciona una tabla primero")
            return
        }
        val colNames = columns.map { it.name }
        val colChecks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val checkBoxes = ArrayList<android.widget.CheckBox>()
        colNames.forEach { name ->
            val cb = android.widget.CheckBox(this).apply {
                text = name
                isChecked = true
            }
            colChecks.addView(cb)
            checkBoxes.add(cb)
        }
        val whereField = UiKit.input(this, "Condición WHERE (opcional)", "1=1")
        val orderByField = UiKit.input(this, "ORDER BY (opcional)")
        val limitField = UiKit.input(this, "LIMIT", "100", numeric = true)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(UiKit.label(this@MySqlActivity, "Columnas:", bold = true))
            addView(colChecks)
            addView(whereField)
            addView(orderByField)
            addView(limitField)
        }

        Modal.show(
            this,
            "Constructor de consulta · $table",
            content = UiKit.scroll(this, box),
            positiveText = "Ejecutar",
            negativeText = "Cerrar",
            onPositive = {
                val cols = colNames.filterIndexed { index, _ ->
                    checkBoxes.getOrNull(index)?.isChecked == true
                }
                if (cols.isEmpty()) {
                    Notify.error(this@MySqlActivity, "Selecciona al menos una columna")
                } else {
                val colStr = cols.joinToString(", ") { "`$it`" }
                val where = whereField.editText?.text?.toString()?.trim().orEmpty()
                val orderBy = orderByField.editText?.text?.toString()?.trim().orEmpty()
                val limit = limitField.editText?.text?.toString()?.trim().orEmpty().ifEmpty { "100" }
                val sql = buildString {
                    append("SELECT $colStr FROM `$table`")
                    if (where.isNotEmpty() && where != "1=1") append(" WHERE $where")
                    if (orderBy.isNotEmpty()) append(" ORDER BY $orderBy")
                    append(" LIMIT $limit")
                }
                io.execute {
                    try {
                        val active = client ?: return@execute
                        val result = active.query(sql)
                        runOnUiThread {
                            if (closing) return@runOnUiThread
                            showQueryResultTable(result, sql)
                        }
                    } catch (e: Throwable) {
                        runOnUiThread {
                            if (!closing) Notify.error(this, "Error SQL: ${Errors.humanize(e)}")
                        }
                    }
                }
                }
            }
        )
    }

    // ---- Reglas de validacion por columna ----

    private fun showValidationRulesDialog() {
        val table = currentTable ?: return
        val colNames = columns.map { it.name }
        val options = colNames + "Cancelar"
        Modal.choose(
            this,
            "Reglas de validación · $table",
            options,
            "Cancelar",
            icons = List(options.size) { R.drawable.ic_columns }
        ) { which ->
            if (which >= colNames.size) return@choose
            val col = colNames[which]
            showColumnValidationDialog(col)
        }
    }

    private fun showColumnValidationDialog(colName: String) {
        val col = columns.find { it.name == colName } ?: return
        val ruleOptions = listOf(
            "Ninguna" to "ninguna",
            "Obligatorio" to "required",
            "Solo letras" to "regex:^[A-Za-z]+$",
            "Número mínimo 0" to "min:0",
            "Número máximo 100" to "max:100",
            "En rango 0-999" to "range:0-999"
        )
        val currentRule = col.validationRule ?: "ninguna"
        val selectedLabel = ruleOptions.firstOrNull { it.second == currentRule }?.first
            ?: ruleOptions.first().first
        val ruleField = UiKit.spinner(
            this, "Regla", ruleOptions.map { it.first }, selectedLabel
        )
        Modal.show(
            this,
            "Validación · $colName",
            content = UiKit.scroll(this, ruleField),
            positiveText = "Guardar",
            negativeText = "Cancelar",
            onPositive = {
                val label = (ruleField.editText as? MaterialAutoCompleteTextView)?.text?.toString()
                    ?: ruleField.editText?.text?.toString().orEmpty()
                val token = ruleOptions.firstOrNull { it.first == label }?.second ?: "ninguna"
                col.validationRule = if (token == "ninguna") null else token
                Notify.ok(this, "Regla guardada para $colName")
            }
        )
    }

    // ---- Resultado de consulta como tabla ----

    private fun showQueryResultTable(result: QueryResult, sql: String) {
        val density = resources.displayMetrics.density
        val indexWidth = (46 * density).toInt()
        val rowHeight = (30 * density).toInt()
        val colNames = result.columns

        val alignments = IntArray(colNames.size) { i ->
            val name = colNames[i].lowercase()
            if (name.contains("int") || name.contains("dec") || name.contains("float") ||
                name.contains("double") || name.contains("numeric")) {
                Gravity.END or Gravity.CENTER_VERTICAL
            } else if (name.contains("date") || name.contains("time")) {
                Gravity.CENTER
            } else {
                Gravity.START or Gravity.CENTER_VERTICAL
            }
        }

        val widths = IntArray(colNames.size) { i ->
            var max = colNames[i].length
            for (r in result.rows.take(50)) {
                val cell = r.getOrElse(i) { "" }
                max = maxOf(max, cell.length.coerceAtMost(30))
            }
            ((max + 3) * 7 * density).toInt().coerceIn((52 * density).toInt(), (250 * density).toInt())
        }

        val total = indexWidth + widths.sum()

        val headerRow = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(total, (32 * density).toInt())
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(ColorUtils.blendARGB(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface),
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceVariant), 0.6f))
        }

        val idxHeader = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(indexWidth, ViewGroup.LayoutParams.MATCH_PARENT)
            text = "#"
            textSize = 10f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        headerRow.addView(idxHeader)

        colNames.forEachIndexed { i, name ->
            val cell = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(widths[i], ViewGroup.LayoutParams.MATCH_PARENT)
                text = name
                textSize = 9f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = alignments[i]
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            headerRow.addView(cell)
        }

        val dataRows = result.rows.map { row ->
            colNames.mapIndexed { i, _ ->
                row.getOrElse(i) { "NULL" }
            }
        }

        val recycler = RecyclerView(this).apply {
            layoutParams = ViewGroup.LayoutParams(total, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val adapter = MySqlGridAdapter(
            columns = colNames,
            alignments = alignments,
            widths = widths,
            indexWidth = indexWidth,
            rowHeight = rowHeight,
            onClick = { _ -> },
            onLongClick = { _ -> }
        )
        adapter.submit(dataRows)
        recycler.adapter = adapter
        recycler.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)

        val gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(total, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(headerRow)
            addView(recycler)
        }

        val hScroll = HorizontalScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (400 * density).toInt())
            isFillViewport = true
            addView(gridContainer)
        }

        val info = TextView(this).apply {
            text = "SQL: $sql\nFilas: ${result.rows.size}"
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, 0, 0, (8 * density).toInt())
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info)
            addView(hScroll)
        }

        Modal.show(
            this,
            "Resultado de consulta",
            content = UiKit.scroll(this, box),
            positiveText = "Cerrar"
        )
    }

    // ---- Ayudas ----

    private fun showLoading(message: String) {
        // Simple loading indicator via status
        status.text = message
    }

    // ---- Progreso de importacion / exportacion ----

    private fun createTaskProgressPanel(initialStep: String): TaskProgressPanel {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val step = TextView(this).apply {
            text = initialStep
            textSize = 15f
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface
                )
            )
        }
        val bar = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(10)
            }
        }
        val detail = TextView(this).apply {
            text = "Esto puede tardar varios minutos…"
            textSize = 12f
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                )
            )
        }
        root.addView(step)
        root.addView(bar)
        root.addView(detail)
        return TaskProgressPanel(root, bar, step, detail)
    }

    private fun showTaskProgressDialog(
        title: String,
        panel: TaskProgressPanel,
        onCancel: (() -> Unit)? = null
    ): Dialog {
        lastProgressPost = 0L
        var dialog: Dialog? = null
        dialog = Modal.show(
            context = this,
            title = title,
            content = panel.root,
            positiveText = null,
            negativeText = if (onCancel != null) "Detener" else null,
            cancelable = false,
            autoDismiss = false,
            onNegative = {
                onCancel?.invoke()
                dialog?.findViewById<MaterialButton>(R.id.modalNegative)?.apply {
                    isEnabled = false
                    text = "Deteniendo…"
                }
            }
        )
        return dialog
    }

    private fun postTaskProgress(
        panel: TaskProgressPanel,
        percent: Int,
        step: String,
        detail: String,
        force: Boolean = false
    ) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastProgressPost < 60L) return
        lastProgressPost = now
        handler.post {
            if (closing) return@post
            if (panel.bar.isIndeterminate) panel.bar.isIndeterminate = false
            panel.bar.setProgressCompat(percent.coerceIn(0, 100), true)
            panel.step.text = step
            panel.detail.text = detail
        }
    }

    private val loadLater = Runnable { applyFilter() }

    private fun applyFilter() {
        val needle = search.text.toString().trim().lowercase()
        rows = if (needle.isEmpty()) {
            allRows
        } else {
            allRows.filter { row ->
                row.values.values.any { (it ?: "").lowercase().contains(needle) }
            }
        }
        selectedPosition = -1
        if (!closing) {
            status.text = if (rows.size == allRows.size) "${rows.size} registros" else "${rows.size} de ${allRows.size} registros"
            buildGrid()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_mysql, menu)
        // Los iconos tambien se ven en el desplegable (no solo en la barra).
        (menu as? androidx.appcompat.view.menu.MenuBuilder)?.setOptionalIconsVisible(true)
        val mode0 = ThemePrefs.get(this)
        menu.findItem(R.id.action_theme_system)?.isChecked = mode0 == 0
        menu.findItem(R.id.action_theme_light)?.isChecked = mode0 == 1
        menu.findItem(R.id.action_theme_dark)?.isChecked = mode0 == 2
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val mode = ThemePrefs.get(this)
        menu.findItem(R.id.action_theme_system)?.isChecked = mode == 0
        menu.findItem(R.id.action_theme_light)?.isChecked = mode == 1
        menu.findItem(R.id.action_theme_dark)?.isChecked = mode == 2
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_mysql_ddl -> { showDdlDialog(); true }
            R.id.action_mysql_query -> { showQueryBuilder(); true }
            R.id.action_mysql_validation -> { showValidationRulesDialog(); true }
            R.id.action_mysql_import -> { showImportMenu(); true }
            R.id.action_mysql_export -> { showExportMenu(); true }
            R.id.action_mysql_drop_tables -> { showDropTablesDialog(); true }
            R.id.action_mysql_refresh -> { refreshTable(); true }
            R.id.action_mysql_reset_widths -> { columnWidthOverrides.clear(); buildGrid(); true }
            R.id.action_mysql_about -> { AboutDialog.show(this); true }
            R.id.action_mysql_reconnect -> { reconnect(); true }
            R.id.action_mysql_disconnect -> { confirmDisconnect(); true }
            R.id.action_theme_system -> { ThemePrefs.set(this, 0); pendingToast = "Tema: seguir al sistema"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_light -> { ThemePrefs.set(this, 1); pendingToast = "Tema: claro"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_dark -> { ThemePrefs.set(this, 2); pendingToast = "Tema: oscuro"; ThemePrefs.apply(this); item.isChecked = true; true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun confirmDisconnect() {
        if (closing) return
        if (client == null) {
            finish()
            return
        }
        Modal.confirm(
            this,
            "Cerrar conexión",
            "Se cerrará la sesión con $host:$port y volverás a la pantalla anterior.",
            confirmText = "Cerrar conexión",
            destructive = true
        ) {
            disconnect()
        }
    }

    /** Cierra el cliente y termina la actividad para volver a la pantalla previa. */
    private fun disconnect() {
        if (closing) return
        closing = true
        runCatching { client?.close() }
        client = null
        io.shutdownNow()
        finish()
    }

    override fun onDestroy() {
        closing = true
        dismissConnectProgress()
        client?.close()
        client = null
        io.shutdown()
        super.onDestroy()
    }

    companion object {
        var pendingToast: String? = null
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_DATABASE = "database"
        const val EXTRA_USER = "user"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_SSL = "ssl"

        fun intent(
            activity: AppCompatActivity,
            host: String,
            port: Int,
            database: String,
            user: String,
            password: String,
            useSsl: Boolean = false
        ): Intent = Intent(activity, MySqlActivity::class.java).apply {
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_PORT, port)
            putExtra(EXTRA_DATABASE, database)
            putExtra(EXTRA_USER, user)
            putExtra(EXTRA_PASSWORD, password)
            putExtra(EXTRA_SSL, useSsl)
        }
    }
}
