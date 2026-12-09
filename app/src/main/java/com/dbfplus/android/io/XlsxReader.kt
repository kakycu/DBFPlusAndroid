package com.dbfplus.android.io

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.util.zip.ZipFile

/**
 * Lector nativo de libros Excel .xlsx (Office Open XML).
 *
 * No usa librerias externas: un .xlsx es un ZIP con XML dentro. Se leen las
 * cadenas compartidas (sharedStrings.xml) y la primera hoja de calculo.
 * Las fechas de Excel se devuelven como numero de serie, igual que las ve el
 * motor; el usuario las puede convertir al importar.
 */
object XlsxReader {

    /** Lee la primera hoja del libro y devuelve sus filas como texto. */
    fun read(file: File): List<List<String>> {
        ZipFile(file).use { zip ->
            val shared = readSharedStrings(zip)
            val sheetPath = firstSheetPath(zip)
            val rows = readSheet(zip, sheetPath, shared)
            if (rows.isEmpty()) throw IllegalStateException("La hoja está vacía")
            return trim(rows)
        }
    }

    /** Nombres de las hojas del libro, en orden. */
    fun sheetNames(file: File): List<String> {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("xl/workbook.xml") ?: return emptyList()
            val parser = parser(zip, entry)
            val names = ArrayList<String>()
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "sheet") {
                    names.add(parser.getAttributeValue(null, "name") ?: "Hoja ${names.size + 1}")
                }
            }
            return names
        }
    }

    // ------------------------------------------------------------- internals

    private fun parser(zip: ZipFile, entry: java.util.zip.ZipEntry): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val p = factory.newPullParser()
        p.setInput(zip.getInputStream(entry), "UTF-8")
        return p
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val parser = parser(zip, entry)
        val list = ArrayList<String>()
        val text = StringBuilder()
        var inside = false
        var inText = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> { inside = true; text.setLength(0) }
                    "t" -> if (inside) inText = true
                }
                XmlPullParser.TEXT -> if (inside && inText) text.append(parser.text ?: "")
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "si" -> {
                        list.add(text.toString())
                        inside = false
                    }
                }
            }
        }
        return list
    }

    /** Localiza la ruta de la primera hoja usando workbook.xml.rels. */
    private fun firstSheetPath(zip: ZipFile): String {
        val fallback = zip.entries().asSequence()
            .map { it.name }
            .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
            .sortedBy { it }
            .firstOrNull()
            ?: throw IllegalStateException("El archivo no parece un .xlsx válido")

        val workbook = zip.getEntry("xl/workbook.xml") ?: return fallback
        var relId: String? = null
        try {
            val p = parser(zip, workbook)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                    relId = p.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                        ?: p.getAttributeValue(null, "r:id")
                    break
                }
            }
        } catch (_: Exception) {
            return fallback
        }
        if (relId == null) return fallback

        val rels = zip.getEntry("xl/_rels/workbook.xml.rels") ?: return fallback
        val p = parser(zip, rels)
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
                val id = p.getAttributeValue(null, "Id")
                if (id == relId) {
                    var target = p.getAttributeValue(null, "Target") ?: return fallback
                    if (target.startsWith("/")) target = target.removePrefix("/")
                    else if (!target.startsWith("xl/")) target = "xl/$target"
                    return target
                }
            }
        }
        return fallback
    }

    private fun readSheet(zip: ZipFile, path: String, shared: List<String>): List<List<String>> {
        val entry = zip.getEntry(path) ?: throw IllegalStateException("No se encontró la hoja $path")
        val parser = parser(zip, entry)
        val rows = ArrayList<MutableMap<Int, String>>()
        var current: MutableMap<Int, String>? = null
        var column = 0
        var reference: String? = null
        var cellType: String? = null
        var value: String? = null
        var inlineText: StringBuilder? = null

        fun finishCell() {
            val row = current ?: return
            val text = when {
                cellType == "s" -> value?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                cellType == "inlineStr" -> inlineText?.toString() ?: ""
                cellType == "b" -> if (value == "1") "VERDADERO" else "FALSO"
                else -> value ?: ""
            }
            val col = reference?.let { columnIndex(it) } ?: column
            if (text.isNotEmpty()) row[col] = text
            column = col + 1
            reference = null
            cellType = null
            value = null
            inlineText = null
        }

        fun finishRow() {
            finishCell()
            val row = current
            if (row != null) rows.add(row)
            current = null
        }

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        current = LinkedHashMap()
                        column = 0
                    }
                    "c" -> {
                        reference = parser.getAttributeValue(null, "r")
                        cellType = parser.getAttributeValue(null, "t")
                        value = null
                        inlineText = null
                        reference?.let { column = columnIndex(it) }
                    }
                    "v" -> value = parser.nextText()
                    "is" -> inlineText = StringBuilder()
                    "t" -> if (inlineText != null) inlineText!!.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "c" -> finishCell()
                    "row" -> { finishCell(); rows.add(current ?: LinkedHashMap()); current = null }
                }
            }
        }

        // Convierte mapas dispersos en filas completas.
        val width = rows.maxOfOrNull { r -> (r.keys.maxOrNull() ?: -1) + 1 }?.coerceAtLeast(1) ?: 1
        return rows.map { row -> List(width) { i -> row[i] ?: "" } }
    }

    /** "C12" -> 2 (indice de columna basado en cero). */
    private fun columnIndex(reference: String): Int {
        var n = 0
        for (c in reference) {
            if (c in 'A'..'Z') n = n * 26 + (c - 'A' + 1)
            else if (c in 'a'..'z') n = n * 26 + (c - 'a' + 1)
            else break
        }
        return (n - 1).coerceAtLeast(0)
    }

    /** Quita filas y columnas totalmente vacias del final. */
    private fun trim(rows: List<List<String>>): List<List<String>> {
        var last = rows.lastIndex
        while (last >= 0 && rows[last].all { it.isBlank() }) last--
        if (last < 0) return emptyList()
        var width = 1
        for (i in 0..last) width = maxOf(width, (rows[i].indexOfLast { it.isNotBlank() } + 1).coerceAtLeast(1))
        return rows.subList(0, last + 1).map { row -> List(width) { i -> row.getOrElse(i) { "" } } }
    }
}
