package com.dbfplus.android.dbf

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * Lectura/escritura de campos memo.
 *
 * Soporta los dos formatos clasicos:
 *  - DBT  (dBASE III / IV): bloques de 512 bytes, el campo guarda el numero de bloque en ASCII.
 *  - FPT  (FoxPro): cabecera de 512 bytes, el campo guarda un entero big-endian de 4 bytes.
 */
class MemoStore(
    file: File,
    val kind: Kind,
    private val charset: Charset
) : Closeable {

    enum class Kind { DBT, FPT }

    private val raf = RandomAccessFile(file, "rw")
    private val lock = Any()

    private var blockSize: Int = 512

    init {
        if (raf.length() == 0L) initEmpty()
        blockSize = if (kind == Kind.FPT) readFptBlockSize() else readDbtBlockSize()
    }

    private fun initEmpty() {
        if (kind == Kind.FPT) {
            val header = ByteArray(512)
            writeBe32(header, 0, 1)      // siguiente bloque libre
            writeBe16(header, 6, 512)    // tamano de bloque
            raf.seek(0)
            raf.write(header)
        } else {
            // Un DBT de dBASE III empieza directamente en el bloque 1.
            raf.seek(0)
            raf.write(ByteArray(512))
        }
    }

    private fun readFptBlockSize(): Int {
        raf.seek(6)
        val bs = readBe16()
        return if (bs in 32..32768) bs else 512
    }

    private fun readDbtBlockSize(): Int {
        if (raf.length() < 32) return 512
        raf.seek(20)
        val b = ByteArray(2)
        raf.readFully(b)
        val little = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
        val big = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
        // dBASE III lo guarda en little-endian y dBASE IV en big-endian; nos
        // quedamos con el valor que tenga sentido.
        return when {
            little in 256..4096 -> little
            big in 256..4096 -> big
            else -> 512
        }
    }

    // ---------------------------------------------------------------- lectura

    fun read(pointer: ByteArray): String = synchronized(lock) {
        if (pointer.isEmpty()) return ""
        val block = reference(pointer)
        if (block <= 0) return ""
        return try {
            if (kind == Kind.FPT) readFpt(block) else readDbt(block)
        } catch (e: Exception) {
            ""
        }
    }

    private fun reference(pointer: ByteArray): Int {
        if (kind == Kind.FPT) {
            if (pointer.size < 4) return 0
            return readBe32(pointer, 0)
        }
        // DBT: normalmente ASCII con el numero de bloque; dBASE IV a veces binario.
        var digits = 0
        for (b in pointer) {
            val c = b.toInt() and 0xFF
            if (c == 0x20 || c == 0x00) continue
            if (c in 0x30..0x39) { digits++; continue }
            return readLe32(pointer, 0)
        }
        if (digits == 0) return 0
        val text = String(pointer, Charsets.US_ASCII).trim()
        return text.toIntOrNull() ?: 0
    }

    private fun readDbt(block: Int): String {
        val start = block.toLong() * blockSize
        if (start >= raf.length()) return ""
        raf.seek(start)
        val available = (raf.length() - start).toInt().coerceAtMost(blockSize * 64)
        if (available <= 0) return ""
        val buf = ByteArray(available)
        raf.readFully(buf)
        var end = buf.size
        for (i in buf.indices) {
            val value = buf[i].toInt() and 0xFF
            if (value == 0x1A || value == 0x00) {
                end = i
                break
            }
        }
        return String(buf, 0, end, charset).trimEnd('\u0000', ' ')
    }

    private fun readFpt(block: Int): String {
        val start = block.toLong() * blockSize
        if (start + 8 >= raf.length()) return ""
        raf.seek(start)
        val type = readBe32()
        val len = readBe32()
        if (type != 1 || len <= 0 || len > 16 * 1024 * 1024) return ""
        val buf = ByteArray(len)
        raf.readFully(buf)
        return String(buf, charset)
    }

    // --------------------------------------------------------------- escritura

    /** Devuelve los bytes que hay que guardar en el campo del registro. */
    fun write(text: String, fieldLength: Int): ByteArray = synchronized(lock) {
        if (text.isEmpty()) {
            return if (kind == Kind.FPT) ByteArray(4) else " ".repeat(fieldLength).toByteArray(Charsets.US_ASCII)
        }
        val data = text.toByteArray(charset)
        return if (kind == Kind.FPT) {
            val block = appendFpt(data)
            be32(block)
        } else {
            val block = appendDbt(data)
            val s = block.toString().padStart(fieldLength.coerceAtMost(10), ' ')
            s.toByteArray(Charsets.US_ASCII).copyOf(fieldLength)
        }
    }

    private fun appendFpt(data: ByteArray): Int {
        val total = 8 + data.size
        val blocks = (total + blockSize - 1) / blockSize
        val startBlock = ((raf.length() + blockSize - 1) / blockSize).toInt()
        val out = ByteArray(blocks * blockSize)
        writeBe32(out, 0, 1)
        writeBe32(out, 4, data.size)
        System.arraycopy(data, 0, out, 8, data.size)
        raf.seek(startBlock.toLong() * blockSize)
        raf.write(out)
        val next = startBlock + blocks
        raf.seek(0)
        writeBe32ToFile(next)
        raf.seek(raf.length())
        return startBlock
    }

    private fun appendDbt(data: ByteArray): Int {
        var end = raf.length()
        val remainder = (end % blockSize).toInt()
        if (remainder != 0) {
            raf.seek(end)
            raf.write(ByteArray(blockSize - remainder))
            end = raf.length()
        }
        val block = (end / blockSize).toInt()
        val payload = ByteArray(data.size + 2)
        System.arraycopy(data, 0, payload, 0, data.size)
        payload[data.size] = 0x1A
        payload[data.size + 1] = 0x1A
        raf.seek(end)
        raf.write(payload)
        raf.seek(raf.length())
        return block
    }

    // ------------------------------------------------------------------ utils

    private fun readBe16(): Int {
        val b = ByteArray(2); raf.readFully(b); return readBe16(b, 0)
    }

    private fun readLe16(): Int {
        val b = ByteArray(2); raf.readFully(b); return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
    }

    private fun readBe32(): Int {
        val b = ByteArray(4); raf.readFully(b); return readBe32(b, 0)
    }

    private fun writeBe32ToFile(value: Int) {
        val b = ByteArray(4); writeBe32(b, 0, value); raf.write(b)
    }

    companion object {
        fun readBe16(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

        fun readBe32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

        fun readLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

        fun writeBe16(b: ByteArray, off: Int, v: Int) {
            b[off] = ((v ushr 8) and 0xFF).toByte()
            b[off + 1] = (v and 0xFF).toByte()
        }

        fun writeBe32(b: ByteArray, off: Int, v: Int) {
            b[off] = ((v ushr 24) and 0xFF).toByte()
            b[off + 1] = ((v ushr 16) and 0xFF).toByte()
            b[off + 2] = ((v ushr 8) and 0xFF).toByte()
            b[off + 3] = (v and 0xFF).toByte()
        }

        fun be32(v: Int): ByteArray = ByteArray(4).also { writeBe32(it, 0, v) }
    }

    override fun close() {
        try { raf.close() } catch (_: Exception) { }
    }
}
