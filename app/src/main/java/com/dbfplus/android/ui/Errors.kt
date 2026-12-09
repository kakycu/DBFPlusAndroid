package com.dbfplus.android.ui

/**
 * Traduce a español los mensajes de error de librerías (MySQL Connector/J,
 * SQLite, java.io, red) que de otro modo aparecerían en inglés al usuario.
 *
 * Se revisan el mensaje y sus causas. Si no hay una traducción conocida se
 * devuelve el texto original (sin prefijos de clase) para no ocultar
 * información útil.
 */
object Errors {

    fun humanize(error: Throwable?, fallback: String = "Ha ocurrido un error inesperado"): String {
        if (error == null) return fallback
        val messages = collect(error)
        if (messages.isEmpty()) return fallback
        translate(messages.joinToString(" · "))?.let { return it }
        // Si el conjunto no coincide, se prueba causa por causa: el mensaje
        // útil suele estar en la raíz (por ejemplo "Communications link failure").
        messages.forEach { message -> translate(message)?.let { return it } }
        return messages.joinToString(" · ")
    }

    /** [humanize] en una sola línea, para avisos y modales. */
    fun oneLine(error: Throwable?, fallback: String = "Ha ocurrido un error inesperado"): String =
        humanize(error, fallback).replace(Regex("\\s+"), " ").trim()

    /** Mensajes de la excepción y sus causas, ya limpios y sin repetir. */
    private fun collect(error: Throwable): List<String> {
        val messages = ArrayList<String>()
        var current: Throwable? = error
        var guard = 0
        while (current != null && guard < 6) {
            val text = current.message?.let { clean(it) }
            if (!text.isNullOrBlank() && !messages.contains(text)) messages.add(text)
            current = current.cause
            guard++
        }
        return messages
    }

    private val CLASS_PREFIX =
        Regex("^(?:[a-zA-Z_$][\\w$]*\\.)+[A-Za-z_$][\\w$]*(?:Exception|Error):\\s*")

