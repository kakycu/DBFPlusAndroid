package com.dbfplus.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.dbf.DbfTable
import com.dbfplus.android.dbf.NdxIndex
import com.dbfplus.android.io.ExportFormat
import com.dbfplus.android.io.Exporters
import com.dbfplus.android.io.SafFiles
import com.dbfplus.android.io.TablePrintAdapter
import com.google.android.material.color.MaterialColors
import java.io.File
import java.util.concurrent.Executors

class TableActivity : AppCompatActivity() {

    companion object {
        var pendingToast: String? = null
        const val EXTRA_PATH = "path"
        const val EXTRA_SAVE_URI = "uri"
        const val EXTRA_NAME = "name"
    }

    private lateinit var table: DbfTable
    private lateinit var adapter: GridAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var headerRow: LinearLayout
    private lateinit var gridContainer: LinearLayout
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var toolbar: Toolbar
    private lateinit var hscroll: HorizontalScrollView

    private var saveUri: Uri? = null
    private var displayName: String = ""
    private var dirty = false

    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var pendingFilter: Runnable? = null
    @Volatile private var filterToken = 0
        private var filterText = ""
    private var filterConditions: List<FilterCondition> = emptyList()
    /** Pila de deshacer para ediciones de registros (indice, bytes originales). */
    private val undoStack = ArrayDeque<Pair<Int, ByteArray>>()
    private val UNDO_LIMIT = 30
    private var showDeleted = false
    private var rowHeightDp = 30
    private var fitWidths = false
    private var visibleFields = BooleanArray(0)
    private var columnFields = IntArray(0)
    private var columnWidths = IntArray(0)
    private var pendingReveal: Int? = null
    private var pendingExport: ExportFormat? = null
    private var pendingScroll = -1

    // Copia del estado guardado. Los cambios se hacen sobre la copia de
    // trabajo; "No guardar" y "Recargar" restauran esta copia.
    private var backupFile: File? = null
    private var dirtyMarker: File? = null

    // Indice .ndx activo y orden de registros que impone.
    private var activeIndex: File? = null
    private var indexOrder: IntArray? = null
    private var indexStale = false

    // Orden por columna elegido tocando el encabezado.
    private var sortField = -1
    private var sortAscending = true
    private val columnWidthOverrides = HashMap<Int, Int>()

    // ------------------------------------------------------------------ launchers

    private val saveAsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { uri ->
            if (uri != null) {
                try {
                    val target = SafFiles.ensureExtension(contentResolver, uri, "dbf")
                    contentResolver.openOutputStream(target)?.use { it.write(table.bytes()) }
                        ?: throw IllegalStateException("sin permiso de escritura")
                    saveUri = target
                    updateBackup()
                    clearDirtyMarker()
                    dirty = false
                    Notify.ok(this, "Guardado")
                } catch (e: Exception) {
                    Notify.error(this, "Error al guardar: ${Errors.humanize(e)}")
                }
            }
        }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { uri ->
            val format = pendingExport
            pendingExport = null
            if (uri != null && format != null) {
                val target = SafFiles.ensureExtension(contentResolver, uri, format.extension)
                val indices = adapter.snapshot()
                io.execute {
                    try {
                        contentResolver.openOutputStream(target)?.use { out ->
                            Exporters.export(table, indices, out, format, true, cacheDir)
                        }
                        runOnUiThread { Notify.ok(this@TableActivity, "Exportado: ${format.label}") }
                    } catch (e: Exception) {
                        runOnUiThread { Notify.error(this@TableActivity, "Error al exportar: ${Errors.humanize(e)}") }
                    }
                }
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) loadImport(uri)
        }

