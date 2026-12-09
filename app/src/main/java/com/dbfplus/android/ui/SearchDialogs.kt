package com.dbfplus.android.ui

import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.button.MaterialButton

/** Criterio de busqueda de "Buscar valor". fieldIndex -1 = todos los campos. */
data class LocateCriteria(
    val fieldIndex: Int,
    val value: String,
    val ignoreCase: Boolean,
    val partial: Boolean
)

object SearchDialog {

    fun showLocate(activity: AppCompatActivity, table: DbfTable, onSearch: (LocateCriteria) -> Unit) {
        val names = ArrayList<String>()
        names.add("Todos los campos")
        table.fields.forEach { names.add("${it.name}  (${it.type})") }

        val fieldSpinner = UiKit.spinner(activity, "Campo", names)
        val valueInput = UiKit.input(activity, "Valor a buscar")
        val ignoreCase = CheckBox(activity).apply { text = "Ignorar mayusculas"; isChecked = true }
        val partial = CheckBox(activity).apply { text = "Coincidencia parcial"; isChecked = true }

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldSpinner)
            addView(valueInput)
            addView(ignoreCase)
            addView(partial)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Buscar valor",
            content = box,
            positiveText = "Buscar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val value = valueInput.editText?.text?.toString()?.trim() ?: ""
                if (value.isEmpty()) {
                    Notify.error(activity, "Escribe un valor")
                } else {
                    val fieldIndex = names.indexOf(fieldSpinner.editText?.text?.toString()).let { it - 1 }
                    onSearch(LocateCriteria(fieldIndex, value, ignoreCase.isChecked, partial.isChecked))
                    dialog.dismiss()
                }
            }
        )
        UiKit.focus(valueInput)
    }

    /** Recorre la tabla y devuelve el primer registro que coincide. */
    fun find(table: DbfTable, criteria: LocateCriteria, from: Int = 0): Int {
        val needle = if (criteria.ignoreCase) criteria.value.lowercase() else criteria.value
        val start = if (from in 0 until table.recordCount) from else 0
        for (step in 0 until table.recordCount) {
            val i = (start + step) % table.recordCount
            if (table.isDeleted(i)) continue
            val rec = try { table.readRecord(i) } catch (e: Exception) { continue }
            val ok = if (criteria.fieldIndex in table.fields.indices) {
                matches(table.text(rec, table.fields[criteria.fieldIndex]), needle, criteria)
            } else {
                table.fields.any { matches(table.text(rec, it), needle, criteria) }
            }
            if (ok) return i
        }
        return -1
    }

    private fun matches(text: String, needle: String, criteria: LocateCriteria): Boolean {
        val hay = if (criteria.ignoreCase) text.lowercase() else text
        return if (criteria.partial) hay.contains(needle) else hay == needle
    }
}

/** Una condicion del filtro multiple. */
data class FilterCondition(val fieldIndex: Int, val op: String, val value: String) {

    fun matches(table: DbfTable, rec: ByteArray): Boolean {
        val f = table.fields.getOrNull(fieldIndex) ?: return true
        val text = table.text(rec, f)
        val a = text.trim()
        val b = value.trim()
        if (op == "está vacío") return a.isEmpty()
        if (op == "no está vacío") return a.isNotEmpty()

        val na = a.replace(',', '.').toDoubleOrNull()
        val nb = b.replace(',', '.').toDoubleOrNull()
        if (na != null && nb != null) {
            return when (op) {
                "=" -> na == nb
                "<>" -> na != nb
                ">" -> na > nb
                ">=" -> na >= nb
                "<" -> na < nb
                "<=" -> na <= nb
                else -> textContains(a, b)
            }
        }
        val x = a.lowercase()
        val y = b.lowercase()
        return when (op) {
            "=" -> x == y
            "<>" -> x != y
            ">" -> x > y
            ">=" -> x >= y
            "<" -> x < y
            "<=" -> x <= y
            "empieza por" -> x.startsWith(y)
            "termina en" -> x.endsWith(y)
            else -> x.contains(y)
        }
    }

    private fun textContains(a: String, b: String) = a.lowercase().contains(b.lowercase())

    fun describe(table: DbfTable): String {
        val name = table.fields.getOrNull(fieldIndex)?.name ?: "?"
        return if (op == "está vacío" || op == "no está vacío") "$name $op" else "$name $op \"$value\""
    }
}

