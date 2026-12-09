package com.dbfplus.android.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import com.dbfplus.android.R

/**
 * Modal "Acerca de" con el estilo verde plano de referencia: barra de
 * titulo con icono, cuerpo con parrafo y bloque de datos, y pie con
 * los botones Cerrar/Aceptar. Se cierra tocando fuera, con la X, con
 * cualquiera de los botones o con Atras.
 */
object AboutDialog {

    fun show(activity: Activity) {
        val dialog = Dialog(activity)
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.dialog_about, null, false)
        dialog.setContentView(view)

        val card = view.findViewById<View>(R.id.aboutCard)
        // La tarjeta consume los toques para que no cierren el modal.
        card.isClickable = true
        card.setOnClickListener { }

        val close = { dialog.dismiss() }
        view.findViewById<View>(R.id.aboutCloseTop).setOnClickListener { close() }
        view.findViewById<View>(R.id.aboutClose).setOnClickListener { close() }
        view.findViewById<View>(R.id.aboutOk).setOnClickListener { close() }
        // Tocar el fondo (fuera de la tarjeta) tambien cierra.
        view.findViewById<View>(R.id.aboutRoot).setOnClickListener { close() }
        view.findViewById<View>(R.id.aboutScroll).setOnClickListener { close() }

        // Version real de la app, sin duplicarla en el layout.
        val version = runCatching {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            info.versionName
        }.getOrNull()
        if (!version.isNullOrBlank()) {
            view.findViewById<TextView>(R.id.aboutVersion).text = "v$version"
        }

        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
            attributes = attributes.apply {
                windowAnimations = R.style.ModalAnimation
            }
        }

        // Igual que en Modal: setLayout vuelve a disparar el layout, asi que
        // solo se aplica cuando el ancho calculado cambia realmente.
        val applySize: () -> Unit = {
            val dm = activity.resources.displayMetrics
            val density = dm.density
            val width = minOf(
                dm.widthPixels - (20 * density).toInt(),
                (420 * density).toInt()
            ).coerceAtLeast((280 * density).toInt())
            val window = dialog.window
            if (window != null && window.attributes.width != width) {
                window.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
        dialog.setOnShowListener {
            applySize()

            // Entrada con un pequeno rebote, como el diseno CSS.
            card.alpha = 0f
            card.scaleX = 0.94f
            card.scaleY = 0.94f
            card.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(320)
                .setInterpolator(OvershootInterpolator(0.7f))
                .start()
        }

        val layoutListener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (dialog.isShowing) applySize()
            }
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        dialog.setOnDismissListener {
            view.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
        }
        dialog.show()
    }
}
