package com.dbfplus.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.WindowInsetsCompat
import com.dbfplus.android.R
import com.google.android.material.card.MaterialCardView

/**
 * Avisos flotantes propios (sustituyen a Toast). Entran desde la derecha,
 * muestran icono, mensaje, boton de cierre y una barra de progreso que indica
 * el tiempo restante; al cerrarse salen con la animacion inversa.
 */
object Notify {

    enum class Kind { INFO, OK, ERROR, WARNING }

    // Colores del diseno de referencia.
    private const val COLOR_INFO = 0xFF1976D2.toInt()
    private const val COLOR_OK = 0xFF2E7D32.toInt()
    private const val COLOR_ERROR = 0xFFD32F2F.toInt()
    private const val COLOR_WARNING = 0xFFF0A500.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private var active: View? = null
    private var removeTask: Runnable? = null

    fun info(context: Context, message: String) = show(context, message, Kind.INFO)

    fun ok(context: Context, message: String) = show(context, message, Kind.OK)

    fun error(context: Context, message: String) = show(context, message, Kind.ERROR)

    fun warning(context: Context, message: String) = show(context, message, Kind.WARNING)

    fun show(context: Context, message: String, kind: Kind = Kind.INFO) {
        val activity = context.findActivity() ?: return
        if (activity.isFinishing) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed) return

        // La ventana con foco (un dialogo abierto, etc.) para quedar por encima.
        val dialogRoot = Modal.topOverlayRoot()?.takeIf { it.isAttachedToWindow } as? ViewGroup
        val root = dialogRoot
            ?: (activity.currentFocus?.rootView as? ViewGroup)
            ?: (activity.window?.decorView as? ViewGroup)
            ?: activity.findViewById<ViewGroup>(android.R.id.content)
            ?: return

        removeTask?.let { task ->
            handler.removeCallbacks(task)
            task.run()
        }

        val density = activity.resources.displayMetrics.density
        val view = LayoutInflater.from(activity).inflate(R.layout.view_toast, root, false)
        val card = view.findViewById<MaterialCardView>(R.id.toastCard)
        val text = view.findViewById<TextView>(R.id.toastText)
        val icon = view.findViewById<ImageView>(R.id.toastIcon)
        val close = view.findViewById<ImageButton>(R.id.toastClose)
        val progress = view.findViewById<View>(R.id.toastProgress)

        text.text = message
        val background = when (kind) {
            Kind.OK -> COLOR_OK
            Kind.ERROR -> COLOR_ERROR
            Kind.WARNING -> COLOR_WARNING
            Kind.INFO -> COLOR_INFO
        }
        card.setCardBackgroundColor(background)
        text.setTextColor(Color.WHITE)
        icon.setImageResource(
            when (kind) {
                Kind.OK -> R.drawable.ic_check_circle
                Kind.ERROR -> R.drawable.ic_error_circle
                Kind.WARNING -> R.drawable.ic_warning
                Kind.INFO -> R.drawable.ic_info
            }
        )
        icon.imageTintList = ColorStateList.valueOf(Color.WHITE)
        close.imageTintList = ColorStateList.valueOf(Color.WHITE)

        // Los avisos van arriba, debajo de la barra de estado, y por encima de todo.
        val insetsSource = dialogRoot ?: activity.window?.decorView
        val topInset = insetsSource?.rootWindowInsets?.let {
            WindowInsetsCompat.toWindowInsetsCompat(it)
                .getInsets(WindowInsetsCompat.Type.statusBars()).top
        } ?: 0
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP
            leftMargin = (16 * density).toInt()
            rightMargin = (16 * density).toInt()
            topMargin = topInset + (12 * density).toInt()
        }
        view.elevation = 100f * density
        root.addView(view, params)
        root.bringChildToFront(view)
        active = view

        val duration = if (kind == Kind.ERROR) 5000L else 4000L

        fun dismiss() {
            removeTask?.let { handler.removeCallbacks(it) }
            removeTask = null
            active = null
            progress.animate().cancel()
            val distance = (view.width.takeIf { it > 0 } ?: (320 * density).toInt()) * 1.2f
            view.animate()
                .translationX(distance)
                .alpha(0f)
                .setDuration(300)
                .setInterpolator(PathInterpolator(0.6f, -0.28f, 0.74f, 0.05f))
                .withEndAction { runCatching { root.removeView(view) } }
                .start()
        }

        close.setOnClickListener { dismiss() }
        view.isClickable = true
        view.setOnClickListener { dismiss() }

        // Entrada: desde la derecha, ligeramente fuera de pantalla.
        view.post {
            val distance = (view.width.takeIf { it > 0 } ?: (320 * density).toInt()) * 1.2f
            view.translationX = distance
            view.alpha = 0f
            view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(350)
                .setInterpolator(PathInterpolator(0.21f, 1.02f, 0.73f, 1f))
                .start()

            progress.pivotX = 0f
            progress.scaleX = 1f
            progress.animate()
                .scaleX(0f)
                .setDuration(duration)
                .start()
        }

        val task = Runnable { dismiss() }
        removeTask = task
        handler.postDelayed(task, duration)
    }
}
