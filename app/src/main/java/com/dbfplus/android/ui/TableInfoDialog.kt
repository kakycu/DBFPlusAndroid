package com.dbfplus.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.dbf.DbfTable

/** Dialogo "Información de tabla" (equivalente al Table Info de DBF Plus). */
object TableInfoDialog {

    fun show(activity: AppCompatActivity, table: DbfTable) {
        val info = table.info()

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(activity, 2), 0, 0)
        }

        fun row(key: String, value: String) {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 3))
            }
            line.addView(UiKit.secondary(activity, key).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f)
            })
            line.addView(UiKit.label(activity, value).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f)
            })
            box.addView(line)
        }

        row("Registros", "${info.recordCount}  (${info.activeRecords} activos · ${info.deletedRecords} borrados)")
        row("Tipo de tabla", info.typeName)
        row("Idioma / codepage", "${info.codepageName}  (0x%02X)".format(info.codepage))
        row("Cabecera", "${info.headerLength} bytes")
        row("Registro", "${info.recordLength} bytes")
        row("Última actualización", info.lastUpdate.ifEmpty { "-" })
        row("Archivo memo", info.memoFile ?: "no tiene")
        row("Campos", info.fieldCount.toString())

        box.addView(UiKit.section(activity, "Estructura de campos"))
        table.fields.forEachIndexed { i, f ->
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, UiKit.dp(activity, 5), 0, UiKit.dp(activity, 5))
            }
            line.addView(UiKit.label(activity, "${i + 1}. ${f.name}", bold = true))
            line.addView(UiKit.secondary(activity,
                "${f.typeName} · longitud ${f.length}" + if (f.decimals > 0) " · ${f.decimals} decimales" else ""
            ))
            box.addView(line)
        }

        val summary = buildString {
            appendLine("DBF Plus Android · Información de tabla")
            appendLine("Registros: ${info.recordCount} (${info.activeRecords} activos, ${info.deletedRecords} borrados)")
            appendLine("Tipo: ${info.typeName}")
            appendLine("Codepage: ${info.codepageName} (${info.codepage})")
            appendLine("Cabecera: ${info.headerLength} bytes · Registro: ${info.recordLength} bytes")
            appendLine("Actualizado: ${info.lastUpdate}")
            appendLine("Campos:")
            table.fields.forEach { appendLine("  ${it.name} ${it.type} ${it.length},${it.decimals}") }
        }

        Modal.show(
            context = activity,
            title = "Información de tabla",
            message = table.fileName,
            content = UiKit.scroll(activity, box),
            positiveText = "Copiar",
            negativeText = "Cerrar",
            onPositive = {
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Table info", summary))
                Notify.ok(activity, "Información copiada")
            }
        )
    }
}
