package com.dbfplus.android.ui

import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.dbf.DbfTable

/**
 * Dialogos de estructura: listado de campos con acciones (renombrar, cambiar
 * tipo, copiar, eliminar), alta de campo y cambio de tipo de tabla.
 */
object FieldDialogs {

    fun showStructure(activity: AppCompatActivity, table: DbfTable, onChanged: () -> Unit) {
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        table.fields.forEachIndexed { index, field ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    UiKit.dp(activity, 6), UiKit.dp(activity, 9),
                    UiKit.dp(activity, 6), UiKit.dp(activity, 9)
                )
                setBackgroundResource(selectable(activity))
                isClickable = true
                setOnClickListener {
                    chooseAction(activity, table, index, onChanged)
                }
            }
            row.addView(UiKit.label(activity, field.name, bold = true))
            row.addView(UiKit.secondary(activity,
                "${field.typeName} · ${field.length}" + if (field.decimals > 0) ",${field.decimals}" else ""
            ))
            box.addView(row)
            if (index < table.fields.lastIndex) box.addView(UiKit.divider(activity))
        }

        val scroll = UiKit.scroll(activity, box)
        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Estructura · ${table.fields.size} campos",
            message = "Toca un campo para renombrarlo, cambiar el tipo, copiarlo o eliminarlo.",
            content = scroll,
            positiveText = "Añadir campo",
            negativeText = "Cerrar",
            autoDismiss = false,
            onPositive = {
                dialog.dismiss()
                showAddField(activity, table, onChanged)
            }
        )
        limitHeight(activity, scroll)
    }

    private fun chooseAction(
        activity: AppCompatActivity,
        table: DbfTable,
        index: Int,
        onChanged: () -> Unit
    ) {
        val field = table.fields.getOrNull(index) ?: return
        val actions = listOf("Renombrar", "Cambiar tipo / tamaño", "Copiar campo", "Eliminar")
        Modal.choose(activity, "Campo ${field.name}", actions, "Cancelar") { which ->
            when (which) {
                0 -> showRename(activity, table, index, onChanged)
                1 -> showAlter(activity, table, index, onChanged)
                2 -> showCopy(activity, table, index, onChanged)
                3 -> confirmDelete(activity, table, index, onChanged)
            }
        }
    }

    fun showAddField(activity: AppCompatActivity, table: DbfTable, onChanged: () -> Unit) {
        val nameInput = UiKit.input(activity, "Nombre (máximo 10)")
        val typeSpinner = UiKit.spinner(activity, "Tipo", UiKit.TYPE_LABELS, UiKit.TYPE_LABELS[0])
        val lengthInput = UiKit.input(activity, "Longitud", "30", numeric = true)
        val decimalsInput = UiKit.input(activity, "Decimales", "0", numeric = true)

        typeSpinner.editText?.setOnFocusChangeListener { _, _ -> }
        typeSpinner.editText?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val type = UiKit.typeOf(s?.toString() ?: return)
                lengthInput.editText?.setText(UiKit.defaultLength(type).toString())
            }
        })

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameInput)
            addView(typeSpinner)
            addView(lengthInput)
            addView(decimalsInput)
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Añadir campo",
            message = "Se agregará al final. La tabla se reescribe completa.",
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
                    name.isEmpty() -> Notify.error(activity, "Escribe un nombre de campo")
                    name.length > 10 -> Notify.error(activity, "El nombre no puede pasar de 10 caracteres")
                    table.fields.any { it.name.equals(name, true) } ->
                        Notify.error(activity, "Ya existe un campo con ese nombre")
                    length !in 1..254 -> Notify.error(activity, "Longitud inválida (1 a 254)")
                    type in charArrayOf('N', 'F') && decimals !in 0 until length ->
                        Notify.error(activity, "Decimales inválidos")
                    else -> try {
                        table.addField(name, type, length, if (type in charArrayOf('N', 'F')) decimals else 0)
                        table.flush()
                        dialog.dismiss()
                        onChanged()
                        Notify.ok(activity, "Campo añadido")
                    } catch (e: Exception) {
                        Notify.error(activity, "Error: ${Errors.humanize(e)}")
                    }
                }
            }
        )
        UiKit.focus(nameInput)
    }

    fun showAlter(
        activity: AppCompatActivity,
        table: DbfTable,
        index: Int,
        onChanged: () -> Unit
    ) {
        val field = table.fields.getOrNull(index) ?: return
        val fieldNames = table.fields.map { "${it.name}  (${it.type} ${it.length})" }
        val fieldSpinner = UiKit.spinner(activity, "Campo", fieldNames,
            "${field.name}  (${field.type} ${field.length})")
        val typeSpinner = UiKit.spinner(activity, "Nuevo tipo", UiKit.TYPE_LABELS, UiKit.typeLabel(field.type))
        val lengthInput = UiKit.input(activity, "Nueva longitud", field.length.toString(), numeric = true)
        val decimalsInput = UiKit.input(activity, "Decimales", field.decimals.toString(), numeric = true)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldSpinner)
            addView(typeSpinner)
            addView(lengthInput)
            addView(decimalsInput)
            addView(UiKit.secondary(activity,
                "Se convierte el texto de todos los registros al nuevo tipo. Si el campo se achica, se recorta."
            ))
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Cambiar tipo de campo",
            content = box,
            positiveText = "Cambiar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val selected = fieldNames.indexOf(fieldSpinner.editText?.text?.toString())
                val type = UiKit.typeOf(typeSpinner.editText?.text?.toString() ?: "")
                val requested = lengthInput.editText?.text?.toString()?.toIntOrNull() ?: field.length
                val decimals = decimalsInput.editText?.text?.toString()?.toIntOrNull() ?: 0
                val length = UiKit.fieldLength(type, requested)
                when {
                    selected < 0 -> Notify.error(activity, "Elige un campo")
                    length !in 1..254 -> Notify.error(activity, "Longitud inválida (1 a 254)")
                    type in charArrayOf('N', 'F') && decimals !in 0 until length ->
                        Notify.error(activity, "Decimales inválidos")
                    else -> Modal.confirm(
                        activity,
                        "Reescribir tabla",
                        "Se convertirá el campo '${table.fields[selected].name}' en todos los registros. Puede tardar.",
                        "Convertir",
                        destructive = false
                    ) {
                        try {
                            table.alterField(selected, type, length, if (type in charArrayOf('N', 'F')) decimals else 0)
                            table.flush()
                            dialog.dismiss()
                            onChanged()
                            Notify.ok(activity, "Campo modificado")
                        } catch (e: Exception) {
                            Notify.error(activity, "Error: ${Errors.humanize(e)}")
                        }
                    }
                }
            }
        )
    }

    fun showRename(
        activity: AppCompatActivity,
        table: DbfTable,
        index: Int,
        onChanged: () -> Unit
    ) {
        val field = table.fields.getOrNull(index) ?: return
        val nameInput = UiKit.input(activity, "Nuevo nombre", field.name)

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Renombrar campo",
            message = "Campo actual: ${field.name}",
            content = nameInput,
            positiveText = "Renombrar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val name = nameInput.editText?.text?.toString()?.trim()?.uppercase() ?: ""
                when {
                    name.isEmpty() -> Notify.error(activity, "Escribe un nombre")
                    name.length > 10 -> Notify.error(activity, "Máximo 10 caracteres")
                    table.fields.any { it !== field && it.name.equals(name, true) } ->
                        Notify.error(activity, "Ya existe un campo con ese nombre")
                    else -> try {
                        table.renameField(index, name)
                        table.flush()
                        dialog.dismiss()
                        onChanged()
                        Notify.ok(activity, "Campo renombrado")
                    } catch (e: Exception) {
                        Notify.error(activity, "Error: ${Errors.humanize(e)}")
                    }
                }
            }
        )
        UiKit.focus(nameInput)
    }

    fun showCopy(
        activity: AppCompatActivity,
        table: DbfTable,
        index: Int,
        onChanged: () -> Unit
    ) {
        val field = table.fields.getOrNull(index) ?: return
        val nameInput = UiKit.input(activity, "Nombre del campo copia", "${field.name}_2".take(10))

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Copiar campo",
            message = "Se duplica '${field.name}' con sus datos.",
            content = nameInput,
            positiveText = "Copiar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val name = nameInput.editText?.text?.toString()?.trim()?.uppercase() ?: ""
                when {
                    name.isEmpty() -> Notify.error(activity, "Escribe un nombre")
                    name.length > 10 -> Notify.error(activity, "Máximo 10 caracteres")
                    table.fields.any { it.name.equals(name, true) } ->
                        Notify.error(activity, "Ya existe un campo con ese nombre")
                    else -> try {
                        table.copyField(index, name)
                        table.flush()
                        dialog.dismiss()
                        onChanged()
                        Notify.ok(activity, "Campo copiado")
                    } catch (e: Exception) {
                        Notify.error(activity, "Error: ${Errors.humanize(e)}")
                    }
                }
            }
        )
        UiKit.focus(nameInput)
    }

    private fun confirmDelete(
        activity: AppCompatActivity,
        table: DbfTable,
        index: Int,
        onChanged: () -> Unit
    ) {
        val field = table.fields.getOrNull(index) ?: return
        Modal.confirm(
            activity,
            "Eliminar campo",
            "Se eliminará '${field.name}' y sus datos en TODOS los registros. Esto reescribe el archivo.",
            "Eliminar",
            destructive = true
        ) {
            try {
                table.deleteField(index)
                table.flush()
                onChanged()
                Notify.ok(activity, "Campo eliminado")
            } catch (e: Exception) {
                Notify.error(activity, "Error: ${Errors.humanize(e)}")
            }
        }
    }

    fun showTableType(activity: AppCompatActivity, table: DbfTable, onChanged: () -> Unit) {
        val labels = listOf(
            "dBASE III  (0x03)" to 0x03,
            "dBASE III con memo  (0x83)" to 0x83,
            "dBASE IV  (0x04)" to 0x04,
            "dBASE IV con memo  (0x8B)" to 0x8B,
            "FoxPro 2.x con memo  (0xF5)" to 0xF5,
            "Visual FoxPro  (0x30)" to 0x30,
            "Visual FoxPro autoincremento  (0x31)" to 0x31
        )
        val current = labels.firstOrNull { it.second == table.version }?.first ?: labels[0].first
        val spinner = UiKit.spinner(activity, "Tipo de tabla", labels.map { it.first }, current)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(spinner)
            addView(UiKit.secondary(activity,
                "Solo cambia el byte de tipo de la cabecera. Úsalo si el archivo fue detectado mal; no convierte los datos."
            ))
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Tipo de tabla",
            content = box,
            positiveText = "Establecer",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                val selected = labels.indexOfFirst { it.first == spinner.editText?.text?.toString() }
                if (selected < 0) {
                    Notify.error(activity, "Elige un tipo")
                } else {
                    try {
                        table.setTableType(labels[selected].second)
                        table.flush()
                        dialog.dismiss()
                        onChanged()
                        Notify.ok(activity, "Tipo de tabla actualizado")
                    } catch (e: Exception) {
                        Notify.error(activity, "Error: ${Errors.humanize(e)}")
                    }
                }
            }
        )
    }

    private fun selectable(context: android.content.Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    private fun limitHeight(activity: AppCompatActivity, scroll: android.widget.ScrollView) {
        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.55).toInt()
        scroll.post {
            if (scroll.height > maxHeight) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxHeight }
                scroll.requestLayout()
            }
        }
    }
}
