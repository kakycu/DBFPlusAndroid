package com.dbfplus.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintManager
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.io.DataExport
import com.dbfplus.android.io.DataFormat
import com.dbfplus.android.io.DataTable
import com.dbfplus.android.io.SafFiles
import com.dbfplus.android.io.SqlitePrintAdapter
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.util.concurrent.Executors

/**
 * Visor/editor de bases SQLite (.db, .sqlite, .sqlite3).
 *
 * - Lista tablas y vistas.
 * - Muestra hasta 2000 filas en una grilla con busqueda.
 * - Edita, inserta y borra filas usando rowid.
 * - Consola SQL integrada.
 * - Guarda los cambios en el archivo original (SAF) o en una copia.
 * - Puede exportar la tabla actual a un DBF para abrirla con el editor DBF.
 */
class SqliteActivity : AppCompatActivity() {

    companion object {
        var pendingToast: String? = null
        const val EXTRA_PATH = "path"
        const val EXTRA_SAVE_URI = "uri"
        const val EXTRA_NAME = "name"
        private const val ROW_LIMIT = 2000
    }

    private data class Column(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val primaryKey: Boolean
    ) {
        val isBlob: Boolean get() = type.contains("BLOB", true)
        val isNumeric: Boolean get() = Regex("(?i)(INT|REAL|FLOA|DOUB|NUM|DEC|BOOL)")
            .containsMatchIn(type)
        /** INTEGER PRIMARY KEY: alias de rowid, lo genera SQLite. */
        val isAutoIncrement: Boolean
            get() = primaryKey && type.uppercase().contains("INT")
    }

    private data class TableEntry(val name: String, val type: String)

    private data class QueryResult(
        val columns: List<Column>,
        val display: List<String>,
        val rows: List<List<String>>,
        val rowIds: LongArray,
        val rowidAvailable: Boolean
    )

    private lateinit var db: SQLiteDatabase
    private lateinit var dbFile: File
    private lateinit var toolbar: Toolbar
    private lateinit var tableInput: MaterialAutoCompleteTextView
    private lateinit var search: EditText
    private lateinit var status: TextView
    private lateinit var headerRow: LinearLayout
    private lateinit var gridContainer: LinearLayout
    private lateinit var recycler: RecyclerView
    private lateinit var hscroll: HorizontalScrollView
    private lateinit var adapter: SqliteGridAdapter

    private var saveUri: Uri? = null
    private var displayName: String = ""
    private var dirty = false
    private var readOnly = false

    private var tables: List<TableEntry> = emptyList()
    private var currentTable: String = ""
    private var currentIsView = false
    private var sortColumn = -1
    private var sortAscending = true
    private var filterWhere = ""
    private val columnWidthOverrides = HashMap<String, Int>()
    private val hiddenColumns = HashSet<String>()
    private var rowHeightDp = 30
    private var columns: List<Column> = emptyList()
    private var displayColumns: List<String> = emptyList()
    private var rows: List<List<String>> = emptyList()
    private var rowIds: LongArray = LongArray(0)
    private var rowidAvailable = false
    private var widths = IntArray(0)
    private var loadToken = 0
    private var closing = false

    // Estado que se conserva al girar la pantalla.
    private var pendingTable: String? = null
    private var pendingSearch: String? = null
    private var pendingScroll = -1
    private var pendingSelected = -1

    // Copia del ultimo estado guardado, para poder descartar cambios.
    private var backupFile: File? = null
    private var dirtyMarker: File? = null

