package com.dbfplus.android.dbf

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Cabecera pública de un índice .NDX de dBASE III.
 *
 * [recordCount] es el número de claves que contiene el árbol (no el número de
 * registros del DBF, que puede ser mayor si hay registros borrados).
 */
data class NdxHeader(
    val keyLength: Int,
    val keyType: Char,
    val expression: String,
    val descending: Boolean,
    val unique: Boolean,
    val recordCount: Int,
    val rootPage: Int,
    val pageCount: Int
)

/**
 * Motor mínimo de índices dBASE III (.NDX) de un solo campo, compatible con
 * el componente TDbf que usa DBFPlus 1.77.
 *
 * Formato:
 *  - Página 0: cabecera de 512 bytes.
 *  - Páginas 1..NumPages-1: nodos de 512 bytes.
 *  - Entrada: LowerPageNo (int32 LE), RecNo (int32 LE) y KeyData.
 *  - KeyRecLen = (KeyLen + 8 + 3) and -4.
 *
 * El árbol se construye por carga masiva (bulk load), no por inserción
 * incremental. Los nodos internos siguen la convención de TDbf:
 * NumEntries = hijos - 1, las entradas 0..N-1 tienen como clave la última
 * clave de su hijo y la entrada N es el hijo derecho (cuya clave TDbf no usa
 * para buscar, aunque aquí se escribe correctamente).
 *
 * Los RecNo que se guardan en el archivo son 1-based, igual que los números
 * de registro de TDbf/dBASE. La API pública [order] los devuelve 0-based para
 * encajar con [DbfTable].
 */
object NdxIndex {

    private const val PAGE_SIZE = 512
    private const val PAGE_HEADER_SIZE = 4
    private const val MAX_KEY_LENGTH = 100

    private const val KEY_FORMAT_DESCENDING = 0x08
    private const val KEY_FORMAT_STRING = 0x10
    private const val KEY_FORMAT_DISTINCT = 0x20
    private const val KEY_FORMAT_UNIQUE = 0x40

    private const val UNIQUE_NONE = 0
    private const val UNIQUE_UNIQUE = 1

    // --------------------------------------------------------------- API

    /**
     * Crea o reconstruye un .NDX de un solo campo.
     *
     * Solo se indexan los registros no marcados como borrados. Si [unique] es
     * true se conserva la primera clave de cada grupo de duplicados (en el
     * orden ascendente estable, es decir, el registro de menor número).
     *
     * @return número de claves escritas.
     */
    fun create(
        table: DbfTable,
        fieldIndex: Int,
        file: File,
        descending: Boolean = false,
        unique: Boolean = false
    ): Int {
        require(fieldIndex in table.fields.indices) {
            "Índice de campo fuera de rango: $fieldIndex"
        }
        val field = table.fields[fieldIndex]
        val spec = keySpec(field)

        // Leemos las marcas de borrado de una sola vez para no hacer un seek
        // por registro durante la carga.
        val deleted = table.deletedFlags()
        val entries = ArrayList<KeyEntry>(table.recordCount)

        for (i in 0 until table.recordCount) {
            if (i < deleted.size && deleted[i]) continue
            val record = table.readRecord(i)
            entries.add(KeyEntry(i, extractKey(table, record, field, spec)))
        }

        val comparator = keyComparator(spec)
        entries.sortWith(comparator)
        // Para que un índice único conserve siempre el mismo registro que
        // conservaría TDbf (el primero insertado, es decir, el de menor
        // número), deduplicamos antes de invertir el orden descendente.
        if (unique) removeDuplicates(entries, comparator)
        if (descending) entries.reverse()

        val keyLength = spec.keyLength
        val keyRecLen = (keyLength + 8 + 3) and -4
        val numKeys = (PAGE_SIZE - PAGE_HEADER_SIZE) / keyRecLen

        val pages = ArrayList<BuildPage>()
        var nextPage = 1

        // --- hojas -------------------------------------------------------
        if (entries.isEmpty()) {
            // Un índice vacío sigue necesitando una hoja raíz válida.
            pages.add(BuildPage(nextPage++, ArrayList(), leaf = true))
        } else {
            var start = 0
            while (start < entries.size) {
                val end = minOf(start + numKeys, entries.size)
                val leafEntries = ArrayList<PageEntry>(end - start)
                for (i in start until end) {
                    val entry = entries[i]
                    // +1: en disco los recnos son 1-based (convención TDbf).
                    leafEntries.add(PageEntry(0, entry.recNo + 1, entry.key))
                }
                pages.add(BuildPage(nextPage++, leafEntries, leaf = true))
                start = end
            }
        }

        // --- niveles internos -------------------------------------------
        var level: MutableList<BuildPage> = ArrayList(pages)
        while (level.size > 1) {
            val groupSizes = balancedGroups(level.size, numKeys)
            val parents = ArrayList<BuildPage>(groupSizes.size)
            var start = 0
            for (size in groupSizes) {
                val parentEntries = ArrayList<PageEntry>(size)
                for (i in 0 until size) {
                    val child = level[start + i]
                    parentEntries.add(PageEntry(child.pageNo, 0, child.highKey))
                }
                parents.add(BuildPage(nextPage++, parentEntries, leaf = false))
                start += size
            }
            pages.addAll(parents)
            level = parents
        }

        val rootPage = level[0].pageNo
        val pageCount = nextPage // la página 0 es la cabecera
        writeIndex(
            file = file,
            pages = pages,
            rootPage = rootPage,
            pageCount = pageCount,
            spec = spec,
            descending = descending,
            unique = unique,
            keyRecLen = keyRecLen,
            numKeys = numKeys
        )
        return entries.size
    }

