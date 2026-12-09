package com.dbfplus.android.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.SuperscriptSpan
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.R
import java.util.Calendar

/**
 * Pantalla de presentacion: el emblema alterna con un fundido entre la
 * version azul y la verde, el nombre de la app y el credito a Unicornio
 * Software. Al terminar las animaciones aparece el boton de entrar, que
 * recorre la pantalla con un reflejo metalico hasta que se pulsa.
 */
class SplashActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var launched = false
    private var logoPulse: android.animation.ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemePrefs.apply(this)
        setContentView(R.layout.activity_splash)
        pendingToast?.let { msg ->
            Notify.info(this, msg)
            pendingToast = null
        }

        // Determina si la portada debe pintarse en claro u oscuro segun el tema elegido.
        val isLight = when (ThemePrefs.get(this)) {
            1 -> true
            2 -> false
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val root = findViewById<android.view.ViewGroup>(R.id.splashRoot)
        root.setBackgroundResource(if (isLight) R.drawable.bg_splash_light else R.drawable.bg_splash)

        val art = findViewById<View>(R.id.splashArt)
        val blue = findViewById<ImageView>(R.id.splashBlue)
        val green = findViewById<ImageView>(R.id.splashGreen)
        val brand = findViewById<TextView>(R.id.splashBrand)
        val tagline = findViewById<TextView>(R.id.splashTagline)
        val progress = findViewById<View>(R.id.splashProgress)
        val enter = findViewById<MetallicShineButton>(R.id.splashEnter)
        val credits = findViewById<View>(R.id.splashCredits)
        val company = findViewById<TextView>(R.id.splashCompany)
        val themeBtn = findViewById<android.widget.ImageButton>(R.id.splashTheme)
        // Colores de texto e icono adaptativos a la portada clara/oscura.
        brand.setTextColor(if (isLight) android.graphics.Color.parseColor("#10240D") else android.graphics.Color.parseColor("#FFFFFFFF"))
        tagline.setTextColor(if (isLight) android.graphics.Color.parseColor("#2E7D32") else android.graphics.Color.parseColor("#C9E4CF"))
        company.setTextColor(if (isLight) android.graphics.Color.parseColor("#10240D") else android.graphics.Color.parseColor("#F4D58D"))
        themeBtn.setColorFilter(if (isLight) android.graphics.Color.parseColor("#10240D") else android.graphics.Color.parseColor("#FFFFFFFF"))
        if (isLight) {
            (credits as? android.view.ViewGroup)?.getChildAt(0)?.setBackgroundColor(android.graphics.Color.parseColor("#10240D"))
        }
        // Tinte oscuro a las estrellas decorativas en tema claro.
        if (isLight) {
            for (i in 0 until root.childCount) {
                val v = root.getChildAt(i)
                if (v is ImageView && v.drawable?.constantState?.toString()?.contains("ic_sparkle") == true) {
                    v.setColorFilter(android.graphics.Color.parseColor("#10240D"))
                    v.alpha = (v.alpha * 2.2f).coerceAtMost(0.5f)
                }
            }
        }
        themeBtn.setOnClickListener {
            val next = (ThemePrefs.get(this) + 1) % 3
            ThemePrefs.set(this, next)
            ThemePrefs.apply(this)
            pendingToast = when (next) { 0 -> "Tema: seguir al sistema"; 1 -> "Tema: claro"; else -> "Tema: oscuro" }
            recreate()
        }

        // "DBF Plus" con un "+" en voladizo sobre la letra final.
        brand.text = SpannableString("DBF Plus+").apply {
            val plus = length - 1
            setSpan(SuperscriptSpan(), plus, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.55f), plus, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        // El ano sale de la fecha del propio telefono.
        val year = Calendar.getInstance().get(Calendar.YEAR)
        company.text = "UnicornioSoftware (USC) - \u00A9 $year Kaky\u00B0"

        if (savedInstanceState != null) {
            // Si la pantalla se recrea (por ejemplo al girar el telefono) no se
            // repiten las animaciones: se pinta la escena final ya terminada.
            art.alpha = 1f
            art.scaleX = 1f
            art.scaleY = 1f
            blue.alpha = 1f
            green.alpha = 0f
            brand.alpha = 1f
            brand.translationY = 0f
            tagline.alpha = 1f
            tagline.translationY = 0f
            credits.alpha = 1f
            progress.visibility = View.GONE
            enter.visibility = View.VISIBLE
            enter.startShine()

            // El emblema sigue vivo aunque la pantalla se haya recreado.
            startLogoPulse(art, delayMillis = 0L)
            startCrossfadeLoop(blue, green)
        } else {
            // Entrada del emblema con un pequeno zoom y de los textos por separado.
            art.apply {
                alpha = 0f
                scaleX = 0.84f
                scaleY = 0.84f
                animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(800)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }

            // Latido suave del emblema mientras no se pulse el boton.
            startLogoPulse(art, delayMillis = 850L)

            animateIn(brand, delay = 380, rise = 24f)
            animateIn(tagline, delay = 540, rise = 18f)
            animateIn(progress, delay = 900, rise = 10f)
            credits.alpha = 0f
            credits.animate().alpha(1f).setStartDelay(800).setDuration(600).start()

            // Fundido azul <-> verde continuo hasta que se entra.
            blue.alpha = 1f
            green.alpha = 0f
            startCrossfadeLoop(blue, green)

            // Al acabar los fundidos se cambia el indicador por el boton de entrar.
            handler.postDelayed({
                revealEnter(enter, progress)
            }, REVEAL_MILLIS)
        }

        enter.setOnClickListener { launchMain() }
    }

    /** Latido suave del emblema: sube y baja de tamano sin parar. */
    private fun startLogoPulse(art: View, delayMillis: Long) {
        logoPulse?.cancel()
        logoPulse = android.animation.ValueAnimator.ofFloat(1f, 1.045f).apply {
            duration = 1200
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            startDelay = delayMillis
            addUpdateListener { animation ->
                val scale = animation.animatedValue as Float
                art.scaleX = scale
                art.scaleY = scale
            }
            start()
        }
    }

    /** Encadena fundidos entre las dos versiones del emblema mientras no se entre. */
    private fun startCrossfadeLoop(blue: View, green: View) {
        var step = 0
        val task = object : Runnable {
            override fun run() {
                if (launched) return
                if (step % 2 == 0) crossfade(blue, green) else crossfade(green, blue)
                step++
                handler.postDelayed(this, FADE_INTERVAL)
            }
        }
        handler.postDelayed(task, 600)
    }

    private fun crossfade(from: View, to: View) {
        val fade = AccelerateDecelerateInterpolator()
        to.alpha = 0f
        to.animate().alpha(1f).setDuration(FADE_MILLIS).setInterpolator(fade).start()
        from.animate().alpha(0f).setDuration(FADE_MILLIS).setInterpolator(fade).start()
    }

    private fun animateIn(view: View, delay: Long, rise: Float) {
        view.alpha = 0f
        view.translationY = rise
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(delay)
            .setDuration(420)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /**
     * Sustituye el indicador de progreso por el boton de entrar, con una
     * pequena entrada elastica. El reflejo metalico arranca al terminar.
     */
    private fun revealEnter(enter: MetallicShineButton, progress: View) {
        if (launched || enter.visibility == View.VISIBLE) return

        progress.animate()
            .alpha(0f)
            .setDuration(160)
            .withEndAction { progress.visibility = View.GONE }
            .start()

        enter.visibility = View.VISIBLE
        enter.alpha = 0f
        enter.scaleX = 0.8f
        enter.scaleY = 0.8f
        enter.translationY = 22f * resources.displayMetrics.density
        enter.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(560)
            .setInterpolator(OvershootInterpolator(1.4f))
            .withEndAction { enter.startShine() }
            .start()
    }

    private fun launchMain() {
        if (launched) return
        launched = true
        handler.removeCallbacksAndMessages(null)
        startActivity(Intent(this, MainActivity::class.java))
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        logoPulse?.cancel()
        logoPulse = null
        findViewById<MetallicShineButton>(R.id.splashEnter)?.stopShine()
        super.onDestroy()
    }

    private companion object {
        /** Mensaje de toast pendiente tras recrear por cambio de tema. */
        var pendingToast: String? = null

        /** Momento en que ya han terminado los fundidos iniciales del emblema. */
        const val REVEAL_MILLIS = 4250L
        const val FADE_MILLIS = 800L
        const val FADE_INTERVAL = 900L
    }
}
