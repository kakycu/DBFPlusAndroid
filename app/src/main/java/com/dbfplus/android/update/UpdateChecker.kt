package com.dbfplus.android.update

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Datos de la ultima version publicada en GitHub Releases.
 *
 * El APK de distribucion se publica como asset de la release (lo genera el
 * workflow de CI al crear un tag `vX.Y.Z`).
 */
data class UpdateInfo(
    val tag: String,
    val version: String,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long
)

/**
 * Comprueba si hay una version nueva en las Releases de GitHub y compara
 * versiones semanticas simples (1.2.3).
 *
 * No usa dependencias externas: HttpURLConnection + org.json.
 */
object UpdateChecker {

    /** Repositorio publico del que se leen las releases. */
    private const val REPO = "kakycu/DBFPlusAndroid"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"

    /** El repositorio todavia no tiene ninguna release publicada. */
    class NoReleaseException : Exception("Todavia no hay versiones publicadas")

    /**
     * Devuelve la ultima release publicada.
     *
     * @throws NoReleaseException si el repositorio no tiene releases.
     * @throws IOException si falla la red, la API o la release no trae APK.
     */
    fun fetchLatest(): UpdateInfo {
        val conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 15000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DBFPlus-Android")
        }

        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) throw NoReleaseException()
            if (code !in 200..299) {
                val detail = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IOException("GitHub respondio $code${if (detail.isBlank()) "" else ": ${detail.take(160)}"}")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) throw IOException("La release no tiene etiqueta de version")

            val notes = readNotes(json)
            val assets = json.optJSONArray("assets") ?: JSONArray()

            var apkUrl: String? = null
            var apkSize = 0L
            var preferred = false
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val url = asset.optString("browser_download_url")
                if (url.isBlank()) continue
                val isPreferred = name.equals("DBFPlusUnicornio.apk", ignoreCase = true)
                if (apkUrl == null || isPreferred) {
                    apkUrl = url
                    apkSize = asset.optLong("size")
                    preferred = isPreferred
                }
                if (preferred) break
            }
            if (apkUrl.isNullOrBlank()) {
                throw IOException("La version $tag no tiene un APK adjunto")
            }

            return UpdateInfo(
                tag = tag,
                version = normalizeVersion(tag),
                notes = notes,
                apkUrl = apkUrl,
                sizeBytes = apkSize
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Lee las novedades de la release sin devolver nunca el literal "null":
     * la API entrega `"body": null` cuando la release no tiene descripcion y
     * `optString` lo convierte en la cadena "null".
     */
    private fun readNotes(json: JSONObject): String {
        if (json.isNull("body")) return ""
        val raw = json.optString("body").trim()
        return if (raw.equals("null", ignoreCase = true)) "" else raw
    }

    /** "v1.2.3" / "V1.2.3" -> "1.2.3". */
    fun normalizeVersion(tag: String): String =
        tag.trim().removePrefix("v").removePrefix("V").trim()

    /** True si [remote] es una version mas nueva que [current]. */
    fun isNewer(remote: String, current: String): Boolean =
        compareVersions(remote, current) > 0

    /**
     * Compara dos versiones por partes numericas: "1.2.10" > "1.2.9".
     * Las partes no numericas (beta, rc...) cuentan como 0 para no romper
     * la comparacion de los tags normales.
     */
    fun compareVersions(a: String, b: String): Int {
        val left = normalizeVersion(a).split('.')
        val right = normalizeVersion(b).split('.')
        val count = maxOf(left.size, right.size)
        for (i in 0 until count) {
            val x = numericPart(left.getOrNull(i))
            val y = numericPart(right.getOrNull(i))
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun numericPart(part: String?): Int {
        if (part == null) return 0
        val digits = part.takeWhile { it.isDigit() }
        return digits.toIntOrNull() ?: 0
    }
}
