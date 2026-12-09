package com.dbfplus.android.ui

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.R
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * "Vista de formulario": muestra un registro por pantalla con una cabecera
 * clara, navegacion con iconos y los campos en un area desplazable. Al cambiar
 * de registro avisa si hay cambios sin guardar.
 */
object FormViewDialog {

    fun show(activity: AppCompatActivity, table: DbfTable, startIndex: Int, onChanged: () -> Unit) {
        if (table.recordCount == 0) {
            Notify.info(activity, "La tabla está vacía")
            return
        }
        var current = startIndex.coerceIn(0, table.recordCount - 1)

        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val editors = ArrayList<Triple<com.dbfplus.android.dbf.DbfField, TextInputLayout, TextInputEditText>>()
        val fieldsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val compact = activity.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE

        // ---------------------------------------------------------- cabecera
        val counter = TextView(activity).apply {
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val fileName = TextView(activity).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val deletedBadge = TextView(activity).apply {
            text = "BORRADO"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(9), dp(4), dp(9), dp(4))
            setBackgroundResource(R.drawable.bg_form_badge)
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorError)
            )
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnError)
            )
            visibility = View.GONE
        }
        val headerText = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(counter)
            addView(fileName, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) })
        }
        val header = MaterialCardView(activity).apply {
            radius = dp(18).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer)
            )
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    dp(if (compact) 10 else 16),
                    dp(if (compact) 5 else 12),
                    dp(if (compact) 10 else 16),
                    dp(if (compact) 5 else 12)
                )
                addView(headerText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(deletedBadge)
            })
        }
        val colorProbe = TextView(activity)
        val onContainer = MaterialColors.getColor(
            colorProbe,
            com.google.android.material.R.attr.colorOnPrimaryContainer
        )
        counter.setTextColor(onContainer)
        fileName.setTextColor(onContainer)
        fileName.alpha = 0.75f

        // -------------------------------------------------------- navegacion
        val navCounter = TextView(activity).apply {
            textSize = if (compact) 12f else 14f
            gravity = Gravity.CENTER
            setPadding(dp(2), 0, dp(2), 0)
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }
        val nav = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(if (compact) 2 else 8), 0, dp(if (compact) 2 else 8))
        }
        val btnFirst = navButton(activity, R.drawable.ic_first_page, "Primer registro")
        val btnPrev = navButton(activity, R.drawable.ic_chevron_left, "Registro anterior")
        val btnNext = navButton(activity, R.drawable.ic_chevron_right, "Registro siguiente")
        val btnLast = navButton(activity, R.drawable.ic_last_page, "Último registro")
        nav.addView(btnFirst)
        nav.addView(btnPrev)
        nav.addView(navCounter, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(btnNext)
        nav.addView(btnLast)

        // ------------------------------------------------------------ campos
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (compact) {
                // Cabecera y navegacion en la misma fila: los campos se llevan
                // casi todo el alto disponible del modal.
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(header, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(btnFirst)
                    addView(btnPrev)
                    addView(navCounter)
                    addView(btnNext)
                    addView(btnLast)
                })
            } else {
                addView(header)
                addView(nav)
            }
            addView(fieldsBox)
        }

        fun render() {
            val index = current
            val rec = try { table.readRecord(index) } catch (e: Exception) { return }
            fieldsBox.removeAllViews()
            editors.clear()
            var rowLayout: LinearLayout? = null
            table.fields.forEachIndexed { index, field ->
                val layout = TextInputLayout(activity).apply {
                    boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                    hint = "${field.name}  (${field.type} ${field.length})"
                    layoutParams = if (compact) {
                        LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        ).apply {
                            bottomMargin = dp(6)
                            if (index % 2 == 1) marginStart = dp(8)
                        }
                    } else {
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    }
                }
                val input = TextInputEditText(layout.context).apply {
                    setText(table.text(rec, field))
                    textSize = if (compact) 14f else 15f
                    isSingleLine = field.type.uppercaseChar() !in charArrayOf('M', 'G')
                    if (!isSingleLine) {
                        minLines = if (compact) 2 else 3
                        maxLines = 8
                        gravity = Gravity.TOP or Gravity.START
                    }
                    isEnabled = field.isEditable
                }
                layout.addView(input)
                if (field.isEditable) UiKit.highlightFocusedField(layout)
                if (compact) {
                    if (index % 2 == 0) {
                        rowLayout = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        fieldsBox.addView(rowLayout)
                    }
                    rowLayout?.addView(layout)
                } else {
                    fieldsBox.addView(layout)
                }
                editors.add(Triple(field, layout, input))
            }
            counter.text = "Registro ${index + 1} de ${table.recordCount}"
            fileName.text = table.fileName
            val deleted = table.isDeleted(index)
            deletedBadge.visibility = if (deleted) View.VISIBLE else View.GONE
            navCounter.text = "${index + 1} / ${table.recordCount}"
            btnFirst.isEnabled = index > 0
            btnPrev.isEnabled = index > 0
            btnNext.isEnabled = index < table.recordCount - 1
            btnLast.isEnabled = index < table.recordCount - 1
            listOf(btnFirst, btnPrev, btnNext, btnLast).forEach {
                it.alpha = if (it.isEnabled) 1f else 0.35f
            }
        }

        fun hasUnsavedChanges(): Boolean {
            val rec = try { table.readRecord(current) } catch (e: Exception) { return false }
            return editors.any { (field, _, input) ->
                field.isEditable && (input.text?.toString() ?: "") != table.text(rec, field)
            }
        }

        fun moveTo(target: Int) {
            if (target !in 0 until table.recordCount || target == current) return
            if (hasUnsavedChanges()) {
                Modal.confirm(
                    activity,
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
        btnLast.setOnClickListener { moveTo(table.recordCount - 1) }

        Modal.show(
            context = activity,
            title = "Vista de formulario",
            content = UiKit.scroll(activity, root),
            positiveText = "Guardar",
            neutralText = "Deshacer",
            negativeText = "Cerrar",
            autoDismiss = false,
            onPositive = {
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
                } else {
                    try {
                        val index = current
                        editors.forEach { (field, _, input) ->
                            if (field.isEditable) {
                                table.setText(index, field, input.text?.toString() ?: "")
                            }
                        }
                        table.flush()
                        onChanged()
                        render()
                        Notify.ok(activity, "Registro guardado")
                    } catch (e: Exception) {
                        Notify.error(activity, "Error al guardar: ${Errors.humanize(e)}")
                    }
                }
            },
            onNeutral = {
                if (hasUnsavedChanges()) {
                    render()
                    Notify.info(activity, "Cambios descartados")
                } else {
                    Notify.info(activity, "No hay cambios pendientes")
                }
            }
        )
        render()
    }

    private fun navButton(activity: AppCompatActivity, iconRes: Int, description: String): ImageButton =
        ImageButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setImageResource(iconRes)
            contentDescription = description
            imageTintList = android.content.res.ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
            )
            val side = UiKit.dp(activity, 46)
            layoutParams = LinearLayout.LayoutParams(side, side)
            setPadding(UiKit.dp(activity, 11), UiKit.dp(activity, 11), UiKit.dp(activity, 11), UiKit.dp(activity, 11))
        }
}
