package com.dbfplus.android.ui

import android.app.DatePickerDialog
import android.content.res.Configuration
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfField
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.Calendar

/**
 * Modal de alta/edicion de un registro, construido sobre [Modal].
 * Usa TextInputLayout (colores del tema, claro/oscuro) y atajos por tipo:
 * fecha con calendario y logico con lista T/F/?. En horizontal se muestra
 * a dos columnas y con los ayudantes dentro del propio campo, para que el
 * dialogo tenga mas espacio util.
 */
class RecordEditor(
    private val activity: AppCompatActivity,
    private val table: DbfTable,
    private val recordIndex: Int?,
    private val onSaved: () -> Unit,
    private val onToggleDeleted: (Int) -> Unit
) {

    private val editors = ArrayList<Triple<DbfField, TextInputLayout, TextInputEditText>>()
    private val original: ByteArray? = recordIndex?.let { table.readRecord(it) }

    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()

    fun show() {
        val compact = activity.resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, if (compact) 0 else dp(2), 0, 0)
        }

        if (compact) {
            var row: LinearLayout? = null
            table.fields.forEachIndexed { index, field ->
                val view = fieldView(field, compact = true)
                view.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    bottomMargin = dp(4)
                    if (index % 2 == 1) marginStart = dp(8)
                }
                if (index % 2 == 0) {
                    row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    container.addView(row)
                }
                row?.addView(view)
            }
        } else {
            table.fields.forEach { field -> container.addView(fieldView(field, compact = false)) }
        }

        if (recordIndex != null && original != null) {
            val undoBtn = com.google.android.material.button.MaterialButton(activity).apply {
                text = "Deshacer cambios de este registro"
                setOnClickListener {
                    editors.forEach { (field, _, input) ->
                        input.setText(table.text(original, field))
                    }
                    Notify.info(activity, "Campos restaurados")
                }
            }
            container.addView(undoBtn)
        }

        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = ScrollView.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(container)
        }

        val subtitle = if (recordIndex == null) {
            "Nuevo registro · ${table.fields.size} campos"
        } else {
            "Registro ${recordIndex + 1} de ${table.recordCount} · ${table.fields.size} campos"
        }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = if (recordIndex == null) "Nuevo registro" else "Editar registro",
            message = subtitle,
            content = scroll,
            positiveText = "Guardar",
            negativeText = "Cancelar",
            neutralText = when {
                recordIndex == null -> null
                table.isDeleted(recordIndex) -> "Recuperar"
                else -> "Borrar"
            },
            cancelable = true,
            autoDismiss = false,
            onPositive = {
                if (save()) dialog.dismiss()
            },
            onNeutral = {
                if (recordIndex != null) {
                    dialog.dismiss()
                    onToggleDeleted(recordIndex)
                }
            }
        )
    }

    private fun fieldView(field: DbfField, compact: Boolean): TextInputLayout {
        val typeLabel = buildString {
            append(field.typeName)
            append(" · ")
            append(field.length)
            if (field.decimals > 0) append(",").append(field.decimals)
        }
        val extra = if (field.isAutoIncrement) " · automático" else ""
        val fullLabel = "$typeLabel$extra"
        val layout = TextInputLayout(activity).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            hint = if (compact) "${field.name}  ($fullLabel)" else field.name
            isHelperTextEnabled = !compact
            if (!compact) helperText = fullLabel
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            if (compact) minimumHeight = dp(52)
        }

        val input = TextInputEditText(layout.context).apply {
            val shown = original?.let { table.text(it, field) }
                ?: if (field.isAutoIncrement) {
                    table.nextAutoIncrement(table.fields.indexOf(field)).toString()
                } else ""
            setText(shown)
            isSingleLine = true
            if (compact) textSize = 14f
        }

        when (field.type.uppercaseChar()) {
            'M', 'G' -> {
                input.isSingleLine = false
                input.minLines = if (compact) 2 else 4
                input.maxLines = 9
                input.gravity = Gravity.TOP or Gravity.START
                input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                input.setPadding(0, dp(8), 0, dp(8))
            }
            'N', 'F', 'I', 'B', 'Y' -> {
                input.inputType = InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            'D' -> {
                input.inputType = InputType.TYPE_CLASS_DATETIME
                layout.setEndIconMode(TextInputLayout.END_ICON_CUSTOM)
                layout.setEndIconDrawable(R.drawable.ic_calendar)
                layout.setEndIconOnClickListener { pickDate(input) }
            }
            'L' -> {
                input.inputType = InputType.TYPE_NULL
                input.isCursorVisible = false
                layout.setEndIconMode(TextInputLayout.END_ICON_DROPDOWN_MENU)
                layout.setEndIconOnClickListener { pickLogical(input) }
                input.setOnClickListener { pickLogical(input) }
            }
            'T', '@' -> input.hint = "AAAA-MM-DD HH:MM:SS"
        }

        if (!field.isEditable) {
            layout.isEnabled = false
            if (!compact) {
                layout.helperText = "${layout.helperText} · " +
                    if (field.isAutoIncrement) "se calcula al insertar" else "solo lectura"
            }
        }

        layout.addView(input)
        if (field.isEditable) UiKit.highlightFocusedField(layout)
        editors.add(Triple(field, layout, input))
        return layout
    }

    private fun pickLogical(input: TextInputEditText) {
        val options = listOf("T · verdadero", "F · falso", "? · desconocido")
        Modal.choose(activity, "Valor lógico", options) { index ->
            input.setText(arrayOf("T", "F", "?")[index])
        }
    }

    private fun pickDate(input: TextInputEditText) {
        val calendar = Calendar.getInstance()
        val digits = input.text?.toString()?.filter { it.isDigit() } ?: ""
        if (digits.length == 8) {
            calendar.set(
                digits.substring(0, 4).toInt(),
                digits.substring(4, 6).toInt() - 1,
                digits.substring(6, 8).toInt()
            )
        }
        DatePickerDialog(
            activity,
            { _, year, month, day ->
                input.setText(String.format("%04d%02d%02d", year, month + 1, day))
            },
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH),
            calendar.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun save(): Boolean {
        var invalid = false
        editors.forEach { (field, layout, input) ->
            val error = if (field.isEditable) {
                field.validationError(input.text?.toString() ?: "")
            } else null
            layout.isErrorEnabled = error != null
            layout.error = error
            if (error != null) invalid = true
        }
        if (invalid) {
            Notify.error(activity, "Revisa los campos marcados")
            return false
        }
        return try {
            if (recordIndex == null) {
                val values = HashMap<Int, String>()
                editors.forEachIndexed { index, (field, _, input) ->
                    values[index] = if (field.isAutoIncrement) {
                        table.nextAutoIncrement(index).toString()
                    } else {
                        input.text?.toString() ?: ""
                    }
                }
                table.appendRecord(values)
            } else {
                val before = original ?: table.readRecord(recordIndex)
                editors.forEach { (field, _, input) ->
                    val now = input.text?.toString() ?: ""
                    if (field.isEditable && now != table.text(before, field)) {
                        table.setText(recordIndex, field, now)
                    }
                }
            }
            table.flush()
            onSaved()
            true
        } catch (e: Exception) {
            Notify.error(activity, "Error al guardar: ${Errors.humanize(e)}")
            false
        }
    }
}
