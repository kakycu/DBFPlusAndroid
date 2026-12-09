package com.dbfplus.android.io

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/**
 * Utilidades para archivos creados con el selector SAF (CreateDocument).
 * Algunos proveedores ignoran la extension sugerida, asi que se comprueba
 * el nombre final y se renombra cuando falta.
 */
object SafFiles {

    fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** Garantiza que el documento termine en ".extension" (sin el punto). */
    fun ensureExtension(resolver: ContentResolver, uri: Uri, extension: String): Uri {
        val ext = extension.trim().trimStart('.')
        if (ext.isEmpty()) return uri
        val name = displayName(resolver, uri) ?: return uri
        if (name.endsWith(".$ext", ignoreCase = true)) return uri
        return runCatching {
            DocumentsContract.renameDocument(resolver, uri, "$name.$ext") ?: uri
        }.getOrDefault(uri)
    }
}
