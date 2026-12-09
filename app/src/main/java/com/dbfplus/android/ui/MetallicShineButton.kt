package com.dbfplus.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Gravity
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatTextView

/**
 * Boton de "Entrar" del splash: una placa metalica dorada con un destello de
 * luz blanca que la recorre en diagonal de forma periodica. Se usa como un
 * TextView normal (android:text, textSize, textColor...), solo anade el brillo.
 *
 * El destello arranca con [startShine] y se detiene con [stopShine]. El ciclo
 * incluye una pausa: la luz cruza el boton en la primera parte del ciclo y
 * luego espera fuera de pantalla hasta el siguiente recorrido.
 */
class MetallicShineButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val plate = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val press = Paint(Paint.ANTI_ALIAS_FLAG)

    private val plateBounds = RectF()
    private val clip = Path()
    private val glowBounds = RectF()

    private var shineAnimator: ValueAnimator? = null
    private var shineProgress = Float.NaN

    init {
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setWillNotDraw(false)

        border.style = Paint.Style.STROKE
        border.strokeWidth = density
        glow.style = Paint.Style.STROKE
        press.style = Paint.Style.FILL
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)

        val inset = density * 1.5f
        plateBounds.set(inset, inset, w - inset, h - inset)
        glowBounds.set(plateBounds)
        glowBounds.inset(-density * 2.5f, -density * 2.5f)

        val radius = plateBounds.height() / 2f
        clip.reset()
        clip.addRoundRect(plateBounds, radius, radius, Path.Direction.CW)

        // Placa dorada con bandas claras y oscuras en diagonal, como metal pulido.
        plate.shader = LinearGradient(
            plateBounds.left, plateBounds.top, plateBounds.right, plateBounds.bottom,
            intArrayOf(
                0xFF6A4E14.toInt(),
                0xFFC9A24D.toInt(),
                0xFFFFF3C9.toInt(),
                0xFFD8B25C.toInt(),
                0xFF74571A.toInt()
            ),
            floatArrayOf(0f, 0.24f, 0.48f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )

        // Brillo fijo en la mitad superior para dar volumen a la pieza.
        gloss.shader = LinearGradient(
            0f, plateBounds.top, 0f, plateBounds.centerY(),
            intArrayOf(0x8CFFFFFF.toInt(), 0x1FFFFFFF, Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        shine.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        if (plateBounds.isEmpty) {
            super.onDraw(canvas)
            return
        }

        val radius = plateBounds.height() / 2f

        // Halo exterior muy tenue para despegar el boton del fondo oscuro.
        glow.color = 0x26F4D58D
        glow.strokeWidth = density * 5f
        canvas.drawRoundRect(glowBounds, radius + density * 2.5f, radius + density * 2.5f, glow)

        canvas.drawRoundRect(plateBounds, radius, radius, plate)
        canvas.drawRoundRect(plateBounds, radius, radius, gloss)

        if (isPressed) {
            press.color = 0x33000000
            canvas.drawRoundRect(plateBounds, radius, radius, press)
        }

        border.color = 0x99FFF0C2.toInt()
        canvas.drawRoundRect(plateBounds, radius, radius, border)

        super.onDraw(canvas)

        drawShine(canvas)
    }

    /** Dibuja la franja de luz recortada a la silueta redondeada del boton. */
    private fun drawShine(canvas: Canvas) {
        if (shineProgress.isNaN()) return

        val width = plateBounds.width()
        val band = width * 0.34f
        val travel = width + band * 2f
        val x = plateBounds.left - band + shineProgress * travel
        val top = -height.toFloat()
        val bottom = height * 2f

        canvas.save()
        canvas.clipPath(clip)
        canvas.rotate(-22f, plateBounds.centerX(), plateBounds.centerY())

        shine.shader = LinearGradient(
            x, 0f, x + band, 0f,
            intArrayOf(
                Color.TRANSPARENT,
                0x66FFFFFF,
                0xF2FFFFFF.toInt(),
                0x66FFFFFF,
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(x, top, x + band, bottom, shine)
        canvas.restore()
    }

    /** Arranca el recorrido de la luz en bucle, con una pequena pausa entre pasadas. */
    fun startShine(delayMillis: Long = 250L) {
        stopShine()
        shineAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHINE_CYCLE
            startDelay = delayMillis
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                val fraction = animation.animatedFraction
                val sweep = if (fraction < SWEEP_FRACTION) fraction / SWEEP_FRACTION else 1f
                shineProgress = -0.15f + sweep * 1.3f
                invalidate()
            }
            start()
        }
    }

    fun stopShine() {
        shineAnimator?.cancel()
        shineAnimator = null
        shineProgress = Float.NaN
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stopShine()
        super.onDetachedFromWindow()
    }

    private companion object {
        /** Duracion completa de un ciclo (barrido + espera). */
        const val SHINE_CYCLE = 2800L

        /** Fraccion del ciclo que dura el barrido; el resto es pausa. */
        const val SWEEP_FRACTION = 0.42f
    }
}
