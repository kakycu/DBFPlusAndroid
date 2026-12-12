package com.dbfplus.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.color.MaterialColors
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.core.graphics.ColorUtils

/** Utilidades pequenas compartidas por los dialogos de la app. */
object UiKit {

    /** Pinta de blanco todos los iconos del menu (fondo verde oscuro). */
    fun tintMenuIconsWhite(menu: android.view.Menu) {
        fun tint(m: android.view.Menu) {
            for (i in 0 until m.size()) {
                val item = m.getItem(i)
                item.icon?.setTint(android.graphics.Color.WHITE)
                item.subMenu?.let { tint(it) }
            }
        }
        tint(menu)
    }

    val TYPES = listOf('C', 'N', 'F', 'D', 'L', 'M', 'I', 'B', 'Y', 'T')
    val TYPE_LABELS = listOf(
        "C · Carácter", "N · Numérico", "F · Flotante", "D · Fecha", "L · Lógico",
        "M · Memo", "I · Entero", "B · Doble", "Y · Moneda", "T · Fecha/Hora"
    )

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** Alineacion de una columna DBF: numeros a la derecha, fechas al centro. */
    fun gravityForDbfType(type: Char): Int = when (type.uppercaseChar()) {
        'N', 'F', 'I', 'B', 'Y' -> Gravity.END or Gravity.CENTER_VERTICAL
        'D', 'T', 'L', '@' -> Gravity.CENTER
        else -> Gravity.START or Gravity.CENTER_VERTICAL
    }

    /** Alineacion de una columna SQLite segun su tipo declarado. */
    fun gravityForSqliteType(type: String): Int = when {
        type.contains("DATE", true) || type.contains("TIME", true) -> Gravity.CENTER
        type.contains("BOOL", true) -> Gravity.CENTER
        type.contains("BLOB", true) -> Gravity.CENTER
        Regex("(?i)(INT|REAL|FLOA|DOUB|NUM|DEC)").containsMatchIn(type) ->
            Gravity.END or Gravity.CENTER_VERTICAL
        else -> Gravity.START or Gravity.CENTER_VERTICAL
    }

    /** Da a un boton creado por codigo un icono descriptivo y un tamano legible. */
    fun decorateButton(
        button: MaterialButton,
        iconRes: Int,
        iconSizeDp: Int = 18,
        textSizeSp: Float = 14f
    ) {
        val context = button.context
        button.setIconResource(iconRes)
        button.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        button.iconSize = dp(context, iconSizeDp)
        button.iconPadding = dp(context, 5)
        button.textSize = textSizeSp
        button.minHeight = dp(context, 48)
        button.insetTop = 0
        button.insetBottom = 0
    }

