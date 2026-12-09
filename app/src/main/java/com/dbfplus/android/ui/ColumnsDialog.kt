package com.dbfplus.android.ui

import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.dbfplus.android.dbf.DbfTable
import com.google.android.material.button.MaterialButton

/** Dialogo "Mostrar / ocultar columnas". */
object ColumnsDialog {

    fun show(
        activity: AppCompatActivity,
        table: DbfTable,
        visible: BooleanArray,
        onApply: (BooleanArray) -> Unit
    ) {
        val state = visible.copyOf()
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val btnAll = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Todas"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(activity, 4)
            }
            UiKit.decorateButton(this, com.dbfplus.android.R.drawable.ic_check, 17)
        }
        val btnNone = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Ninguna"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(activity, 4)
            }
            UiKit.decorateButton(this, com.dbfplus.android.R.drawable.ic_close, 17)
        }
        actions.addView(btnAll)
        actions.addView(btnNone)
        box.addView(actions)

        val checks = ArrayList<CheckBox>()
        table.fields.forEachIndexed { i, f ->
            val check = CheckBox(activity).apply {
                text = "${f.name}   ${f.type} ${f.length}"
                isChecked = state.getOrElse(i) { true }
                setOnCheckedChangeListener { _, value -> state[i] = value }
            }
            checks.add(check)
            box.addView(check)
        }

        btnAll.setOnClickListener { checks.forEach { it.isChecked = true } }
        btnNone.setOnClickListener { checks.forEach { it.isChecked = false } }

        lateinit var dialog: android.app.Dialog
        dialog = Modal.show(
            context = activity,
            title = "Mostrar / ocultar columnas",
            message = "Elige las columnas que quieres ver en la grilla.",
            content = UiKit.scroll(activity, box),
            positiveText = "Aplicar",
            negativeText = "Cancelar",
            autoDismiss = false,
            onPositive = {
                if (state.none { it }) {
                    Notify.error(activity, "Tiene que quedar al menos una columna visible")
                } else {
                    onApply(state)
                    dialog.dismiss()
                }
            }
        )
    }
}