    /**
     * Lee la cabecera y valida que el árbol se pueda recorrer.
     * Devuelve null si el archivo no es un NDX válido para este motor.
     */
    fun header(file: File): NdxHeader? {
        val raw = parseHeader(file) ?: return null
        var count = 0
        val ok = walk(file, raw) {
            count++
            true
        }
        if (!ok) return null
        return NdxHeader(
            keyLength = raw.keyLength,
            keyType = raw.keyType,
            expression = raw.expression,
            descending = raw.descending,
            unique = raw.unique,
            recordCount = count,
            rootPage = raw.rootPage,
            pageCount = raw.pageCount
        )
    }

    /**
     * Devuelve los números de registro (0-based) en el orden físico del
     * índice. Si el archivo no es válido devuelve un array vacío.
     */
    fun order(file: File): IntArray {
        val raw = parseHeader(file) ?: return IntArray(0)
        val result = ArrayList<Int>()
        var valid = true
        val ok = walk(file, raw) { entry ->
            if (entry.recNo < 1) {
                valid = false
                false
            } else {
                result.add(entry.recNo - 1)
                true
            }
        }
        if (!ok || !valid) return IntArray(0)
        return result.toIntArray()
    }

    /**
     * Comprueba que el árbol se puede recorrer, que todas las hojas están a
     * la misma profundidad, que las claves de las hojas son monótonas (según
     * el orden ascendente/descendente de la cabecera) y que los recnos son
     * válidos. No puede comprobar que el recno exista en el DBF porque solo
     * recibe el archivo de índice; [create] garantiza ese rango.
     */
    fun verify(file: File): Boolean {
        val raw = parseHeader(file) ?: return false
        var previous: ByteArray? = null
        var valid = true

        val ok = walk(file, raw) { entry ->
            if (entry.recNo < 1) {
                valid = false
                return@walk false
            }
            val prev = previous
            if (prev != null) {
                val cmp = compareKeys(prev, entry.key, raw.keyType, raw.keyLength)
                val ordered = if (raw.descending) cmp >= 0 else cmp <= 0
                if (!ordered) {
                    valid = false
                    return@walk false
                }
                if (raw.unique && cmp == 0) {
                    valid = false
                    return@walk false
                }
            }
            previous = entry.key
            true
        }
        return ok && valid
    }

    // ------------------------------------------------------ creación de claves

    private enum class KeyKind { STRING, NUMERIC, DATE, LOGICAL }

    private class KeySpec(
        val kind: KeyKind,
        val keyLength: Int,
        val keyType: Char,
        val expression: String
    )

    /** Clave extraída de un registro; [recNo] es 0-based mientras se ordena. */
    private class KeyEntry(val recNo: Int, val key: ByteArray)

    /** Entrada tal como se guarda en una página (recno 1-based en hojas). */
    private class PageEntry(
        val lowerPage: Int,
        val recNo: Int,
        val key: ByteArray
    )

    private class BuildPage(
        val pageNo: Int,
        val entries: MutableList<PageEntry>,
        val leaf: Boolean
    ) {
        /** Última clave de la página; solo se usa si [entries] no está vacía. */
        val highKey: ByteArray
            get() = entries.last().key
    }

