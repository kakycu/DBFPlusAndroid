package com.dbfplus.android.io

/** Lector CSV sencillo: comillas dobles, comillas escapadas y saltos de linea. */
object CsvReader {

    fun detectDelimiter(sample: String): Char {
        val first = sample.lineSequence().take(8).joinToString("\n")
        val candidates = charArrayOf(';', ',', '\t', '|')
        var best = ';'
        var bestCount = -1
        for (c in candidates) {
            val count = first.count { it == c }
            if (count > bestCount) {
                bestCount = count
                best = c
            }
        }
        return best
    }

    fun parse(text: String, delimiter: Char): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                when {
                    c == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                    c == '"' -> quoted = false
                    else -> cell.append(c)
                }
            } else {
                when (c) {
                    '"' -> quoted = true
                    delimiter -> { row.add(cell.toString()); cell.setLength(0) }
                    '\r' -> { /* se gestiona con \n */ }
                    '\n' -> {
                        row.add(cell.toString()); cell.setLength(0)
                        if (row.any { it.isNotEmpty() }) rows.add(row)
                        row = ArrayList()
                    }
                    else -> cell.append(c)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) {
            row.add(cell.toString())
            if (row.any { it.isNotEmpty() }) rows.add(row)
        }
        return rows
    }

    /** Convierte el encabezado en nombres de campo comparables. */
    fun normalize(v: String): String = v.trim().uppercase()
        .replace("Á", "A").replace("É", "E").replace("Í", "I")
        .replace("Ó", "O").replace("Ú", "U").replace("Ñ", "N")
        .replace(Regex("[^A-Z0-9_]"), "")
}
