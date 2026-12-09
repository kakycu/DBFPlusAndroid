package com.dbfplus.android.ui

import android.app.Activity
import androidx.appcompat.app.AppCompatDelegate

object ThemePrefs {

    private const val PREFS = "dbfplus_prefs"
    private const val KEY = "theme_mode"

    fun get(context: android.content.Context): Int =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .getInt(KEY, 2)

    fun set(context: android.content.Context, mode: Int) {
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putInt(KEY, mode.coerceIn(0, 2)).apply()
    }

    fun nightMode(context: android.content.Context): Int = when (get(context)) {
        1 -> AppCompatDelegate.MODE_NIGHT_NO
        2 -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /** Aplica el tema guardado a esta actividad (recrea si cambia). */
    fun apply(activity: androidx.appcompat.app.AppCompatActivity) {
        activity.delegate.localNightMode = nightMode(activity)
    }
}