    fun label(context: Context, text: String, bold: Boolean = false, small: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            textSize = if (small) 12f else 14f
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
            )
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun secondary(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(
            MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
    }

    fun section(context: Context, text: String): TextView = label(context, text, bold = true).apply {
        setPadding(0, dp(context, 10), 0, dp(context, 4))
    }

    fun divider(context: Context): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = dp(context, 4)
            bottomMargin = dp(context, 4)
        }
        setBackgroundColor(
            MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
        )
    }

    fun input(
        context: Context,
        hint: String,
        value: String = "",
        numeric: Boolean = false,
        multiline: Boolean = false
    ): TextInputLayout {
        val layout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            this.hint = hint
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 8) }
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(value)
            isSingleLine = !multiline
            if (multiline) {
                minLines = 3
                maxLines = 9
                gravity = Gravity.TOP or Gravity.START
            }
            inputType = when {
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                numeric -> InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                else -> InputType.TYPE_CLASS_TEXT
            }
        }
        layout.addView(edit)
        return layout
    }

    fun spinner(
        context: Context,
        hint: String,
        items: List<String>,
        selected: String? = null
    ): TextInputLayout {
        val layout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            this.hint = hint
            endIconMode = TextInputLayout.END_ICON_DROPDOWN_MENU
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 8) }
        }
        val auto = MaterialAutoCompleteTextView(layout.context).apply {
            inputType = InputType.TYPE_NULL
            isCursorVisible = false
            setAdapter(dropdownAdapter(context, items))
            if (items.isNotEmpty()) setText(selected ?: items.first(), false)
        }
        layout.addView(auto)
        return layout
    }

    /**
     * Adaptador para desplegables de seleccion. El AutoCompleteTextView filtra
     * la lista segun el texto que ya tiene escrito; como estos desplegables
     * traen la opcion actual seleccionada, el filtro ocultaba todas las demas
     * (por ejemplo solo dejaba ver "dBASE III" y "dBASE III con memo").
     * Este filtro devuelve siempre todas las opciones.
     */
    fun dropdownAdapter(context: Context, items: List<String>): ArrayAdapter<String> =
        AllItemsAdapter(context, items)

    private class AllItemsAdapter(
        context: Context,
        private val entries: List<String>
    ) : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, entries) {

        private val showAll = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults =
                FilterResults().apply {
                    values = entries
                    count = entries.size
                }

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                notifyDataSetChanged()
            }
        }

        override fun getFilter(): Filter = showAll
    }

    fun scroll(context: Context, content: View): ScrollView = ScrollView(context).apply {
        isFillViewport = false
        addView(content)
    }

    fun fieldLength(type: Char, requested: Int): Int = when (type.uppercaseChar()) {
        'D' -> 8
        'L' -> 1
        'I' -> 4
        'B', 'Y', 'T' -> 8
        'M' -> 10
        else -> requested
    }

    fun defaultLength(type: Char): Int = when (type.uppercaseChar()) {
        'D', 'B', 'Y', 'T' -> 8
        'L' -> 1
        'I' -> 4
        'M' -> 10
        else -> 30
    }

    fun typeOf(label: String): Char = TYPES[typeIndex(label)]

    fun typeIndex(label: String): Int = TYPE_LABELS.indexOf(label).let { if (it < 0) 0 else it }

    fun typeLabel(type: Char): String {
        val i = TYPES.indexOf(type.uppercaseChar())
        return if (i >= 0) TYPE_LABELS[i] else "Tipo $type"
    }

    /**
     * En la vista de formulario, el campo con el foco se rellena con el color
     * primario y el texto toma el color inverso; al salir vuelve al contorno.
     */
    fun highlightFocusedField(layout: TextInputLayout) {
        val edit = layout.editText ?: return
        val primary = MaterialColors.getColor(layout, com.google.android.material.R.attr.colorPrimary)
        val onPrimary = MaterialColors.getColor(layout, com.google.android.material.R.attr.colorOnPrimary)
        val onSurface = MaterialColors.getColor(layout, com.google.android.material.R.attr.colorOnSurface)
        val onSurfaceVariant = MaterialColors.getColor(
            layout, com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        layout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE)
        edit.setTextColor(onSurface)
        layout.setHintTextColor(ColorStateList.valueOf(onSurfaceVariant))
        edit.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                layout.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
                layout.boxBackgroundColor = primary
                edit.setTextColor(onPrimary)
                layout.setHintTextColor(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(onPrimary, 210))
                )
                // El cursor y la seleccion tambien cambian de color: sobre el
                // relleno primario un cursor primario seria invisible.
                edit.highlightColor = ColorUtils.setAlphaComponent(onPrimary, 70)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    edit.textCursorDrawable?.setTint(onPrimary)
                }
            } else {
                layout.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                layout.boxBackgroundColor = Color.TRANSPARENT
                edit.setTextColor(onSurface)
                layout.setHintTextColor(ColorStateList.valueOf(onSurfaceVariant))
                edit.highlightColor = ColorUtils.setAlphaComponent(primary, 60)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    edit.textCursorDrawable?.setTint(primary)
                }
            }
        }
    }

    /** Pone el foco y el cursor al final de un TextInputLayout. */
    fun focus(layout: TextInputLayout) {
        layout.editText?.requestFocus()
        layout.editText?.setSelection(layout.editText?.text?.length ?: 0)
    }

    fun editText(layout: TextInputLayout): TextInputEditText? = layout.editText as? TextInputEditText
}
