package com.dbfplus.android.dbf

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * Motor DBF: lee y escribe tablas xBase (dBASE III/IV, FoxPro/VFP).
 *
 * Solo depende de java.io, asi que se puede probar fuera de Android.
 */
class DbfTable private constructor(val file: File) : Closeable {

    private var raf = RandomAccessFile(file, "rw")
    private val lock = Any()

    var version: Int = 0x03
        private set
    var recordCount: Int = 0
        private set
    var headerLength: Int = 33
        private set
    var recordLength: Int = 1
        private set
    var codepage: Int = CodePages.DEFAULT
        private set
    var charset: Charset = CodePages.charset(CodePages.DEFAULT)
        private set

    val fields: MutableList<DbfField> = mutableListOf()
    var memo: MemoStore? = null
        private set
    var memoFile: File? = null
        private set

    val hasMemo: Boolean get() = memo != null
    val hasMemoFields: Boolean
        get() = fields.any { it.type.uppercaseChar() in charArrayOf('M', 'G', 'P') }
    /** Hay campos memo pero no se encontro su archivo .dbt/.fpt. */
    val memoMissing: Boolean get() = hasMemoFields && memo == null
    val fileName: String get() = file.name

    // ------------------------------------------------------------------ abrir

    private fun readHeader(memoOverride: File?) {
        val header = ByteArray(32)
        raf.seek(0)
        if (raf.length() < 32) throw IllegalArgumentException("El archivo es demasiado pequeño para ser un DBF")
        raf.readFully(header)

        version = header[0].toInt() and 0xFF
        recordCount = MemoStore.readLe32(header, 4)
        headerLength = le16(header, 8)
        recordLength = le16(header, 10)
        codepage = header[29].toInt() and 0xFF
        charset = CodePages.charset(codepage)

        // Si el archivo no es DBF (por ejemplo una base SQLite con extension
        // .db3) la cabecera produce longitudes absurdas. Validamos antes de
        // reservar memoria para evitar un cierre por OutOfMemory.
        if (version !in DBF_VERSIONS) {
            throw IllegalArgumentException(
                "El archivo no es una tabla DBF válida (firma 0x${version.toString(16).uppercase()})"
            )
        }
        if (headerLength < 33 || recordLength < 1 || headerLength > raf.length()) {
            throw IllegalArgumentException("Cabecera DBF no válida")
        }
        if (recordCount < 0) recordCount = 0

        // Ajustamos el numero de registros a lo que realmente cabe en el
        // archivo: una cabecera danada no debe intentar crear arreglos enormes.
        val maxRecords = ((raf.length() - headerLength) / recordLength)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
        if (recordCount.toLong() > maxRecords) recordCount = maxRecords.toInt()

        fields.clear()
        var pos = 32
        var offset = 1
        while (pos + 32 <= headerLength) {
            raf.seek(pos.toLong())
            val fd = ByteArray(32)
            raf.readFully(fd)
            if ((fd[0].toInt() and 0xFF) == 0x0D) break
            val rawName = String(fd, 0, 11, Charsets.US_ASCII)
            val name = rawName.substringBefore('\u0000').trim()
            if (name.isEmpty()) break
            val type = (fd[11].toInt() and 0xFF).toChar()
            val len = fd[16].toInt() and 0xFF
            val dec = fd[17].toInt() and 0xFF
            val flags = fd[18].toInt() and 0xFF
            val f = DbfField(name, type, len, dec, flags)
            f.offset = offset
            offset += len
            fields.add(f)
            pos += 32
        }

        if (offset > recordLength) {
            // Cabecera incoherente: nos guiamos por la suma de los campos.
            recordLength = offset
        }

        openMemo(memoOverride)
    }

    private fun openMemo(override: File?) {
        if (!hasMemoFields) return
        val candidate = override?.takeIf { it.exists() } ?: findMemoFile()
        // Un memo de 0 bytes suele ser un resto de una copia fallida: se trata
        // como ausente para que no oculte el aviso de memo faltante.
        if (candidate == null || !candidate.isFile || candidate.length() == 0L) return
        val kind = if (candidate.extension.equals("fpt", true)) MemoStore.Kind.FPT else MemoStore.Kind.DBT
        try {
            memoFile = candidate
            memo = MemoStore(candidate, kind, charset)
        } catch (e: Exception) {
            // Un memo ilegible no debe impedir abrir la tabla.
            memo = null
            memoFile = null
        }
    }