    /**
     * Quita prefijos técnicos que el usuario no necesita leer:
     * "java.net.UnknownHostException: foo" o "null, message from server: ...".
     */
    private fun clean(raw: String): String = raw
        .replace(CLASS_PREFIX, "")
        .replace("null, message from server: ", "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun translate(raw: String): String? {
        val low = raw.lowercase()

        // ---- MySQL / MariaDB ----
        if (low.contains("access denied for user")) {
            return "Acceso denegado: usuario o contraseña incorrectos, o el usuario no tiene permisos."
        }
        if (low.contains("access denied")) {
            return "Acceso denegado: no hay permisos suficientes para esta operación."
        }
        if (low.contains("unknown database")) {
            return "La base de datos indicada no existe."
        }
        if (low.contains("public key retrieval") || low.contains("caching_sha2")) {
            return "El servidor exige una autenticación que necesita conexión cifrada " +
                "(caching_sha2). Usa SSL o un usuario con mysql_native_password."
        }
        if (low.contains("time zone")) {
            return "El servidor usa una zona horaria que el controlador no reconoce. " +
                "Configura la zona horaria del servidor."
        }
        if (low.contains("character set")) {
            return "El servidor no admite la codificación de caracteres solicitada."
        }
        if (low.contains("marked as crashed")) {
            return "La tabla está dañada y necesita reparación (REPAIR TABLE)."
        }
        if (low.contains("too many connections")) {
            return "El servidor tiene demasiadas conexiones abiertas. Inténtalo más tarde."
        }
        if (low.contains("lock wait timeout")) {
            return "Se agotó el tiempo de espera porque otro proceso tiene la tabla bloqueada."
        }
        if (low.contains("unknown column") || low.contains("no such column")) {
            return "La columna indicada no existe."
        }
        if (low.contains("duplicate entry")) {
            return "Entrada duplicada: ya existe un registro con ese valor único."
        }
        if (low.contains("foreign key constraint fails")) {
            return "Operación rechazada por una clave foránea: hay registros relacionados."
        }
        if (low.contains("cannot add or update a child row")) {
            return "No se puede añadir o actualizar: la clave foránea no existe en la tabla relacionada."
        }
        if (low.contains("cannot delete or update a parent row")) {
            return "No se puede borrar o actualizar: existen registros que dependen de esta fila."
        }
        if (low.contains("data too long")) {
            return "El dato es demasiado largo para la columna."
        }
        if (low.contains("incorrect") && low.contains("value")) {
            return "El valor no es válido para el tipo de la columna."
        }
        if (low.contains("column count doesn't match")) {
            return "El número de columnas no coincide con el número de valores."
        }
        if (low.contains("you have an error in your sql syntax") || low.contains("syntax error")) {
            return "Error de sintaxis SQL."
        }
        if (low.contains("doesn't have a default value")) {
            return "Un campo obligatorio no tiene valor por defecto."
        }
        if (low.contains("cannot be null")) {
            return "Un campo obligatorio no puede quedar vacío."
        }
        if (low.contains("out of range")) {
            return "El valor está fuera del rango permitido por la columna."
        }
        if (low.contains("already exists")) {
            return "Ya existe un objeto con ese nombre."
        }
        if (low.contains("doesn't exist") || low.contains("does not exist") ||
            low.contains("no such table")
        ) {
            return "La tabla o la base de datos indicada no existe."
        }
        if (low.contains("communications link failure") ||
            low.contains("connection refused") ||
            low.contains("failed to connect") ||
            low.contains("could not create connection") ||
            low.contains("can't connect to mysql server") ||
            low.contains("cannot connect to mysql server") ||
            low.contains("no route to host") ||
            low.contains("network is unreachable")
        ) {
            return "No se pudo conectar con el servidor. Comprueba la dirección, el puerto y la red."
        }
        if (low.contains("unable to resolve host") ||
            low.contains("no address associated with hostname") ||
            low.contains("unknownhost")
        ) {
            return "No se encontró el servidor con ese nombre. Revisa la dirección."
        }
        if (low.contains("sslhandshake") || low.contains("handshake failed") ||
            low.contains("no appropriate protocol")
        ) {
            return "No se pudo establecer la conexión cifrada (SSL) con el servidor."
        }

        // ---- SQLite ----
        if (low.contains("unique constraint failed")) {
            return "Valor duplicado: ya existe un registro con ese valor único."
        }
        if (low.contains("not null constraint failed")) {
            return "Falta un valor obligatorio (no puede ser nulo)."
        }
        if (low.contains("check constraint failed")) {
            return "El valor no cumple la restricción CHECK de la tabla."
        }
        if (low.contains("database is locked")) {
            return "La base de datos está bloqueada porque otro proceso la está usando."
        }
        if (low.contains("database disk image is malformed")) {
            return "El archivo de base de datos está dañado."
        }
        if (low.contains("file is not a database") || low.contains("file is encrypted")) {
            return "El archivo no es una base de datos válida o está cifrado."
        }
        if (low.contains("readonly database") || low.contains("read-only")) {
            return "La base de datos es de solo lectura."
        }
        if (low.contains("disk i/o error")) {
            return "Error de lectura o escritura en el almacenamiento."
        }
        if (low.contains("no such function")) {
            return "La función SQL indicada no existe."
        }

        // ---- Archivos y E/S ----
        if (low.contains("no such file") || low.contains("file not found") ||
            low.contains("cannot find the path") || low.contains("cannot find the file")
        ) {
            return "No se encontró el archivo o la carpeta."
        }
        if (low.contains("permission denied") || low.contains("access is denied") ||
            low.contains("operation not permitted")
        ) {
            return "Permiso denegado para acceder al archivo o a la carpeta."
        }
        if (low.contains("is a directory")) {
            return "La ruta indicada es una carpeta, no un archivo."
        }
        if (low.contains("not a directory")) {
            return "La ruta indicada no es una carpeta."
        }
        if (low.contains("no space left")) {
            return "No hay espacio suficiente en el almacenamiento."
        }
        if (low.contains("being used by another process") || low.contains("file is in use")) {
            return "El archivo está siendo usado por otro proceso. Ciérralo e inténtalo de nuevo."
        }
        if (low.contains("closed")) {
            return "La conexión o el archivo ya está cerrado."
        }

        // ---- Red ----
        if (low.contains("timeout") || low.contains("timed out")) {
            return "Se agotó el tiempo de espera. Comprueba la conexión e inténtalo de nuevo."
        }
        if (low.contains("connection reset")) {
            return "La conexión se interrumpió inesperadamente."
        }

        // ---- Genéricos de JVM ----
        if (low.contains("outofmemory") || low.contains("out of memory")) {
            return "Memoria insuficiente para completar la operación."
        }
        if (low.contains("nullpointer") || low.contains("null pointer")) {
            return "Error interno: se intentó usar un valor nulo."
        }
        if (low.contains("index out of bounds")) {
            return "Índice fuera de rango."
        }
        if (low.contains("invalid argument")) {
            return "Argumento no válido."
        }

        return null
    }
}
