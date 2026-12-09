package com.dbfplus.android.ui

import android.app.DownloadManager
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfTable
import com.dbfplus.android.update.UpdateChecker
import com.dbfplus.android.update.UpdateInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var emptyState: LinearLayout
    private lateinit var recentBox: LinearLayout
    private lateinit var listRecent: ListView

    private val io = Executors.newSingleThreadExecutor()

    // --- Comprobador de actualizaciones ---
    private val updateHandler = Handler(Looper.getMainLooper())
    private var updateDownloadId = -1L
    private var updatePoll: Runnable? = null
    private var updateCheckToken = 0
    private var updateDialog: Dialog? = null

    private data class Recent(val name: String, val path: String, val uri: String)

    private val recents = mutableListOf<Recent>()

    /** URI que se esta abriendo desde otra app, para no repetirlo al recrear. */
    private var handlingUri: String? = null

    /**
     * Si el archivo llego por "Abrir con...", cerramos esta pantalla en cuanto
     * se abre la tabla: al volver atras el usuario regresa a la app de origen.
     */
    private var closeAfterOpen = false

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) { }
            importSingle(uri)
        }
    }

    private val openTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) { }
            chooseTableInTree(uri)
        }
    }

    private data class PendingMemo(
        val dest: File,
        val dir: File,
        val name: String,
        val saveUri: String,
        val sqlite: Boolean
    )

    private var pendingMemo: PendingMemo? = null

    /** Copia a mano el .dbt/.fpt elegido junto al DBF y sigue con la apertura. */
    private val openMemoFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = pendingMemo
        pendingMemo = null
        if (pending == null) return@registerForActivityResult
        if (uri == null) {
            completeImport(pending.dest, pending.saveUri, pending.name, pending.sqlite)
            return@registerForActivityResult
        }
        val base = pending.name.substringBeforeLast('.', pending.name)
        io.execute {
            val ext = queryName(uri)?.substringAfterLast('.', "")?.lowercase()
            val memoExt = if (ext == "dbt" || ext == "fpt") ext else memoExtensionFor(pending.dest)
            val copied = copyMemoStream(pending.dir, base, memoExt) {
                contentResolver.openInputStream(uri)
            }
            if (!copied) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Notify.error(this, "El memo está vacío o no se pudo leer")
                    }
                }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    completeImport(pending.dest, pending.saveUri, pending.name, pending.sqlite)
                }
            }
        }
    }

    /** Crea una base SQLite vacia en la carpeta que elija el usuario. */
    private val createSqlite = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) { }

        val name = safeFileName(queryName(uri) ?: "nueva_base.db3")
            .let { if (it.contains('.')) it else "$it.db3" }

        io.execute {
            try {
                val dir = newWorkDir()
                val dest = File(dir, name)
                val db = SQLiteDatabase.openOrCreateDatabase(dest, null)
                try {
                    // Una tabla minima para que la base no quede vacia y se
                    // pueda comprobar que se creo bien.
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS tabla (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nombre TEXT, fecha TEXT)"
                    )
                } finally {
                    db.close()
                }

                contentResolver.openOutputStream(uri)?.use { out ->
                    dest.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("sin permiso de escritura")

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    addRecent(Recent(name, dest.absolutePath, uri.toString()))
                    openSqlite(dest, uri.toString(), name)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showOpenError(name, "No se pudo crear la base: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_main)
        pendingToast?.let { msg -> Notify.info(this, msg); pendingToast = null }

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.overflowIcon?.setTint(android.graphics.Color.WHITE)

        emptyState = findViewById(R.id.emptyState)
        recentBox = findViewById(R.id.recentBox)
        listRecent = findViewById(R.id.listRecent)

        findViewById<Button>(R.id.btnOpenFile).setOnClickListener { pickFile() }
        findViewById<Button>(R.id.btnOpenFile2).setOnClickListener { pickFile() }
        findViewById<Button>(R.id.btnOpenFolder).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.btnOpenFolder2).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.btnNewDatabase).setOnClickListener { chooseNewDatabase() }
        findViewById<Button>(R.id.btnMySql)?.setOnClickListener { showMysqlDialog() }
        findViewById<Button>(R.id.btnMySql2)?.setOnClickListener { showMysqlDialog() }
        findViewById<Button>(R.id.btnNewDatabase2).setOnClickListener { chooseNewDatabase() }
        findViewById<Button>(R.id.btnClearRecents).setOnClickListener { confirmClearRecents() }

        listRecent.setOnItemClickListener { _, _, position, _ ->
            recents.getOrNull(position)?.let { openRecent(it) }
        }

        loadRecents()

        // Si nos han mandado un archivo (ACTION_VIEW), lo abrimos. Al recrearse
        // la pantalla no se repite: el archivo ya esta en la carpeta de trabajo.
        if (savedInstanceState == null) handleViewIntent(intent)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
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
            R.id.action_new_table -> {
                chooseNewDatabase()
                true
            }
            R.id.action_open_file -> { pickFile(); true }
            R.id.action_open_folder -> { pickFolder(); true }
            R.id.action_clear_recents -> { confirmClearRecents(); true }
            R.id.action_open_mysql -> { showMysqlDialog(); true }
            R.id.action_check_updates -> { checkForUpdates(); true }
            R.id.action_about -> { showAbout(); true }
            R.id.action_exit -> { confirmCloseApp(); true }
            R.id.action_theme_system -> { ThemePrefs.set(this, 0); pendingToast = "Tema: seguir al sistema"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_light -> { ThemePrefs.set(this, 1); pendingToast = "Tema: claro"; ThemePrefs.apply(this); item.isChecked = true; true }
            R.id.action_theme_dark -> { ThemePrefs.set(this, 2); pendingToast = "Tema: oscuro"; ThemePrefs.apply(this); item.isChecked = true; true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** Cierra la aplicacion desde la pantalla sin tabla abierta. */
    private fun confirmCloseApp() {
        Modal.confirm(
            this,
            "Cerrar aplicación",
            "Se cerrará DBFPlus. Los archivos abiertos ya están guardados.",
            confirmText = "Cerrar",
            destructive = true
        ) {
            finishAndRemoveTask()
        }
    }

    override fun onResume() {
        super.onResume()
        loadRecents()
    }

    /** Nueva llegada de "Abrir con..." mientras esta pantalla ya estaba abierta. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    override fun onDestroy() {
        updatePoll?.let { updateHandler.removeCallbacks(it) }
        updatePoll = null
        updateDialog?.dismiss()
        updateDialog = null
        super.onDestroy()
        io.shutdownNow()
    }

    // ------------------------------------------------------------- seleccion

    private fun pickFile() {
        openFile.launch(arrayOf("*/*"))
    }

    private fun pickFolder() {
        openTree.launch(null)
    }

    /**
     * Abre un archivo que otra app manda mostrar (ACTION_VIEW: "Abrir con...",
     * adjuntos...). Se copia a la carpeta de trabajo igual que con el selector,
     * porque el permiso de lectura del URI suele durar solo mientras vive esta
     * pantalla.
     */
    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (uri.toString() == handlingUri) return
        handlingUri = uri.toString()
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { }
        closeAfterOpen = true
        importSingle(uri)
    }

    /** Pregunta si la base nueva sera DBF o SQLite. */
    private fun chooseNewDatabase() {
        Modal.choose(
            this,
            "Crear base de datos nueva",
            listOf(
                "Tabla DBF (.dbf)",
                "Base SQLite (.db3 / .sqlite)"
            ),
            "Cancelar"
        ) { which ->
            if (which == 0) {
                startActivity(Intent(this, NewTableActivity::class.java))
            } else {
                val i = Intent(this, NewTableActivity::class.java)
                i.putExtra(NewTableActivity.EXTRA_SQLITE, true)
                startActivity(i)
            }
        }
    }

    private fun chooseTableInTree(treeUri: Uri) {
        val root = DocumentFile.fromTreeUri(this, treeUri)
        if (root == null) {
            Notify.error(this, "No se pudo abrir la carpeta")
            return
        }
        // Listar una carpeta SAF puede tardar (nube, SD): no bloqueamos la UI.
        io.execute {
            try {
                val files = root.listFiles()
                    .filter { it.isFile && (it.name?.endsWith(".dbf", true) == true || isSqlite(it.name ?: "")) }
                    .sortedBy { it.name?.lowercase() }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (files.isEmpty()) {
                        Notify.error(this, "La carpeta no contiene archivos .dbf, .db, .db3 o .sqlite")
                        return@runOnUiThread
                    }
                    val names = files.map { f ->
                        val n = f.name ?: "(sin nombre)"
                        if (isSqlite(n)) "$n   [SQLite]" else n
                    }
                    Modal.choose(this, "Elige una tabla", names, "Cancelar") { which ->
                        importFrom(root, files[which])
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) Notify.error(this, "Error al leer la carpeta: ${Errors.humanize(e)}")
                }
            }
        }
    }

    // --------------------------------------------------------------- importar

    private fun importSingle(uri: Uri) {
        io.execute {
            // El nombre se consulta al proveedor en segundo plano: algunos
            // (nube, adjuntos) tardan y no conviene bloquear la interfaz.
            val name = safeFileName(queryName(uri) ?: "tabla.dbf")
            try {
                val dir = newWorkDir()
                val dest = File(dir, name)
                contentResolver.openInputStream(uri)!!.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                // No nos fiamos solo de la extension: algunas apps guardan
                // SQLite como .db3 o con nombres sin extension.
                val sqlite = isSqliteFile(dest, name)
                if (sqlite) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        completeImport(dest, uri.toString(), name, true)
                    }
                    return@execute
                }
                // Un archivo suelto no da permiso sobre su carpeta, pero el memo
                // (.dbt/.fpt) suele estar junto al original: lo buscamos y copiamos
                // para que los campos memo no salgan vacios.
                val memo = copySiblingMemo(uri, dir, name)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (memo || !dbfHasMemoFields(dest)) {
                        completeImport(dest, uri.toString(), name, false)
                    } else {
                        askForMemo(dest, dir, name, uri.toString())
                    }
                }
            } catch (e: Exception) {
                closeAfterOpen = false
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showOpenError(name, "No se pudo copiar el archivo: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    private fun completeImport(dest: File, saveUri: String, name: String, sqlite: Boolean) {
        addRecent(Recent(name, dest.absolutePath, saveUri))
        val close = closeAfterOpen
        closeAfterOpen = false
        val opened = if (sqlite) openSqlite(dest, saveUri, name) else openTable(dest, saveUri, name)
        // Venimos de "Abrir con...": dejamos sola la tabla para que atras
        // devuelva al usuario a la app desde la que abrio el archivo.
        if (opened && close && !isFinishing && !isDestroyed) finish()
    }

    /** Avisa que el memo no viajo con el archivo y ofrece elegirlo a mano. */
    private fun askForMemo(dest: File, dir: File, name: String, saveUri: String) {
        Modal.show(
            this,
            "Falta el archivo memo",
            "«$name» tiene campos memo, pero su .DBT/.FPT no se pudo copiar porque " +
                "Android no da acceso a la carpeta al elegir un solo archivo.\n\n" +
                "Elige el archivo memo para ver y editar esos textos, o usa " +
                "«Abrir carpeta» para que se copie solo la próxima vez.",
            positiveText = "Elegir memo",
            negativeText = "Abrir sin memo",
            cancelable = false,
            onPositive = {
                pendingMemo = PendingMemo(dest, dir, name, saveUri, false)
                try {
                    openMemoFile.launch(arrayOf("*/*"))
                } catch (_: Exception) {
                    pendingMemo = null
                    completeImport(dest, saveUri, name, false)
                }
            },
            onNegative = {
                completeImport(dest, saveUri, name, false)
            }
        )
    }

    /**
     * Copia el .dbt/.fpt que este en la misma carpeta que el .dbf elegido.
     * Primero por ruta real, luego con un permiso de carpeta ya guardado y,
     * por ultimo, pidiendo al proveedor el hermano por su nombre.
     */
    private fun copySiblingMemo(uri: Uri, dir: File, name: String): Boolean {
        val base = name.substringBeforeLast('.', name)

        val local = localPathOf(uri)
        if (local != null) {
            findMemoFile(File(local).parentFile, base)?.let { memo ->
                if (copyMemoFile(memo, dir, base)) return true
            }
        }
        if (copyMemoFromTree(uri, dir, base)) return true
        if (copyMemoFromGuess(uri, dir, base)) return true
        // Ningun intento trajo el memo: quitamos cualquier resto vacio para que
        // no tape al memo real ni silencie el aviso de memo faltante.
        findMemoFile(dir, base)?.let { leftover ->
            if (leftover.length() == 0L) leftover.delete()
        }
        return false
    }

    private fun findMemoFile(dir: File?, base: String): File? {
        val files = dir?.listFiles() ?: return null
        return files.firstOrNull { f ->
            f.isFile &&
                f.name.substringBeforeLast('.', f.name).equals(base, true) &&
                (f.extension.equals("dbt", true) || f.extension.equals("fpt", true))
        }
    }

    private fun copyMemoFile(src: File, dir: File, base: String): Boolean =
        copyMemoStream(dir, base, src.extension.ifBlank { "dbt" }) { src.inputStream() }

    /**
     * Copia un memo a la carpeta de trabajo. Si queda vacio o falla la
     * lectura, borra el archivo: un memo vacio taparia al memo real.
     */
    private fun copyMemoStream(
        dir: File,
        base: String,
        ext: String,
        open: () -> java.io.InputStream?
    ): Boolean {
        val target = File(dir, "$base.$ext")
        return try {
            val input = open() ?: return false
            input.use { i ->
                target.outputStream().use { o -> i.copyTo(o) }
            }
            if (target.length() > 0L) {
                true
            } else {
                target.delete()
                false
            }
        } catch (_: Exception) {
            target.delete()
            false
        }
    }

    /** Ruta real del documento si el proveedor es el almacenamiento externo. */
    private fun localPathOf(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        if (uri.authority != "com.android.externalstorage.documents") return null
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            return null
        }
        val volume = docId.substringBefore(':', "")
        val relative = docId.substringAfter(':', "")
        if (volume.isBlank() || relative.isBlank()) return null
        val root = if (volume.equals("primary", true)) "/storage/emulated/0" else "/storage/$volume"
        return "$root/$relative"
    }

    /**
     * Usa un permiso de carpeta ya concedido ("Abrir carpeta") si cubre el
     * archivo, aunque este quede en una subcarpeta del arbol permitido.
     */
    private fun copyMemoFromTree(uri: Uri, dir: File, base: String): Boolean {
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            return false
        }
        if (!docId.contains('/')) return false
        contentResolver.persistedUriPermissions.forEach { perm ->
            if (!perm.isReadPermission) return@forEach
            val tree = perm.uri
            if (tree.authority != uri.authority) return@forEach
            try {
                val treeId = DocumentsContract.getTreeDocumentId(tree)
                if (docId == treeId || !docId.startsWith("$treeId/")) return@forEach
                val relative = docId.substring(treeId.length + 1)
                val parentPath = relative.substringBeforeLast('/', "")
                val parentId = if (parentPath.isEmpty()) {
                    treeId
                } else {
                    findSubFolder(tree, treeId, parentPath) ?: return@forEach
                }
                if (copyMemoInTreeFolder(tree, parentId, dir, base)) return true
            } catch (_: Exception) { }
        }
        return false
    }

    private fun findSubFolder(tree: Uri, rootId: String, relPath: String): String? {
        var current = rootId
        for (segment in relPath.split('/')) {
            if (segment.isEmpty()) continue
            var next: String? = null
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, current)
            contentResolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == segment) {
                        next = c.getString(0)
                        break
                    }
                }
            }
            current = next ?: return null
        }
        return current
    }

    private fun copyMemoInTreeFolder(tree: Uri, folderId: String, dir: File, base: String): Boolean {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
        contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            ),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val docName = c.getString(1) ?: continue
                val childId = c.getString(0) ?: continue
                val sameBase = docName.substringBeforeLast('.', docName).equals(base, true)
                val isMemo = docName.endsWith(".dbt", true) || docName.endsWith(".fpt", true)
                if (sameBase && isMemo) {
                    val ext = docName.substringAfterLast('.')
                    if (copyMemoStream(dir, base, ext) {
                            contentResolver.openInputStream(
                                DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                            )
                        }) return true
                }
            }
        }
        return false
    }

    /**
     * Intenta leer el memo hermano construyendo su URI. Algunos proveedores
     * (como el de almacenamiento externo) lo permiten; si no, devuelve false.
     */
    private fun copyMemoFromGuess(uri: Uri, dir: File, base: String): Boolean {
        if (uri.authority != "com.android.externalstorage.documents") return false
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            return false
        }
        val parent = docId.substringBeforeLast('/', "")
        if (parent.isEmpty()) return false
        for (ext in listOf("dbt", "DBT", "fpt", "FPT")) {
            try {
                val sibling = DocumentsContract.buildDocumentUri(uri.authority, "$parent/$base.$ext")
                if (copyMemoStream(dir, base, ext) { contentResolver.openInputStream(sibling) }) {
                    return true
                }
            } catch (_: Exception) { }
        }
        return false
    }

    /** Lee la cabecera DBF y dice si declara campos memo (M, G o P). */
    private fun dbfHasMemoFields(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(32)
            raf.readFully(head)
            val headerLen = (head[8].toInt() and 0xFF) or ((head[9].toInt() and 0xFF) shl 8)
            val desc = ByteArray(32)
            var pos = 32
            while (pos + 32 <= headerLen) {
                raf.seek(pos.toLong())
                raf.readFully(desc)
                if ((desc[0].toInt() and 0xFF) == 0x0D) return false
                val type = (desc[11].toInt() and 0xFF).toChar().uppercaseChar()
                if (type == 'M' || type == 'G' || type == 'P') return true
                pos += 32
            }
            false
        }
    } catch (_: Exception) {
        false
    }

    /** FoxPro/VFP usan .fpt; dBASE III/IV usan .dbt. */
    private fun memoExtensionFor(dbf: File): String = try {
        RandomAccessFile(dbf, "r").use { raf ->
            val version = raf.read()
            if (version in listOf(0x30, 0x31, 0x32, 0xF5, 0xFB, 0xFE)) "fpt" else "dbt"
        }
    } catch (_: Exception) {
        "dbt"
    }

    private fun importFrom(root: DocumentFile, doc: DocumentFile) {
        val name = safeFileName(doc.name ?: "tabla.dbf")
        val base = name.substringBeforeLast('.')
        io.execute {
            try {
                val dir = newWorkDir()
                val dest = File(dir, name)
                contentResolver.openInputStream(doc.uri)!!.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                val sqlite = isSqliteFile(dest, name)

                if (sqlite) {
                    // Copiamos tambien el diario WAL/SHM si existe, para no perder datos.
                    root.listFiles().filter { f ->
                        val fn = f.name ?: return@filter false
                        f.isFile && fn.startsWith(name, true) &&
                            (fn.endsWith("-wal", true) || fn.endsWith("-shm", true))
                    }.forEach { sibling ->
                        val mDest = File(dir, sibling.name!!)
                        contentResolver.openInputStream(sibling.uri)?.use { input ->
                            mDest.outputStream().use { input.copyTo(it) }
                        }
                    }
                } else {
                    // Copiamos el memo hermano (.dbt / .fpt) si existe.
                    root.listFiles().firstOrNull { f ->
                        val fn = f.name ?: return@firstOrNull false
                        f.isFile && fn.substringBeforeLast('.').equals(base, true) &&
                            (fn.endsWith(".dbt", true) || fn.endsWith(".fpt", true))
                    }?.let { memo ->
                        val mName = memo.name!!
                        val mDest = File(dir, mName)
                        contentResolver.openInputStream(memo.uri)?.use { input ->
                            mDest.outputStream().use { input.copyTo(it) }
                        }
                    }
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    addRecent(Recent(name, dest.absolutePath, doc.uri.toString()))
                    if (sqlite) openSqlite(dest, doc.uri.toString(), name)
                    else openTable(dest, doc.uri.toString(), name)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showOpenError(name, "No se pudo copiar el archivo: ${Errors.humanize(e)}")
                    }
                }
            }
        }
    }

    /** Evita que un nombre raro del proveedor SAF salga de la carpeta privada. */
    private fun safeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "tabla.dbf" }

    /** @return true si la tabla se abrio (o al menos se lanzo la pantalla). */
    private fun openTable(file: File, saveUri: String, name: String): Boolean {
        // Validamos aqui, con MainActivity viva, para que un archivo danado
        // muestre un modal en lugar de cerrar la pantalla de golpe.
        val problem = validateDbf(file)
        if (problem != null) {
            showOpenError(name, problem)
            return false
        }
        val i = Intent(this, TableActivity::class.java)
        i.putExtra(TableActivity.EXTRA_PATH, file.absolutePath)
        i.putExtra(TableActivity.EXTRA_SAVE_URI, saveUri)
        i.putExtra(TableActivity.EXTRA_NAME, name)
        startActivity(i)
        return true
    }

    /** @return true si la base se abrio (o al menos se lanzo la pantalla). */
    private fun openSqlite(file: File, saveUri: String, name: String): Boolean {
        val problem = validateSqlite(file)
        if (problem != null) {
            showOpenError(name, problem)
            return false
        }
        val i = Intent(this, SqliteActivity::class.java)
        i.putExtra(SqliteActivity.EXTRA_PATH, file.absolutePath)
        i.putExtra(SqliteActivity.EXTRA_SAVE_URI, saveUri)
        i.putExtra(SqliteActivity.EXTRA_NAME, name)
        startActivity(i)
        return true
    }

    private fun validateDbf(file: File): String? = try {
        DbfTable.open(file).close()
        null
    } catch (e: Exception) {
        Errors.humanize(e, "Formato DBF no reconocido")
    }

    private fun validateSqlite(file: File): String? = try {
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        db.close()
        null
    } catch (e: Exception) {
        Errors.humanize(e, "Formato SQLite no reconocido")
    }

    /** Aviso claro cuando el archivo elegido no se puede abrir. */
    private fun showOpenError(name: String, detail: String?) {
        if (isFinishing || isDestroyed) return
        Modal.show(
            this,
            "No se pudo abrir",
            buildString {
                append("\"$name\" no es un archivo compatible o está dañado.\n\n")
                append("Se admiten tablas DBF (dBASE III/IV, FoxPro/VFP) y bases SQLite (.db, .db3, .sqlite).")
                if (!detail.isNullOrBlank()) append("\n\nDetalle: $detail")
            },
            positiveText = "Entendido"
        )
    }

    private fun isSqlite(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext == "db" || ext == "db3" || ext == "sqlite" || ext == "sqlite3" ||
            ext == "s3db" || ext == "sl3"
    }

    /** Comprueba la firma real del archivo ("SQLite format 3"). */
    private fun looksLikeSqlite(file: File): Boolean = try {
        file.inputStream().use { input ->
            val magic = ByteArray(16)
            input.read(magic) == 16 &&
                String(magic, Charsets.US_ASCII) == "SQLite format 3\u0000"
        }
    } catch (_: Exception) {
        false
    }

    private fun isSqliteFile(file: File, name: String): Boolean =
        isSqlite(name) || looksLikeSqlite(file)

    private fun newWorkDir(): File {
        val root = File(filesDir, "tables")
        if (!root.exists()) root.mkdirs()
        val dir = File(root, System.currentTimeMillis().toString())
        dir.mkdirs()
        pruneWorkDirs(root)
        return dir
    }

    private fun pruneWorkDirs(root: File) {
        val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(15).forEach { runCatching { it.deleteRecursively() } }
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
            }
        } catch (_: Exception) {
            // Algunos proveedores no dejan leer metadatos aunque luego si el
            // archivo; en ese caso se usa el nombre que traiga el propio URI.
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    // --------------------------------------------------------------- recientes

    private fun loadRecents() {
        recents.clear()
        val raw = getSharedPreferences("dbfplus", MODE_PRIVATE).getString("recent", "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                recents.add(Recent(o.optString("name"), o.optString("path"), o.optString("uri")))
            }
        } catch (_: Exception) { }
        recents.removeAll { !File(it.path).exists() }

        if (recents.isEmpty()) {
            emptyState.visibility = LinearLayout.VISIBLE
            recentBox.visibility = LinearLayout.GONE
        } else {
            emptyState.visibility = LinearLayout.GONE
            recentBox.visibility = LinearLayout.VISIBLE
            val labels = recents.map {
                val kind = if (isSqliteFile(File(it.path), it.name)) "SQLite" else "DBF"
                "${it.name}\n$kind"
            }
            listRecent.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        }
    }

    private fun addRecent(r: Recent) {
        recents.removeAll { it.name == r.name && it.uri == r.uri }
        recents.add(0, r)
        saveRecents()
    }

    private fun saveRecents() {
        val arr = JSONArray()
        recents.take(15).forEach {
            arr.put(JSONObject().put("name", it.name).put("path", it.path).put("uri", it.uri))
        }
        getSharedPreferences("dbfplus", MODE_PRIVATE).edit().putString("recent", arr.toString()).apply()
    }

    private fun openRecent(r: Recent) {
        if (File(r.path).exists()) {
            val file = File(r.path)
            if (isSqliteFile(file, r.name)) openSqlite(file, r.uri, r.name)
            else openTable(file, r.uri, r.name)
        } else {
            Notify.error(this, "El archivo ya no existe")
            loadRecents()
        }
    }

    private fun confirmClearRecents() {
        if (recents.isEmpty()) {
            Notify.info(this, "No hay archivos recientes")
            return
        }
        Modal.confirm(
            this,
            "Limpiar recientes",
            "Se quitará la lista de archivos recientes. Los archivos originales no se borran.",
            confirmText = "Limpiar",
            destructive = true
        ) {
            clearRecents()
        }
    }

    private fun clearRecents() {
        recents.clear()
        getSharedPreferences("dbfplus", MODE_PRIVATE).edit().remove("recent").apply()
        loadRecents()
        Notify.ok(this, "Lista de recientes limpia")
    }

    private fun showAbout() {
        AboutDialog.show(this)
    }

    private fun toast(msg: String) = Notify.info(this, msg)

    /**
     * Pide los datos del servidor MySQL/MariaDB de la red y abre el explorador.
     * Si el usuario marca «Guardar datos de conexión», los campos se recuperan
     * la proxima vez desde las preferencias privadas de la app.
     */
    private fun showMysqlDialog() {
        val prefs = getSharedPreferences("dbfplus", MODE_PRIVATE)
        // Compatibilidad: las versiones anteriores guardaban host/puerto/base/
        // usuario/SSL sin casilla. Si ya existian, la casilla aparece marcada.
        val saved = prefs.getBoolean("mysql_save", prefs.contains("mysql_host"))
        val savedHost = if (saved) prefs.getString("mysql_host", "").orEmpty() else ""
        val savedPort = if (saved) prefs.getInt("mysql_port", 3306) else 3306
        val savedDb = if (saved) prefs.getString("mysql_db", "").orEmpty() else ""
        val savedUser = if (saved) prefs.getString("mysql_user", "").orEmpty() else ""
        val savedPass = if (saved) prefs.getString("mysql_pass", "").orEmpty() else ""
        val savedSsl = saved && prefs.getBoolean("mysql_ssl", false)

        val hostField = UiKit.input(this, "Servidor (IP o nombre)", savedHost)
        val portField = UiKit.input(this, "Puerto", savedPort.toString(), numeric = true)
        val dbField = UiKit.input(this, "Base de datos", savedDb)
        val userField = UiKit.input(this, "Usuario", savedUser)
        val passField = UiKit.input(this, "Contraseña", savedPass)
        passField.editText?.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        // Ojito para mostrar u ocultar la contraseña mientras se escribe.
        passField.endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_PASSWORD_TOGGLE
        passField.endIconContentDescription = "Mostrar u ocultar la contraseña"

        val sslSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Usar SSL (servidores en internet)"
            isChecked = savedSsl
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, UiKit.dp(this@MainActivity, 4))
        }

        val saveCheck = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
            text = "Guardar datos de conexión"
            isChecked = saved
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, UiKit.dp(this@MainActivity, 4))
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hostField)
            addView(portField)
            addView(dbField)
            addView(userField)
            addView(passField)
            addView(sslSwitch)
            addView(saveCheck)
            addView(UiKit.secondary(this@MainActivity,
                "Si marcas «Guardar datos de conexión», el servidor, puerto, base, usuario, " +
                    "contraseña y SSL se recordarán en este dispositivo para la próxima vez. " +
                    "Desmárcalo para no guardar nada."
            ))
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Conectar a MySQL",
            message = "Servidor de la red local",
            content = UiKit.scroll(this, box),
            positiveText = "Conectar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val host = hostField.editText?.text?.toString()?.trim().orEmpty()
                val portText = portField.editText?.text?.toString()?.trim().orEmpty()
                val database = dbField.editText?.text?.toString()?.trim().orEmpty()
                val user = userField.editText?.text?.toString()?.trim().orEmpty()
                val pass = passField.editText?.text?.toString().orEmpty()
                val port = portText.toIntOrNull()

                hostField.error = when {
                    host.isEmpty() -> "Indica el servidor (IP o nombre)"
                    host.any { it.isWhitespace() } -> "El servidor no puede tener espacios"
                    else -> null
                }
                portField.error =
                    if (port == null || port !in 1..65535) "Puerto inválido (1 a 65535)" else null
                dbField.error = if (database.isEmpty()) "Indica la base de datos" else null
                userField.error = if (user.isEmpty()) "Indica el usuario" else null
                if (host.isEmpty() || host.any { it.isWhitespace() } ||
                    port == null || port !in 1..65535 ||
                    database.isEmpty() || user.isEmpty()
                ) {
                    return@show
                }

                val ssl = sslSwitch.isChecked
                val editor = prefs.edit()
                if (saveCheck.isChecked) {
                    editor.putString("mysql_host", host)
                        .putInt("mysql_port", port)
                        .putString("mysql_db", database)
                        .putString("mysql_user", user)
                        .putString("mysql_pass", pass)
                        .putBoolean("mysql_ssl", ssl)
                        .putBoolean("mysql_save", true)
                } else {
                    editor.remove("mysql_host")
                        .remove("mysql_port")
                        .remove("mysql_db")
                        .remove("mysql_user")
                        .remove("mysql_pass")
                        .remove("mysql_ssl")
                        .putBoolean("mysql_save", false)
                }
                editor.apply()

                startActivity(MySqlActivity.intent(this, host, port, database, user, pass, ssl))
                dialog.dismiss()
            }
        )
    }

    // ------------------------------------------------------ actualizaciones

    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    /**
     * Consulta las Releases de GitHub en segundo plano con un modal animado.
     * Si hay una version mas nueva, ofrece descargarla con DownloadManager.
     */
    private fun checkForUpdates() {
        if (isFinishing || isDestroyed) return
        updateDialog?.dismiss()
        updateDialog = null
        val token = ++updateCheckToken
        val current = currentVersionName()

        val checking = UpdateDialogs.showChecking(this) {
            // Cancelado por el usuario (boton, atras o tocar fuera).
            if (token == updateCheckToken) {
                updateCheckToken++
                updateDialog = null
            }
        }
        updateDialog = checking

        io.execute {
            val result = runCatching { UpdateChecker.fetchLatest() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (token != updateCheckToken) return@runOnUiThread
                if (updateDialog === checking) updateDialog = null
                checking.dismiss()
                result.onSuccess { info ->
                    if (UpdateChecker.isNewer(info.version, current)) {
                        UpdateDialogs.showUpdateAvailable(this, current, info) {
                            startUpdateDownload(info)
                        }
                    } else {
                        UpdateDialogs.showNoUpdate(this, current)
                    }
                }.onFailure { e ->
                    if (e is UpdateChecker.NoReleaseException) {
                        UpdateDialogs.showNoRelease(this, current)
                    } else {
                        UpdateDialogs.showCheckError(this, Errors.humanize(e)) {
                            checkForUpdates()
                        }
                    }
                }
            }
        }
    }

    /**
     * Descarga el APK con DownloadManager y refresca un modal con el
     * porcentaje real. Al terminar ofrece abrir el instalador de Android.
     */
    private fun startUpdateDownload(info: UpdateInfo) {
        if (isFinishing || isDestroyed) return
        cancelUpdateDownload()

        val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (dir == null) {
            UpdateDialogs.showDownloadError(
                this,
                "No hay almacenamiento disponible para guardar la actualización."
            )
            return
        }

        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val fileName = "DBFPlusUnicornio-${info.version}.apk"
        val dest = File(dir, fileName)
        if (dest.exists()) dest.delete()

        val request = DownloadManager.Request(Uri.parse(info.apkUrl))
            .setTitle("DBFPlus ${info.version}")
            .setDescription("Descargando actualización")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            .setDestinationInExternalFilesDir(
                this,
                Environment.DIRECTORY_DOWNLOADS,
                fileName
            )

        updateDownloadId = try {
            dm.enqueue(request)
        } catch (e: Exception) {
            UpdateDialogs.showDownloadError(
                this,
                "No se pudo iniciar la descarga: ${Errors.humanize(e)}"
            )
            return
        }

        val progress = UpdateDialogs.showDownloadProgress(this, info.version) {
            cancelUpdateDownload()
        }
        updateDialog = progress.dialog
        pollUpdateDownload(dm, progress, dest, info)
    }

    private fun pollUpdateDownload(
        dm: DownloadManager,
        progress: UpdateDialogs.DownloadProgress,
        dest: File,
        info: UpdateInfo
    ) {
        val id = updateDownloadId
        if (id == -1L) return
        val runnable = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                var keep = true
                try {
                    dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                        if (!c.moveToFirst()) return@use
                        val status = c.getInt(
                            c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                        )
                        val done = c.getLong(
                            c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        )
                        val total = c.getLong(
                            c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        )
                        when (status) {
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                keep = false
                                updateDownloadId = -1L
                                progress.dialog.dismiss()
                                if (dest.exists()) {
                                    UpdateDialogs.showInstallReady(this@MainActivity, info.version) {
                                        installApk(dest)
                                    }
                                } else {
                                    UpdateDialogs.showDownloadError(
                                        this@MainActivity,
                                        "El archivo descargado no se encontró."
                                    )
                                }
                            }
                            DownloadManager.STATUS_FAILED -> {
                                keep = false
                                updateDownloadId = -1L
                                val reason = c.getInt(
                                    c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                                )
                                progress.dialog.dismiss()
                                UpdateDialogs.showDownloadError(
                                    this@MainActivity,
                                    UpdateDialogs.downloadReason(reason)
                                ) {
                                    startUpdateDownload(info)
                                }
                            }
                            else -> {
                                val percent = if (total > 0) {
                                    ((done * 100) / total).toInt().coerceIn(0, 100)
                                } else {
                                    0
                                }
                                progress.update(percent, done, total)
                            }
                        }
                    }
                } catch (_: Exception) {
                    keep = false
                    updateDownloadId = -1L
                    progress.dialog.dismiss()
                    UpdateDialogs.showDownloadError(
                        this@MainActivity,
                        "Se perdió el estado de la descarga."
                    )
                }
                if (keep) {
                    updateHandler.postDelayed(this, 500)
                } else {
                    updatePoll = null
                }
            }
        }
        updatePoll = runnable
        updateHandler.post(runnable)
    }

    private fun cancelUpdateDownload() {
        updatePoll?.let { updateHandler.removeCallbacks(it) }
        updatePoll = null
        if (updateDownloadId != -1L) {
            try {
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                    .remove(updateDownloadId)
            } catch (_: Exception) { }
            updateDownloadId = -1L
        }
    }

    /** Abre el instalador de Android con el APK descargado. */
    private fun installApk(file: File) {
        if (!file.exists()) {
            Notify.error(this, "El APK descargado no existe")
            return
        }
        // Android 8+ exige autorizar a la app para instalar apps desconocidas.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            Modal.confirm(
                this,
                "Permiso para instalar",
                "Android necesita que autorices a DBFPlus para instalar aplicaciones. " +
                    "Se abrirán los ajustes; activa «Permitir desde esta fuente» y vuelve a intentarlo.",
                confirmText = "Abrir ajustes"
            ) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    Notify.error(this, "No se pudieron abrir los ajustes: ${Errors.humanize(e)}")
                }
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Modal.info(
                this,
                "No se pudo instalar",
                "No se encontró un instalador de APK en el dispositivo: ${Errors.humanize(e)}"
            )
        }
    }

    companion object {
        var pendingToast: String? = null
    }
}