/** Constructor de filtros con varias condiciones unidas por AND. */
object FilterDialog {

    private val OPS = listOf(
        "=", "<>", ">", ">=", "<", "<=",
        "contiene", "empieza por", "termina en", "está vacío", "no está vacío"
    )

    fun show(
        activity: AppCompatActivity,
        table: DbfTable,
        current: List<FilterCondition>,
        onApply: (List<FilterCondition>) -> Unit
    ) {
        val conditions = current.toMutableList()
        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        lateinit var dialog: android.app.Dialog

        fun render() {
            listBox.removeAllViews()
            if (conditions.isEmpty()) {
                listBox.addView(UiKit.secondary(activity, "Sin condiciones. Se muestran todos los registros."))
            }
            conditions.forEachIndexed { index, cond ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 2))
                }
                val text = UiKit.label(activity, cond.describe(table)).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    this.text = "Quitar"
                    UiKit.decorateButton(this, com.dbfplus.android.R.drawable.ic_delete, 17, 13f)
                    setOnClickListener {
                        conditions.removeAt(index)
                        render()
                    }
                }
                row.addView(text)
                row.addView(del)
                listBox.addView(row)
            }
        }

        fun addCondition() {
            editCondition(activity, table, null) { cond ->
                conditions.add(cond)
                render()
            }
        }

        render()

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(listBox)
            addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Añadir condicion"
                UiKit.decorateButton(this, com.dbfplus.android.R.drawable.ic_new, 18)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = UiKit.dp(activity, 8) }
                setOnClickListener { addCondition() }
            })
        }

        dialog = Modal.show(
            context = activity,
            title = "Filtrar tabla",
            message = "Se muestran los registros que cumplen TODAS las condiciones.",
            content = UiKit.scroll(activity, box),
            positiveText = "Aplicar filtro",
            neutralText = "Quitar filtro",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                onApply(conditions.toList())
                dialog.dismiss()
            },
            onNeutral = {
                onApply(emptyList())
                dialog.dismiss()
            }
        )
    }

    private fun editCondition(
        activity: AppCompatActivity,
        table: DbfTable,
        existing: FilterCondition?,
        onSave: (FilterCondition) -> Unit
    ) {
        val fieldNames = table.fields.map { "${it.name}  (${it.type})" }
        val fieldSpinner = UiKit.spinner(
            activity, "Campo", fieldNames,
            existing?.let { table.fields.getOrNull(it.fieldIndex)?.let { f -> "${f.name}  (${f.type})" } }
        )
        val opSpinner = UiKit.spinner(activity, "Operador", OPS, existing?.op)
        val valueInput = UiKit.input(activity, "Valor", existing?.value ?: "")

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldSpinner)
            addView(opSpinner)
            addView(valueInput)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Condicion",
            content = box,
            positiveText = "Aceptar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val fieldIndex = fieldNames.indexOf(fieldSpinner.editText?.text?.toString())
                val op = opSpinner.editText?.text?.toString() ?: "="
                val value = valueInput.editText?.text?.toString() ?: ""
                if (fieldIndex < 0) {
                    Notify.error(activity, "Elige un campo")
                } else if (value.isEmpty() && op != "está vacío" && op != "no está vacío") {
                    Notify.error(activity, "Escribe un valor")
                } else {
                    onSave(FilterCondition(fieldIndex, op, value))
                    dialog.dismiss()
                }
            }
        )
    }
}

object WordSearchDialog {

