package com.dbfplus.android.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.dbfplus.android.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Sistema de modales propio: una sola tarjeta con titulo, mensaje, contenido
 * libre y hasta tres botones. Sustituye a AlertDialog en toda la app.
 */
object Modal {

    // Pila de raices de dialogos abiertos: los avisos flotantes se anaden a
    // la ultima para quedar siempre por encima de todo.
    private val dialogRoots = ArrayList<View>()

    fun topOverlayRoot(): View? = dialogRoots.lastOrNull()

    fun show(
        context: Context,
        title: CharSequence,
        message: CharSequence? = null,
        content: View? = null,
        positiveText: String? = "Aceptar",
        negativeText: String? = null,
        neutralText: String? = null,
        destructive: Boolean = false,
        cancelable: Boolean = true,
        autoDismiss: Boolean = true,
        onPositive: (() -> Unit)? = null,
        onNegative: (() -> Unit)? = null,
        onNeutral: (() -> Unit)? = null,
        showHeader: Boolean = true,
        onDismiss: (() -> Unit)? = null
    ): Dialog {
        val host = context.findActivity() ?: context
        val dialog = Dialog(host)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val view = LayoutInflater.from(dialog.context).inflate(R.layout.dialog_modal, null, false)
        dialog.setContentView(view)
        dialog.window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }

        val card = view.findViewById<MaterialCardView>(R.id.modalCard)
        val tvTitle = view.findViewById<TextView>(R.id.modalTitle)
        val tvMessage = view.findViewById<TextView>(R.id.modalMessage)
        val contentBox = view.findViewById<FrameLayout>(R.id.modalContent)
        val icon = view.findViewById<ImageView>(R.id.modalIcon)
        val close = view.findViewById<ImageButton>(R.id.modalClose)
        val btnPositive = view.findViewById<MaterialButton>(R.id.modalPositive)
        val btnNegative = view.findViewById<MaterialButton>(R.id.modalNegative)
        val btnNeutral = view.findViewById<MaterialButton>(R.id.modalNeutral)

        if (!showHeader) {
            view.findViewById<View>(R.id.modalHeader)?.visibility = View.GONE
        }

        // Tocar fuera de la tarjeta cierra el dialogo, igual que un AlertDialog.
        view.isClickable = true
        view.setOnClickListener { if (cancelable) dialog.dismiss() }
        card.isClickable = true

        card.setCardBackgroundColor(MaterialColors.getColor(card, com.google.android.material.R.attr.colorSurface))
        tvTitle.text = title
        tvTitle.setTextColor(MaterialColors.getColor(tvTitle, com.google.android.material.R.attr.colorOnSurface))

