package com.dbfplus.android.ui

import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.dbf.DbfTable
import com.dbfplus.android.io.CsvReader
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout

/**
 * Asistente de importacion: detecta el separador del CSV (o recibe las filas
 * ya leidas de un XLSX), permite mapear cada columna del archivo a un campo
 * de la tabla y luego importa las filas.
 */
object ImportCsvDialog {

    fun show(
        activity: AppCompatActivity,
        table: DbfTable,
        text: String,
        onImport: (rows: List<List<String>>, mapping: IntArray, skipFirst: Boolean) -> Unit
    ) {
        val delimiter = CsvReader.detectDelimiter(text)
        val rows = CsvReader.parse(text, delimiter)
        if (rows.isEmpty()) {
            Notify.error(activity, "El archivo no tiene filas")
            return
        }
        val sep = if (delimiter == '\t') "TAB" else delimiter.toString()
        showRows(activity, table, rows, "CSV · separador '$sep'", onImport)
    }

    /** Version generica: recibe las filas ya extraidas (CSV, XLSX, ...). */
    fun showRows(
        activity: AppCompatActivity,
        table: DbfTable,
        rows: List<List<String>>,
        source: String,
        onImport: (rows: List<List<String>>, mapping: IntArray, skipFirst: Boolean) -> Unit
    ) {
        if (rows.isEmpty()) {
            Notify.error(activity, "El archivo no tiene filas")
            return
        }

        val first = rows.first()
        val hasHeader = first.any { it.isNotBlank() && it.toDoubleOrNull() == null }
        val columnCount = rows.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1
        val header = if (hasHeader) {
            List(columnCount) { i -> first.getOrElse(i) { "" } }
        } else {
            List(columnCount) { i -> "Columna ${i + 1}" }
        }

        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(UiKit.secondary(activity,
            "${rows.size} filas · ${header.size} columnas" + if (source.isBlank()) "" else " · $source"
        ))

        val skipFirst = CheckBox(activity).apply {
            this.text = "La primera fila contiene los títulos"
            isChecked = hasHeader
        }
        box.addView(skipFirst)
        box.addView(UiKit.section(activity, "Asignar columnas a los campos"))

        val mapping = IntArray(table.fields.size) { -1 }
        val spinners = ArrayList<TextInputLayout>()
        val optionSets = ArrayList<List<String>>()

        table.fields.forEach { field ->
            val options = ArrayList<String>()
            options.add("(no importar)")
            header.forEachIndexed { i, name ->
                options.add("${i + 1}. ${name.ifBlank { "Columna ${i + 1}" }}")
            }
            optionSets.add(options)
            val auto = header.indexOfFirst {
                CsvReader.normalize(it) == CsvReader.normalize(field.name)
            }
            val layout = TextInputLayout(activity).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                hint = "${field.name}  (${field.type} ${field.length})"
                endIconMode = TextInputLayout.END_ICON_DROPDOWN_MENU
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiKit.dp(activity, 6) }
            }
            val autoText = MaterialAutoCompleteTextView(layout.context).apply {
                inputType = InputType.TYPE_NULL
                isCursorVisible = false
                setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, options))
                setText(options[if (auto >= 0) auto + 1 else 0], false)
            }
            layout.addView(autoText)
            box.addView(layout)
            spinners.add(layout)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Importar datos",
            message = "Elige que columna del archivo alimenta cada campo.",
            content = UiKit.scroll(activity, box),
            positiveText = "Importar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                var any = false
                spinners.forEachIndexed { i, layout ->
                    val selected = layout.editText?.text?.toString() ?: ""
                    val optionIndex = optionSets[i].indexOf(selected)
                    mapping[i] = if (optionIndex <= 0) -1 else optionIndex - 1
                    if (mapping[i] >= 0) any = true
                }
                if (!any) {
                    Notify.error(activity, "Asigna al menos una columna")
                } else {
                    dialog.dismiss()
                    onImport(rows, mapping, skipFirst.isChecked)
                }
            }
        )
    }
}