    // ------------------------------------------------------------------- onCreate

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_table)
        pendingToast?.let { msg -> Notify.info(this, msg); pendingToast = null }

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.overflowIcon?.setTint(android.graphics.Color.WHITE)
        toolbar.setNavigationOnClickListener { confirmExit() }

        recycler = findViewById(R.id.recycler)
        headerRow = findViewById(R.id.headerRow)
        gridContainer = findViewById(R.id.gridContainer)
        status = findViewById(R.id.status)
        search = findViewById(R.id.search)
        hscroll = findViewById(R.id.hscroll)

        val path = intent.getStringExtra(EXTRA_PATH)
        displayName = intent.getStringExtra(EXTRA_NAME) ?: File(path ?: "").name
        intent.getStringExtra(EXTRA_SAVE_URI)?.let { saveUri = Uri.parse(it) }

        if (path == null) {
            showFatalOpen("Falta la ruta del archivo.")
            return
        }

        val working = File(path)
        backupFile = File(working.parentFile, working.name + ".orig")
        dirtyMarker = File(working.parentFile, working.name + ".dirty")

        // Si la aplicacion se cerro de golpe con cambios sin guardar,
        // volvemos al ultimo estado guardado antes de abrir la tabla.
        // Al girar la pantalla no se restaura: los cambios siguen en la copia.
        if (savedInstanceState == null && dirtyMarker?.exists() == true && backupFile?.exists() == true) {
            try {
                backupFile!!.copyTo(working, overwrite = true)
            } catch (_: Exception) { }
            try { dirtyMarker?.delete() } catch (_: Exception) { }
        }
        // La primera vez que se abre el archivo creamos la copia de seguridad.
        if (backupFile?.exists() != true) {
            try { working.copyTo(backupFile!!, overwrite = true) } catch (_: Exception) { }
        }
        // Al girar la pantalla los cambios siguen sin guardar: se mantiene el
        // aviso al salir y no se descarta nada.
        if (savedInstanceState != null) {
            dirty = dirtyMarker?.exists() == true
        }

        try {
            table = DbfTable.open(working)
        } catch (e: Exception) {
            showFatalOpen(
                "El archivo no es una tabla DBF válida o está dañado.\n\n" +
                    "Detalle: ${Errors.humanize(e)}"
            )
            return
        }

        if (table.memoMissing) {
            window.decorView.post {
                Notify.warning(this,
                    "La tabla tiene campos memo pero falta su archivo .DBT/.FPT; " +
                        "se verán vacíos y se creará uno al guardar un memo"
                )
            }
        }

        val prefs = getSharedPreferences("dbfplus", MODE_PRIVATE)
        showDeleted = prefs.getBoolean("show_deleted", false)
        rowHeightDp = prefs.getInt("row_height", 30)
        visibleFields = BooleanArray(table.fields.size) { i ->
            prefs.getBoolean("col_${displayName}_$i", true)
        }

        // Al girar la pantalla se conserva la vista: busqueda, filtro, orden,
        // desplazamiento y seleccion.
        if (savedInstanceState != null) {
            sortField = savedInstanceState.getInt("sortField", -1)
            sortAscending = savedInstanceState.getBoolean("sortAscending", true)
            pendingScroll = savedInstanceState.getInt("scroll", -1)
            search.setText(savedInstanceState.getString("searchText") ?: "")
            val filterCount = savedInstanceState.getInt("filterCount", 0)
            val filterFields = savedInstanceState.getIntArray("filterFields") ?: IntArray(0)
            val filterOps = savedInstanceState.getStringArray("filterOps") ?: emptyArray()
            val filterValues = savedInstanceState.getStringArray("filterValues") ?: emptyArray()
            filterConditions = (0 until minOf(filterCount, filterFields.size)).mapNotNull { i ->
                if (i < filterOps.size && i < filterValues.size) {
                    FilterCondition(filterFields[i], filterOps[i], filterValues[i])
                } else null
            }
        }

        recycler.layoutManager = LinearLayoutManager(this)
        rebuildGrid()

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                scheduleFilter(s?.toString() ?: "")
            }
        })

        findViewById<android.widget.Button>(R.id.btnNew).setOnClickListener { showRecordDialog(null) }
        findViewById<android.widget.Button>(R.id.btnEdit).setOnClickListener {
            val first = currentSelectedRecord()
            if (first == null) Notify.info(this, "Toca una fila para seleccionarla")
            else showRecordDialog(first)
        }
        findViewById<android.widget.Button>(R.id.btnDelete).setOnClickListener {
            val first = currentSelectedRecord()
            if (first == null) Notify.info(this, "Toca una fila para seleccionarla")
            else toggleDeleted(first)
        }

        scheduleFilter(search.text.toString())

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmExit()
            }
        })
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_table, menu)
        // Los iconos tambien se ven en el desplegable (no solo en la barra).
        (menu as? androidx.appcompat.view.menu.MenuBuilder)?.setOptionalIconsVisible(true)
        val mode0 = ThemePrefs.get(this)
        menu.findItem(R.id.action_theme_system)?.isChecked = mode0 == 0
        menu.findItem(R.id.action_theme_light)?.isChecked = mode0 == 1
        menu.findItem(R.id.action_theme_dark)?.isChecked = mode0 == 2
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_show_deleted)?.isChecked = showDeleted
        val mode = ThemePrefs.get(this)
        menu.findItem(R.id.action_theme_system)?.isChecked = mode == 0
        menu.findItem(R.id.action_theme_light)?.isChecked = mode == 1
        menu.findItem(R.id.action_theme_dark)?.isChecked = mode == 2
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_new_table -> { startActivity(Intent(this, NewTableActivity::class.java)); true }
            R.id.action_open -> { finish(); true }
            R.id.action_save -> { save(); true }
            R.id.action_save_as -> { saveAs(); true }
            R.id.action_import -> {
                importLauncher.launch(arrayOf(
                    "text/*",
                    "text/csv",
                    "text/comma-separated-values",
                    "application/csv",
                    "application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "*/*"
                ))
                true
            }
            R.id.action_export -> { chooseExport(); true }
            R.id.action_print -> { printTable(); true }
            R.id.action_exit -> { confirmExit(); true }

            R.id.action_first -> { goToRecord(0); true }
            R.id.action_prev -> { move(-1); true }
            R.id.action_next -> { move(1); true }
            R.id.action_last -> { goToRecord(table.recordCount - 1); true }
            R.id.action_insert -> { showRecordDialog(null); true }
            R.id.action_delete -> { currentSelectedRecord()?.let { toggleDeleted(it) } ?: Notify.info(this, "Selecciona un registro"); true }
            R.id.action_copy_row -> { currentSelectedRecord()?.let { copyRow(it) } ?: Notify.info(this, "Selecciona un registro"); true }
            R.id.action_undo -> { undoLastEdit(); true }
            R.id.action_memo -> { currentSelectedRecord()?.let { editMemo(it) } ?: Notify.info(this, "Selecciona un registro"); true }

            R.id.action_search -> { searchValue(); true }
            R.id.action_word_search -> { wordSearch(); true }
            R.id.action_filter -> { showFilter(); true }
            R.id.action_filter_clear -> { clearFilter(); true }
            R.id.action_replace -> { replaceAll(); true }

            R.id.action_columns -> { showColumns(); true }
            R.id.action_goto_column -> { gotoColumn(); true }
            R.id.action_resize -> { fitWidths = true; rebuildGrid(); runFilter(filterText); Notify.ok(this, "Anchos ajustados al contenido"); true }
            R.id.action_form_view -> {
                val index = currentSelectedRecord() ?: firstVisibleRecord()
                if (index == null) Notify.info(this, "La tabla está vacía") else {
                    FormViewDialog.show(this, table, index) {
                        markDirty()
                        runFilter(filterText)
                    }
                }
                true
            }
            R.id.action_show_deleted -> {
                showDeleted = !showDeleted
                getSharedPreferences("dbfplus", MODE_PRIVATE).edit().putBoolean("show_deleted", showDeleted).apply()
                invalidateOptionsMenu()
                runFilter(filterText)
                Notify.info(this, if (showDeleted) "Mostrando registros borrados" else "Ocultando registros borrados")
                true
            }
            R.id.action_enlarge -> { changeRowHeight(4); true }
            R.id.action_reduce -> { changeRowHeight(-4); true }

            R.id.action_record_count -> { showCounts(); true }
            R.id.action_visual_count -> { Notify.info(this, "Registros visibles: ${adapter.itemCount}"); true }
            R.id.action_record_size -> {
                Modal.info(this, "Tamaño de registro",
                    "Cabecera: ${table.headerLength} bytes\nRegistro: ${table.recordLength} bytes\nCampos: ${table.fields.size}"
                )
                true
            }

            R.id.action_add_field -> {
                FieldDialogs.showAddField(this, table) { afterStructureChange() }
                true
            }
            R.id.action_remove_field -> {
                FieldDialogs.showStructure(this, table) { afterStructureChange() }
                true
            }

            R.id.action_table_structure -> { showStructure(); true }
            R.id.action_table_info -> { TableInfoDialog.show(this, table); true }
            R.id.action_pack -> { confirmPack(); true }
            R.id.action_zap -> { confirmZap(); true }
            R.id.action_table_type -> { FieldDialogs.showTableType(this, table) { afterStructureChange() }; true }
            R.id.action_refresh -> { reloadTable(); true }

            R.id.action_index_create -> { createIndexDialog(); true }
            R.id.action_indexes -> { showIndexes(); true }
            R.id.action_reindex -> { reindexIndexes(); true }
            R.id.action_index_clear -> { clearActiveIndex(); true }

            R.id.action_about -> { showAbout(); true }
            R.id.action_theme_system -> { ThemePrefs.set(this, 0); pendingToast = "Tema: seguir al sistema"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_light -> { ThemePrefs.set(this, 1); pendingToast = "Tema: claro"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_dark -> { ThemePrefs.set(this, 2); pendingToast = "Tema: oscuro"; ThemePrefs.apply(this); item.isChecked = true; true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::search.isInitialized) return
        outState.putString("searchText", search.text.toString())
        outState.putInt("sortField", sortField)
        outState.putBoolean("sortAscending", sortAscending)
        val lm = recycler.layoutManager as? LinearLayoutManager
        outState.putInt("scroll", lm?.findFirstVisibleItemPosition() ?: 0)
        outState.putInt("filterCount", filterConditions.size)
        outState.putIntArray("filterFields", filterConditions.map { it.fieldIndex }.toIntArray())
        outState.putStringArray("filterOps", filterConditions.map { it.op }.toTypedArray())
        outState.putStringArray("filterValues", filterConditions.map { it.value }.toTypedArray())
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try { table.close() } catch (_: Exception) { }
        io.shutdownNow()
    }

    // ------------------------------------------------------------------ grid

    private fun rebuildGrid() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        if (visibleFields.size != table.fields.size) {
            val old = visibleFields
            visibleFields = BooleanArray(table.fields.size) { old.getOrElse(it) { true } }
        }
        if (visibleFields.none { it }) {
            visibleFields = BooleanArray(table.fields.size) { true }
        }
        if (sortField >= table.fields.size) sortField = -1

        columnFields = table.fields.indices.filter { visibleFields[it] }.toIntArray()
        columnWidths = if (fitWidths) measureFitWidths(density)
        else IntArray(columnFields.size) { i -> measureWidth(table.fields[columnFields[i]], density) }
        columnWidthOverrides.forEach { (fieldIndex, width) ->
            val i = columnFields.indexOf(fieldIndex)
            if (i >= 0) columnWidths[i] = width
        }

        val indexW = dp(38)
        val total = indexW + columnWidths.sum()

        gridContainer.layoutParams = gridContainer.layoutParams.apply { width = total }
        recycler.layoutParams = recycler.layoutParams.apply { width = total }

        headerRow.removeAllViews()
        headerRow.layoutParams = headerRow.layoutParams.apply { width = total }
        val surface = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurface)
        val variant = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorSurfaceVariant)
        val primary = MaterialColors.getColor(headerRow, com.google.android.material.R.attr.colorPrimary)
        headerRow.setBackgroundColor(androidx.core.graphics.ColorUtils.blendARGB(surface, variant, 0.6f))
        headerRow.addView(headerCell("#", indexW, Gravity.CENTER))
        columnFields.forEachIndexed { i, fieldIndex ->
            val f = table.fields[fieldIndex]
            val arrow = when {
                sortField != fieldIndex -> ""
                sortAscending -> "▲ "
                else -> "▼ "
            }
            val cell = headerCell(
                "$arrow${f.name} ${f.type}",
                columnWidths[i],
                UiKit.gravityForDbfType(f.type)
            )
            if (sortField == fieldIndex) {
                cell.setTextColor(primary)
                cell.setBackgroundColor(
                    androidx.core.graphics.ColorUtils.blendARGB(surface, primary, 0.18f)
                )
            }
            cell.contentDescription = "Ordenar por ${f.name}"
            cell.setOnClickListener { toggleSort(fieldIndex) }
            cell.setOnLongClickListener {
                showColumnWidthMenu(fieldIndex, columnWidths[i])
                true
            }
            headerRow.addView(cell)
        }

        adapter = GridAdapter(
            table = table,
            fieldIndices = columnFields,
            widths = columnWidths,
            indexWidth = indexW,
            rowHeight = dp(rowHeightDp),
            onClick = { record -> status.text = "Registro ${record + 1} de ${table.recordCount}" },
            onLongClick = { record -> showRowMenu(record) }
        )
        recycler.adapter = adapter
        updateStatus()
    }

    /**
     * Ajuste al contenido en una sola pasada: se leen como maximo 250
     * registros y se calcula el ancho de todas las columnas a la vez.
     */
    private fun measureFitWidths(density: Float): IntArray {
        val max = IntArray(columnFields.size) { i ->
            table.fields[columnFields[i]].name.length + 4
        }
        val limit = minOf(table.recordCount, 250)
        for (r in 0 until limit) {
            val rec = try { table.readRecord(r) } catch (e: Exception) { continue }
            columnFields.forEachIndexed { i, fieldIndex ->
                val t = table.text(rec, table.fields[fieldIndex])
                if (t.length > max[i]) max[i] = t.length
            }
        }
        return IntArray(columnFields.size) { i ->
            ((max[i] + 2) * 7 * density).toInt()
                .coerceIn((44 * density).toInt(), (260 * density).toInt())
        }
    }

    private fun measureWidth(field: DbfField, density: Float): Int {
        val base = when (field.type.uppercaseChar()) {
            'C' -> field.length * 8
            'D' -> 78
            'L' -> 38
            'M', 'G' -> 130
            'I', '+' -> 70
            'B', 'Y' -> 92
            'T', '@' -> 130
            else -> field.length * 8
        }
        return (base.coerceIn(40, 230) * density).toInt()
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

    private fun updateStatus() {
        val total = table.recordCount
        val shown = if (::adapter.isInitialized) adapter.itemCount else total
        val memoTxt = if (table.hasMemo) " · memo" else ""
        status.text = if (shown == total) "$total" else "$shown/$total"
        supportActionBar?.title = displayName
        supportActionBar?.subtitle = "${table.fields.size} campos$memoTxt"
    }

    private fun changeRowHeight(delta: Int) {
        rowHeightDp = (rowHeightDp + delta).coerceIn(22, 60)
        getSharedPreferences("dbfplus", MODE_PRIVATE).edit().putInt("row_height", rowHeightDp).apply()
        val selected = if (::adapter.isInitialized) adapter.selectedRecord() else -1
        rebuildGrid()
        if (selected >= 0) adapter.setSelected(selected)
        runFilter(filterText)
    }

    // ------------------------------------------------------------------ filtro

    private fun scheduleFilter(q: String) {
        filterText = q
        pendingFilter?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { runFilter(q) }
        pendingFilter = runnable
        handler.postDelayed(runnable, 300)
    }

    private fun runFilter(q: String) {
        val token = ++filterToken
        val conds = filterConditions
        val includeDeleted = showDeleted
        io.execute {
            try {
                val needle = q.trim().lowercase()

                // Camino rapido: sin texto ni condiciones solo hay que decidir
                // que registros estan borrados. No se lee el cuerpo de cada fila.
                if (needle.isEmpty() && conds.isEmpty()) {
                    val result = if (includeDeleted) {
                        IntArray(table.recordCount) { it }
                    } else {
                        val flags = table.deletedFlags()
                        var count = 0
                        for (flag in flags) if (!flag) count++
                        val visible = IntArray(count)
                        var k = 0
                        for (i in flags.indices) if (!flags[i]) visible[k++] = i
                        visible
                    }
                    postFilterResult(token, applyColumnSort(applyIndexOrder(result)))
                    return@execute
                }

                val out = ArrayList<Int>()
                for (i in 0 until table.recordCount) {
                    // Si el usuario siguio escribiendo, abandonamos esta busqueda.
                    if (token != filterToken) return@execute
                    if (!includeDeleted && table.isDeleted(i)) continue
                    val rec = try { table.readRecord(i) } catch (e: Exception) { continue }
                    if (conds.any { !it.matches(table, rec) }) continue
                    if (needle.isNotEmpty() && table.fields.none {
                            table.text(rec, it).lowercase().contains(needle)
                        }) continue
                    out.add(i)
                    if (needle.isNotEmpty() && out.size >= 3000) break
                }
                postFilterResult(token, applyColumnSort(applyIndexOrder(out.toIntArray())))
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Notify.error(this, "Error al filtrar: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    private fun postFilterResult(token: Int, result: IntArray) {
        runOnUiThread {
            if (token != filterToken || isFinishing || isDestroyed) return@runOnUiThread
            adapter.submit(result)
            updateStatus()
            if (pendingScroll >= 0) {
                recycler.scrollToPosition(pendingScroll.coerceIn(0, maxOf(adapter.itemCount - 1, 0)))
                pendingScroll = -1
            }
            val reveal = pendingReveal
            if (reveal != null) {
                val pos = adapter.positionOf(reveal)
                if (pos >= 0) {
                    recycler.scrollToPosition(pos)
                    adapter.setSelected(reveal)
                } else {
                    Notify.info(this, "El registro ${reveal + 1} está oculto por el filtro o borrado")
                }
                pendingReveal = null
            }
        }
    }

    /**
     * Reordena el resultado del filtro segun el indice activo. Los registros
     * que no estan en el indice (recien insertados) se dejan al final.
     */
    private fun applyIndexOrder(records: IntArray): IntArray {
        val order = indexOrder ?: return records
        if (order.isEmpty() || records.isEmpty()) return records
        val total = table.recordCount
        val wanted = BooleanArray(total)
        for (r in records) if (r in 0 until total) wanted[r] = true
        val included = BooleanArray(total)
        val out = IntArray(records.size)
        var k = 0
        for (r in order) {
            if (r in 0 until total && wanted[r] && !included[r]) {
                included[r] = true
                out[k++] = r
            }
        }
        for (r in records) {
            if (r in 0 until total && !included[r]) {
                included[r] = true
                out[k++] = r
            }
        }
        return if (k == out.size) out else out.copyOf(k)
    }

    /** Ordena los registros visibles por la columna tocada en el encabezado. */
    private fun applyColumnSort(records: IntArray): IntArray {
        val fieldIndex = sortField
        if (fieldIndex < 0 || fieldIndex >= table.fields.size || records.size < 2) return records
        val field = table.fields[fieldIndex]
        val numeric = field.type.uppercaseChar() in charArrayOf('N', 'F', 'I', 'B', 'Y')
        val keys = ArrayList<Pair<Int, String>>(records.size)
        for (record in records) {
            val text = try {
                table.text(table.readRecord(record), field).trim()
            } catch (_: Exception) {
                ""
            }
            keys.add(record to text)
        }
        keys.sortWith { a, b ->
            val cmp = if (numeric) {
                val na = a.second.toDoubleOrNull()
                val nb = b.second.toDoubleOrNull()
                when {
                    na != null && nb != null -> na.compareTo(nb)
                    na != null -> -1
                    nb != null -> 1
                    else -> a.second.compareTo(b.second, ignoreCase = true)
                }
            } else {
                a.second.compareTo(b.second, ignoreCase = true)
            }
            if (cmp != 0) cmp else a.first.compareTo(b.first)
        }
        val out = IntArray(keys.size) { keys[it].first }
        if (!sortAscending) out.reverse()
        return out
    }

    /** Muestra opciones para abrir o cerrar el ancho de una columna. */
    private fun showColumnWidthMenu(fieldIndex: Int, current: Int) {
        if (fieldIndex !in table.fields.indices) return
        val field = table.fields[fieldIndex]
        val density = resources.displayMetrics.density
        val options = listOf("Abrir más (ampliar)", "Cerrar más (reducir)", "Tamaño automático")
        Modal.choose(this, "Ancho de ${field.name}", options, "Cancelar") { which ->
            val step = (44 * density).toInt()
            val min = (44 * density).toInt()
            val max = (420 * density).toInt()
            when (which) {
                0 -> columnWidthOverrides[fieldIndex] = (current + step).coerceAtMost(max)
                1 -> columnWidthOverrides[fieldIndex] = (current - step).coerceAtLeast(min)
                else -> columnWidthOverrides.remove(fieldIndex)
            }
            rebuildGrid()
            runFilter(filterText)
        }
    }

    /** Toca una vez para ascendente y otra vez para descendente. */
    private fun toggleSort(fieldIndex: Int) {
        if (fieldIndex !in table.fields.indices) return
        if (sortField == fieldIndex) {
            sortAscending = !sortAscending
        } else {
            sortField = fieldIndex
            sortAscending = true
        }
        // El orden por columna reemplaza al del indice .ndx activo.
        activeIndex = null
        indexOrder = null
        indexStale = false
        rebuildGrid()
        runFilter(filterText)
        recycler.scrollToPosition(0)
    }

    private fun currentSelectedRecord(): Int? {
        val sel = if (::adapter.isInitialized) adapter.selectedRecord() else -1
        if (sel in 0 until table.recordCount) return sel
        return firstVisibleRecord()
    }

    private fun firstVisibleRecord(): Int? {
        val lm = recycler.layoutManager as? LinearLayoutManager ?: return null
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return null
        return adapter.recordAt(pos)
    }

    private fun goToRecord(index: Int) {
        if (index !in 0 until table.recordCount) {
            Notify.info(this, "No hay registros")
            return
        }
        val pos = adapter.positionOf(index)
        if (pos >= 0) {
            recycler.scrollToPosition(pos)
            adapter.setSelected(index)
            status.text = "Registro ${index + 1} de ${table.recordCount}"
        } else {
            pendingReveal = index
            search.setText("")
            filterConditions = emptyList()
            runFilter("")
        }
    }

    private fun move(delta: Int) {
        val current = currentSelectedRecord() ?: if (delta > 0) -1 else table.recordCount
        val next = (current + delta).coerceIn(0, table.recordCount - 1)
        goToRecord(next)
    }

    // ------------------------------------------------------------- registros

    private fun showRecordDialog(recordIndex: Int?) {
        val originalBytes = recordIndex?.let { idx ->
            try { table.readRecord(idx) } catch (e: Exception) { null }
        }
        RecordEditor(
            activity = this,
            table = table,
            recordIndex = recordIndex,
            onSaved = {
                if (recordIndex != null && originalBytes != null) {
                    undoStack.addLast(recordIndex to originalBytes.copyOf())
                    while (undoStack.size > UNDO_LIMIT) undoStack.removeFirst()
                }
                markDirty()
                runFilter(filterText)
            },
            onToggleDeleted = { index -> toggleDeleted(index) }
        ).show()
    }

    private fun undoLastEdit() {
        val last = undoStack.removeLastOrNull()
        if (last == null) {
            Notify.info(this, "Nada que deshacer")
            return
        }
        val (index, original) = last
        if (index !in 0 until table.recordCount) {
            Notify.error(this, "El registro ya no existe")
            return
        }
        io.execute {
            try {
                table.fields.forEach { f ->
                    val value = table.text(original, f)
                    table.setText(index, f, value)
                }
                table.flush()
                runOnUiThread {
                    markDirty()
                    runFilter(filterText)
                    Notify.ok(this, "Edición deshecha (registro ${index + 1})")
                }
            } catch (e: Exception) {
                runOnUiThread { Notify.error(this, "Error al deshacer: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun toggleDeleted(recordIndex: Int) {
        val wasDeleted = table.isDeleted(recordIndex)
        Modal.confirm(
            context = this,
            title = if (wasDeleted) "Recuperar registro" else "Borrar registro",
            message = if (wasDeleted) {
                "El registro ${recordIndex + 1} volverá a estar activo."
            } else {
                "El registro ${recordIndex + 1} se marcara como borrado. Puedes recuperarlo o compactar la tabla después."
            },
            confirmText = if (wasDeleted) "Recuperar" else "Borrar",
            destructive = !wasDeleted
        ) {
            table.setDeleted(recordIndex, !wasDeleted)
            table.flush()
            markDirty()
            runFilter(filterText)
            Notify.ok(this, if (wasDeleted) "Registro recuperado" else "Registro marcado como borrado")
        }
    }

    private fun showRowMenu(record: Int) {
        val deleted = table.isDeleted(record)
        val actions = ArrayList<String>()
        actions.add("Ver / editar registro")
        actions.add("Vista de formulario")
        actions.add("Copiar fila al portapapeles")
        actions.add("Copiar valor de campo")
        // Se ofrece aunque falte el .DBT/.FPT: al guardar se crea el archivo.
        if (table.hasMemoFields) actions.add("Ver / editar memo")
        actions.add(if (deleted) "Recuperar registro" else "Borrar registro")

        Modal.choose(this, "Registro ${record + 1}", actions, "Cancelar") { which ->
            when (actions[which]) {
                "Ver / editar registro" -> showRecordDialog(record)
                "Vista de formulario" -> FormViewDialog.show(this, table, record) {
                    markDirty()
                    runFilter(filterText)
                }
                "Copiar fila al portapapeles" -> copyRow(record)
                "Copiar valor de campo" -> chooseFieldToCopy(record)
                "Ver / editar memo" -> editMemo(record)
                else -> toggleDeleted(record)
            }
        }
    }

    private fun copyRow(record: Int) {
        try {
            val rec = table.readRecord(record)
            val text = columnFields.joinToString("\t") { i ->
                table.text(rec, table.fields[i])
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Fila ${record + 1}", text))
            Notify.ok(this, "Fila copiada")
        } catch (e: Exception) {
            Notify.error(this, "Error al copiar: ${Errors.humanize(e)}")
        }
    }

    private fun chooseFieldToCopy(record: Int) {
        val names = columnFields.map { table.fields[it].name }
        Modal.choose(this, "Copiar campo", names, "Cancelar") { which ->
            try {
                val fieldIndex = columnFields[which]
                val rec = table.readRecord(record)
                val text = table.text(rec, table.fields[fieldIndex])
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(table.fields[fieldIndex].name, text))
                Notify.ok(this, "Valor copiado")
            } catch (e: Exception) {
                Notify.error(this, "Error al copiar: ${Errors.humanize(e)}")
            }
        }
    }

    private fun editMemo(record: Int) {
        val memos = table.fields.withIndex()
            .filter { it.value.type.uppercaseChar() in charArrayOf('M', 'G') }
        if (memos.isEmpty()) {
            Notify.info(this, "La tabla no tiene campos memo")
            return
        }
        if (memos.size == 1) {
            showMemoEditor(record, memos[0].index)
        } else {
            Modal.choose(this, "Campo memo", memos.map { it.value.name }, "Cancelar") { which ->
                showMemoEditor(record, memos[which].index)
            }
        }
    }

    private fun showMemoEditor(record: Int, fieldIndex: Int) {
        val field = table.fields.getOrNull(fieldIndex) ?: return
        val current = try {
            table.text(table.readRecord(record), field)
        } catch (e: Exception) {
            ""
        }
        val input = UiKit.input(this, field.name, current, multiline = true)
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Memo · ${field.name}",
            message = "Registro ${record + 1}",
            content = input,
            positiveText = "Guardar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                try {
                    val saved = table.setText(record, field, input.editText?.text?.toString() ?: "")
                    if (!saved) {
                        Notify.error(this,
                            "No se pudo escribir el memo: revisa que la carpeta permita crear " +
                                ".DBT/.FPT"
                        )
                        return@show
                    }
                    table.flush()
                    markDirty()
                    runFilter(filterText)
                    dialog.dismiss()
                    Notify.ok(this, "Memo guardado")
                } catch (e: Exception) {
                    Notify.error(this, "Error: ${Errors.humanize(e)}")
                }
            }
        )
        UiKit.focus(input)
    }

    // ---------------------------------------------------------------- buscar

    private fun searchValue() {
        SearchDialog.showLocate(this, table) { criteria ->
            val from = (currentSelectedRecord() ?: -1) + 1
            io.execute {
                val found = SearchDialog.find(table, criteria, from)
                runOnUiThread {
                    if (found >= 0) {
                        reveal(found)
                        Notify.ok(this, "Encontrado en el registro ${found + 1}")
                    } else {
                        Notify.info(this, "No se encontró el valor")
                    }
                }
            }
        }
    }

    private fun replaceAll() {
        WordSearchDialog.showReplace(this, table) { criteria ->
            io.execute {
                val visible = if (criteria.onlyVisible) adapter.snapshot() else null
                val changed = WordSearchDialog.replaceAll(table, visible, criteria)
                table.flush()
                runOnUiThread {
                    markDirty()
                    runFilter(filterText)
                    Notify.ok(this, "Reemplazos realizados: $changed")
                }
            }
        }
    }

    private fun wordSearch() {
        WordSearchDialog.show(this, table) { fieldIndex, text ->
            val terms = text.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            io.execute {
                val results = ArrayList<WordResult>()
                for (i in 0 until table.recordCount) {
                    if (table.isDeleted(i)) continue
                    val rec = try { table.readRecord(i) } catch (e: Exception) { continue }
                    val fields = if (fieldIndex >= 0) intArrayOf(fieldIndex) else table.fields.indices.toList().toIntArray()
                    for (fi in fields) {
                        val f = table.fields.getOrNull(fi) ?: continue
                        if (f.type.uppercaseChar() !in charArrayOf('C', 'M', 'G')) continue
                        val value = table.text(rec, f)
                        val low = value.lowercase()
                        if (terms.all { low.contains(it) }) {
                            results.add(WordResult(i, f.name, value.take(160)))
                            break
                        }
                    }
                    if (results.size >= 500) break
                }
                runOnUiThread { showWordResults(results) }
            }
        }
    }

    private data class WordResult(val record: Int, val field: String, val text: String)

    private fun showWordResults(results: List<WordResult>) {
        if (results.isEmpty()) {
            Notify.info(this, "Sin coincidencias")
            return
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val dialog = Modal.show(
            context = this,
            title = "Resultados (${results.size})",
            content = UiKit.scroll(this, box),
            positiveText = "Cerrar"
        )
        results.forEach { result ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, UiKit.dp(this@TableActivity, 7), 0, UiKit.dp(this@TableActivity, 7))
                isClickable = true
                setOnClickListener {
                    dialog.dismiss()
                    reveal(result.record)
                }
            }
            row.addView(UiKit.label(this, "Registro ${result.record + 1} · ${result.field}", bold = true))
            row.addView(UiKit.secondary(this, result.text))
            box.addView(row)
            box.addView(UiKit.divider(this))
        }
    }

    private fun reveal(recordIndex: Int) {
        val pos = if (::adapter.isInitialized) adapter.positionOf(recordIndex) else -1
        if (pos >= 0) {
            recycler.scrollToPosition(pos)
            adapter.setSelected(recordIndex)
            status.text = "Registro ${recordIndex + 1} de ${table.recordCount}"
        } else {
            pendingReveal = recordIndex
            if (search.text.isNotEmpty()) search.setText("")
            if (filterConditions.isNotEmpty()) filterConditions = emptyList()
            runFilter("")
        }
    }

    private fun showFilter() {
        FilterDialog.show(this, table, filterConditions) { conditions ->
            filterConditions = conditions
            runFilter(filterText)
            if (conditions.isEmpty()) Notify.info(this, "Filtro quitado")
            else Notify.ok(this, "Filtro aplicado (${conditions.size} condiciones)")
        }
    }

    private fun clearFilter() {
        filterConditions = emptyList()
        runFilter(filterText)
        Notify.info(this, "Filtro quitado")
    }

    // ---------------------------------------------------------------- columnas

    private fun showColumns() {
        ColumnsDialog.show(this, table, visibleFields.copyOf()) { state ->
            visibleFields = state
            val editor = getSharedPreferences("dbfplus", MODE_PRIVATE).edit()
            state.forEachIndexed { i, value -> editor.putBoolean("col_${displayName}_$i", value) }
            editor.apply()
            rebuildGrid()
            runFilter(filterText)
        }
    }

    private fun gotoColumn() {
        if (columnFields.isEmpty()) return
        val names = columnFields.map { table.fields[it].name }
        Modal.choose(this, "Ir a columna", names, "Cancelar") { which ->
            var x = (38 * resources.displayMetrics.density).toInt()
            for (i in 0 until which) x += columnWidths[i]
            hscroll.smoothScrollTo(x, 0)
        }
    }

    // -------------------------------------------------------------- estructura

    private fun afterStructureChange() {
        markDirty()
        rebuildGrid()
        runFilter(filterText)
    }

    /** Estructura de la tabla: campos, tipo, longitud y posicion en el registro. */
    private fun showStructure() {
        val deleted = (0 until table.recordCount).count { table.isDeleted(it) }
        val text = buildString {
            appendLine("Archivo: ${table.fileName}")
            appendLine("Registros: ${table.recordCount} (borrados: $deleted)")
            appendLine("Cabecera: ${table.headerLength} bytes · Registro: ${table.recordLength} bytes")
            appendLine("Campos: ${table.fields.size}")
            appendLine()
            appendLine(pad("N°", 4) + pad("Campo", 14) + pad("Tipo", 14) + pad("Long", 6) + "Dec")
            appendLine("-".repeat(48))
            table.fields.forEachIndexed { index, field ->
                appendLine(
                    pad((index + 1).toString(), 4) +
                        pad(field.name, 14) +
                        pad("${field.type} ${field.typeName}", 14) +
                        pad(field.length.toString(), 6) +
                        field.decimals
                )
            }
            appendLine("-".repeat(48))
            appendLine("Total en el registro: ${table.fields.sumOf { it.length }} bytes")
        }
        StructureDialog.show(this, "Estructura · ${table.fileName}", "Campos, tipo y longitud", text)
    }

    private fun pad(text: String, width: Int): String = text.take(width).padEnd(width)

    private fun confirmPack() {
        Modal.confirm(
            context = this,
            title = "Compactar tabla",
            message = "Se eliminarán definitivamente los registros marcados como borrados.",
            confirmText = "Compactar",
            destructive = true
        ) {
            val removed = table.pack()
            markDirty()
            rebuildGrid()
            runFilter(filterText)
            Notify.ok(this, "$removed registros eliminados")
        }
    }

    private fun confirmZap() {
        Modal.confirm(
            context = this,
            title = "Vaciar tabla",
            message = "Se borrarán TODOS los registros y quedará solo la estructura. No se puede deshacer.",
            confirmText = "Vaciar",
            destructive = true
        ) {
            table.zap()
            markDirty()
            rebuildGrid()
            runFilter(filterText)
            Notify.ok(this, "Tabla vaciada")
        }
    }

    // ----------------------------------------------------------------- guardar

    private fun save(): Boolean {
        val uri = saveUri
        if (uri == null) {
            saveAs()
            return false
        }
        return try {
            contentResolver.openOutputStream(uri)?.use { it.write(table.bytes()) }
                ?: throw IllegalStateException("sin permiso de escritura")
            updateBackup()
            clearDirtyMarker()
            dirty = false
            Notify.ok(this, "Guardado en el archivo original")
            true
        } catch (e: Exception) {
            Notify.error(this, "No se pudo guardar: ${Errors.humanize(e)}")
            saveAs()
            false
        }
    }

    private fun saveAs() {
        saveAsLauncher.launch(displayName)
    }

    /** Marca que hay cambios sin guardar y deja una senal para recuperarlos. */
    private fun markDirty() {
        dirty = true
        try { dirtyMarker?.writeText("") } catch (_: Exception) { }
    }

    private fun clearDirtyMarker() {
        try { dirtyMarker?.delete() } catch (_: Exception) { }
    }

    /** Copia el estado actual como nueva referencia de "guardado". */
    private fun updateBackup() {
        try {
            table.flush()
            backupFile?.let { table.file.copyTo(it, overwrite = true) }
        } catch (_: Exception) { }
    }

    /**
     * Descarta los cambios: cierra la tabla, restaura la copia guardada y
     * la vuelve a abrir. Devuelve false si no habia copia disponible.
     */
    private fun restoreBackup(): Boolean {
        val backup = backupFile ?: return false
        if (!backup.exists()) return false
        return try {
            val working = table.file
            table.close()
            backup.copyTo(working, overwrite = true)
            clearDirtyMarker()
            table = DbfTable.open(working)
            dirty = false
            true
        } catch (e: Exception) {
            Notify.error(this, "No se pudo descartar los cambios: ${Errors.humanize(e)}")
            false
        }
    }

    /** Sale sin guardar: deja el archivo de trabajo como estaba al abrirlo. */
    private fun discardAndFinish() {
        try {
            val working = table.file
            table.close()
            backupFile?.takeIf { it.exists() }?.copyTo(working, overwrite = true)
        } catch (_: Exception) { }
        clearDirtyMarker()
        finish()
    }

    /** Recarga desde la copia guardada, descartando lo editado. */
    private fun reloadFromBackup() {
        if (!restoreBackup()) {
            rebuildGrid()
            runFilter(filterText)
            return
        }
        rebuildGrid()
        runFilter("")
        Notify.ok(this, "Tabla recargada desde el original")
    }

    /** "Recargar" avisa antes de tirar los cambios sin guardar. */
    private fun reloadTable() {
        if (!dirty) {
            rebuildGrid()
            runFilter(filterText)
            Notify.ok(this, "Recargado")
            return
        }
        Modal.show(
            context = this,
            title = "Recargar tabla",
            message = "Se descartarán los cambios que no has guardado y se volverá al último estado guardado.",
            positiveText = "Recargar",
            negativeText = "Cancelar",
            destructive = true,
            onPositive = { reloadFromBackup() }
        )
    }

    private fun confirmExit() {
        if (!dirty) {
            finish()
            return
        }
        Modal.show(
            context = this,
            title = "Cambios sin guardar",
            message = "¿Quieres guardar los cambios antes de salir? Si eliges 'No guardar' se perderá lo editado.",
            positiveText = "Guardar",
            neutralText = "No guardar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = { if (save()) finish() },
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

    // ------------------------------------------------------------ import/export

    private fun loadImport(uri: Uri) {
        io.execute {
            try {
                val name = queryName(uri) ?: "datos"
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext == "xlsx" || ext == "xlsm") {
                    val tmp = File(cacheDir, "import_${System.currentTimeMillis()}.xlsx")
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { input.copyTo(it) }
                        } ?: throw IllegalStateException("no se pudo leer el archivo")
                        val rows = com.dbfplus.android.io.XlsxReader.read(tmp)
                        runOnUiThread {
                            ImportCsvDialog.showRows(this, table, rows, "Excel · $name") { data, mapping, skip ->
                                importRows(data, mapping, skip)
                            }
                        }
                    } finally {
                        tmp.delete()
                    }
                } else if (ext == "xls") {
                    runOnUiThread {
                        Notify.error(this@TableActivity,
                            "El .xls antiguo no está soportado. Guarda el libro como .xlsx o CSV e inténtalo de nuevo.")
                    }
                } else {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("no se pudo leer el archivo")
                    val text = Exporters.decode(bytes)
                    runOnUiThread {
                        ImportCsvDialog.show(this, table, text) { rows, mapping, skipFirst ->
                            importRows(rows, mapping, skipFirst)
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { Notify.error(this@TableActivity, "Error al leer el archivo: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
            }
        } catch (_: Exception) { }
        return name ?: uri.lastPathSegment
    }

    private fun importRows(rows: List<List<String>>, mapping: IntArray, skipFirst: Boolean) {
        io.execute {
            try {
                var added = 0
                val start = if (skipFirst) 1 else 0
                val batch = ArrayList<Map<Int, String>>(256)
                for (r in start until rows.size) {
                    val row = rows[r]
                    val values = HashMap<Int, String>()
                    mapping.forEachIndexed { field, col ->
                        if (col >= 0 && col < row.size) values[field] = row[col]
                    }
                    if (values.isNotEmpty()) {
                        batch.add(values)
                        if (batch.size >= 256) {
                            added += table.appendRecords(batch)
                            batch.clear()
                        }
                    }
                }
                if (batch.isNotEmpty()) added += table.appendRecords(batch)
                table.flush()
                runOnUiThread {
                    markDirty()
                    rebuildGrid()
                    runFilter(filterText)
                    Notify.ok(this@TableActivity, "$added registros importados")
                }
            } catch (e: Exception) {
                runOnUiThread { Notify.error(this@TableActivity, "Error al importar: ${Errors.humanize(e)}") }
            }
        }
    }

    private fun chooseExport() {
        val formats = ExportFormat.values().toList()
        Modal.choose(this, "Exportar tabla", formats.map { it.label }, "Cancelar") { which ->
            val format = formats[which]
            pendingExport = format
            val base = displayName.substringBeforeLast('.')
            exportLauncher.launch("$base.${format.extension}")
        }
    }

    private fun printTable() {
        try {
            val manager = getSystemService(Context.PRINT_SERVICE) as PrintManager
            manager.print(displayName, TablePrintAdapter(this, table, columnFields, displayName), null)
        } catch (e: Exception) {
            Notify.error(this, "No se pudo imprimir: ${Errors.humanize(e)}")
        }
    }

    // ------------------------------------------------------------------- varios

    private fun showCounts() {
        val info = table.info()
        Modal.info(
            this,
            "Contar registros",
            "Totales: ${info.recordCount}\nActivos: ${info.activeRecords}\nBorrados: ${info.deletedRecords}\nVisibles con el filtro actual: ${adapter.itemCount}"
        )
    }

    // ------------------------------------------------------------- indices .ndx

    /** Archivos .ndx que acompanan a la tabla de trabajo. */
    private fun indexFiles(): List<File> {
        val file = table.file
        val base = file.nameWithoutExtension.lowercase()
        return file.parentFile?.listFiles()?.filter {
            it.isFile && it.nameWithoutExtension.startsWith(base, true) &&
                it.extension.equals("ndx", true)
        }?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    /** Campos que se pueden indexar (los memo y binarios no). */
    private fun indexableFields(): List<Int> =
        table.fields.indices.filter {
            table.fields[it].type.uppercaseChar() in setOf('C', 'N', 'F', 'D', 'L')
        }

    private fun createIndexDialog() {
        val fields = indexableFields()
        if (fields.isEmpty()) {
            Modal.info(this, "Crear índice", "Esta tabla no tiene campos que se puedan indexar.")
            return
        }
        val labels = fields.map { "${table.fields[it].name}  (${table.fields[it].type})" }
        Modal.choose(this, "Campo del índice", labels) { which ->
            askIndexOptions(fields[which])
        }
    }

    private fun askIndexOptions(fieldIndex: Int) {
        val field = table.fields[fieldIndex]
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val desc = android.widget.CheckBox(this).apply {
            text = "Orden descendente"
            setPadding(0, dp(6), 0, dp(6))
        }
        val unique = android.widget.CheckBox(this).apply {
            text = "Solo valores únicos"
            setPadding(0, dp(6), 0, dp(6))
        }
        box.addView(desc)
        box.addView(unique)

        Modal.show(
            context = this,
            title = "Crear índice .ndx",
            message = "Se creará un índice para el campo ${field.name}. " +
                "El índice se guarda junto a la copia de trabajo de la tabla.",
            content = box,
            positiveText = "Crear",
            negativeText = "Cancelar",
            onPositive = {
                val file = File(
                    table.file.parentFile,
                    table.file.nameWithoutExtension + "_" + safeName(field.name) + ".ndx"
                )
                try {
                    val keys = NdxIndex.create(
                        table = table,
                        fieldIndex = fieldIndex,
                        file = file,
                        descending = desc.isChecked,
                        unique = unique.isChecked
                    )
                    activateIndex(file)
                    Notify.ok(this, "Índice creado con $keys claves")
                } catch (e: Exception) {
                    Notify.error(this, "No se pudo crear el índice: ${Errors.humanize(e)}")
                }
            }
        )
    }

    private fun safeName(name: String): String =
        name.map { if (it.isLetterOrDigit() || it == '_') it else '_' }.joinToString("")

    private fun showIndexes() {
        val files = indexFiles()
        if (files.isEmpty()) {
            Modal.show(
                context = this,
                title = "Ver / usar índices",
                message = "Todavía no hay índices .ndx para esta tabla. " +
                    "Puedes crear uno con 'Crear índice...'.",
                positiveText = "Crear índice...",
                negativeText = "Cerrar",
                onPositive = { createIndexDialog() }
            )
            return
        }

        val items = files.map { file ->
            val header = try { NdxIndex.header(file) } catch (_: Exception) { null }
            val detail = when {
                header == null -> "índice no válido"
                header.descending -> "descendente"
                else -> "ascendente"
            }
            val mark = if (file == activeIndex) "  [activo]" else ""
            "${file.name}  ·  ${header?.expression ?: "?"}  ($detail)$mark"
        }
        Modal.choose(this, "Ver / usar índices", items) { which ->
            activateIndex(files[which])
        }
    }

    private fun activateIndex(file: File) {
        try {
            val header = NdxIndex.header(file)
                ?: throw IllegalStateException("el archivo no es un índice .ndx válido")
            val order = NdxIndex.order(file)
            if (!NdxIndex.verify(file)) {
                Notify.error(this, "El índice ${file.name} está dañado; se reconstruirá al reindexar")
            }
            activeIndex = file
            indexOrder = order
            indexStale = false
            sortField = -1
            rebuildGrid()
            runFilter(filterText)
            Notify.ok(
                this,
                "Ordenado por ${header.expression} (${if (header.descending) "desc" else "asc"})"
            )
        } catch (e: Exception) {
            Notify.error(this, "No se pudo usar el índice: ${Errors.humanize(e)}")
        }
    }

    private fun clearActiveIndex() {
        if (activeIndex == null) {
            Notify.info(this, "No hay un índice activo")
            return
        }
        activeIndex = null
        indexOrder = null
        indexStale = false
        runFilter(filterText)
        Notify.ok(this, "Orden de índice quitado")
    }

    private fun reindexIndexes() {
        val file = activeIndex ?: indexFiles().firstOrNull()
        if (file == null) {
            Modal.show(
                context = this,
                title = "Reindexar",
                message = "No hay índices .ndx que reconstruir.",
                positiveText = "Crear índice...",
                negativeText = "Cerrar",
                onPositive = { createIndexDialog() }
            )
            return
        }
        try {
            val header = NdxIndex.header(file)
                ?: throw IllegalStateException("el archivo no es un índice .ndx válido")
            val fieldIndex = table.fields.indexOfFirst {
                it.name.equals(header.expression, true)
            }
            if (fieldIndex < 0) {
                throw IllegalStateException("el campo ${header.expression} ya no existe")
            }
            val keys = NdxIndex.create(
                table = table,
                fieldIndex = fieldIndex,
                file = file,
                descending = header.descending,
                unique = header.unique
            )
            activateIndex(file)
            Notify.ok(this, "Índice reconstruido con $keys claves")
        } catch (e: Exception) {
            Notify.error(this, "No se pudo reindexar: ${Errors.humanize(e)}")
        }
    }

    private fun showAbout() {
        AboutDialog.show(this)
    }
}