    private fun keySpec(field: DbfField): KeySpec {
        return when (field.type.uppercaseChar()) {
            'C' -> {
                require(field.length > 0) {
                    "El campo '${field.name}' no tiene longitud válida"
                }
                KeySpec(
                    kind = KeyKind.STRING,
                    // TDbf limita las claves a MaxIndexKeyLen = 100.
                    keyLength = minOf(field.length, MAX_KEY_LENGTH),
                    keyType = 'C',
                    expression = field.name
                )
            }

            'N', 'F' -> KeySpec(KeyKind.NUMERIC, 8, 'N', field.name)
            'D' -> KeySpec(KeyKind.DATE, 8, 'D', field.name)
            'L' -> KeySpec(KeyKind.LOGICAL, 1, 'L', field.name)

            else -> throw IllegalArgumentException(
                "El campo '${field.name}' es de tipo '${field.type}' y no se " +
                    "puede indexar. Solo se admiten campos C, N, F, D y L."
            )
        }
    }

    private fun extractKey(
        table: DbfTable,
        record: ByteArray,
        field: DbfField,
        spec: KeySpec
    ): ByteArray {
        return when (spec.kind) {
            KeyKind.STRING -> {
                // Bytes crudos del campo, rellenados con espacios (0x20).
                val out = ByteArray(spec.keyLength) { 0x20.toByte() }
                val available = minOf(
                    spec.keyLength,
                    field.length,
                    (record.size - field.offset).coerceAtLeast(0)
                )
                if (available > 0) {
                    System.arraycopy(record, field.offset, out, 0, available)
                }
                out
            }

            KeyKind.NUMERIC -> doubleToLe(parseNumber(table.text(record, field)))
            KeyKind.DATE -> doubleToLe(parseDate(table.text(record, field)))
            KeyKind.LOGICAL -> byteArrayOf(logicalByte(record, field))
        }
    }

    /** Acepta coma decimal; valores vacíos o inválidos valen 0.0. */
    private fun parseNumber(text: String): Double {
        val value = text.trim().replace(',', '.')
        if (value.isEmpty()) return 0.0
        return value.toDoubleOrNull() ?: 0.0
    }

    /**
     * Convierte una fecha a TDateTime de Delphi (días desde 1899-12-30).
     * Acepta AAAAMMDD y AAAA-MM-DD. Vacía o inválida -> 0.0.
     */
    private fun parseDate(text: String): Double {
        val value = text.trim()
        if (value.isEmpty()) return 0.0

        val digits = value.filter { it in '0'..'9' }
        if (digits.length != 8) return 0.0
        // Solo aceptamos las dos formas documentadas.
        if (value.length != 8 && value.length != 10) return 0.0

        val year = digits.substring(0, 4).toIntOrNull() ?: return 0.0
        val month = digits.substring(4, 6).toIntOrNull() ?: return 0.0
        val day = digits.substring(6, 8).toIntOrNull() ?: return 0.0
        if (!isValidDate(year, month, day)) return 0.0

        return (daysFromCivil(year, month, day) - DATE_EPOCH_DAYS).toDouble()
    }

    private fun logicalByte(record: ByteArray, field: DbfField): Byte {
        if (field.offset !in record.indices) return '?'.code.toByte()
        return when ((record[field.offset].toInt() and 0xFF).toChar().uppercaseChar()) {
            'T', 'Y' -> 'T'.code.toByte()
            'F', 'N' -> 'F'.code.toByte()
            else -> '?'.code.toByte()
        }
    }

    // -------------------------------------------------------- comparadores

    private fun keyComparator(spec: KeySpec): Comparator<KeyEntry> {
        return Comparator { a, b ->
            when (spec.kind) {
                KeyKind.STRING ->
                    compareStringCaseInsensitive(a.key, b.key, spec.keyLength)

                KeyKind.NUMERIC, KeyKind.DATE ->
                    compareDoubleLe(a.key, b.key)

                KeyKind.LOGICAL ->
                    compareUnsigned(a.key, b.key, spec.keyLength)
            }
        }
    }

    private fun compareKeys(
        a: ByteArray,
        b: ByteArray,
        keyType: Char,
        keyLength: Int
    ): Int {
        return when (keyType) {
            'C' -> compareStringCaseInsensitive(a, b, keyLength)
            'N', 'D' -> compareDoubleLe(a, b)
            else -> compareUnsigned(a, b, keyLength)
        }
    }

