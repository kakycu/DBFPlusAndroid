package com.dbfplus.android.ui

import android.animation.ObjectAnimator
import android.app.Dialog
import android.app.DownloadManager
import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.dbfplus.android.R
import com.dbfplus.android.update.UpdateInfo
import com.google.android.material.color.MaterialColors
import java.util.Locale

/**
 * Modales del comprobador de actualizaciones:
 *  - busqueda con icono girando y texto palpitando,
 *  - aviso de version nueva,
 *  - progreso de descarga en tiempo real,
 *  - aviso de instalacion y errores.
 */
object UpdateDialogs {

    /** Modal animado mientras se consulta la ultima version. */
    fun showChecking(context: Context, onCancel: () -> Unit): Dialog {
        val host = context.findActivity() ?: context
        val density = host.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }

        val icon = ImageView(host).apply {
            setImageResource(R.drawable.ic_refresh)
            imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
            )
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
        }
        box.addView(icon)

        val label = TextView(host).apply {
            text = "Buscando actualizaciones…"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
            )
            setPadding(0, dp(14), 0, 0)
        }
        box.addView(label)

        val rotate = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
            duration = 1100
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
        }
        val pulse = ObjectAnimator.ofFloat(label, View.ALPHA, 0.45f, 1f).apply {
            duration = 650
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
        }
        rotate.start()
        pulse.start()

        return Modal.show(
            context = host,
            title = "Buscando actualizaciones",
            content = box,
            positiveText = null,
            negativeText = "Cancelar",
            // No se cierra tocando fuera ni con Atras: solo con Cancelar.
            cancelable = false,
            showHeader = false,
            onDismiss = {
                rotate.cancel()
                pulse.cancel()
                onCancel()
            }
        )
    }

    /** Hay una version nueva: muestra version actual, nueva y novedades. */
    fun showUpdateAvailable(
        context: Context,
        current: String,
        info: UpdateInfo,
        onUpdate: () -> Unit
    ) {
        // La API puede devolver "body": null; se descarta para no mostrar "null".
        val notes = info.notes.trim().takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }.orEmpty()
        val message = buildString {
            append("Tienes la versión ")
            append(current)
            append(".\nHay una nueva versión ")
            append(info.version)
            append(" disponible.")
            if (notes.isNotEmpty()) {
                append("\n\n")
                append(notes.take(700))
                if (notes.length > 700) append("…")
            } else {
                append("\n\nIncluye mejoras y correcciones.")
            }
        }
        Modal.show(
            context = context,
            title = "Actualización disponible",
            message = message,
            positiveText = "Actualizar",
            negativeText = "Ahora no",
            onPositive = onUpdate
        )
    }

    /** Ya se tiene la ultima version publicada. */
    fun showNoUpdate(context: Context, current: String) {
        Modal.info(
            context,
            "Sin actualizaciones",
            "Ya tienes la última versión ($current)."
        )
    }

    /** El repositorio todavia no tiene releases publicadas. */
    fun showNoRelease(context: Context, current: String) {
        Modal.info(
            context,
            "Sin actualizaciones",
            "Todavía no hay versiones publicadas. Tienes la $current."
        )
    }

    /** Falla la consulta (red, API, rate limit...). */
    fun showCheckError(context: Context, detail: String, onRetry: () -> Unit) {
        Modal.show(
            context = context,
            title = "No se pudo comprobar",
            message = "No se pudo consultar el servidor de actualizaciones.\n\n$detail",
            positiveText = "Reintentar",
            negativeText = "Cerrar",
            onPositive = onRetry
        )
    }

    /** Control del modal de descarga: permite actualizar barra y texto. */
    class DownloadProgress internal constructor(
        val dialog: Dialog,
        private val bar: ProgressBar,
        private val label: TextView
    ) {
        fun update(percent: Int, downloaded: Long, total: Long) {
            bar.progress = percent
            label.text = if (total > 0) {
                String.format(
                    Locale.getDefault(),
                    "%d %%  ·  %s de %s",
                    percent,
                    formatBytes(downloaded),
                    formatBytes(total)
                )
            } else {
                String.format(Locale.getDefault(), "%d %%  ·  %s", percent, formatBytes(downloaded))
            }
        }
    }

    /** Modal con barra de progreso real de DownloadManager. */
    fun showDownloadProgress(
        context: Context,
        version: String,
        onCancel: () -> Unit
    ): DownloadProgress {
        val host = context.findActivity() ?: context
        val density = host.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val box = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }

        val bar = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            )
        }
        box.addView(bar)

        val label = TextView(host).apply {
            text = "0 %"
            textSize = 14f
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(label)

        val note = TextView(host).apply {
            text = "Descargando DBFPlus $version…"
            textSize = 14f
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
            setPadding(0, dp(2), 0, 0)
        }
        box.addView(note)

        val dialog = Modal.show(
            context = host,
            title = "Descargando actualización",
            content = box,
            positiveText = null,
            negativeText = "Cancelar",
            // No se cierra tocando fuera ni con Atras: solo con el boton
            // Cancelar, para no perder el progreso por un toque accidental.
            cancelable = false,
            onDismiss = onCancel
        )
        // Refuerzo explicito: aunque cambie el comportamiento por defecto del
        // modal, esta ventana nunca debe cerrarse al tocar fuera.
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        return DownloadProgress(dialog, bar, label)
    }

    /** La descarga termino: ofrece abrir el instalador de Android. */
    fun showInstallReady(context: Context, version: String, onInstall: () -> Unit) {
        Modal.show(
            context = context,
            title = "Listo para instalar",
            message = "La versión $version se descargó correctamente. " +
                "Android abrirá el instalador; confirma la instalación.",
            positiveText = "Instalar ahora",
            negativeText = "Más tarde",
            onPositive = onInstall
        )
    }

    /** Error al descargar o al leer el estado de la descarga. */
    fun showDownloadError(context: Context, detail: String, onRetry: (() -> Unit)? = null) {
        if (onRetry != null) {
            Modal.show(
                context = context,
                title = "Error de descarga",
                message = detail,
                positiveText = "Reintentar",
                negativeText = "Cerrar",
                onPositive = onRetry
            )
        } else {
            Modal.info(context, "Error de descarga", detail)
        }
    }

    /** Texto legible para los codigos de error de DownloadManager. */
    fun downloadReason(reason: Int): String = when (reason) {
        DownloadManager.ERROR_CANNOT_RESUME -> "No se pudo reanudar la descarga."
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "No se encontró el almacenamiento."
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "El archivo ya existe."
        DownloadManager.ERROR_FILE_ERROR -> "Error al escribir el archivo."
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "Error de datos HTTP."
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "No hay espacio suficiente."
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Demasiadas redirecciones."
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Respuesta HTTP no soportada."
        else -> "La descarga falló (código $reason)."
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 KB"
        val kb = bytes / 1024.0
        return if (kb < 1024) {
            String.format(Locale.getDefault(), "%.1f KB", kb)
        } else {
            String.format(Locale.getDefault(), "%.1f MB", kb / 1024.0)
        }
    }
}
