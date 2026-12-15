package pnpc.core

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The two sides of a contact. The phone that was USB host at the first pairing is A. */
enum class Dir(val code: Int) {
    A(0), B(1);

    fun other(): Dir = if (this == A) B else A

    companion object {
        fun of(code: Int): Dir = when (code) {
            0 -> A
            1 -> B
            else -> throw IllegalArgumentException("bad direction $code")
        }
    }
}

/** Fixed packet sizes (design §8.1). The relay sees only the class. */
enum class PacketClass(val code: Int, val payloadLen: Int) {
    /** Text, acknowledgements, handovers and other control messages. */
    SMALL(0, 256),
    /** Chunks of photos, files and voice notes. */
    BULK(1, 65_536),
    /** Call audio: two 20 ms Opus frames. */
    CALL(2, 160);

    /** Pad bytes one packet uses: the encrypted payload plus the 16-byte tag mask. */
    val padNeed: Int get() = payloadLen + Wire.TAG_LEN

    /** Bytes on the wire. */
    val wireLen: Int get() = Wire.HEADER_LEN + payloadLen + Wire.TAG_LEN

    companion object {
        fun of(code: Int): PacketClass = entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("bad class $code")
        fun ofWireLen(len: Int): PacketClass? = entries.firstOrNull { it.wireLen == len }
    }
}

/** Reliable packets are acknowledged and resent; unreliable ones (standalone acks, call audio) are not. */
enum class Stream(val code: Int) {
    RELIABLE(0), UNRELIABLE(1);

    companion object {
        fun of(code: Int): Stream = entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("bad stream $code")
    }
}

object Wire {
    const val VERSION = 1
    const val HEADER_LEN = 22
    const val TAG_LEN = 16
}

internal object Bytes {
    fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte()
        b[off + 1] = v.toByte()
    }

    fun putU32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = (v ushr (24 - 8 * i)).toByte()
    }

    fun putU64(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (56 - 8 * i)).toByte()
    }

    fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xff
    fun u16(b: ByteArray, off: Int): Int = (u8(b, off) shl 8) or u8(b, off + 1)
    fun u32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or u8(b, off + i).toLong()
        return v
    }

    fun u64(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or u8(b, off + i).toLong()
        return v
    }

    fun isZero(b: ByteArray): Boolean {
        var acc = 0
        for (x in b) acc = acc or x.toInt()
        return acc == 0
    }

    /** Constant-time comparison. */
    fun equal(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var acc = 0
        for (i in a.indices) acc = acc or (a[i].toInt() xor b[i].toInt())
        return acc == 0
    }
}

object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(b: ByteArray): String = buildString(b.size * 2) {
        for (x in b) {
            append(DIGITS[(x.toInt() ushr 4) and 15])
            append(DIGITS[x.toInt() and 15])
        }
    }

    fun decode(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { i ->
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            require(hi >= 0 && lo >= 0) { "not hex" }
            ((hi shl 4) or lo).toByte()
        }
    }
}

/** Crash-safe file writes: temp file, fsync, atomic rename (design §7). */
object SafeFile {
    fun write(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(data)
            out.fd.sync()
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDir(target.parentFile)
    }

    /** Makes a rename durable where the platform allows it (Linux and Android do; Windows doesn't need it). */
    fun syncDir(dir: File?) {
        if (dir == null) return
        try {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
        }
    }

    /** Overwrites a file with zeros, syncs it, then deletes it. */
    fun wipe(f: File) {
        if (!f.exists()) return
        try {
            java.io.RandomAccessFile(f, "rw").use { raf ->
                val zeros = ByteArray(1 shl 20)
                var left = raf.length()
                raf.seek(0)
                while (left > 0) {
                    val n = minOf(left, zeros.size.toLong()).toInt()
                    raf.write(zeros, 0, n)
                    left -= n
                }
                raf.fd.sync()
            }
        } finally {
            f.delete()
        }
    }

    fun wipeTree(dir: File) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { if (it.isDirectory) wipeTree(it) else wipe(it) }
        dir.delete()
    }
}