    /**
     * Busca el archivo memo del DBF sin depender de mayusculas: en muchos
     * sistemas el memo se llama .DBT o .FPT y antes no se encontraba, por eso
     * los campos memo salian vacios.
     */
    private fun findMemoFile(): File? {
        val dir = file.parentFile ?: return null
        val base = file.name.substringBeforeLast('.', file.name)
        val siblings = dir.listFiles() ?: return null
        return siblings.firstOrNull { f ->
            f.isFile &&
                f.name.substringBeforeLast('.', f.name).equals(base, ignoreCase = true) &&
                (f.extension.equals("dbt", true) || f.extension.equals("fpt", true))
        }
    }

    /**
     * Abre el memo si existe o lo crea si la tabla declara campos memo pero
     * falta el archivo. Asi una tabla sin su .dbt/.fpt puede seguir editandose.
     */
    fun ensureMemo(): MemoStore? = synchronized(lock) {
        memo?.let { return it }
        if (!hasMemoFields) return null
        val dir = file.parentFile ?: return null
        dir.mkdirs()
        val existing = findMemoFile()
        val useFpt = existing?.extension?.equals("fpt", true)
            ?: (version in setOf(0x30, 0x31, 0x32, 0xF5, 0xFB, 0xFE))
        val target = existing ?: File(
            dir, file.name.substringBeforeLast('.', file.name) + if (useFpt) ".fpt" else ".dbt"
        )
        return try {
            val kind = if (target.extension.equals("fpt", true)) MemoStore.Kind.FPT else MemoStore.Kind.DBT
            val store = MemoStore(target, kind, charset)
            memoFile = target
            memo = store
            store
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- registros

    fun isDeleted(index: Int): Boolean = synchronized(lock) {
        raf.seek(recordOffset(index))
        return (raf.read() == 0x2A)
    }

    /**
     * Lee de una sola vez las marcas de borrado de toda la tabla.
     * Evita miles de seek individuales al contar o al aplicar un filtro vacio.
     */
    fun deletedFlags(): BooleanArray = synchronized(lock) {
        val flags = BooleanArray(recordCount)
        if (recordCount == 0) return@synchronized flags
        raf.seek(headerLength.toLong())
        val buffer = ByteArray(maxOf(256 * 1024, recordLength))
        var index = 0
        while (index < recordCount) {
            val chunk = minOf(recordCount - index, buffer.size / recordLength).coerceAtLeast(1)
            raf.readFully(buffer, 0, chunk * recordLength)
            for (k in 0 until chunk) {
                flags[index + k] = (buffer[k * recordLength].toInt() and 0xFF) == 0x2A
            }
            index += chunk
        }
        flags
    }

    fun readRecord(index: Int): ByteArray = synchronized(lock) {
        val rec = ByteArray(recordLength)
        raf.seek(recordOffset(index))
        raf.readFully(rec)
        rec
    }

    fun readRaw(index: Int, field: DbfField): ByteArray = synchronized(lock) {
        val rec = ByteArray(field.length)
        raf.seek(recordOffset(index) + field.offset)
        raf.readFully(rec)
        rec
    }

    private fun recordOffset(index: Int): Long = headerLength.toLong() + index.toLong() * recordLength

    fun text(rec: ByteArray, f: DbfField): String {
        val t = f.type.uppercaseChar()
        return try {
            when (t) {
                'C' -> decode(rec, f.offset, f.length).trimEnd(' ', '\u0000')
                'N', 'F' -> decode(rec, f.offset, f.length).trim()
                'D' -> decode(rec, f.offset, f.length).trim()
                'L' -> when (rec[f.offset].toInt().toChar().uppercaseChar()) {
                    'T', 'Y' -> "T"
                    'F', 'N' -> "F"
                    else -> ""
                }
                'M', 'G', 'P' -> {
                    val ptr = rec.copyOfRange(f.offset, f.offset + f.length)
                    memo?.read(ptr) ?: ""
                }
                'I' -> MemoStore.readLe32(rec, f.offset).toString()
                'B' -> java.lang.Double.longBitsToDouble(readLe64(rec, f.offset)).toString()
                'Y' -> (readLe64(rec, f.offset) / 10000.0).toString()
                'T', '@' -> readDateTime(rec, f.offset)
                '+' -> MemoStore.readLe32(rec, f.offset).toString()
                else -> decode(rec, f.offset, f.length).trimEnd(' ', '\u0000')
            }
        } catch (e: Exception) {
            ""
        }
    }

    /** Texto tal cual esta guardado (sin formatear), util para depurar. */
    fun rawText(rec: ByteArray, f: DbfField): String {
        if (f.offset + f.length > rec.size) return ""
        return decode(rec, f.offset, f.length)
    }

    fun setText(index: Int, f: DbfField, value: String): Boolean = synchronized(lock) {
        val t = f.type.uppercaseChar()
        if (t !in charArrayOf('C', 'N', 'F', 'D', 'L', 'M', 'I', 'B', 'Y', 'T', '@', '+')) return false
        val bytes = when (t) {
            'C' -> fit(value, f.length, left = true)
            'N', 'F' -> fit(value.trim(), f.length, left = false)
            'D' -> fit(normalizeDate(value), f.length, left = true)
            'L' -> fit(if (value.isEmpty()) "?" else value.take(1).uppercase(), f.length, left = true)
            'M', 'G', 'P' -> {
                val store = memo ?: ensureMemo() ?: return false
                store.write(value, f.length).copyOf(f.length)
            }
            'I', '+' -> be32Le(value.trim().toIntOrNull() ?: 0).copyOf(f.length)
            'B' -> le64(java.lang.Double.doubleToLongBits(value.trim().replace(',', '.').toDoubleOrNull() ?: 0.0))
            'Y' -> le64(((value.trim().replace(',', '.').toDoubleOrNull() ?: 0.0) * 10000).toLong())
            'T', '@' -> writeDateTime(value)
            else -> return false
        }
        raf.seek(recordOffset(index) + f.offset)
        raf.write(bytes)
        true
    }

    /**
     * Siguiente numero para un campo autoincremento: el mayor valor guardado
     * mas uno. El campo no se edita a mano, la app lo calcula al insertar.
     */
    fun nextAutoIncrement(fieldIndex: Int): Int = synchronized(lock) {
        val field = fields.getOrNull(fieldIndex) ?: return 0
        var max = 0
        for (i in 0 until recordCount) {
            val value = text(readRecord(i), field).trim().replace("\u0000", "").toIntOrNull() ?: continue
            if (value > max) max = value
        }
        max + 1
    }

    fun appendRecord(values: Map<Int, String> = emptyMap()): Int = synchronized(lock) {
        appendRecordsLocked(listOf(values))
        recordCount - 1
    }

    /**
     * Anade varias filas en una sola pasada. La importacion CSV/XLSX usa esta
     * ruta: antes cada fila reescribia la cabecera y la fecha, lo que hacia
     * que importar miles de registros fuera muy lento.
     */
    fun appendRecords(valuesList: List<Map<Int, String>>): Int = synchronized(lock) {
        appendRecordsLocked(valuesList)
    }

    private fun appendRecordsLocked(valuesList: List<Map<Int, String>>): Int {
        if (valuesList.isEmpty()) return 0
        raf.seek(recordOffset(recordCount))

        val chunk = java.io.ByteArrayOutputStream(recordLength * 64)
        var pending = 0
        fun flushChunk() {
            if (pending == 0) return
            raf.write(chunk.toByteArray())
            chunk.reset()
            pending = 0
        }

        for (values in valuesList) {
            val rec = ByteArray(recordLength) { 0x20 }
            for ((i, v) in values) {
                val f = fields.getOrNull(i) ?: continue
                val tmp = encodeFor(f, v)
                System.arraycopy(tmp, 0, rec, f.offset, minOf(tmp.size, f.length))
            }
            chunk.write(rec)
            pending++
            // Bloques de 256 filas: equilibrio entre velocidad y memoria.
            if (pending >= 256) flushChunk()
        }
        flushChunk()
        raf.write(0x1A) // marca de fin de archivo
        recordCount += valuesList.size
        writeRecordCount()
        updateDate()
        return valuesList.size
    }

    private fun encodeFor(f: DbfField, value: String): ByteArray {
        val t = f.type.uppercaseChar()
        return when (t) {
            'C' -> fit(value, f.length, left = true)
            'N', 'F' -> fit(value.trim(), f.length, left = false)
            'D' -> fit(normalizeDate(value), f.length, left = true)
            'L' -> fit(if (value.isEmpty()) "?" else value.take(1).uppercase(), f.length, left = true)
            'M', 'G', 'P' -> (memo ?: ensureMemo())?.write(value, f.length)?.copyOf(f.length)
                ?: ByteArray(f.length) { 0x20 }
            'I', '+' -> be32Le(value.trim().toIntOrNull() ?: 0)
            'B' -> le64(java.lang.Double.doubleToLongBits(value.trim().replace(',', '.').toDoubleOrNull() ?: 0.0))
            'Y' -> le64(((value.trim().replace(',', '.').toDoubleOrNull() ?: 0.0) * 10000).toLong())
            'T', '@' -> writeDateTime(value)
            else -> fit(value, f.length, left = true)
        }
    }

    fun setDeleted(index: Int, deleted: Boolean): Boolean = synchronized(lock) {
        raf.seek(recordOffset(index))
        raf.write(if (deleted) 0x2A else 0x20)
        true
    }

    // ----------------------------------------------------------- mantenimiento

    /** Compacta: elimina fisicamente los registros marcados como borrados. */
    fun pack(): Int = synchronized(lock) {
        val tmp = File(file.parentFile, "${file.name}.pack")
        val removed: Int
        RandomAccessFile(tmp, "rw").use { out ->
            out.write(readHeaderBytes())
            var written = 0
            var read = 0
            var deleted = 0
            while (read < recordCount) {
                val rec = readRecord(read)
                if ((rec[0].toInt() and 0xFF) == 0x2A) {
                    deleted++
                } else {
                    out.write(rec)
                    written++
                }
                read++
            }
            out.write(0x1A)
            removed = deleted
            writeCountInto(out, written)
        }
        raf.close()
        if (file.exists()) file.delete()
        tmp.renameTo(file)
        reopen()
        removed
    }

    /** Vacia la tabla dejando la estructura. */
    fun zap() = synchronized(lock) {
        raf.setLength(headerLength.toLong())
        raf.seek(headerLength.toLong())
        raf.write(0x1A)
        recordCount = 0
        writeRecordCount()
        updateDate()
    }

    /** Agrega un campo al final y reescribe todos los registros. */
    fun addField(name: String, type: Char, length: Int, decimals: Int) = synchronized(lock) {
        val nf = DbfField(name.trim().uppercase(), type.uppercaseChar(), length, decimals)
        val newFields = fields.map { it.copy() } + nf
        rebuild(newFields) { old, _ -> old }
        if (nf.type.uppercaseChar() in charArrayOf('M', 'G', 'P')) ensureMemoHeader()
    }

    /**
     * Marca la cabecera como "con memo" y prepara el .dbt/.fpt cuando se
     * agrega un campo memo a una tabla que no tenia ninguno.
     */
    private fun ensureMemoHeader() {
        val memoVersion = when (version) {
            0x03 -> 0x83
            0x04 -> 0x8B
            in setOf(0x30, 0x31, 0x32, 0x83, 0x8B, 0xCB, 0xF5, 0xFB, 0xFE) -> version
            else -> return
        }
        if (memoVersion != version) {
            version = memoVersion
            try {
                raf.seek(0)
                raf.write(version)
            } catch (_: Exception) { }
        }
        ensureMemo()
    }

    /** Elimina un campo y reescribe todos los registros. */
    fun deleteField(index: Int): Boolean = synchronized(lock) {
        if (index !in fields.indices) return false
        val newFields = fields.map { it.copy() }.toMutableList().also { it.removeAt(index) }
        val oldStart = fields[index].offset - 1 // el cuerpo no incluye la marca de borrado
        val oldLen = fields[index].length
        rebuild(newFields) { old, _ ->
            val out = ByteArray(old.size - oldLen)
            System.arraycopy(old, 0, out, 0, oldStart)
            System.arraycopy(old, oldStart + oldLen, out, oldStart, old.size - oldStart - oldLen)
            out
        }
        true
    }

    /** Cambia el nombre de un campo (solo toca la cabecera). */
    fun renameField(index: Int, newName: String): Boolean = synchronized(lock) {
        if (index !in fields.indices) return false
        val clean = newName.trim().uppercase()
        if (clean.isEmpty() || clean.length > 10) return false
        if (fields.indices.any { it != index && fields[it].name.equals(clean, true) }) return false
        val newFields = fields.map { it.copy() }
        newFields[index].name = clean
        rebuild(newFields) { old, _ -> old }
        true
    }

    /**
     * Cambia el tipo y/o tamano de un campo. Convierte el texto de cada
     * registro al nuevo formato; si el nuevo campo es mas chico se recorta.
     */
    fun alterField(index: Int, newType: Char, newLength: Int, newDecimals: Int): Boolean = synchronized(lock) {
        if (index !in fields.indices) return false
        val old = fields[index]
        val nf = DbfField(old.name, newType.uppercaseChar(), newLength, newDecimals, old.flags)
        val newFields = fields.map { it.copy() }.toMutableList().also { it[index] = nf }
        if (newType.uppercaseChar() in charArrayOf('M', 'G', 'P')) ensureMemoHeader()
        rebuild(newFields) { body, _ ->
            val rec = ByteArray(body.size + 1) { 0x20 }
            System.arraycopy(body, 0, rec, 1, body.size)
            val txt = text(rec, old)
            val enc = encodeFor(nf, txt)
            val start = old.offset - 1
            val out = ByteArray(body.size - old.length + nf.length)
            System.arraycopy(body, 0, out, 0, start)
            System.arraycopy(enc, 0, out, start, minOf(nf.length, enc.size))
            if (enc.size < nf.length) {
                for (i in start + enc.size until start + nf.length) out[i] = 0x20
            }
            System.arraycopy(body, start + old.length, out, start + nf.length, body.size - start - old.length)
            out
        }
        true
    }

    /** Duplica un campo (definicion y datos) con un nombre nuevo. */
    fun copyField(index: Int, newName: String): Boolean = synchronized(lock) {
        if (index !in fields.indices) return false
        val clean = newName.trim().uppercase()
        if (clean.isEmpty() || clean.length > 10) return false
        if (fields.any { it.name.equals(clean, true) }) return false
        val src = fields[index]
        val nf = DbfField(clean, src.type, src.length, src.decimals, src.flags)
        val newFields = fields.map { it.copy() } + nf
        rebuild(newFields) { body, _ ->
            val start = src.offset - 1
            val out = ByteArray(body.size + src.length)
            System.arraycopy(body, 0, out, 0, body.size)
            System.arraycopy(body, start, out, body.size, src.length)
            out
        }
        true
    }

    /** Cambia el byte de version (tipo de tabla) y la fecha de actualizacion. */
    fun setTableType(newVersion: Int) = synchronized(lock) {
        version = newVersion and 0xFF
        raf.seek(0)
        raf.write(version)
        updateDate()
        raf.seek(raf.length())
    }

    /** Cantidad de registros activos (sin contar los marcados como borrados). */
    fun activeCount(): Int = synchronized(lock) {
        deletedFlags().count { !it }
    }

    /** Fecha de la ultima actualizacion guardada en la cabecera. */
    fun lastUpdate(): String = synchronized(lock) {
        val b = ByteArray(3)
        raf.seek(1)
        raf.readFully(b)
        val y = (b[0].toInt() and 0xFF) + 1900
        val m = b[1].toInt() and 0xFF
        val d = b[2].toInt() and 0xFF
        if (m in 1..12 && d in 1..31) String.format("%04d-%02d-%02d", y, m, d) else ""
    }

    fun info(): TableInfo = synchronized(lock) {
        val active = activeCount()
        TableInfo(
            version = version,
            recordCount = recordCount,
            activeRecords = active,
            deletedRecords = recordCount - active,
            headerLength = headerLength,
            recordLength = recordLength,
            codepage = codepage,
            codepageName = CodePages.label(codepage),
            lastUpdate = lastUpdate(),
            memoFile = memoFile?.name,
            fieldCount = fields.size
        )
    }

    /**
     * Reescribe el archivo con una nueva lista de campos.
     * [map] recibe el registro viejo y el nuevo indice y devuelve los bytes nuevos
     * (sin contar la marca de borrado, que se conserva aparte).
     */
    private fun rebuild(newFields: List<DbfField>, map: (ByteArray, Int) -> ByteArray) {
        var off = 1
        newFields.forEach { it.offset = off; off += it.length }
        val newRecLen = off
        val newHeaderLen = 32 + 32 * newFields.size + 1

        val tmp = File(file.parentFile, "${file.name}.tmp")
        RandomAccessFile(tmp, "rw").use { out ->
            val h = ByteArray(32)
            raf.seek(0)
            raf.readFully(h)
            putLe32(h, 4, 0)
            putLe16(h, 8, newHeaderLen)
            putLe16(h, 10, newRecLen)
            out.write(h)

            for (f in newFields) {
                val d = ByteArray(32) { 0x00 }
                val nm = f.name.toByteArray(Charsets.US_ASCII)
                System.arraycopy(nm, 0, d, 0, minOf(10, nm.size))
                d[11] = f.type.code.toByte()
                d[16] = f.length.toByte()
                d[17] = f.decimals.toByte()
                d[18] = f.flags.toByte()
                out.write(d)
            }
            out.write(0x0D)

            var count = 0
            for (i in 0 until recordCount) {
                val old = readRecord(i)
                var body = map(old.copyOfRange(1, old.size), i)
                if (body.size != newRecLen - 1) {
                    val want = newRecLen - 1
                    body = if (body.size > want) body.copyOf(want)
                    else ByteArray(want) { 0x20 }.also { System.arraycopy(body, 0, it, 0, body.size) }
                }
                out.write(old[0].toInt())
                out.write(body)
                count++
            }
            out.write(0x1A)
            writeCountInto(out, count)
        }

        memo?.close()
        memo = null
        raf.close()
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        reopen()
    }

    // ------------------------------------------------------------------ guardar

    /** Fuerza el volcado a disco. */
    fun flush() = synchronized(lock) {
        try { raf.fd.sync() } catch (_: Exception) { }
    }

    fun bytes(): ByteArray = synchronized(lock) {
        flush()
        file.readBytes()
    }

    // ------------------------------------------------------------------ interno

    private fun reopen() {
        raf = RandomAccessFile(file, "rw")
        fields.clear()
        memoFile = null
        readHeader(null)
    }

    private fun readHeaderBytes(): ByteArray {
        raf.seek(0)
        val h = ByteArray(headerLength)
        raf.readFully(h)
        return h
    }

    private fun writeRecordCount() = synchronized(lock) {
        raf.seek(4)
        val b = ByteArray(4)
        putLe32(b, 0, recordCount)
        raf.write(b)
        raf.seek(raf.length())
    }

    private fun writeCountInto(out: RandomAccessFile, n: Int) {
        out.seek(4)
        val b = ByteArray(4)
        putLe32(b, 0, n)
        out.write(b)
        out.seek(out.length())
    }

    private fun updateDate() {
        val now = java.util.Calendar.getInstance()
        raf.seek(1)
        raf.write(now.get(java.util.Calendar.YEAR) - 1900)
        raf.write(now.get(java.util.Calendar.MONTH) + 1)
        raf.write(now.get(java.util.Calendar.DAY_OF_MONTH))
        raf.seek(raf.length())
    }

    private fun decode(b: ByteArray, off: Int, len: Int): String =
        String(b, off, minOf(len, b.size - off), charset)

    private fun fit(value: String, len: Int, left: Boolean): ByteArray {
        var bytes = value.toByteArray(charset)
        if (bytes.size > len) bytes = bytes.copyOf(len)
        val out = ByteArray(len) { 0x20 }
        if (left) {
            System.arraycopy(bytes, 0, out, 0, bytes.size)
        } else {
            System.arraycopy(bytes, 0, out, len - bytes.size, bytes.size)
        }
        return out
    }

    private fun normalizeDate(v: String): String {
        val t = v.trim()
        if (t.isEmpty()) return " ".repeat(8)
        val digits = t.filter { it.isDigit() }
        if (digits.length == 8) return digits
        // aceptar dd/mm/aaaa o aaaa-mm-dd
        val parts = t.split('/', '-', '.')
        if (parts.size == 3) {
            val a = parts[0]; val b = parts[1]; val c = parts[2]
            return when {
                a.length == 4 -> a + b.padStart(2, '0') + c.padStart(2, '0')
                c.length == 4 -> c + b.padStart(2, '0') + a.padStart(2, '0')
                else -> " ".repeat(8)
            }
        }
        return " ".repeat(8)
    }

    private fun readDateTime(rec: ByteArray, off: Int): String {
        val j = MemoStore.readLe32(rec, off)
        val ms = MemoStore.readLe32(rec, off + 4)
        if (j <= 0) return ""
        val (y, m, d) = fromJulian(j)
        val secs = ms / 1000
        return String.format("%04d-%02d-%02d %02d:%02d:%02d", y, m, d, secs / 3600, (secs / 60) % 60, secs % 60)
    }

    private fun writeDateTime(v: String): ByteArray {
        val out = ByteArray(8)
        val t = v.trim().replace('T', ' ')
        if (t.isEmpty()) return out
        val datePart = t.substringBefore(' ')
        val timePart = if (t.contains(' ')) t.substringAfter(' ') else "00:00:00"
        val dp = datePart.split('/', '-', '.')
        if (dp.size != 3) return out
        val (y, m, d) = if (dp[0].length == 4) Triple(dp[0].toInt(), dp[1].toInt(), dp[2].toInt())
        else Triple(dp[2].toInt(), dp[1].toInt(), dp[0].toInt())
        val j = toJulian(y, m, d)
        val tp = timePart.split(':')
        val ms = ((tp.getOrNull(0)?.toIntOrNull() ?: 0) * 3600 +
            (tp.getOrNull(1)?.toIntOrNull() ?: 0) * 60 +
            (tp.getOrNull(2)?.toIntOrNull() ?: 0)) * 1000
        putLe32(out, 0, j)
        putLe32(out, 4, ms)
        return out
    }

    override fun close() {
        try { memo?.close() } catch (_: Exception) { }
        try { raf.close() } catch (_: Exception) { }
    }

    companion object {
        /** Firmas de cabecera DBF conocidas (dBASE, FoxPro, Visual FoxPro). */
        private val DBF_VERSIONS = setOf(
            0x02, 0x03, 0x04, 0x05, 0x07, 0x30, 0x31, 0x32, 0x43, 0x63,
            0x83, 0x8B, 0x8E, 0xCB, 0xE5, 0xF5, 0xFB, 0xFE
        )

        fun open(file: File, memoFile: File? = null): DbfTable {
            val t = DbfTable(file)
            t.readHeader(memoFile)
            return t
        }

        /** Crea una tabla DBF vacia con la estructura indicada. */
        fun create(
            file: File,
            defs: List<DbfField>,
            version: Int = 0x03,
            codepage: Int = CodePages.DEFAULT
        ): DbfTable {
            val list = defs.map {
                DbfField(it.name.trim().uppercase(), it.type.uppercaseChar(), it.length, it.decimals, it.flags)
            }
            require(list.isNotEmpty()) { "La tabla necesita al menos un campo" }
            val headerLen = 32 + 32 * list.size + 1
            var recLen = 1
            list.forEach { recLen += it.length }

            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { out ->
                out.setLength(0)
                val h = ByteArray(32)
                h[0] = version.toByte()
                val now = java.util.Calendar.getInstance()
                h[1] = (now.get(java.util.Calendar.YEAR) - 1900).toByte()
                h[2] = (now.get(java.util.Calendar.MONTH) + 1).toByte()
                h[3] = now.get(java.util.Calendar.DAY_OF_MONTH).toByte()
                putLe32(h, 4, 0)
                putLe16(h, 8, headerLen)
                putLe16(h, 10, recLen)
                h[29] = codepage.toByte()
                out.write(h)
                for (f in list) {
                    val d = ByteArray(32)
                    val nm = f.name.toByteArray(Charsets.US_ASCII)
                    System.arraycopy(nm, 0, d, 0, minOf(10, nm.size))
                    d[11] = f.type.code.toByte()
                    d[16] = f.length.toByte()
                    d[17] = f.decimals.toByte()
                    d[18] = f.flags.toByte()
                    out.write(d)
                }
                out.write(0x0D)
                out.write(0x1A)
            }

            if (list.any { it.type.uppercaseChar() in charArrayOf('M', 'G', 'P') }) {
                val base = file.absolutePath.substringBeforeLast('.')
                // FoxPro usa FPT; dBASE III y dBASE IV (0x8B) usan DBT.
                val usesFpt = version in setOf(0x30, 0x31, 0x32, 0xF5, 0xFB, 0xFE)
                val memoFile = if (usesFpt) File("$base.fpt") else File("$base.dbt")
                val kind = if (usesFpt) MemoStore.Kind.FPT else MemoStore.Kind.DBT
                MemoStore(memoFile, kind, CodePages.charset(codepage)).close()
            }
            return open(file)
        }

        fun le16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        fun putLe16(b: ByteArray, off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte()
            b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        fun putLe32(b: ByteArray, off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte()
            b[off + 1] = ((v ushr 8) and 0xFF).toByte()
            b[off + 2] = ((v ushr 16) and 0xFF).toByte()
            b[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }

        fun readLe64(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
            return v
        }

        fun le64(v: Long): ByteArray {
            val b = ByteArray(8)
            for (i in 0..7) b[i] = ((v ushr (8 * i)) and 0xFF).toByte()
            return b
        }

        fun be32Le(v: Int): ByteArray {
            val b = ByteArray(4)
            putLe32(b, 0, v)
            return b
        }

        fun toJulian(y: Int, m: Int, d: Int): Int {
            val a = (14 - m) / 12
            val yy = y + 4800 - a
            val mm = m + 12 * a - 3
            return d + (153 * mm + 2) / 5 + 365 * yy + yy / 4 - yy / 100 + yy / 400 - 32045
        }

        fun fromJulian(j: Int): Triple<Int, Int, Int> {
            val a = j + 32044
            val b = (4 * a + 3) / 146097
            val c = a - 146097 * b / 4
            val d2 = (4 * c + 3) / 1461
            val e = c - 1461 * d2 / 4
            val m = (5 * e + 2) / 153
            val day = e - (153 * m + 2) / 5 + 1
            val month = m + 3 - 12 * (m / 10)
            val year = 100 * b + d2 - 4800 + m / 10
            return Triple(year, month, day)
        }
    }
}

/** Resumen de la cabecera del DBF, para el dialogo "Informacion de tabla". */
data class TableInfo(
    val version: Int,
    val recordCount: Int,
    val activeRecords: Int,
    val deletedRecords: Int,
    val headerLength: Int,
    val recordLength: Int,
    val codepage: Int,
    val codepageName: String,
    val lastUpdate: String,
    val memoFile: String?,
    val fieldCount: Int
) {
    val typeName: String
        get() = when (version) {
            0x02 -> "FoxBASE"
            0x03 -> "dBASE III"
            0x04 -> "dBASE IV"
            0x05 -> "dBASE V"
            0x30 -> "Visual FoxPro"
            0x31 -> "Visual FoxPro (autoincremento)"
            0x32 -> "Visual FoxPro (Varchar)"
            0x43 -> "dBASE IV SQL"
            0x63 -> "dBASE IV SQL (memo)"
            0x7B -> "dBASE IV (memo)"
            0x83 -> "dBASE III con memo"
            0x8B -> "dBASE IV con memo"
            0xCB -> "dBASE IV SQL con memo"
            0xF5 -> "FoxPro 2.x con memo"
            else -> "Desconocido (0x%02X)".format(version)
        }
}
