package com.dbfplus.android.ui

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File

/**
 * Crea una tabla DBF nueva: nombre, tipo de tabla y definicion de campos.
 * Es el equivalente al "New Table" de DBF Plus.
 */
class NewTableActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SQLITE = "sqlite"
    }

    private val fields = mutableListOf<DbfField>()
    private val sqliteFields = mutableListOf<Pair<String, String>>()
    private lateinit var fieldList: LinearLayout
    private lateinit var nameInput: TextInputEditText
    private lateinit var typeInput: MaterialAutoCompleteTextView
    private var isSqlite = false

    private val typeLabels = listOf(
        "dBASE III" to 0x03,
        "dBASE III con memo" to 0x83,
        "dBASE IV" to 0x04,
        "dBASE IV con memo" to 0x8B,
        "FoxPro 2.x con memo" to 0xF5,
        "Visual FoxPro" to 0x30
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_new_table)

        isSqlite = intent.getBooleanExtra(EXTRA_SQLITE, false)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.overflowIcon?.setTint(android.graphics.Color.WHITE)
        toolbar.setNavigationOnClickListener { finish() }
        if (isSqlite) toolbar.title = "Nueva base SQLite"

        fieldList = findViewById(R.id.fieldList)
        nameInput = findViewById(R.id.nameInput)
        typeInput = findViewById(R.id.typeInput)

        if (isSqlite) {
            findViewById<android.view.View>(R.id.typeLayout).visibility = android.view.View.GONE
            findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.nameLayout).hint = "Nombre del archivo (sin .db3)"
        } else {
            typeInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, typeLabels.map { it.first }))
            typeInput.setText(typeLabels[0].first, false)
        }

        findViewById<MaterialButton>(R.id.btnAddField).setOnClickListener { addField() }
        findViewById<MaterialButton>(R.id.btnCreate).setOnClickListener { create() }

        // Al girar la pantalla se recuperan el nombre, el tipo y los campos
        // que ya se habian agregado.
        savedInstanceState?.let { state ->
            val names = state.getStringArray("fieldNames")
            val types = state.getCharArray("fieldTypes")
            val lengths = state.getIntArray("fieldLengths")
            val decimals = state.getIntArray("fieldDecimals")
            if (names != null && types != null && lengths != null && decimals != null) {
                for (i in names.indices) {
                    if (i < types.size && i < lengths.size && i < decimals.size) {
                        fields.add(DbfField(names[i], types[i], lengths[i], decimals[i]))
                    }
                }
            }
            nameInput.setText(state.getString("fileName") ?: "")
            val savedType = state.getString("tableType")
            if (savedType != null && typeLabels.any { it.first == savedType }) {
                typeInput.setText(savedType, false)
            }
        }

        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("fileName", nameInput.text?.toString() ?: "")
        outState.putString("tableType", typeInput.text?.toString() ?: "")
        outState.putStringArray("fieldNames", fields.map { it.name }.toTypedArray())
        outState.putCharArray("fieldTypes", fields.map { it.type }.toCharArray())
        outState.putIntArray("fieldLengths", fields.map { it.length }.toIntArray())
        outState.putIntArray("fieldDecimals", fields.map { it.decimals }.toIntArray())
    }

    private fun addField() {
        val nameInput = UiKit.input(this, "Nombre (máximo 10)")
        val typeSpinner = UiKit.spinner(this, "Tipo", UiKit.TYPE_LABELS, UiKit.TYPE_LABELS[0])
        val lengthInput = UiKit.input(this, "Longitud", "30", numeric = true)
        val decimalsInput = UiKit.input(this, "Decimales", "0", numeric = true)

        typeSpinner.editText?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val type = UiKit.typeOf(s?.toString() ?: return)
                lengthInput.editText?.setText(UiKit.defaultLength(type).toString())
            }
        })

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameInput)
            addView(typeSpinner)
            addView(lengthInput)
            addView(decimalsInput)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = this,
            title = "Campo ${fields.size + 1}",
            content = box,
            positiveText = "Añadir",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val name = nameInput.editText?.text?.toString()?.trim()?.uppercase() ?: ""
                val type = UiKit.typeOf(typeSpinner.editText?.text?.toString() ?: "")
                val requested = lengthInput.editText?.text?.toString()?.toIntOrNull() ?: 30
                val decimals = decimalsInput.editText?.text?.toString()?.toIntOrNull() ?: 0
                val length = UiKit.fieldLength(type, requested)
                when {
                    name.isEmpty() -> Notify.error(this, "Escribe un nombre")
                    name.length > 10 -> Notify.error(this, "Máximo 10 caracteres")
                    fields.any { it.name.equals(name, true) } -> Notify.error(this, "Nombre repetido")
                    length !in 1..254 -> Notify.error(this, "Longitud inválida")
                    type in charArrayOf('N', 'F') && decimals !in 0 until length ->
                        Notify.error(this, "Decimales inválidos")
                    else -> {
                        fields.add(DbfField(name, type, length, if (type in charArrayOf('N', 'F')) decimals else 0))
                        dialog.dismiss()
                        render()
                    }
                }
            }
        )
        UiKit.focus(nameInput)
    }

    private fun render() {
        fieldList.removeAllViews()
        if (fields.isEmpty()) {
            fieldList.addView(UiKit.secondary(this, "Todavía no hay campos. Toca 'Añadir campo'."))
            return
        }
        fields.forEachIndexed { index, f ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, UiKit.dp(this@NewTableActivity, 6), 0, UiKit.dp(this@NewTableActivity, 6))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(UiKit.label(this, f.name, bold = true))
            info.addView(UiKit.secondary(this,
                "${f.typeName} · ${f.length}" + if (f.decimals > 0) ",${f.decimals}" else ""
            ))
            row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "Quitar"
                UiKit.decorateButton(this, com.dbfplus.android.R.drawable.ic_delete, 17, 13f)
                setOnClickListener {
                    fields.removeAt(index)
                    render()
                }
            })
            fieldList.addView(row)
            fieldList.addView(UiKit.divider(this))
        }
    }

    private fun create() {
        val base = nameInput.text?.toString()?.trim()?.ifEmpty { null } ?: run {
            Notify.error(this, "Escribe un nombre de archivo")
            return
        }
        if (fields.isEmpty()) {
            Notify.error(this, "Añade al menos un campo")
            return
        }
        val safe = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").removeSuffix(".dbf").removeSuffix(".DBF")
        if (safe.isBlank()) {
            Notify.error(this, "Nombre de archivo inválido")
            return
        }

        if (isSqlite) {
            try {
                val dir = File(filesDir, "tables/new_${System.currentTimeMillis()}")
                dir.mkdirs()
                val file = File(dir, "$safe.db3")
                val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
                try {
                    val defs = fields.map { f ->
                        val sqlType = when (f.type.uppercaseChar()) {
                            'I' -> "INTEGER"
                            'N', 'F' -> "REAL"
                            'B', 'Y' -> "REAL"
                            'L' -> "INTEGER"
                            'D', 'T' -> "TEXT"
                            'M' -> "TEXT"
                            else -> "TEXT"
                        }
                        "\"${f.name}\" $sqlType"
                    }
                    db.execSQL("CREATE TABLE IF NOT EXISTS \"tabla\" (${defs.joinToString(", ")})")
                } finally {
                    db.close()
                }

                val intent = Intent(this, SqliteActivity::class.java)
                intent.putExtra(SqliteActivity.EXTRA_PATH, file.absolutePath)
                intent.putExtra(SqliteActivity.EXTRA_NAME, file.name)
                startActivity(intent)
                finish()
            } catch (e: Exception) {
                Notify.error(this, "No se pudo crear: ${Errors.humanize(e)}")
            }
            return
        }

        var version = typeLabels[typeLabels.indexOfFirst { it.first == typeInput.text.toString() }].second
        if (fields.any { it.type.uppercaseChar() in charArrayOf('M', 'G', 'P') }) {
            version = when (version) {
                0x03 -> 0x83
                0x04 -> 0x8B
                else -> version
            }
        }

        try {
            val dir = File(filesDir, "tables/new_${System.currentTimeMillis()}")
            dir.mkdirs()
            val file = File(dir, "$safe.dbf")
            DbfTable.create(file, fields, version).close()

            val intent = Intent(this, TableActivity::class.java)
            intent.putExtra(TableActivity.EXTRA_PATH, file.absolutePath)
            intent.putExtra(TableActivity.EXTRA_NAME, file.name)
            startActivity(intent)
            finish()
        } catch (e: Exception) {
            Notify.error(this, "No se pudo crear: ${Errors.humanize(e)}")
        }
    }
}
