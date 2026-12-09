package com.dbfplus.android.dbf

/**
 * Descriptor de un campo (32 bytes en la cabecera del DBF).
 */
class DbfField(
    var name: String,
    var type: Char,
    var length: Int,
    var decimals: Int = 0,
    var flags: Int = 0
) {
    /** Posicion del campo dentro del registro (el byte 0 es la marca de borrado). */
    var offset: Int = 0

    val typeName: String
        get() = when (type.uppercaseChar()) {
            'C' -> "Carácter"
            'N' -> "Numérico"
            'F' -> "Flotante"
            'D' -> "Fecha"
            'L' -> "Lógico"
            'M' -> "Memo"
            'I' -> "Entero"
            'B' -> "Doble"
            'Y' -> "Moneda"
            'T' -> "FechaHora"
            '@' -> "Timestamp"
            'G' -> "General/OLE"
            '+' -> "Autoincremento"
            else -> "Tipo $type"
        }

    /**
     * Tipos que la app sabe leer y escribir texto. El autoincremento (+) no se
     * edita: lo calcula la aplicacion al insertar.
     */
    val isEditable: Boolean
        get() = type.uppercaseChar() in charArrayOf('C', 'N', 'F', 'D', 'L', 'M', 'I', 'B', 'Y', 'T', '@')

    /** True para el campo contador que se rellena solo. */
    val isAutoIncrement: Boolean
        get() = type == '+'

    fun copy(): DbfField = DbfField(name, type, length, decimals, flags)

    /**
     * Valida el texto que el usuario escribe antes de guardarlo.
     * Devuelve un mensaje de error legible, o null si el valor es aceptable.
     */
    fun validationError(value: String): String? {
        val t = type.uppercaseChar()
        val v = value.trim()
        return when (t) {
            'C' -> if (value.length > length) "máximo $length caracteres" else null
            'N', 'F' -> {
                if (v.isEmpty()) return null
                val normalized = v.replace(",", ".")
                if (normalized.toDoubleOrNull() == null) {
                    "debe ser numérico"
                } else {
                    val dot = normalized.indexOf('.')
                    val used = if (dot >= 0) normalized.length - dot - 1 else 0
                    when {
                        used > decimals -> "máximo $decimals decimales"
                        normalized.length > length -> "máximo $length caracteres (con signo y punto)"
                        else -> null
                    }
                }
            }
            'I', '+' -> {
                if (v.isEmpty()) return null
                val number = v.toLongOrNull() ?: return "debe ser un entero"
                if (number < Int.MIN_VALUE || number > Int.MAX_VALUE) {
                    "fuera del rango de 32 bits"
                } else null
            }
            'B', 'Y' -> if (v.isEmpty()) null else
                if (v.replace(",", ".").toDoubleOrNull() == null) "debe ser numérico" else null
            'D' -> dateError(v)
            'T', '@' -> datetimeError(v)
            'L' -> {
                if (v.isEmpty()) return null
                if (v.take(1).uppercase() !in listOf("T", "F", "Y", "N", "?", "1", "0")) {
                    "use T (verdadero) o F (falso)"
                } else null
            }
            else -> null
        }
    }

    /** Fecha en cualquiera de los formatos aceptados. */
    private fun dateError(value: String): String? {
        if (value.isEmpty()) return null
        val parts = when {
            Regex("^\\d{8}$").matches(value) ->
                listOf(value.substring(0, 4), value.substring(4, 6), value.substring(6, 8))
            Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(value) -> value.split("-")
            Regex("^\\d{2}/\\d{2}/\\d{4}$").matches(value) -> value.split("/").let { listOf(it[2], it[1], it[0]) }
            Regex("^\\d{2}-\\d{2}-\\d{4}$").matches(value) -> value.split("-").let { listOf(it[2], it[1], it[0]) }
            else -> null
        } ?: return "use AAAA-MM-DD o DD/MM/AAAA"
        val year = parts[0].toIntOrNull() ?: 0
        val month = parts[1].toIntOrNull() ?: 0
        val day = parts[2].toIntOrNull() ?: 0
        return if (year < 1800 || month !in 1..12 || day !in 1..31) "fecha inválida" else null
    }

    /** Fecha con hora opcional para los tipos T y @. */
    private fun datetimeError(value: String): String? {
        if (value.isEmpty()) return null
        val datePart: String
        val timePart: String
        when {
            Regex("^\\d{14}$").matches(value) -> {
                datePart = value.substring(0, 8)
                timePart = value.substring(8, 14)
            }
            Regex("^\\d{12}$").matches(value) -> {
                datePart = value.substring(0, 8)
                timePart = value.substring(8, 12)
            }
            Regex("^\\d{8}$").matches(value) -> {
                datePart = value
                timePart = ""
            }
            Regex("^\\S+[ T]\\d{2}:\\d{2}(:\\d{2})?$").matches(value) -> {
                val cut = value.indexOfFirst { it == ' ' || it == 'T' }
                datePart = value.substring(0, cut)
                timePart = value.substring(cut + 1).replace(":", "")
            }
            Regex("^\\S+$").matches(value) -> {
                datePart = value
                timePart = ""
            }
            else -> return "use AAAA-MM-DD HH:MM:SS"
        }
        dateError(datePart)?.let { return it }
        if (timePart.length !in listOf(0, 4, 6)) return "hora incompleta"
        if (timePart.length >= 4) {
            val hour = timePart.substring(0, 2).toIntOrNull() ?: -1
            val minute = timePart.substring(2, 4).toIntOrNull() ?: -1
            if (hour !in 0..23 || minute !in 0..59) return "hora inválida"
            if (timePart.length == 6) {
                val second = timePart.substring(4, 6).toIntOrNull() ?: -1
                if (second !in 0..59) return "hora inválida"
            }
        }
        return null
    }
}