    /**
     * Comparación estable sin distinguir mayúsculas/minúsculas. El plegado
     * cubre ASCII y el rango latino básico (0xE0..0xFE). Si las claves
     * plegadas coinciden, se desempata por el byte crudo para que el orden
     * sea total y determinista.
     */
    private fun compareStringCaseInsensitive(a: ByteArray, b: ByteArray, length: Int): Int {
        val count = minOf(length, a.size, b.size)
        for (i in 0 until count) {
            val ca = foldCase(a[i])
            val cb = foldCase(b[i])
            if (ca != cb) return ca - cb
        }
        for (i in 0 until count) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return 0
    }

    private fun foldCase(value: Byte): Int {
        val c = value.toInt() and 0xFF
        return when {
            c in 'a'.code..'z'.code -> c - 32
            c in 0xE0..0xFE && c != 0xF7 -> c - 32
            else -> c
        }
    }

    private fun compareDoubleLe(a: ByteArray, b: ByteArray): Int {
        val va = leToDouble(a)
        val vb = leToDouble(b)
        return va.compareTo(vb)
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray, length: Int): Int {
        val count = minOf(length, a.size, b.size)
        for (i in 0 until count) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return 0
    }

    private fun removeDuplicates(entries: MutableList<KeyEntry>, comparator: Comparator<KeyEntry>) {
        if (entries.size < 2) return
        var write = 1
        for (read in 1 until entries.size) {
            if (comparator.compare(entries[write - 1], entries[read]) != 0) {
                entries[write] = entries[read]
                write++
            }
        }
        while (entries.size > write) {
            entries.removeAt(entries.size - 1)
        }
    }

    // --------------------------------------------------- escritura de páginas