    fun show(activity: AppCompatActivity, table: DbfTable, onSearch: (Int, String) -> Unit) {
        val textFields = table.fields.withIndex()
            .filter { it.value.type.uppercaseChar() in charArrayOf('C', 'M', 'G') }
            .toList()
        if (textFields.isEmpty()) {
            Notify.info(activity, "La tabla no tiene campos de texto")
            return
        }
        val names = ArrayList<String>()
        names.add("Todos los campos de texto")
        textFields.forEach { names.add("${it.value.name}  (${it.value.type})") }

        val fieldSpinner = UiKit.spinner(activity, "Campo", names)
        val valueInput = UiKit.input(activity, "Palabra o frase")
        val hint = UiKit.secondary(activity, "Busca en todos los registros y muestra las coincidencias.")

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldSpinner)
            addView(valueInput)
            addView(hint)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Buscar palabra",
            content = box,
            positiveText = "Buscar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val value = valueInput.editText?.text?.toString()?.trim() ?: ""
                if (value.isEmpty()) {
                    Notify.error(activity, "Escribe una palabra")
                } else {
                    val index = names.indexOf(fieldSpinner.editText?.text?.toString())
                    val fieldIndex = if (index <= 0) -1 else textFields[index - 1].index
                    onSearch(fieldIndex, value)
                    dialog.dismiss()
                }
            }
        )
        UiKit.focus(valueInput)
    }

    /** Criterio de reemplazo masivo. fieldIndex -1 = todos los campos de texto. */
    data class ReplaceCriteria(
        val fieldIndex: Int,
        val find: String,
        val replacement: String,
        val ignoreCase: Boolean,
        val wholeWord: Boolean,
        val onlyVisible: Boolean
    )

    /** Dialogo de reemplazo masivo. Devuelve el criterio para que la actividad lo ejecute. */
    fun showReplace(activity: AppCompatActivity, table: DbfTable, onReplace: (ReplaceCriteria) -> Unit) {
        val textFields = table.fields.withIndex()
            .filter { it.value.type.uppercaseChar() in charArrayOf('C', 'M', 'G') }
            .toList()
        val names = ArrayList<String>()
        names.add("Todos los campos de texto")
        textFields.forEach { names.add("${it.value.name}  (${it.value.type})") }

        val fieldSpinner = UiKit.spinner(activity, "Campo", names)
        val findInput = UiKit.input(activity, "Texto a buscar")
        val replaceInput = UiKit.input(activity, "Reemplazar por")
        val ignoreCase = CheckBox(activity).apply { text = "Ignorar mayusculas"; isChecked = true }
        val wholeWord = CheckBox(activity).apply { text = "Palabra completa"; isChecked = false }
        val onlyVisible = CheckBox(activity).apply { text = "Solo registros visibles (filtrados)"; isChecked = false }

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldSpinner)
            addView(findInput)
            addView(replaceInput)
            addView(ignoreCase)
            addView(wholeWord)
            addView(onlyVisible)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Reemplazar en todos los registros",
            content = box,
            positiveText = "Reemplazar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val find = findInput.editText?.text?.toString() ?: ""
                if (find.isEmpty()) {
                    Notify.error(activity, "Escribe el texto a buscar")
                    return@show
                }
                val replacement = replaceInput.editText?.text?.toString() ?: ""
                val index = names.indexOf(fieldSpinner.editText?.text?.toString())
                val fieldIndex = if (index <= 0) -1 else textFields[index - 1].index
                onReplace(
                    ReplaceCriteria(
                        fieldIndex = fieldIndex,
                        find = find,
                        replacement = replacement,
                        ignoreCase = ignoreCase.isChecked,
                        wholeWord = wholeWord.isChecked,
                        onlyVisible = onlyVisible.isChecked
                    )
                )
                dialog.dismiss()
            }
        )
        UiKit.focus(findInput)
    }

    /** Ejecuta el reemplazo y devuelve cuantos campos se modificaron. */
    fun replaceAll(
        table: DbfTable,
        visible: IntArray?,
        criteria: ReplaceCriteria
    ): Int {
        var changed = 0
        val records = visible ?: IntArray(table.recordCount) { it }
        records.forEach { recIndex ->
            if (recIndex !in 0 until table.recordCount) return@forEach
            if (table.isDeleted(recIndex)) return@forEach
            val rec = try { table.readRecord(recIndex) } catch (e: Exception) { return@forEach }
            val fields = if (criteria.fieldIndex >= 0) {
                listOfNotNull(table.fields.getOrNull(criteria.fieldIndex))
            } else {
                table.fields.filter { it.type.uppercaseChar() in charArrayOf('C', 'M', 'G') }
            }
            fields.forEach { field ->
                val current = table.text(rec, field)
                val newValue = replaceIn(current, criteria)
                if (newValue != current) {
                    if (table.setText(recIndex, field, newValue)) changed++
                }
            }
        }
        return changed
    }

    private fun replaceIn(text: String, c: ReplaceCriteria): String {
        if (c.find.isEmpty()) return text
        val flags = if (c.ignoreCase) RegexOption.IGNORE_CASE else null
        val pattern = if (c.wholeWord) {
            "\\b" + Regex.escape(c.find) + "\\b"
        } else {
            Regex.escape(c.find)
        }
        val regex = if (flags != null) Regex(pattern, flags) else Regex(pattern)
        return regex.replace(text, c.replacement)
    }
}
