package com.dbfplus.android.dbf

import java.nio.charset.Charset

/**
 * Tabla de "language driver" del byte 29 de la cabecera DBF.
 * Si un DBF no trae codepage utilizable se usa windows-1252, que es lo
 * habitual en bases de datos xBase en espanol.
 */
object CodePages {

    private val MAP: Map<Int, String> = mapOf(
        0x01 to "IBM437",
        0x02 to "IBM850",
        0x03 to "windows-1252",
        0x04 to "IBM852",
        0x57 to "windows-1252",
        0x58 to "windows-1252",
        0x59 to "windows-1252",
        0x64 to "IBM852",
        0x65 to "IBM866",
        0x66 to "IBM865",
        0x6A to "IBM857",
        0x6B to "IBM869",
        0xC8 to "windows-1250",
        0xC9 to "windows-1251",
        0xCA to "windows-1254",
        0xCB to "windows-1253",
        0xCC to "windows-1257"
    )

    fun name(byte: Int): String = MAP[byte and 0xFF] ?: "windows-1252"

    fun charset(byte: Int): Charset {
        val n = name(byte)
        return try {
            Charset.forName(n)
        } catch (e: Exception) {
            Charset.forName("windows-1252")
        }
    }

    fun label(byte: Int): String {
        val n = name(byte)
        return if (n == "windows-1252") "Windows-1252 (ANSI)" else n
    }

    /** Codepage mas comun para guardar archivos nuevos. */
    const val DEFAULT: Int = 0x03
}