    private fun writeIndex(
        file: File,
        pages: List<BuildPage>,
        rootPage: Int,
        pageCount: Int,
        spec: KeySpec,
        descending: Boolean,
        unique: Boolean,
        keyRecLen: Int,
        numKeys: Int
    ) {
        file.parentFile?.mkdirs()
        val header = buildHeader(
            rootPage = rootPage,
            pageCount = pageCount,
            spec = spec,
            descending = descending,
            unique = unique,
            keyRecLen = keyRecLen,
            numKeys = numKeys
        )

        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            raf.write(header)
            // Las páginas se han numerado en orden de creación.
            for (page in pages.sortedBy { it.pageNo }) {
                raf.write(serializePage(page, spec.keyLength, keyRecLen))
            }
        }
    }

    private fun buildHeader(
        rootPage: Int,
        pageCount: Int,
        spec: KeySpec,
        descending: Boolean,
        unique: Boolean,
        keyRecLen: Int,
        numKeys: Int
    ): ByteArray {
        val header = ByteArray(PAGE_SIZE)

        putInt32(header, 0, rootPage)
        putInt32(header, 4, pageCount)

        var keyFormat = 0
        if (spec.keyType == 'C') keyFormat = keyFormat or KEY_FORMAT_STRING
        if (descending) keyFormat = keyFormat or KEY_FORMAT_DESCENDING
        if (unique) keyFormat = keyFormat or KEY_FORMAT_UNIQUE
        header[8] = keyFormat.toByte()

        header[9] = spec.keyType.code.toByte()

        // Constante que escribe TDbf en los NDX.
        putUInt16(header, 10, 0x5800)

        putUInt16(header, 12, spec.keyLength)
        putUInt16(header, 14, numKeys)
        // 0 para C, 1 para D/N (igual que TDbf).
        putUInt16(header, 16, if (spec.keyType == 'C' || spec.keyType == 'L') 0 else 1)
        putUInt16(header, 18, keyRecLen)

        header[20] = 4 // versión que usa el BDE/TDbf para NDX
        header[23] = if (unique) UNIQUE_UNIQUE.toByte() else UNIQUE_NONE.toByte()

        // Expresión de la clave, terminada en NUL, desde el offset 24.
        val expression = spec.expression.toByteArray(Charsets.ISO_8859_1)
        val expressionLength = minOf(expression.size, 219)
        System.arraycopy(expression, 0, header, 24, expressionLength)
        header[24 + expressionLength] = 0

        // KeyExist = 1, como en TIndexFile.CreateIndex de TDbf.
        header[246] = 1
        // FirstNode / LastNode quedan a 0.

        return header
    }

    private fun serializePage(page: BuildPage, keyLength: Int, keyRecLen: Int): ByteArray {
        val out = ByteArray(PAGE_SIZE)
        // En un nodo interno la última entrada es el hijo derecho y no se
        // cuenta en NumEntries.
        val numEntries = if (page.leaf) page.entries.size else page.entries.size - 1
        putInt32(out, 0, numEntries)

        var offset = PAGE_HEADER_SIZE
        for (entry in page.entries) {
            putInt32(out, offset, entry.lowerPage)
            putInt32(out, offset + 4, entry.recNo)
            System.arraycopy(entry.key, 0, out, offset + 8, keyLength)
            offset += keyRecLen
        }
        return out
    }

    /**
     * Reparte [count] hijos en el mínimo número de bloques sin superar
     * [maxPerGroup], de forma equilibrada. Como NumKeys siempre es mucho
     * mayor que 2, nunca se generan bloques de un solo hijo salvo la raíz.
     */
    private fun balancedGroups(count: Int, maxPerGroup: Int): IntArray {
        if (count <= maxPerGroup) return intArrayOf(count)
        val groups = (count + maxPerGroup - 1) / maxPerGroup
        val base = count / groups
        val remainder = count % groups
        return IntArray(groups) { index ->
            if (index < remainder) base + 1 else base
        }
    }

    // ------------------------------------------------------- lectura del árbol

    private class RawHeader(
        val keyLength: Int,
        val keyType: Char,
        val expression: String,
        val descending: Boolean,
        val unique: Boolean,
        val rootPage: Int,
        val pageCount: Int,
        val keyRecLen: Int,
        val numKeys: Int
    )

    private class PageData(
        val pageNo: Int,
        val entries: List<PageEntry>,
        val leaf: Boolean
    )

    private fun parseHeader(file: File): RawHeader? {
        if (!file.isFile || file.length() < PAGE_SIZE) return null

        return RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < PAGE_SIZE) return@use null

            val header = ByteArray(PAGE_SIZE)
            raf.readFully(header)

            val rootPage = getInt32(header, 0)
            val pageCount = getInt32(header, 4)
            val keyFormat = header[8].toInt() and 0xFF
            val keyType = (header[9].toInt() and 0xFF).toChar().uppercaseChar()
            val keyLength = getUInt16(header, 12)
            val storedKeyRecLen = getUInt16(header, 18)

            if (keyType !in "CNDL") return@use null
            if (keyLength !in 1..MAX_KEY_LENGTH) return@use null

            val keyRecLen = if (storedKeyRecLen == 0) {
                (keyLength + 8 + 3) and -4
            } else {
                storedKeyRecLen
            }
            if (keyRecLen < keyLength + 8 || keyRecLen > PAGE_SIZE - PAGE_HEADER_SIZE) {
                return@use null
            }

            val numKeys = (PAGE_SIZE - PAGE_HEADER_SIZE) / keyRecLen
            if (numKeys < 2) return@use null

            if (pageCount < 2 || rootPage < 1 || rootPage >= pageCount) return@use null
            if (pageCount.toLong() * PAGE_SIZE > raf.length()) return@use null

            // KeyDesc: 220 bytes (24..243) terminados en NUL.
            val expressionLength = (24 until 244)
                .firstOrNull { header[it].toInt() == 0 }
                ?.minus(24) ?: 219
            val expression = String(
                header,
                24,
                expressionLength,
                Charsets.ISO_8859_1
            )

            RawHeader(
                keyLength = keyLength,
                keyType = keyType,
                expression = expression,
                descending = (keyFormat and KEY_FORMAT_DESCENDING) != 0,
                unique = (keyFormat and (KEY_FORMAT_UNIQUE or KEY_FORMAT_DISTINCT)) != 0,
                rootPage = rootPage,
                pageCount = pageCount,
                keyRecLen = keyRecLen,
                numKeys = numKeys
            )
        }
    }

    /**
     * Recorre el árbol en orden físico. [visitor] se invoca por cada entrada
     * de hoja; devolver false aborta el recorrido.
     *
     * Además de recorrer, valida la estructura: páginas dentro de rango, sin
     * ciclos, todas las hojas a la misma profundidad y coherencia entre la
     * clave de cada entrada interna y la clave alta del hijo (salvo el hijo
     * derecho, cuya clave TDbf no usa y puede quedar obsoleta).
     */
    private fun walk(
        file: File,
        raw: RawHeader,
        visitor: (PageEntry) -> Boolean
    ): Boolean {
        return RandomAccessFile(file, "r").use { raf ->
            val fileLength = raf.length()
            val visited = HashSet<Int>()
            val leafDepths = HashSet<Int>()
            var ok = true

            fun visit(pageNo: Int, depth: Int): ByteArray? {
                if (!ok) return null
                if (pageNo < 1 || pageNo >= raw.pageCount || !visited.add(pageNo)) {
                    ok = false
                    return null
                }

                val page = readPage(raf, fileLength, raw, pageNo)
                if (page == null) {
                    ok = false
                    return null
                }

                if (page.leaf) {
                    leafDepths.add(depth)
                    for (entry in page.entries) {
                        if (!visitor(entry)) {
                            ok = false
                            return null
                        }
                    }
                    return page.entries.lastOrNull()?.key
                        ?: ByteArray(raw.keyLength) { 0x20.toByte() }
                }

                var highKey: ByteArray? = null
                for (index in page.entries.indices) {
                    val entry = page.entries[index]
                    val childHigh = visit(entry.lowerPage, depth + 1) ?: return null
                    // La última entrada es el hijo derecho: TDbf no usa su
                    // clave para buscar y puede dejarla obsoleta tras un split.
                    if (index < page.entries.size - 1 && !childHigh.contentEquals(entry.key)) {
                        ok = false
                        return null
                    }
                    highKey = childHigh
                }
                return highKey
            }

            visit(raw.rootPage, 0)
            ok && leafDepths.size <= 1
        }
    }

    private fun readPage(
        raf: RandomAccessFile,
        fileLength: Long,
        raw: RawHeader,
        pageNo: Int
    ): PageData? {
        val offset = pageNo.toLong() * PAGE_SIZE
        if (offset < 0 || offset + PAGE_SIZE > fileLength) return null

        raf.seek(offset)
        val buffer = ByteArray(PAGE_SIZE)
        raf.readFully(buffer)

        val numEntries = getInt32(buffer, 0)
        if (numEntries < 0 || numEntries > raw.numKeys) return null

        // Una hoja tiene LowerPageNo = 0 en su primera entrada. En un nodo
        // interno la primera entrada apunta al hijo izquierdo.
        val firstLowerPage = getInt32(buffer, PAGE_HEADER_SIZE)
        val leaf = firstLowerPage == 0
        val count = if (leaf) numEntries else numEntries + 1
        if (count > raw.numKeys) return null
        if (PAGE_HEADER_SIZE.toLong() + count.toLong() * raw.keyRecLen > PAGE_SIZE) {
            return null
        }

        val entries = ArrayList<PageEntry>(count)
        for (i in 0 until count) {
            val entryOffset = PAGE_HEADER_SIZE + i * raw.keyRecLen
            val lowerPage = getInt32(buffer, entryOffset)
            val recNo = getInt32(buffer, entryOffset + 4)
            val key = buffer.copyOfRange(
                entryOffset + 8,
                entryOffset + 8 + raw.keyLength
            )

            if (leaf) {
                if (lowerPage != 0) return null
            } else {
                if (lowerPage < 1 || lowerPage >= raw.pageCount) return null
            }

            entries.add(PageEntry(lowerPage, recNo, key))
        }
        return PageData(pageNo, entries, leaf)
    }

    // ------------------------------------------------------------ utilidades

    private fun getInt32(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun putInt32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun getUInt16(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun putUInt16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun doubleToLe(value: Double): ByteArray {
        return ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putDouble(value)
            .array()
    }

    private fun leToDouble(bytes: ByteArray): Double {
        return ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getDouble(0)
    }

    private fun isValidDate(year: Int, month: Int, day: Int): Boolean {
        if (year !in 1..9999) return false
        if (month !in 1..12) return false
        if (day < 1) return false
        val maxDay = when (month) {
            2 -> if (isLeapYear(year)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        return day <= maxDay
    }

    private fun isLeapYear(year: Int): Boolean {
        return (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
    }

    /**
     * Días desde 1970-01-01 (algoritmo de Howard Hinnant). Se usa en lugar de
     * java.time para no exigir API 26 en Android.
     */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        var y = year
        if (month <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era.toLong() * 146097L + dayOfEra.toLong() - 719468L
    }

    /** 1899-12-30 es el día 0 de TDateTime en Delphi. */
    private val DATE_EPOCH_DAYS: Long = daysFromCivil(1899, 12, 30)
}
