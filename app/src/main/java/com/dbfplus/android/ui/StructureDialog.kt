package com.dbfplus.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.color.MaterialColors

/** Muestra la estructura de una tabla en texto monoespaciado, con opcion de copiar. */
object StructureDialog {

    fun show(activity: AppCompatActivity, title: String, subtitle: CharSequence, body: String) {
        val view = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
            )
            setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 4), UiKit.dp(activity, 2), UiKit.dp(activity, 4))
            text = body
        }
        Modal.show(
            context = activity,
            title = title,
            message = subtitle,
            content = UiKit.scroll(activity, view),
            positiveText = "Copiar",
            negativeText = "Cerrar",
            onPositive = {
                val clipboard =
                    activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(title, body))
                Notify.ok(activity, "Estructura copiada")
            }
        )
    }
}