    // Exportacion generica de la tabla actual.
    private var pendingDataExport: DataFormat? = null
    private var pendingDataTable: DataTable? = null

    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private val saveAsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) {
                val target = SafFiles.ensureExtension(
                    contentResolver,
                    uri,
                    dbFile.extension.ifBlank { "db3" }
                )
                io.execute {
                    try {
                        checkpoint()
                        contentResolver.openOutputStream(target)?.use { out ->
                            dbFile.inputStream().use { it.copyTo(out) }
                        } ?: throw IllegalStateException("sin permiso de escritura")
                        updateBackup()
                        runOnUiThread {
                            if (closing || isFinishing || isDestroyed) return@runOnUiThread
                            saveUri = target
                            clearDirtyMarker()
                            dirty = false
                            Notify.ok(this, "Base guardada como copia")
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (!closing && !isFinishing && !isDestroyed) {
                                Notify.error(this, "Error al guardar: ${Errors.humanize(e)}")
                            }
                        }
                    }
                }
            }
        }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val format = pendingDataExport
            val data = pendingDataTable
            pendingDataExport = null
            pendingDataTable = null
            if (uri != null && format != null && data != null) {
                val target = SafFiles.ensureExtension(contentResolver, uri, format.extension)
                io.execute {
                    try {
                        contentResolver.openOutputStream(target)?.use { out ->
                            DataExport.write(data, out, format, true)
                        } ?: throw IllegalStateException("sin permiso de escritura")
                        runOnUiThread {
                            if (closing || isFinishing || isDestroyed) return@runOnUiThread
                            Notify.ok(this, "Tabla exportada")
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (closing || isFinishing || isDestroyed) return@runOnUiThread
                            Notify.error(this, "No se pudo exportar: ${Errors.humanize(e)}")
                        }
                    }
                }
            }
        }

    // ------------------------------------------------------------------ ciclo

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_sqlite)
        pendingToast?.let { msg -> Notify.info(this, msg); pendingToast = null }

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.overflowIcon?.setTint(android.graphics.Color.WHITE)
        toolbar.setNavigationOnClickListener { confirmExit() }

        tableInput = findViewById(R.id.tableInput)
        search = findViewById(R.id.search)
        status = findViewById(R.id.status)
        headerRow = findViewById(R.id.headerRow)
        gridContainer = findViewById(R.id.gridContainer)
        recycler = findViewById(R.id.recycler)
        hscroll = findViewById(R.id.hscroll)

        savedInstanceState?.let { state ->
            pendingTable = state.getString("table")
            pendingSearch = state.getString("search")
            pendingScroll = state.getInt("scroll", -1)
            pendingSelected = state.getInt("selected", -1)
        }

        val path = intent.getStringExtra(EXTRA_PATH)
        displayName = intent.getStringExtra(EXTRA_NAME) ?: File(path ?: "").name
        intent.getStringExtra(EXTRA_SAVE_URI)?.let { saveUri = Uri.parse(it) }

        if (path == null) {
            showFatalOpen("Falta la ruta del archivo.")
            return
        }
        dbFile = File(path)
        backupFile = File(dbFile.parentFile, dbFile.name + ".orig")
        dirtyMarker = File(dbFile.parentFile, dbFile.name + ".dirty")

        // Si quedaron cambios sin guardar de una sesion anterior, volvemos
        // al ultimo estado guardado antes de abrir la base. Al girar la
        // pantalla no se restaura: los cambios siguen en la copia de trabajo.
        if (savedInstanceState == null && dirtyMarker?.exists() == true && backupFile?.exists() == true) {
            try {
                removeSidecars()
                backupFile!!.copyTo(dbFile, overwrite = true)
            } catch (_: Exception) { }
            try { dirtyMarker?.delete() } catch (_: Exception) { }
        }

        try {
            db = openDatabase(dbFile)
        } catch (e: Exception) {
            showFatalOpen(
                "El archivo no es una base SQLite válida o está dañada.\n\n" +
                    "Detalle: ${Errors.humanize(e)}"
            )
            return
        }
        readOnly = db.isReadOnly
        rowHeightDp = getSharedPreferences("dbfplus", MODE_PRIVATE)
            .getInt("sqlite_row_height", 30)
        try {
            // Deja la base en un solo archivo para poder copiarla al guardar.
            db.disableWriteAheadLogging()
        } catch (_: Exception) { }

        if (backupFile?.exists() != true) {
            try { dbFile.copyTo(backupFile!!, overwrite = true) } catch (_: Exception) { }
        }
        // Al girar la pantalla los cambios siguen sin guardar: se mantiene el
        // aviso al salir y no se descarta nada.
        if (savedInstanceState != null) {
            dirty = dirtyMarker?.exists() == true
        }

        toolbar.title = displayName
        toolbar.subtitle = if (readOnly) "solo lectura" else "SQLite"

        recycler.layoutManager = LinearLayoutManager(this)

        findViewById<MaterialButton>(R.id.btnSql).setOnClickListener { showSqlDialog() }
        findViewById<android.widget.Button>(R.id.btnNew).setOnClickListener { editRow(null, insert = true) }
        findViewById<android.widget.Button>(R.id.btnEdit).setOnClickListener {
            val pos = if (::adapter.isInitialized) adapter.selectedPosition() else -1
            if (pos < 0) Notify.info(this, "Toca una fila para seleccionarla")
            else editRow(pos, insert = false)
        }
        findViewById<android.widget.Button>(R.id.btnDelete).setOnClickListener {
            val pos = if (::adapter.isInitialized) adapter.selectedPosition() else -1
            if (pos < 0) Notify.info(this, "Toca una fila para seleccionarla")
            else deleteRow(pos)
        }
        findViewById<android.widget.Button>(R.id.btnSave).setOnClickListener { save() }

        tableInput.setOnItemClickListener { _, _, position, _ ->
            tables.getOrNull(position)?.let { entry ->
                if (entry.name != currentTable) selectTable(entry.name)
            }
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(loadLater)
                handler.postDelayed(loadLater, 350)
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmExit()
            }
        })

        refreshTables()
    }

    private val loadLater = Runnable { loadRows() }

    private fun openDatabase(file: File): SQLiteDatabase {
        return try {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (e: Exception) {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_sqlite, menu)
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
            R.id.action_sqlite_open_other -> { if (dirty) confirmExit() else finish(); true }
            R.id.action_sqlite_save -> { save(); true }
            R.id.action_sqlite_save_as -> { saveAs(); true }
            R.id.action_sqlite_export -> { exportCurrentTable(); true }
            R.id.action_sqlite_export_dbf -> { exportTableToDbf(); true }
            R.id.action_sqlite_exit -> { confirmExit(); true }
            R.id.action_sqlite_first -> { moveTo(0); true }
            R.id.action_sqlite_prev -> { moveBy(-1); true }
            R.id.action_sqlite_next -> { moveBy(1); true }
            R.id.action_sqlite_last -> { moveTo(rows.lastIndex); true }
            R.id.action_sqlite_insert -> { editRow(null, insert = true); true }
            R.id.action_sqlite_edit -> { editSelected(); true }
            R.id.action_sqlite_delete -> { deleteSelected(); true }
            R.id.action_sqlite_copy_row -> { copySelectedRow(); true }
            R.id.action_sqlite_print -> { printCurrentTable(); true }
            R.id.action_sqlite_form -> { showFormView(); true }
            R.id.action_sqlite_structure -> { showStructure(); true }
            R.id.action_sqlite_search -> { focusSearch(); true }
            R.id.action_sqlite_word_search -> { wordSearch(); true }
            R.id.action_sqlite_filter -> { filterTable(); true }
            R.id.action_sqlite_filter_clear -> { clearFilter(); true }
            R.id.action_sqlite_search_clear -> { search.setText(""); true }
            R.id.action_sqlite_columns -> { showColumnPicker(); true }
            R.id.action_sqlite_goto_column -> { gotoColumn(); true }
            R.id.action_sqlite_reset_widths -> { columnWidthOverrides.clear(); buildGrid(); true }
            R.id.action_sqlite_enlarge -> { changeRowHeight(4); true }
            R.id.action_sqlite_reduce -> { changeRowHeight(-4); true }
            R.id.action_sqlite_record_count -> { countRecords(); true }
            R.id.action_sqlite_visible_count -> {
                Notify.info(this, "Registros visibles: ${rows.size} (límite $ROW_LIMIT)")
                true
            }
            R.id.action_sqlite_table_size -> { showTableSize(); true }
            R.id.action_sqlite_add_column -> { addColumn(); true }
            R.id.action_sqlite_rename_column -> { renameColumn(); true }
            R.id.action_sqlite_drop_column -> { dropColumn(); true }
            R.id.action_sqlite_table_info -> { showTableInfo(); true }
            R.id.action_sqlite_zap -> { zapTable(); true }
            R.id.action_sqlite_vacuum -> { vacuum(); true }
            R.id.action_sqlite_reindex -> { reindex(); true }
            R.id.action_sqlite_index_create -> { createIndex(); true }
            R.id.action_sqlite_indexes -> { showIndexes(); true }
            R.id.action_sqlite_index_drop -> { dropIndex(); true }
            R.id.action_sqlite_refresh -> { reloadTable(); true }
            R.id.action_sqlite_info -> { showInfo(); true }
            R.id.action_sqlite_about -> { showAbout(); true }
            R.id.action_theme_system -> { ThemePrefs.set(this, 0); pendingToast = "Tema: seguir al sistema"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_light -> { ThemePrefs.set(this, 1); pendingToast = "Tema: claro"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_dark -> { ThemePrefs.set(this, 2); pendingToast = "Tema: oscuro"; ThemePrefs.apply(this); item.isChecked = true; true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::search.isInitialized) return
        outState.putString("table", currentTable)
        outState.putString("search", search.text.toString())
        val lm = recycler.layoutManager as? LinearLayoutManager
        outState.putInt("scroll", lm?.findFirstVisibleItemPosition() ?: 0)
        outState.putInt("selected", if (::adapter.isInitialized) adapter.selectedPosition() else -1)
    }

    override fun onDestroy() {
        super.onDestroy()
        closing = true
        handler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        try { if (::db.isInitialized) db.close() } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ tablas

    private fun refreshTables() {
        io.execute {
            try {
                val list = ArrayList<TableEntry>()
                db.rawQuery(
                    "SELECT name, type FROM sqlite_master " +
                        "WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' " +
                        "AND name NOT IN ('android_metadata','room_master_table') " +
                        "ORDER BY name COLLATE NOCASE",
                    null
                ).use { c ->
                    while (c.moveToNext()) list.add(TableEntry(c.getString(0), c.getString(1) ?: "table"))
                }
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    tables = list
                    val names = list.map {
                        if (it.type == "view") "${it.name}  (vista)" else it.name
                    }
                    tableInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, names))
                    val wanted = pendingTable
                    val exists = list.any { it.name == currentTable }
                    val next = when {
                        wanted != null && list.any { it.name == wanted } -> wanted
                        exists -> currentTable
                        list.isNotEmpty() -> list.first().name
                        else -> ""
                    }
                    if (next.isNotEmpty()) {
                        tableInput.setText(names[list.indexOfFirst { it.name == next }], false)
                        if (next != currentTable) selectTable(next) else loadRows()
                        val restoreSearch = pendingSearch
                        pendingTable = null
                        pendingSearch = null
                        if (!restoreSearch.isNullOrEmpty() && restoreSearch != search.text.toString()) {
                            search.setText(restoreSearch)
                        }
                    } else {
                        pendingTable = null
                        pendingSearch = null
                        columns = emptyList()
                        displayColumns = emptyList()
                        rows = emptyList()
                        headerRow.removeAllViews()
                        if (::adapter.isInitialized) adapter.submit(emptyList(), LongArray(0))
                        status.text = "sin tablas"
                        Notify.info(this, "La base no tiene tablas de usuario")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { Notify.error(this, "Error al listar tablas: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun selectTable(name: String) {
        currentTable = name
        currentIsView = tables.firstOrNull { it.name == name }?.type == "view"
        sortColumn = -1
        sortAscending = true
        search.setText("")
        toolbar.subtitle = name + if (currentIsView) " · vista" else ""
        loadRows()
    }

    private fun loadRows() {
        if (currentTable.isEmpty()) return
        val token = ++loadToken
        val table = currentTable
        val needle = search.text.toString().trim()
        io.execute {
            try {
                val result = query(table, needle)
                runOnUiThread {
                    if (closing || token != loadToken) return@runOnUiThread
                    columns = result.columns
                    displayColumns = result.display
                    rows = result.rows
                    rowIds = result.rowIds
                    rowidAvailable = result.rowidAvailable
                    buildGrid()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (closing || token != loadToken) return@runOnUiThread
                    Notify.error(this, "Error al leer '$table': ${Errors.humanize(e)}")
                }
            }
        }
    }

    private fun query(table: String, needle: String): QueryResult {
        val cols = readColumns(table)
        val isView = tables.firstOrNull { it.name == table }?.type == "view" || currentIsView
        val textCols = cols.filter { !it.isBlob }
        val searchWhere = if (needle.isNotEmpty() && textCols.isNotEmpty()) {
            textCols.joinToString(" OR ") {
                "IFNULL(CAST(${quote(it.name)} AS TEXT),'') LIKE ? ESCAPE '\\'"
            }
        } else null
        val filter = filterWhere.trim()
        val where = when {
            searchWhere != null && filter.isNotEmpty() -> "($searchWhere) AND ($filter)"
            searchWhere != null -> searchWhere
            filter.isNotEmpty() -> "($filter)"
            else -> null
        }
        val args = if (searchWhere != null) {
            val escaped = needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            Array(textCols.size) { "%$escaped%" }
        } else null

        val orderBy = cols.getOrNull(sortColumn)?.name?.let { name ->
            " ORDER BY ${quote(name)} " + if (sortAscending) "ASC" else "DESC"
        } ?: ""

        if (!isView) {
            val sql = "SELECT rowid AS __dbf_rowid, * FROM ${quote(table)}" +
                (where?.let { " WHERE $it" } ?: "") + orderBy + " LIMIT $ROW_LIMIT"
            try {
                db.rawQuery(sql, args).use { c ->
                    return readCursor(c, cols, true)
                }
            } catch (_: Exception) {
                // Tablas WITHOUT ROWID: se muestran sin poder editar por rowid.
            }
        }

        val sql = "SELECT * FROM ${quote(table)}" +
            (where?.let { " WHERE $it" } ?: "") + orderBy + " LIMIT $ROW_LIMIT"
        db.rawQuery(sql, args).use { c ->
            return readCursor(c, cols, false)
        }
    }

    private fun readColumns(table: String): List<Column> {
        val out = ArrayList<Column>()
        db.rawQuery("PRAGMA table_info(${quote(table)})", null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Column(
                        name = c.getString(1) ?: "",
                        type = c.getString(2) ?: "",
                        notNull = c.getInt(3) != 0,
                        primaryKey = c.getInt(5) != 0
                    )
                )
            }
        }
        return out
    }

    private fun readCursor(c: android.database.Cursor, cols: List<Column>, withRowid: Boolean): QueryResult {
        val names = c.columnNames.toList()
        val offset = if (withRowid) 1 else 0
        val display = names.drop(offset)
        val data = ArrayList<List<String>>()
        val ids = ArrayList<Long>()
        while (c.moveToNext()) {
            if (withRowid) ids.add(c.getLong(0))
            val row = ArrayList<String>(display.size)
            for (i in 0 until display.size) {
                val index = i + offset
                row.add(
                    if (c.getType(index) == android.database.Cursor.FIELD_TYPE_BLOB) {
                        "(BLOB ${c.getBlob(index)?.size ?: 0} bytes)"
                    } else {
                        c.getString(index) ?: ""
                    }
                )
            }
            data.add(row)
        }
        return QueryResult(
            columns = cols,
            display = display,
            rows = data,
            rowIds = ids.toLongArray(),
            rowidAvailable = withRowid
        )
    }

    // ------------------------------------------------------------------ grilla

    private fun buildGrid() {
        val density = resources.displayMetrics.density
        val indexWidth = (46 * density).toInt()
        val rowHeight = (rowHeightDp * density).toInt()

        // Las columnas ocultas se filtran de la cabecera y de las filas, sin
        // tocar el orden de la consulta original.
        val visibleIndexes = displayColumns.indices.filter {
            !hiddenColumns.contains(displayColumns[it])
        }
        val visibleNames = visibleIndexes.map { displayColumns[it] }
        val visibleRows = rows.map { row -> visibleIndexes.map { row.getOrElse(it) { "" } } }

        widths = IntArray(visibleNames.size) { i ->
            var max = visibleNames[i].length
            for (r in 0 until minOf(visibleRows.size, 200)) {
                max = maxOf(max, visibleRows[r].getOrElse(i) { "" }.length)
            }
            ((max + 3) * 6.2f * density).toInt().coerceIn((52 * density).toInt(), (250 * density).toInt())
        }
        visibleNames.forEachIndexed { i, name ->
            columnWidthOverrides[name]?.let { widths[i] = it }
        }

        val total = indexWidth + widths.sum()
        gridContainer.layoutParams = gridContainer.layoutParams.apply { width = total }
        recycler.layoutParams = recycler.layoutParams.apply { width = total }

        headerRow.removeAllViews()
        headerRow.layoutParams = headerRow.layoutParams.apply { width = total }
        val surface = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurfaceVariant)
        val primary = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorPrimary)
        headerRow.setBackgroundColor(ColorUtils.blendARGB(surface, variant, 0.6f))
        headerRow.addView(headerCell("rowid", indexWidth, Gravity.CENTER))

        val columnTypes = List(visibleNames.size) { i ->
            columns.firstOrNull { it.name.equals(visibleNames[i], true) }?.type ?: ""
        }
        val alignments = IntArray(visibleNames.size) { i ->
            UiKit.gravityForSqliteType(columnTypes[i])
        }

        visibleNames.forEachIndexed { i, name ->
            val type = columnTypes[i]
            val original = visibleIndexes[i]
            val arrow = when {
                sortColumn != original -> ""
                sortAscending -> "▲ "
                else -> "▼ "
            }
            val cell = headerCell(
                "$arrow" + (if (type.isBlank()) name else "$name  $type"),
                widths[i],
                alignments[i]
            )
            if (sortColumn == original) {
                cell.setTextColor(primary)
                cell.setBackgroundColor(ColorUtils.blendARGB(surface, primary, 0.18f))
            }
            cell.contentDescription = "Ordenar por $name"
            cell.setOnClickListener { toggleSort(original) }
            cell.setOnLongClickListener {
                showColumnWidthMenu(name, widths[i])
                true
            }
            headerRow.addView(cell)
        }

        adapter = SqliteGridAdapter(
            columns = visibleNames,
            alignments = alignments,
            widths = widths,
            indexWidth = indexWidth,
            rowHeight = rowHeight,
            onClick = { position -> editRow(position, insert = false) },
            onLongClick = { position -> showRowMenu(position) }
        )
        recycler.adapter = adapter
        adapter.submit(visibleRows, rowIds)

        if (pendingScroll >= 0) {
            recycler.scrollToPosition(pendingScroll.coerceIn(0, maxOf(visibleRows.size - 1, 0)))
            if (pendingSelected in visibleRows.indices) adapter.setSelected(pendingSelected)
            pendingScroll = -1
            pendingSelected = -1
        }

        val flags = buildString {
            if (readOnly) append(" · solo lectura")
            if (!rowidAvailable) append(" · sin rowid")
            if (filterWhere.isNotBlank()) append(" · filtro")
        }
        status.text = "${rows.size} filas · ${visibleNames.size} col$flags"
    }

    /** Muestra opciones para abrir o cerrar el ancho de una columna. */
    private fun showColumnWidthMenu(name: String, current: Int) {
        val density = resources.displayMetrics.density
        val options = listOf("Abrir más (ampliar)", "Cerrar más (reducir)", "Tamaño automático")
        Modal.choose(this, "Ancho de $name", options, "Cancelar") { which ->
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

    /** Toca una vez para ascendente y otra vez para descendente. */
    private fun toggleSort(column: Int) {
        if (column !in displayColumns.indices) return
        if (sortColumn == column) {
            sortAscending = !sortAscending
        } else {
            sortColumn = column
            sortAscending = true
        }
        loadRows()
        recycler.scrollToPosition(0)
    }

    private fun headerCell(text: String, width: Int, gravity: Int): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT)
            this.text = text
            textSize = 10f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            this.gravity = gravity
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding((5 * density).toInt(), 0, (5 * density).toInt(), 0)
        }
    }

    // ---------------------------------------------------------------- edicion

    private fun editRow(position: Int?, insert: Boolean) {
        if (readOnly) {
            Notify.error(this, "La base está en solo lectura")
            return
        }
        if (!insert && !rowidAvailable) {
            Notify.error(this, "Esta tabla o vista no se puede editar (no tiene rowid)")
            return
        }
        if (!insert && position == null) return
        if (columns.isEmpty()) {
            Notify.info(this, "La tabla no tiene columnas")
            return
        }

        val row = if (position != null) rows.getOrNull(position) else null
        val editable = columns.filter { !it.isBlob && !it.isAutoIncrement }
        if (editable.isEmpty()) {
            Notify.info(this, "Solo hay columnas BLOB o automáticas; edita esta tabla desde la consola SQL")
            return
        }

        fun valueOf(col: Column): String {
            if (row == null) return ""
            val i = displayColumns.indexOfFirst { it.equals(col.name, true) }
            return if (i >= 0) row.getOrElse(i) { "" } else ""
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val twoColumns = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (!twoColumns) {
            val hint = if (insert) {
                "Los campos vacíos se guardan como NULL. El id se genera solo."
            } else {
                "Los campos vacíos se guardan como NULL. Las columnas BLOB no se modifican."
            }
            box.addView(UiKit.secondary(this, hint))
        }
        val inputs = ArrayList<Triple<Column, TextInputLayout, android.widget.EditText>>()
        var formRow: LinearLayout? = null
        editable.forEachIndexed { index, col ->
            val type = col.type.ifBlank { "TEXT" }
            val multiline = !twoColumns && (type.contains("TEXT", true) ||
                type.contains("CLOB", true) || valueOf(col).length > 60)
            val layout = UiKit.input(this, "${col.name}  ($type)", valueOf(col), multiline = multiline)
            if (twoColumns) {
                layout.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    bottomMargin = UiKit.dp(this@SqliteActivity, 6)
                    if (index % 2 == 1) marginStart = UiKit.dp(this@SqliteActivity, 8)
                }
                if (index % 2 == 0) {
                    formRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    box.addView(formRow)
                }
                formRow?.addView(layout)
            } else {
                box.addView(layout)
            }
            layout.editText?.let { inputs.add(Triple(col, layout, it)) }
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = if (insert) "Nuevo registro · $currentTable" else "Editar · $currentTable",
            message = if (insert) null else "rowid ${rowIds.getOrNull(position ?: -1) ?: -1}",
            content = UiKit.scroll(this, box),
            positiveText = if (insert) "Insertar" else "Guardar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                var invalid = false
                inputs.forEach { (col, layout, edit) ->
                    val error = sqliteValidationError(col, edit.text?.toString() ?: "")
                    layout.isErrorEnabled = error != null
                    layout.error = error
                    if (error != null) invalid = true
                }
                if (invalid) {
                    Notify.error(this, "Revisa los campos marcados")
                    return@show
                }
                val values = android.content.ContentValues()
                inputs.forEach { (col, _, edit) ->
                    val text = edit.text?.toString() ?: ""
                    if (text.isEmpty()) values.putNull(col.name) else values.put(col.name, text)
                }
                val id = rowIds.getOrNull(position ?: -1) ?: -1L
                val tableName = currentTable
                dialog.dismiss()
                // Las escrituras van al hilo de E/S: nunca bloquean la grilla.
                io.execute {
                    try {
                        if (insert) {
                            if (values.size() == 0) {
                                db.execSQL("INSERT INTO ${quote(tableName)} DEFAULT VALUES")
                            } else {
                                db.insertOrThrow(quote(tableName), null, values)
                            }
                        } else {
                            db.update(quote(tableName), values, "rowid = ?", arrayOf(id.toString()))
                        }
                        runOnUiThread {
                            if (closing || isFinishing || isDestroyed) return@runOnUiThread
                            markDirty()
                            loadRows()
                            Notify.ok(this, if (insert) "Registro insertado" else "Registro actualizado")
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (!closing && !isFinishing && !isDestroyed) {
                                Notify.error(this, "Error al guardar: ${Errors.humanize(e)}")
                            }
                        }
                    }
                }
            }
        )
    }

    private fun deleteRow(position: Int) {
        if (readOnly) {
            Notify.error(this, "La base está en solo lectura")
            return
        }
        if (!rowidAvailable) {
            Notify.error(this, "Esta tabla o vista no se puede borrar (no tiene rowid)")
            return
        }
        val id = rowIds.getOrNull(position) ?: return
        val tableName = currentTable
        Modal.confirm(
            this,
            "Borrar registro",
            "Se borrará la fila con rowid $id de '$tableName'. No se puede deshacer.",
            "Borrar",
            destructive = true
        ) {
            io.execute {
                try {
                    val n = db.delete(quote(tableName), "rowid = ?", arrayOf(id.toString()))
                    runOnUiThread {
                        if (closing || isFinishing || isDestroyed) return@runOnUiThread
                        if (n > 0) {
                            markDirty()
                            loadRows()
                            Notify.ok(this, "Registro borrado")
                        } else {
                            Notify.error(this, "No se borró ninguna fila")
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!closing && !isFinishing && !isDestroyed) {
                            Notify.error(this, "Error al borrar: ${Errors.humanize(e)}")
                        }
                    }
                }
            }
        }
    }

    private fun showRowMenu(position: Int) {
        val options = listOf(
            "Editar registro", "Vista de formulario", "Borrar registro", "Copiar fila", "Copiar valor de columna"
        )
        Modal.choose(this, "Fila ${position + 1}", options, "Cancelar") { which ->
            when (which) {
                0 -> editRow(position, insert = false)
                1 -> if (::adapter.isInitialized) {
                    adapter.setSelected(position)
                    showFormView()
                }
                2 -> deleteRow(position)
                3 -> {
                    val text = rows.getOrNull(position)?.joinToString("\t") ?: return@choose
                    copyToClipboard("Fila", text)
                }
                4 -> {
                    if (displayColumns.isEmpty()) return@choose
                    Modal.choose(this, "Copiar columna", displayColumns, "Cancelar") { col ->
                        val text = rows.getOrNull(position)?.getOrNull(col) ?: ""
                        copyToClipboard(displayColumns[col], text)
                    }
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Notify.ok(this, "Copiado al portapapeles")
    }

    // ------------------------------------------------------ vista de formulario

    /** Muestra un registro por pantalla y lo guarda por rowid. */
    private fun showFormView() {
        if (currentTable.isEmpty() || columns.isEmpty()) {
            Notify.info(this, "No hay una tabla abierta")
            return
        }
        if (rows.isEmpty()) {
            Notify.info(this, "La tabla no tiene filas")
            return
        }
        val writable = !readOnly && rowidAvailable && !currentIsView
        val editable = columns.filter { !it.isBlob }
            .filter { col -> displayColumns.any { it.equals(col.name, true) } }
        if (editable.isEmpty()) {
            Notify.info(this, "La tabla no tiene columnas de texto para el formulario")
            return
        }
        var current = if (::adapter.isInitialized) adapter.selectedPosition() else -1
        if (current !in rows.indices) current = 0

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val counter = TextView(this).apply {
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(this).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        val fieldsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val editors = ArrayList<Triple<String, TextInputLayout, TextInputEditText>>()
        val navCounter = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), 0)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        val btnFirst = formNavButton(R.drawable.ic_first_page, "Primer registro")
        val btnPrev = formNavButton(R.drawable.ic_chevron_left, "Registro anterior")
        val btnNext = formNavButton(R.drawable.ic_chevron_right, "Registro siguiente")
        val btnLast = formNavButton(R.drawable.ic_last_page, "Último registro")

        // Cabecera compacta: titulo y navegacion en la misma fila, para que en
        // horizontal quede sitio para los campos.
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(counter)
            addView(subtitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(1) })
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnFirst)
            addView(btnPrev)
            addView(navCounter)
            addView(btnNext)
            addView(btnLast)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar)
            addView(fieldsBox)
        }

        fun render() {
            val row = rows.getOrNull(current) ?: return
            fieldsBox.removeAllViews()
            editors.clear()
            val twoColumns = resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
            var rowLayout: LinearLayout? = null
            editable.forEachIndexed { i, col ->
                val index = displayColumns.indexOfFirst { it.equals(col.name, true) }
                val typeLabel = if (col.type.isBlank()) "" else "  (${col.type})"
                val autoLabel = if (col.isAutoIncrement) "  · automático" else ""
                val layout = TextInputLayout(this).apply {
                    boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                    hint = "${col.name}$typeLabel$autoLabel"
                }
                val input = TextInputEditText(layout.context).apply {
                    setText(row.getOrElse(index) { "" })
                    textSize = 15f
                    isEnabled = writable && !col.isAutoIncrement
                }
                layout.addView(input)
                if (writable) UiKit.highlightFocusedField(layout)
                if (twoColumns) {
                    layout.layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        bottomMargin = dp(6)
                        if (i % 2 == 1) marginStart = dp(8)
                    }
                    if (i % 2 == 0) {
                        rowLayout = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        fieldsBox.addView(rowLayout)
                    }
                    rowLayout?.addView(layout)
                } else {
                    layout.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    fieldsBox.addView(layout)
                }
                editors.add(Triple(col.name, layout, input))
            }
            counter.text = "Registro ${current + 1} de ${rows.size}"
            subtitle.text = buildString {
                append(currentTable)
                if (currentIsView) append(" · vista")
                if (!writable) append(" · solo lectura")
            }
            navCounter.text = "${current + 1} / ${rows.size}"
            btnFirst.isEnabled = current > 0
            btnPrev.isEnabled = current > 0
            btnNext.isEnabled = current < rows.lastIndex
            btnLast.isEnabled = current < rows.lastIndex
            listOf(btnFirst, btnPrev, btnNext, btnLast).forEach {
                it.alpha = if (it.isEnabled) 1f else 0.35f
            }
        }

        fun hasChanges(): Boolean {
            val row = rows.getOrNull(current) ?: return false
            return editors.any { (name, _, input) ->
                val index = displayColumns.indexOfFirst { it.equals(name, true) }
                input.text?.toString().orEmpty() != row.getOrElse(index) { "" }
            }
        }

        fun moveTo(target: Int) {
            if (target !in rows.indices || target == current) return
            if (hasChanges()) {
                Modal.confirm(
                    this,
                    "Cambios sin guardar",
                    "Si cambias de registro se perderán los cambios de este formulario.",
                    confirmText = "Descartar",
                    destructive = true
                ) {
                    current = target
                    render()
                }
            } else {
                current = target
                render()
            }
        }

        btnFirst.setOnClickListener { moveTo(0) }
        btnPrev.setOnClickListener { moveTo(current - 1) }
        btnNext.setOnClickListener { moveTo(current + 1) }
        btnLast.setOnClickListener { moveTo(rows.lastIndex) }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Vista de formulario",
            content = UiKit.scroll(this, root),
            positiveText = if (writable) "Guardar" else null,
            neutralText = "Deshacer",
            negativeText = "Cerrar",
            autoDismiss = false,
            onPositive = {
                var invalid = false
                editors.forEach { (name, layout, input) ->
                    val col = columns.firstOrNull { it.name.equals(name, true) }
                    val error = if (col != null && !col.isAutoIncrement) {
                        sqliteValidationError(col, input.text?.toString() ?: "")
                    } else null
                    layout.isErrorEnabled = error != null
                    layout.error = error
                    if (error != null) invalid = true
                }
                val id = rowIds.getOrNull(current)
                if (invalid) {
                    Notify.error(this, "Revisa los campos marcados")
                } else if (!writable || id == null) {
                    Notify.error(this, "Esta tabla no se puede editar desde el formulario")
                } else {
                    val values = android.content.ContentValues()
                    editors.forEach { (name, _, input) ->
                        val col = columns.firstOrNull { it.name.equals(name, true) }
                        if (col == null || !col.isAutoIncrement) {
                            values.put(name, input.text?.toString() ?: "")
                        }
                    }
                    io.execute {
                        try {
                            db.update(quote(currentTable), values, "rowid = ?", arrayOf(id.toString()))
                            runOnUiThread {
                                if (closing) return@runOnUiThread
                                markDirty()
                                dialog.dismiss()
                                loadRows()
                                Notify.ok(this, "Registro guardado")
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                if (!closing) Notify.error(this, "Error al guardar: ${Errors.humanize(e)}")
                            }
                        }
                    }
                }
            },
            onNeutral = {
                if (hasChanges()) {
                    render()
                    Notify.info(this, "Cambios descartados")
                } else {
                    Notify.info(this, "No hay cambios pendientes")
                }
            }
        )
        render()
    }

    private fun formNavButton(iconRes: Int, description: String): ImageButton =
        ImageButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setImageResource(iconRes)
            contentDescription = description
            imageTintList = android.content.res.ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
            )
            val side = UiKit.dp(this@SqliteActivity, 44)
            layoutParams = LinearLayout.LayoutParams(side, side)
            setPadding(
                UiKit.dp(this@SqliteActivity, 10),
                UiKit.dp(this@SqliteActivity, 10),
                UiKit.dp(this@SqliteActivity, 10),
                UiKit.dp(this@SqliteActivity, 10)
            )
        }

    // ------------------------------------------------------------- busqueda

    private fun wordSearch() {
        if (currentTable.isEmpty()) {
            Notify.info(this, "No hay una tabla abierta")
            return
        }
        val input = UiKit.input(this, "Palabra o texto a buscar")
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Buscar palabra",
            message = "Busca en las filas cargadas de la tabla actual.",
            content = input,
            positiveText = "Buscar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val needle = input.editText?.text?.toString()?.trim() ?: ""
                if (needle.isEmpty()) {
                    Notify.error(this, "Escribe qué buscar")
                } else {
                    dialog.dismiss()
                    showWordSearchResults(needle)
                }
            }
        )
        UiKit.focus(input)
    }

    private fun showWordSearchResults(needle: String) {
        val matches = rows.withIndex().filter { (_, row) -> row.any { it.contains(needle, true) } }
        if (matches.isEmpty()) {
            Notify.info(this, "Sin coincidencias para \"$needle\"")
            return
        }
        val shown = matches.take(200)
        val labels = shown.map { (index, row) ->
            val value = row.firstOrNull { it.contains(needle, true) } ?: row.firstOrNull().orEmpty()
            "Fila ${index + 1} · ${value.take(60)}"
        }.toMutableList()
        if (matches.size > shown.size) labels.add("... y ${matches.size - shown.size} más")
        Modal.choose(this, "Resultados (${matches.size})", labels, "Cerrar") { which ->
            val target = shown.getOrNull(which)?.index ?: return@choose
            if (::adapter.isInitialized) {
                adapter.setSelected(target)
                recycler.scrollToPosition(target)
            }
            Notify.info(this, "Fila ${target + 1} de ${rows.size}")
        }
    }

    // --------------------------------------------------------------- filtros

    private fun filterTable() {
        if (currentTable.isEmpty()) {
            Notify.info(this, "No hay una tabla abierta")
            return
        }
        val input = UiKit.input(this, "Condición WHERE", filterWhere, multiline = true)
        input.editText?.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Filtrar tabla",
            message = "Condición SQL sin la palabra WHERE. Ejemplo: IMPORTE > 1000 AND CIUDAD = 'Lima'.",
            content = input,
            positiveText = "Aplicar",
            neutralText = "Quitar filtro",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                filterWhere = input.editText?.text?.toString()?.trim() ?: ""
                dialog.dismiss()
                loadRows()
                Notify.info(this, if (filterWhere.isEmpty()) "Filtro quitado" else "Filtro aplicado")
            },
            onNeutral = {
                filterWhere = ""
                dialog.dismiss()
                loadRows()
                Notify.info(this, "Filtro quitado")
            }
        )
        UiKit.focus(input)
    }

    private fun clearFilter() {
        if (filterWhere.isBlank()) {
            Notify.info(this, "No hay un filtro activo")
            return
        }
        filterWhere = ""
        loadRows()
        Notify.info(this, "Filtro quitado")
    }

    // --------------------------------------------------------------- impresion

    private fun printCurrentTable() {
        if (currentTable.isEmpty() || displayColumns.isEmpty()) {
            Notify.info(this, "No hay una tabla para imprimir")
            return
        }
        val visible = displayColumns.filter { !hiddenColumns.contains(it) }
        val data = rows.map { row ->
            visible.map { name -> row.getOrElse(displayColumns.indexOf(name)) { "" } }
        }
        try {
            val manager = getSystemService(Context.PRINT_SERVICE) as PrintManager
            manager.print(currentTable, SqlitePrintAdapter(this, currentTable, visible, data), null)
        } catch (e: Exception) {
            Notify.error(this, "No se pudo imprimir: ${Errors.humanize(e)}")
        }
    }

    // -------------------------------------------------------------------- SQL

    private fun showSqlDialog() {
        val input = UiKit.input(this, "Sentencia SQL", "", multiline = true)
        input.editText?.inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Consola SQL",
            message = "Una sentencia por vez. SELECT/PRAGMA muestran resultados; el resto modifica la base.",
            content = input,
            positiveText = "Ejecutar",
            negativeText = "Cerrar",
            autoDismiss = false,
            onPositive = {
                val sql = input.editText?.text?.toString()?.trim() ?: ""
                if (sql.isEmpty()) {
                    Notify.error(this, "Escribe una sentencia")
                } else {
                    dialog.dismiss()
                    runSql(sql)
                }
            }
        )
        UiKit.focus(input)
    }

    private fun runSql(sql: String) {
        io.execute {
            try {
                val isQuery = Regex("(?is)^(select|with|pragma|explain)\\b").containsMatchIn(sql)
                if (isQuery) {
                    var text = ""
                    db.rawQuery(sql, null).use { c ->
                        val names = c.columnNames
                        val sb = StringBuilder()
                        if (names.isEmpty()) {
                            sb.append("(sin resultados)")
                        } else {
                            sb.append(names.joinToString(" | ")).append("\n")
                            sb.append("-".repeat(minOf(60, sb.length))).append("\n")
                            var n = 0
                            while (c.moveToNext() && n < 500) {
                                val line = ArrayList<String>(names.size)
                                for (i in names.indices) {
                                    line.add(
                                        if (c.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB)
                                            "(BLOB)" else c.getString(i) ?: "NULL"
                                    )
                                }
                                sb.append(line.joinToString(" | ")).append("\n")
                                n++
                            }
                            if (n >= 500) sb.append("\n... (resultado truncado a 500 filas)")
                        }
                        text = sb.toString()
                    }
                    runOnUiThread { if (!closing) showSqlResult(text) }
                } else {
                    db.execSQL(sql)
                    runOnUiThread {
                        if (closing) return@runOnUiThread
                        markDirty()
                        Notify.ok(this, "SQL ejecutado")
                        refreshTables()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "SQL: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun showSqlResult(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(UiKit.dp(this@SqliteActivity, 8), UiKit.dp(this@SqliteActivity, 8),
                UiKit.dp(this@SqliteActivity, 8), UiKit.dp(this@SqliteActivity, 8))
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
        }
        val h = HorizontalScrollView(this).apply { addView(tv) }
        val maxHeight = (resources.displayMetrics.heightPixels * 0.55).toInt()
        val scroll = ScrollView(this).apply {
            addView(h)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight)
        }
        Modal.show(this, "Resultado SQL", content = scroll, positiveText = "Cerrar")
    }

    // ------------------------------------------------------------------ guardar

    private fun checkpoint() {
        try {
            db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
        } catch (_: Exception) { }
    }

    /** Borra los diarios que podrian pisar la copia restaurada. */
    private fun removeSidecars() {
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            try { File(dbFile.parentFile, dbFile.name + suffix).delete() } catch (_: Exception) { }
        }
    }

    private fun markDirty() {
        dirty = true
        try { dirtyMarker?.writeText("") } catch (_: Exception) { }
    }

    private fun clearDirtyMarker() {
        try { dirtyMarker?.delete() } catch (_: Exception) { }
    }

    /** Guarda el estado actual como nueva referencia de "guardado". */
    private fun updateBackup() {
        try {
            checkpoint()
            backupFile?.let { dbFile.copyTo(it, overwrite = true) }
        } catch (_: Exception) { }
    }

    /** Descarta los cambios y vuelve al ultimo estado guardado. */
    private fun restoreBackup(): Boolean {
        val backup = backupFile ?: return false
        if (!backup.exists()) return false
        return try {
            try { db.close() } catch (_: Exception) { }
            removeSidecars()
            backup.copyTo(dbFile, overwrite = true)
            clearDirtyMarker()
            db = openDatabase(dbFile)
            readOnly = db.isReadOnly
            try { db.disableWriteAheadLogging() } catch (_: Exception) { }
            dirty = false
            true
        } catch (e: Exception) {
            Notify.error(this, "No se pudo descartar los cambios: ${Errors.humanize(e)}")
            false
        }
    }

    private fun discardAndFinish() {
        try { db.close() } catch (_: Exception) { }
        try {
            removeSidecars()
            backupFile?.takeIf { it.exists() }?.copyTo(dbFile, overwrite = true)
        } catch (_: Exception) { }
        clearDirtyMarker()
        finish()
    }

    private fun reloadFromBackup() {
        if (!restoreBackup()) {
            refreshTables()
            return
        }
        refreshTables()
        Notify.ok(this, "Base recargada desde el original")
    }

    private fun reloadTable() {
        if (!dirty) {
            refreshTables()
            return
        }
        Modal.show(
            context = this,
            title = "Recargar base",
            message = "Se descartarán los cambios que no has guardado y se volverá al último estado guardado.",
            positiveText = "Recargar",
            negativeText = "Cancelar",
            destructive = true,
            onPositive = { reloadFromBackup() }
        )
    }

    private fun save(onDone: (Boolean) -> Unit = {}) {
        if (readOnly) {
            Notify.info(this, "La base se abrió en solo lectura; usa 'Guardar como'")
            onDone(false)
            return
        }
        val uri = saveUri
        if (uri == null) {
            saveAs()
            onDone(false)
            return
        }
        // Copiamos en segundo plano para no congelar la interfaz con bases grandes.
        io.execute {
            try {
                if (closing) return@execute
                checkpoint()
                contentResolver.openOutputStream(uri)?.use { out ->
                    dbFile.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("sin permiso de escritura")
                updateBackup()
                runOnUiThread {
                    if (closing || isFinishing || isDestroyed) return@runOnUiThread
                    clearDirtyMarker()
                    dirty = false
                    Notify.ok(this, "Base guardada en el archivo original")
                    onDone(true)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!closing && !isFinishing && !isDestroyed) {
                        Notify.error(this, "No se pudo guardar: ${Errors.humanize(e)}")
                    }
                    onDone(false)
                }
            }
        }
    }

    private fun saveAs() {
        val base = displayName.substringBeforeLast('.')
        saveAsLauncher.launch("$base.db")
    }

    private fun confirmExit() {
        if (!dirty) {
            finish()
            return
        }
        Modal.show(
            context = this,
            title = "Cambios sin guardar",
            message = "¿Quieres guardar la base antes de salir? Si eliges 'No guardar' se perderá lo editado.",
            positiveText = "Guardar",
            neutralText = "No guardar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = { save { ok -> if (ok) finish() } },
            onNeutral = { discardAndFinish() }
        )
    }

    /** Error de apertura: se avisa con un modal y se cierra al confirmar. */
    private fun showFatalOpen(message: String) {
        Modal.show(
            context = this,
            title = "No se pudo abrir",
            message = message,
            positiveText = "Cerrar",
            cancelable = false,
            onPositive = { finish() }
        )
    }

    // ------------------------------------------------------------------ varios

    private fun showInfo() {
        val info = StringBuilder()
        try {
            val version = queryValue("SELECT sqlite_version()")
            val pageSize = queryValue("PRAGMA page_size")
            val pageCount = queryValue("PRAGMA page_count")
            val encoding = queryValue("PRAGMA encoding")
            info.appendLine("Archivo: ${dbFile.name}")
            info.appendLine("Tamaño: ${dbFile.length()} bytes")
            info.appendLine("SQLite: $version")
            info.appendLine("Páginas: $pageCount de $pageSize bytes")
            info.appendLine("Codificación: $encoding")
            info.appendLine("Tablas/vistas: ${tables.size}")
            info.appendLine("Modo: ${if (readOnly) "solo lectura" else "lectura y escritura"}")
            info.appendLine("Cambios sin guardar: ${if (dirty) "si" else "no"}")
            info.appendLine()
            info.appendLine("Objetos:")
            tables.forEach { info.appendLine("  · ${it.name}  (${it.type})") }
        } catch (e: Exception) {
            info.append("Error: ${Errors.humanize(e)}")
        }
        Modal.info(this, "Información de la base", info.toString())
    }

    private fun queryValue(sql: String): String {
        return try {
            db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getString(0) ?: "-" else "-" }
        } catch (e: Exception) {
            "-"
        }
    }

    private fun showAbout() {
        AboutDialog.show(this)
    }

    // --------------------------------------------------- exportar tabla actual

    private fun exportCurrentTable() {
        if (currentTable.isEmpty() || displayColumns.isEmpty()) {
            Notify.info(this, "No hay una tabla seleccionada")
            return
        }
        val numeric = BooleanArray(displayColumns.size) { i ->
            columns.firstOrNull { it.name.equals(displayColumns[i], true) }?.isNumeric == true
        }
        val data = DataTable(
            title = currentTable,
            columns = displayColumns.toList(),
            rows = rows.map { it.toList() },
            numeric = numeric
        )
        val formats = DataFormat.values().toList()
        Modal.choose(this, "Exportar tabla", formats.map { it.label }, "Cancelar") { which ->
            val format = formats[which]
            pendingDataExport = format
            pendingDataTable = data
            val safe = currentTable.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            exportLauncher.launch("$safe.${format.extension}")
        }
    }

    // -------------------------------------------------------- exportar a DBF

    private data class DbfExportFormat(val label: String, val version: Int)

    /**
     * Pregunta en que formato DBF se guarda la tabla: dBASE III, dBASE IV o
     * FoxPro/Visual FoxPro. El formato decide la firma de cabecera y si el
     * memo que lo acompañe es .dbt o .fpt.
     */
    private fun exportTableToDbf() {
        if (currentTable.isEmpty() || columns.isEmpty()) {
            Notify.info(this, "No hay una tabla seleccionada")
            return
        }
        if (rows.isEmpty()) {
            Notify.info(this, "La tabla no tiene filas que exportar")
            return
        }
        val formats = listOf(
            DbfExportFormat("dBASE III Plus (memo .DBT)", 0x03),
            DbfExportFormat("dBASE IV (memo .DBT)", 0x8B),
            DbfExportFormat("FoxPro 2.x (memo .FPT)", 0xF5),
            DbfExportFormat("Visual FoxPro (memo .FPT)", 0x30)
        )
        Modal.choose(this, "Formato DBF de destino", formats.map { it.label }, "Cancelar") { which ->
            val format = formats.getOrNull(which) ?: return@choose
            Modal.confirm(
                this,
                "Exportar a DBF",
                "Se creará una tabla ${format.label} con ${columns.count { !it.isBlob }} campos y " +
                    "${rows.size} filas (las cargadas en pantalla). Luego se abrirá en el editor DBF.",
                "Exportar"
            ) {
                exportDbf(format.version)
            }
        }
    }

    private fun exportDbf(version: Int) {
        if (currentTable.isEmpty()) return
            io.execute {
                try {
                    val usable = columns.filter { !it.isBlob }.take(100)
                    val names = ArrayList<String>()
                    val defs = ArrayList<DbfField>()
                    usable.forEach { col ->
                        var name = col.name.uppercase().replace(Regex("[^A-Z0-9_]"), "_").take(10)
                        if (name.isBlank()) name = "CAMPO"
                        var candidate = name
                        var n = 2
                        while (names.any { it.equals(candidate, true) }) {
                            candidate = (name.take(8) + n).take(10)
                            n++
                        }
                        names.add(candidate)
                        val values = rows.mapNotNull { r ->
                            val i = displayColumns.indexOfFirst { it.equals(col.name, true) }
                            if (i >= 0) r.getOrNull(i) else null
                        }
                        if (col.isNumeric && values.all { it.isBlank() || it.trim().toDoubleOrNull() != null }) {
                            val decimals = if (col.type.contains("REAL", true) || col.type.contains("FLOA", true) ||
                                col.type.contains("DOUB", true) || col.type.contains("DEC", true)
                            ) 6 else 0
                            defs.add(DbfField(candidate, 'N', 20, decimals))
                        } else {
                            val max = values.maxOfOrNull { it.length } ?: 1
                            defs.add(DbfField(candidate, 'C', max.coerceIn(1, 254), 0))
                        }
                    }
                    if (defs.isEmpty()) throw IllegalStateException("no hay campos utilizables")

                    val dir = File(filesDir, "tables/sqlite_${System.currentTimeMillis()}").apply { mkdirs() }
                    val base = currentTable.replace(Regex("[^A-Za-z0-9_]"), "_").ifBlank { "tabla" }
                    val file = File(dir, "${base.take(24)}.dbf")
                    val table = DbfTable.create(file, defs, version)
                    try {
                        rows.forEach { row ->
                            val values = HashMap<Int, String>()
                            usable.forEachIndexed { fieldIndex, col ->
                                val i = displayColumns.indexOfFirst { it.equals(col.name, true) }
                                if (i >= 0) values[fieldIndex] = row.getOrNull(i) ?: ""
                            }
                            table.appendRecord(values)
                        }
                        table.flush()
                    } finally {
                        table.close()
                    }

                    runOnUiThread {
                        if (closing) return@runOnUiThread
                        Notify.ok(this, "Tabla exportada a ${file.name}")
                        val intent = Intent(this, TableActivity::class.java)
                        intent.putExtra(TableActivity.EXTRA_PATH, file.absolutePath)
                        intent.putExtra(TableActivity.EXTRA_NAME, file.name)
                        startActivity(intent)
                    }
                } catch (e: Exception) {
                    runOnUiThread { if (!closing) Notify.error(this, "Error al exportar: ${Errors.humanize(e)}") }
                }
            }
    }

    // ------------------------------------------------- navegacion y columnas

    private fun moveTo(position: Int) {
        if (rows.isEmpty()) {
            Notify.info(this, "La tabla no tiene filas")
            return
        }
        if (!::adapter.isInitialized) return
        val pos = position.coerceIn(0, rows.lastIndex)
        adapter.setSelected(pos)
        recycler.scrollToPosition(pos)
    }

    private fun moveBy(delta: Int) {
        if (rows.isEmpty()) {
            Notify.info(this, "La tabla no tiene filas")
            return
        }
        val selected = if (::adapter.isInitialized) adapter.selectedPosition() else -1
        val start = if (selected < 0) (if (delta >= 0) -1 else rows.size) else selected
        moveTo(start + delta)
    }

    private fun editSelected() {
        val pos = if (::adapter.isInitialized) adapter.selectedPosition() else -1
        if (pos < 0) Notify.info(this, "Toca una fila para seleccionarla")
        else editRow(pos, insert = false)
    }

    private fun deleteSelected() {
        val pos = if (::adapter.isInitialized) adapter.selectedPosition() else -1
        if (pos < 0) Notify.info(this, "Toca una fila para seleccionarla")
        else deleteRow(pos)
    }

    private fun copySelectedRow() {
        val pos = if (::adapter.isInitialized) adapter.selectedPosition() else -1
        if (pos < 0) {
            Notify.info(this, "Toca una fila para seleccionarla")
            return
        }
        val text = rows.getOrNull(pos)?.joinToString("\t") ?: return
        copyToClipboard("Fila", text)
    }

    private fun focusSearch() {
        search.requestFocus()
        search.setSelection(search.text.length)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(search, 0)
    }

    private fun showColumnPicker() {
        if (displayColumns.isEmpty()) {
            Notify.info(this, "No hay columnas para mostrar")
            return
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val checks = LinkedHashMap<String, CheckBox>()
        displayColumns.forEach { name ->
            val check = CheckBox(this).apply {
                text = name
                isChecked = !hiddenColumns.contains(name)
            }
            box.addView(check)
            checks[name] = check
        }
        Modal.show(
            context = this,
            title = "Mostrar columnas",
            message = "Desmarca las columnas que quieras ocultar.",
            content = UiKit.scroll(this, box),
            positiveText = "Aplicar",
            negativeText = "Cancelar",
            onPositive = {
                val hidden = checks.filterValues { !it.isChecked }.keys
                if (hidden.size >= displayColumns.size) {
                    Notify.error(this, "Debe quedar al menos una columna visible")
                } else {
                    hiddenColumns.clear()
                    hiddenColumns.addAll(hidden)
                    buildGrid()
                }
            }
        )
    }

    private fun gotoColumn() {
        val visible = displayColumns.filter { !hiddenColumns.contains(it) }
        if (visible.isEmpty()) {
            Notify.info(this, "No hay columnas visibles")
            return
        }
        Modal.choose(this, "Ir a columna", visible, "Cancelar") { which ->
            val target = visible.getOrNull(which) ?: return@choose
            val visibleIndex = visible.indexOf(target)
            val child = headerRow.getChildAt(visibleIndex + 1) ?: return@choose
            hscroll.smoothScrollTo(child.left, 0)
        }
    }

    private fun changeRowHeight(delta: Int) {
        rowHeightDp = (rowHeightDp + delta).coerceIn(20, 80)
        getSharedPreferences("dbfplus", MODE_PRIVATE).edit()
            .putInt("sqlite_row_height", rowHeightDp).apply()
        if (::adapter.isInitialized) buildGrid()
    }

    // ------------------------------------------------------ conteos e informes

    private fun countRecords() {
        if (currentTable.isEmpty()) return
        val table = currentTable
        io.execute {
            try {
                val total = db.rawQuery("SELECT COUNT(*) FROM ${quote(table)}", null).use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                runOnUiThread {
                    if (!closing) Notify.info(this, "Registros en '$table': $total")
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error al contar: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun showTableSize() {
        if (currentTable.isEmpty()) return
        val table = currentTable
        io.execute {
            try {
                val count = db.rawQuery("SELECT COUNT(*) FROM ${quote(table)}", null).use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                val pages = db.rawQuery("PRAGMA page_count", null).use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                val pageSize = db.rawQuery("PRAGMA page_size", null).use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                val text = buildString {
                    appendLine("Tabla: $table")
                    appendLine("Registros: $count")
                    appendLine("Columnas: ${columns.size}")
                    appendLine()
                    appendLine("Archivo: ${dbFile.name}")
                    appendLine("Tamaño: ${dbFile.length()} bytes")
                    appendLine("Páginas: $pages de $pageSize bytes")
                }
                runOnUiThread {
                    if (!closing) Modal.info(this, "Tamaño de tabla", text)
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun showTableInfo() {
        if (currentTable.isEmpty()) return
        val table = currentTable
        io.execute {
            try {
                val text = buildString {
                    appendLine("Tabla: $table")
                    appendLine("Tipo: ${if (currentIsView) "vista" else "tabla"}")
                    appendLine("Filas cargadas: ${rows.size} (límite $ROW_LIMIT)")
                    appendLine("Columnas:")
                    appendLine(pad("N°", 4) + pad("Nombre", 18) + pad("Tipo", 16) + pad("Long", 6) + "Nulo")
                    db.rawQuery("PRAGMA table_info(${quote(table)})", null).use { c ->
                        var i = 1
                        while (c.moveToNext()) {
                            val name = c.getString(1) ?: ""
                            val type = c.getString(2).orEmpty().ifBlank { "—" }
                            val length = Regex("\\(\\s*(\\d+)").find(type)?.groupValues?.get(1)
                            appendLine(
                                pad(i.toString(), 4) + pad(name, 18) + pad(type, 16) +
                                    pad(length ?: "—", 6) + (if (c.getInt(3) != 0) "NO" else "sí") +
                                    (if (c.getInt(5) != 0) " · PK" else "")
                            )
                            val default = try { c.getString(4) } catch (e: Exception) { null }
                            if (!default.isNullOrBlank()) appendLine("      por defecto: $default")
                            i++
                        }
                    }
                    db.rawQuery("SELECT sql FROM sqlite_master WHERE name = ?", arrayOf(table)).use { c ->
                        val sql = if (c.moveToFirst()) c.getString(0) else null
                        if (!sql.isNullOrBlank()) {
                            appendLine()
                            appendLine("SQL:")
                            appendLine(sql)
                        }
                    }
                }
                runOnUiThread {
                    if (!closing) {
                        // Dialogo con texto desplazable: en horizontal se puede
                        // recorrer toda la informacion sin que se corte.
                        StructureDialog.show(
                            this, "Información de tabla", "Columnas y SQL de $table", text
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}") }
            }
        }
    }

    // ------------------------------------------------------------ estructura

    /**
     * Valida lo que el usuario escribe segun el tipo declarado de la columna,
     * NOT NULL y la longitud indicada como TEXT(n). SQLite no lo exige, pero
     * asi se evitan datos incoherentes al editar con la app.
     */
    private fun sqliteValidationError(col: Column, value: String): String? {
        val type = col.type.ifBlank { "TEXT" }.uppercase()
        // TEXT(n) o NUMERIC(precision, escala)
        val declared = Regex("\\(\\s*(\\d+)\\s*(?:,\\s*(\\d+))?\\s*\\)").find(type)
        val precision = declared?.groupValues?.getOrNull(1)?.toIntOrNull()
        val scale = declared?.groupValues?.getOrNull(2)?.toIntOrNull()
        if (value.isEmpty()) {
            return if (col.notNull) "obligatorio (NOT NULL)" else null
        }
        if (type.contains("INT")) {
            if (value.trim().toLongOrNull() == null) return "debe ser un número entero"
        } else if (col.isNumeric) {
            val normalized = value.replace(",", ".")
            if (normalized.toDoubleOrNull() == null) return "debe ser numérico"
            val dot = normalized.indexOf('.')
            val decimals = if (dot >= 0) normalized.length - dot - 1 else 0
            if (scale != null && decimals > scale) return "máximo $scale decimales"
            if (precision != null && normalized.count { it.isDigit() } > precision) {
                return "máximo $precision dígitos"
            }
        } else if (type.startsWith("BOOL")) {
            if (value.trim().lowercase() !in listOf("0", "1", "true", "false", "t", "f")) {
                return "use 1/0 o true/false"
            }
        }
        if (precision != null && precision > 0 && !col.isNumeric && value.length > precision) {
            return "máximo $precision caracteres"
        }
        return null
    }

    /** Estructura de la tabla SQLite: columnas, tipo, longitud, nulabilidad y PK. */
    private fun showStructure() {
        if (currentTable.isEmpty()) {
            Notify.info(this, "No hay una tabla abierta")
            return
        }
        val table = currentTable
        io.execute {
            try {
                val text = buildString {
                    appendLine("Tabla: $table (${if (currentIsView) "vista" else "tabla"})")
                    appendLine("Filas cargadas: ${rows.size}")
                    appendLine()
                    appendLine(pad("N°", 4) + pad("Columna", 18) + pad("Tipo", 16) + pad("Long", 6) + "Nulo")
                    appendLine("-".repeat(54))
                    db.rawQuery("PRAGMA table_info(${quote(table)})", null).use { c ->
                        var i = 1
                        while (c.moveToNext()) {
                            val name = c.getString(1) ?: ""
                            val type = c.getString(2).orEmpty().ifBlank { "—" }
                            val notNull = c.getInt(3) != 0
                            val pk = c.getInt(5) != 0
                            val default = try { c.getString(4) } catch (e: Exception) { null }
                            val length = Regex("\\(\\s*(\\d+)").find(type)?.groupValues?.get(1)
                            appendLine(
                                pad(i.toString(), 4) + pad(name, 18) + pad(type, 16) +
                                    pad(length ?: "—", 6) + (if (notNull) "NO" else "sí") +
                                    (if (pk) " · PK" else "")
                            )
                            if (!default.isNullOrBlank()) appendLine("      por defecto: $default")
                            i++
                        }
                    }
                    db.rawQuery("SELECT sql FROM sqlite_master WHERE name = ?", arrayOf(table)).use { c ->
                        val sql = if (c.moveToFirst()) c.getString(0) else null
                        if (!sql.isNullOrBlank()) {
                            appendLine()
                            appendLine("SQL:")
                            appendLine(sql)
                        }
                    }
                }
                runOnUiThread {
                    if (!closing) {
                        StructureDialog.show(
                            this, "Estructura · $table", "Columnas, tipo y longitud", text
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun pad(text: String, width: Int): String = text.take(width).padEnd(width)

    private fun requireWritableTable(): Boolean {
        if (currentTable.isEmpty()) {
            Notify.info(this, "No hay una tabla seleccionada")
            return false
        }
        if (readOnly) {
            Notify.error(this, "La base está en solo lectura")
            return false
        }
        if (currentIsView) {
            Notify.error(this, "No se puede modificar una vista")
            return false
        }
        return true
    }

    private fun alterTable(sql: String, message: String) {
        io.execute {
            try {
                db.execSQL(sql)
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    markDirty()
                    Notify.ok(this, message)
                    refreshTables()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!closing) Notify.error(this, "No se pudo cambiar la estructura: ${Errors.humanize(e)}")
                }
            }
        }
    }

    private fun addColumn() {
        if (!requireWritableTable()) return
        val table = currentTable
        val name = UiKit.input(this, "Nombre de la columna")
        val type = UiKit.spinner(this, "Tipo", listOf("TEXT", "INTEGER", "REAL", "NUMERIC", "BLOB"))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(name)
            addView(type)
        }
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Añadir columna",
            message = "Se agregará al final de '$table'.",
            content = box,
            positiveText = "Añadir",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val column = name.editText?.text?.toString()?.trim() ?: ""
                if (column.isEmpty()) {
                    Notify.error(this, "Escribe un nombre para la columna")
                } else {
                    val sqlType = (type.editText?.text?.toString() ?: "TEXT").ifBlank { "TEXT" }
                    dialog.dismiss()
                    alterTable(
                        "ALTER TABLE ${quote(table)} ADD COLUMN ${quote(column)} $sqlType",
                        "Columna añadida"
                    )
                }
            }
        )
    }

    private fun renameColumn() {
        if (!requireWritableTable()) return
        val table = currentTable
        val names = displayColumns
        if (names.isEmpty()) return
        Modal.choose(this, "Renombrar columna", names, "Cancelar") { which ->
            val old = names.getOrNull(which) ?: return@choose
            val input = UiKit.input(this, "Nuevo nombre", old)
            lateinit var dialog: android.app.Dialog
            dialog = Modal.show(
                context = this,
                title = "Renombrar columna",
                message = "Columna actual: $old",
                content = input,
                positiveText = "Renombrar",
                negativeText = "Cancelar",
                autoDismiss = false,
                onPositive = {
                    val newName = input.editText?.text?.toString()?.trim() ?: ""
                    when {
                        newName.isEmpty() -> Notify.error(this, "Escribe un nombre")
                        newName == old -> dialog.dismiss()
                        else -> {
                            dialog.dismiss()
                            alterTable(
                                "ALTER TABLE ${quote(table)} RENAME COLUMN ${quote(old)} TO ${quote(newName)}",
                                "Columna renombrada"
                            )
                        }
                    }
                }
            )
        }
    }

    private fun dropColumn() {
        if (!requireWritableTable()) return
        val table = currentTable
        val names = displayColumns
        if (names.isEmpty()) return
        Modal.choose(this, "Eliminar columna", names, "Cancelar") { which ->
            val column = names.getOrNull(which) ?: return@choose
            Modal.confirm(
                this,
                "Eliminar columna",
                "Se eliminará la columna '$column' y sus datos de '$table'. No se puede deshacer.",
                "Eliminar",
                destructive = true
            ) {
                alterTable(
                    "ALTER TABLE ${quote(table)} DROP COLUMN ${quote(column)}",
                    "Columna eliminada"
                )
            }
        }
    }

    // ----------------------------------------------------------- tabla/indice

    private fun zapTable() {
        if (!requireWritableTable()) return
        val table = currentTable
        Modal.confirm(
            this,
            "Vaciar tabla",
            "Se borrarán todos los registros de '$table'. No se puede deshacer.",
            "Vaciar",
            destructive = true
        ) {
            io.execute {
                try {
                    db.execSQL("DELETE FROM ${quote(table)}")
                    runOnUiThread {
                        if (closing) return@runOnUiThread
                        markDirty()
                        loadRows()
                        Notify.ok(this, "Tabla vaciada")
                    }
                } catch (e: Exception) {
                    runOnUiThread { if (!closing) Notify.error(this, "No se pudo vaciar: ${Errors.humanize(e)}") }
                }
            }
        }
    }

    private fun vacuum() {
        if (readOnly) {
            Notify.error(this, "La base está en solo lectura")
            return
        }
        io.execute {
            try {
                db.execSQL("VACUUM")
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    markDirty()
                    loadRows()
                    Notify.ok(this, "Base compactada")
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo compactar: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun reindex() {
        if (readOnly) {
            Notify.error(this, "La base está en solo lectura")
            return
        }
        io.execute {
            try {
                db.execSQL("REINDEX")
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    markDirty()
                    Notify.ok(this, "Índices reconstruidos")
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "No se pudo reindexar: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun createIndex() {
        if (!requireWritableTable()) return
        if (displayColumns.isEmpty()) return
        val table = currentTable
        val names = displayColumns
        Modal.choose(this, "Crear índice", names, "Cancelar") { which ->
            val column = names.getOrNull(which) ?: return@choose
            val suggested = "idx_${table}_${column}".replace(Regex("[^A-Za-z0-9_]"), "_")
            val input = UiKit.input(this, "Nombre del índice", suggested)
            lateinit var dialog: android.app.Dialog
            dialog = Modal.show(
                context = this,
                title = "Crear índice",
                message = "Índice sobre la columna '$column'.",
                content = input,
                positiveText = "Crear",
                negativeText = "Cancelar",
                autoDismiss = false,
                onPositive = {
                    val index = input.editText?.text?.toString()?.trim() ?: ""
                    if (index.isEmpty()) {
                        Notify.error(this, "Escribe un nombre para el índice")
                    } else {
                        dialog.dismiss()
                        io.execute {
                            try {
                                db.execSQL(
                                    "CREATE INDEX ${quote(index)} ON ${quote(table)} (${quote(column)})"
                                )
                                runOnUiThread {
                                    if (closing) return@runOnUiThread
                                    markDirty()
                                    Notify.ok(this, "Índice creado")
                                }
                            } catch (e: Exception) {
                                runOnUiThread {
                                    if (!closing) Notify.error(this, "No se pudo crear: ${Errors.humanize(e)}")
                                }
                            }
                        }
                    }
                }
            )
        }
    }

    private fun showIndexes() {
        if (currentTable.isEmpty()) return
        val table = currentTable
        io.execute {
            try {
                val text = buildString {
                    appendLine("Tabla: $table")
                    appendLine()
                    var any = false
                    db.rawQuery("PRAGMA index_list(${quote(table)})", null).use { c ->
                        while (c.moveToNext()) {
                            any = true
                            val name = c.getString(c.getColumnIndexOrThrow("name")) ?: ""
                            val unique = c.getInt(c.getColumnIndexOrThrow("unique")) != 0
                            val origin = c.getString(c.getColumnIndexOrThrow("origin"))
                            append("· ").append(name)
                            if (unique) append("  (único)")
                            if (origin == "pk") append("  (clave primaria)")
                            appendLine()
                            db.rawQuery("PRAGMA index_info(${quote(name)})", null).use { ic ->
                                val cols = ArrayList<String>()
                                while (ic.moveToNext()) cols.add(ic.getString(2) ?: "")
                                if (cols.isNotEmpty()) appendLine("    columnas: ${cols.joinToString(", ")}")
                            }
                        }
                    }
                    if (!any) appendLine("La tabla no tiene índices.")
                }
                runOnUiThread {
                    if (!closing) Modal.info(this, "Índices de $table", text)
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun dropIndex() {
        if (!requireWritableTable()) return
        val table = currentTable
        io.execute {
            try {
                val names = ArrayList<String>()
                db.rawQuery("PRAGMA index_list(${quote(table)})", null).use { c ->
                    while (c.moveToNext()) {
                        if (c.getString(c.getColumnIndexOrThrow("origin")) == "c") {
                            names.add(c.getString(c.getColumnIndexOrThrow("name")) ?: "")
                        }
                    }
                }
                runOnUiThread {
                    if (closing) return@runOnUiThread
                    if (names.isEmpty()) {
                        Notify.info(this, "No hay índices creados por el usuario")
                        return@runOnUiThread
                    }
                    Modal.choose(this, "Eliminar índice", names, "Cancelar") { which ->
                        val index = names.getOrNull(which) ?: return@choose
                        Modal.confirm(
                            this,
                            "Eliminar índice",
                            "Se eliminará el índice '$index' de '$table'.",
                            "Eliminar",
                            destructive = true
                        ) {
                            io.execute {
                                try {
                                    db.execSQL("DROP INDEX ${quote(index)}")
                                    runOnUiThread dropDone@{
                                        if (closing) return@dropDone
                                        markDirty()
                                        Notify.ok(this, "Índice eliminado")
                                    }
                                } catch (e: Exception) {
                                    runOnUiThread {
                                        if (!closing) Notify.error(this, "No se pudo eliminar: ${Errors.humanize(e)}")
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closing) Notify.error(this, "Error: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun quote(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
}
