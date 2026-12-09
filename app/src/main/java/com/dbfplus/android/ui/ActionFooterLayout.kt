package com.dbfplus.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import com.dbfplus.android.R
import com.google.android.material.button.MaterialButton
import java.util.Collections
import java.util.WeakHashMap

/**
 * Barra inferior de acciones con el estilo verde de referencia: fondo plano
 * oscuro, botones transparentes y un destello radial que se expande al tocar.
 * Tambien dibuja una linea breve bajo el boton pulsado.
 */
class ActionFooterLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val footerColor = Color.parseColor("#0F1E17")
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var flashX = 0f
    private var flashY = 0f
    private var flashProgress = 0f
    private var flashAnimator: ValueAnimator? = null

    private var underlineChild: View? = null
    private var underlineProgress = 0f
    private var underlineColor = Color.parseColor("#5FD99A")
    private var underlineAnimator: ValueAnimator? = null

    private val bound = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val handler = Handler(Looper.getMainLooper())
    private val retract = Runnable { retractUnderline() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(footerColor)
        setWillNotDraw(false)
        val compact = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        minimumHeight = dp(if (compact) 58f else 72f).toInt()
        clipToPadding = false
    }

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        child?.let { bind(it) }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        for (i in 0 until childCount) bind(getChildAt(i))
    }

    private fun bind(child: View) {
        val first = bound.add(child)
        val accent = accentFor(child.id)
        if (child is MaterialButton) {
            child.setTextColor(accent)
            child.iconTint = ColorStateList.valueOf(accent)
            child.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            child.rippleColor = ColorStateList.valueOf(withAlpha(accent, 42))
            child.strokeWidth = 0
            // La barra es estrecha: se recorta el relleno interno para que
            // quepan las etiquetas completas junto al icono.
            child.minWidth = 0
            val side = dp(2f).toInt()
            child.setPadding(side, child.paddingTop, side, child.paddingBottom)
        }
        if (!first) return
        child.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                startFlash(view, event.x, event.y)
                startUnderline(view, accentFor(view.id))
            }
            false
        }
    }

    private fun accentFor(id: Int): Int = when (id) {
        R.id.btnNew -> Color.parseColor("#5FD99A")
        R.id.btnEdit -> Color.parseColor("#4FAE7C")
        R.id.btnDelete -> Color.parseColor("#2F7A55")
        R.id.btnSave -> Color.parseColor("#8DF0BC")
        else -> Color.parseColor("#7FCF9F")
    }

    private fun startFlash(view: View, x: Float, y: Float) {
        flashX = view.left + x
        flashY = view.top + y
        flashAnimator?.cancel()
        flashAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 800L
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener {
                flashProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun startUnderline(view: View, color: Int) {
        handler.removeCallbacks(retract)
        underlineChild = view
        underlineColor = color
        underlineAnimator?.cancel()
        underlineAnimator = ValueAnimator.ofFloat(underlineProgress, 1f).apply {
            duration = 120L
            addUpdateListener {
                underlineProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        handler.postDelayed(retract, 300L)
    }

    private fun retractUnderline() {
        underlineAnimator?.cancel()
        underlineAnimator = ValueAnimator.ofFloat(underlineProgress, 0f).apply {
            duration = 180L
            addUpdateListener {
                underlineProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (flashProgress <= 0f || flashProgress >= 1f || width == 0) return
        val radius = maxOf(width, height) * 1.25f * flashProgress
        if (radius <= 0f) return
        flashPaint.shader = RadialGradient(
            flashX,
            flashY,
            radius,
            intArrayOf(
                Color.parseColor("#E61E6E46").let { withAlpha(it, 230) },
                Color.parseColor("#73145037"),
                Color.parseColor("#26102D1E"),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 0.7f, 0.85f),
            Shader.TileMode.CLAMP
        )
        flashPaint.alpha = ((1f - flashProgress) * 255f).toInt().coerceIn(0, 255)
        canvas.drawCircle(flashX, flashY, radius, flashPaint)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val child = underlineChild ?: return
        if (underlineProgress <= 0f) return
        val lineWidth = child.width * 0.7f * underlineProgress
        if (lineWidth <= 0f) return
        val centerX = child.left + child.width / 2f
        val bottom = height - dp(2f)
        linePaint.color = underlineColor
        linePaint.alpha = (255 * underlineProgress).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(
            centerX - lineWidth / 2f,
            bottom - dp(2f),
            centerX + lineWidth / 2f,
            bottom,
            dp(1f),
            dp(1f),
            linePaint
        )
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(retract)
        flashAnimator?.cancel()
        underlineAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