        // Cabecera: icono descriptivo segun el tipo de dialogo.
        val headerIcon = if (destructive) R.drawable.ic_delete else headerIconFor(title.toString())
        icon.setImageResource(headerIcon)
        val iconContainerAttr = if (destructive) {
            com.google.android.material.R.attr.colorErrorContainer
        } else {
            com.google.android.material.R.attr.colorPrimaryContainer
        }
        val iconAttr = if (destructive) {
            com.google.android.material.R.attr.colorOnErrorContainer
        } else {
            com.google.android.material.R.attr.colorOnPrimaryContainer
        }
        icon.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(icon, iconContainerAttr))
        icon.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(icon, iconAttr))

        // La X solo tiene sentido si el dialogo se puede cerrar sin decidir.
        close.visibility = if (cancelable) View.VISIBLE else View.GONE
        close.imageTintList = ColorStateList.valueOf(
            MaterialColors.getColor(close, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        close.setOnClickListener { dialog.dismiss() }

        if (message.isNullOrBlank()) {
            tvMessage.visibility = View.GONE
        } else {
            tvMessage.text = message
            tvMessage.visibility = View.VISIBLE
            tvMessage.setTextColor(
                MaterialColors.getColor(tvMessage, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }

        if (content != null) {
            contentBox.visibility = View.VISIBLE
            contentBox.removeAllViews()

            // Si el contenido no es desplazable lo envolvemos para que un
            // formulario largo nunca saque los botones fuera de la pantalla.
            val hostView = if (content is ScrollView) {
                content
            } else {
                ScrollView(content.context).apply {
                    isFillViewport = false
                    addView(content)
                }
            }
            val params = FrameLayout.LayoutParams(
                hostView.layoutParams?.width ?: ViewGroup.LayoutParams.MATCH_PARENT,
                hostView.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
            )
            contentBox.addView(hostView, params)
        }

        bindButton(dialog, btnPositive, positiveText, destructive, filled = true, autoDismiss, onPositive)
        bindButton(dialog, btnNegative, negativeText, false, filled = false, autoDismiss, onNegative)
        bindButton(dialog, btnNeutral, neutralText, false, filled = false, autoDismiss, onNeutral)

        // Los dialogos sin botones (por ejemplo una barra de progreso) no
        // necesitan el separador ni la franja inferior vacia.
        val hasButtons = !positiveText.isNullOrBlank() ||
            !negativeText.isNullOrBlank() ||
            !neutralText.isNullOrBlank()
        view.findViewById<View>(R.id.modalDivider)?.visibility =
            if (hasButtons) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.modalButtons)?.visibility =
            if (hasButtons) View.VISIBLE else View.GONE

        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.55f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            attributes = attributes.apply { windowAnimations = R.style.ModalAnimation }
        }
        // Funcion reutilizable para recalcular el ancho segun la orientacion
        // actual. Solo se llama a setLayout si el ancho cambia de verdad: ese
        // metodo provoca otro pase de layout y, sin la guarda, el listener se
        // volveria a disparar indefinidamente al rotar.
        val applySize: () -> Unit = {
            val dm = dialog.context.resources.displayMetrics
            val maxWidth = ((if (dm.widthPixels > dm.heightPixels) 760 else 520) * dm.density).toInt()
            val outer = (32 * dm.density).toInt()
            val width = minOf(dm.widthPixels - outer, maxWidth)
                .coerceAtLeast((280 * dm.density).toInt())
            val window = dialog.window
            if (window != null && window.attributes.width != width) {
                window.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
        dialog.setOnShowListener {
            applySize()
            setupKeyboardAware(view, card, contentBox, content != null)
        }
        // Reajusta el tamaño al rotar sin cerrar el modal.
        val layoutListener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (dialog.isShowing) applySize()
            }
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        dialog.show()
        dialogRoots.add(view)
        dialog.setOnDismissListener {
            view.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            dialogRoots.remove(view)
            onDismiss?.invoke()
        }
        return dialog
    }

    /**
     * Modal de progreso: titulo centrado y spinner indeterminado animado a la
     * izquierda, sin cabecera. Si se indica [cancelText] aparece un boton para
     * cancelar (atras y tocar fuera tambien invocan [onCancel]); si no, el
     * modal queda bloqueado hasta que el proceso termine.
     */
    fun showProgress(
        context: Context,
        title: CharSequence,
        message: CharSequence? = null,
        cancelText: String? = null,
        onCancel: (() -> Unit)? = null
    ): Dialog {
        val host = context.findActivity() ?: context
        val density = host.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val box = FrameLayout(host).apply { minimumHeight = dp(56) }
        val spinner = ProgressBar(host).apply { isIndeterminate = true }
        box.addView(
            spinner,
            FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER_VERTICAL or Gravity.START)
        )
        val label = TextView(host).apply {
            text = title
            textSize = 18f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
        }
        box.addView(
            label,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(40)
                marginEnd = dp(40)
            }
        )

        val dialog = show(
            context = host,
            title = "",
            message = message,
            content = box,
            positiveText = null,
            negativeText = cancelText,
            cancelable = cancelText != null,
            showHeader = false,
            onNegative = onCancel
        )
        // Cerrar con atras o tocando fuera de la tarjeta tambien cancela.
        if (cancelText != null) dialog.setOnCancelListener { onCancel?.invoke() }
        return dialog
    }

    /**
     * Mantiene el dialogo dentro del area visible cuando aparece el teclado:
     * aplica los insets del sistema/IME y limita la zona de contenido para que
     * el ScrollView pueda llegar hasta el ultimo campo.
     */
    private fun setupKeyboardAware(
        root: View,
        card: MaterialCardView,
        contentBox: FrameLayout,
        hasContent: Boolean
    ) {
        val density = root.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        fun refresh() {
            val available = root.height - root.paddingTop - root.paddingBottom
            val width = root.width - root.paddingLeft - root.paddingRight
            if (available <= 0 || width <= 0) return
            if (hasContent) {
                // Primero se mide con el alto disponible. Si el contenido no
                // cabe (horizontal o teclado abierto), la tarjeta ocupa todo
                // el alto y el contenido se lleva el espacio sobrante: asi la
                // cabecera y los botones siempre quedan visibles.
                val lp = contentBox.layoutParams as? LinearLayout.LayoutParams
                card.layoutParams = card.layoutParams.apply {
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                lp?.let {
                    it.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    it.weight = 0f
                    contentBox.layoutParams = it
                }
                card.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST)
                )
                if (card.measuredHeight >= available - dp(2)) {
                    card.layoutParams = card.layoutParams.apply { height = available }
                    if (lp != null) {
                        lp.height = 0
                        lp.weight = 1f
                        contentBox.layoutParams = lp
                    } else {
                        contentBox.layoutParams = contentBox.layoutParams.apply {
                            height = (available - dp(220)).coerceAtLeast(dp(72))
                        }
                    }
                }
                contentBox.requestLayout()
                card.requestLayout()
            } else {
                card.layoutParams = card.layoutParams.apply {
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                card.requestLayout()
            }
        }

        fun applyInsets(insets: WindowInsetsCompat) {
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = if (imeVisible) maxOf(bars.bottom, ime.bottom) else bars.bottom
            root.setPadding(dp(16), bars.top + dp(16), dp(16), bottom + dp(16))
            root.post { refresh() }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            applyInsets(insets)
            insets
        }
        root.post {
            val insets = ViewCompat.getRootWindowInsets(root)
            if (insets != null) applyInsets(insets) else refresh()
        }
    }

    fun confirm(
        context: Context,
        title: CharSequence,
        message: CharSequence,
        confirmText: String = "Aceptar",
        destructive: Boolean = false,
        onConfirm: () -> Unit
    ): Dialog = show(
        context = context,
        title = title,
        message = message,
        positiveText = confirmText,
        negativeText = "Cancelar",
        destructive = destructive,
        onPositive = onConfirm
    )

    fun info(context: Context, title: CharSequence, message: CharSequence): Dialog =
        show(context, title, message, positiveText = "Entendido")

    fun choose(
        context: Context,
        title: CharSequence,
        items: List<String>,
        negativeText: String? = "Cancelar",
        icons: List<Int?>? = null,
        onSelect: (Int) -> Unit
    ): Dialog {
        val host = context.findActivity() ?: context
        val box = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        val density = host.resources.displayMetrics.density
        val textColor = MaterialColors.getColor(box, com.google.android.material.R.attr.colorOnSurface)
        val lineColor = MaterialColors.getColor(box, com.google.android.material.R.attr.colorOutlineVariant)

        lateinit var dialog: Dialog
        items.forEachIndexed { index, item ->
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (52 * density).toInt()
                setPadding(
                    (16 * density).toInt(),
                    (4 * density).toInt(),
                    (12 * density).toInt(),
                    (4 * density).toInt()
                )
                setBackgroundResource(selectableItemBackground(host))
                isClickable = true
                setOnClickListener {
                    dialog.dismiss()
                    onSelect(index)
                }
            }
            icons?.getOrNull(index)?.let { iconRes ->
                row.addView(ImageView(host).apply {
                    setImageResource(iconRes)
                    contentDescription = null
                    imageTintList = ColorStateList.valueOf(
                        MaterialColors.getColor(
                            this,
                            com.google.android.material.R.attr.colorOnSurfaceVariant
                        )
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        (20 * density).toInt(),
                        (20 * density).toInt()
                    ).apply { marginEnd = (12 * density).toInt() }
                })
            }
            row.addView(TextView(host).apply {
                text = item
                textSize = 16f
                setTextColor(textColor)
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(ImageView(host).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(
                    MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                layoutParams = LinearLayout.LayoutParams(
                    (20 * density).toInt(),
                    (20 * density).toInt()
                ).apply { marginStart = (8 * density).toInt() }
            })
            box.addView(row)
            if (index < items.lastIndex) {
                box.addView(View(host).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1
                    ).apply {
                        marginStart = (16 * density).toInt()
                        marginEnd = (16 * density).toInt()
                    }
                    setBackgroundColor(lineColor)
                })
            }
        }

        val scroll = ScrollView(host).apply {
            isFillViewport = false
            addView(box)
        }
        dialog = show(
            context = host,
            title = title,
            content = scroll,
            positiveText = null,
            negativeText = negativeText
        )
        return dialog
    }

    private fun bindButton(
        dialog: Dialog,
        button: MaterialButton,
        text: String?,
        destructive: Boolean,
        filled: Boolean,
        autoDismiss: Boolean,
        action: (() -> Unit)?
    ) {
        if (text.isNullOrBlank()) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.text = text
        val iconTint = when {
            destructive -> MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnError)
            filled -> MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnPrimary)
            else -> MaterialColors.getColor(button, com.google.android.material.R.attr.colorPrimary)
        }
        if (destructive) {
            button.setBackgroundTintList(
                ColorStateList.valueOf(
                    MaterialColors.getColor(button, com.google.android.material.R.attr.colorError)
                )
            )
            button.setTextColor(
                MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnError)
            )
        }
        button.setIconResource(iconFor(text, filled))
        button.iconTint = ColorStateList.valueOf(iconTint)
        button.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        button.iconSize = UiKit.dp(button.context, 18)
        button.iconPadding = UiKit.dp(button.context, 6)
        button.setOnClickListener {
            // Un boton sin accion propia (por ejemplo "Cancelar" o "Cerrar")
            // siempre debe cerrar el dialogo, aunque el modal tenga
            // autoDismiss = false para proteger los botones que guardan.
            if (action == null) {
                dialog.dismiss()
                return@setOnClickListener
            }
            val ok = runSafely(button.context, action)
            if (ok && autoDismiss) dialog.dismiss()
        }
    }

    /** Elige un icono descriptivo a partir del texto del boton. */
    private fun iconFor(text: String, filled: Boolean): Int {
        val t = text.lowercase()
        return when {
            t.contains("cancel") || t.contains("cerrar") || t.contains("salir") -> R.drawable.ic_close
            t.contains("quitar filtro") || t.contains("limpiar") -> R.drawable.ic_filter_off
            t.contains("filtr") -> R.drawable.ic_filter
            t.contains("buscar") -> R.drawable.ic_search
            t.contains("eliminar") || t.contains("borrar") -> R.drawable.ic_delete
            t.contains("vaciar") -> R.drawable.ic_erase
            t.contains("compact") -> R.drawable.ic_compress
            t.contains("recuper") || t.contains("restaur") || t.contains("deshacer") -> R.drawable.ic_restore
            t.contains("guardar") -> R.drawable.ic_save
            t.contains("import") -> R.drawable.ic_import
            t.contains("export") -> R.drawable.ic_export
            t.contains("copiar") -> R.drawable.ic_copy
            t.contains("renombrar") || t.contains("cambiar") || t.contains("editar") -> R.drawable.ic_edit
            t.contains("ejecutar") -> R.drawable.ic_play
            t.contains("insertar") || t.contains("añadir") || t.contains("añadir") ||
                t.contains("nuevo") -> R.drawable.ic_new
            t.contains("aplicar") || t.contains("aceptar") || t.contains("entendido") ||
                t.contains("establecer") || t.contains("guardar") -> R.drawable.ic_check
            else -> if (filled) R.drawable.ic_check else R.drawable.ic_close
        }
    }

    /** Icono de la cabecera del modal, segun el titulo. */
    private fun headerIconFor(title: String): Int {
        val t = title.lowercase()
        return when {
            t.contains("borrar") || t.contains("eliminar") || t.contains("vaciar") -> R.drawable.ic_delete
            t.contains("compact") -> R.drawable.ic_compress
            t.contains("guardar") || t.contains("salvar") -> R.drawable.ic_save
            t.contains("buscar") -> R.drawable.ic_search
            t.contains("filtr") -> R.drawable.ic_filter
            t.contains("import") -> R.drawable.ic_import
            t.contains("export") -> R.drawable.ic_export
            t.contains("column") || t.contains("campo") || t.contains("estructura") -> R.drawable.ic_columns
            t.contains("formulario") || t.contains("registro") -> R.drawable.ic_form
            t.contains("tabla") || t.contains("sqlite") || t.contains("sql") -> R.drawable.ic_table
            t.contains("error") || t.contains("problema") || t.contains("no se pudo") -> R.drawable.ic_warning
            else -> R.drawable.ic_info
        }
    }

    private fun runSafely(context: Context, action: (() -> Unit)?): Boolean {
        if (action == null) return true
        return try {
            action()
            true
        } catch (e: Exception) {
            Notify.error(context, Errors.humanize(e, "Ha ocurrido un error"))
            false
        }
    }

    private fun selectableItemBackground(context: Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }
}

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
