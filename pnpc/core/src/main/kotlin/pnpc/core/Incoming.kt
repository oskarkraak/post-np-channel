package pnpc.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Reassembles texts and files from their packets. Every part is written durably before the packet
 * counts as received, so a crash never loses a part whose pad was erased.
 */
class Incoming(val dir: File) {
    init {
        dir.mkdirs()
    }

    /** Stores one text part; returns the whole text once every part is there. */
    fun textPart(msgId: Long, part: Int, parts: Int, bytes: ByteArray): String? {
        require(parts in 1..Payload.MAX_TEXT_PARTS && part in 0 until parts) { "bad text part" }
        val id = "%016x".format(msgId)
        SafeFile.write(File(dir, "t-$id-$parts-$part"), bytes)
        val files = (0 until parts).map { File(dir, "t-$id-$parts-$it") }
        if (!files.all { it.exists() }) return null
        val all = files.fold(ByteArray(0)) { acc, f -> acc + f.readBytes() }
        return String(all, StandardCharsets.UTF_8)
    }

    fun finishText(msgId: Long) {
        val id = "%016x".format(msgId)
        dir.listFiles()?.filter { it.name.startsWith("t-$id-") }?.forEach { it.delete() }
    }

    private fun base(msgId: Long) = "f-%016x".format(msgId)
    fun dataFile(msgId: Long) = File(dir, base(msgId) + ".data")
    private fun headFile(msgId: Long) = File(dir, base(msgId) + ".head")
    private fun haveFile(msgId: Long) = File(dir, base(msgId) + ".have")

    fun head(msgId: Long): Payload.FileHead? =
        headFile(msgId).takeIf { it.exists() }?.let { Payload.parseFileHead(it.readBytes()) }

    /** Stores a file header; returns it once the whole file is there. */
    fun fileHead(raw: ByteArray): Payload.FileHead? {
        val h = Payload.parseFileHead(raw)
        SafeFile.write(headFile(h.msgId), raw)
        return if (complete(h)) h else null
    }

    /** Stores one chunk; returns the header once the whole file is there. */
    fun fileChunk(msgId: Long, index: Int, data: ByteArray, off: Int, len: Int): Payload.FileHead? {
        val h = head(msgId)
        val limit = h?.chunks ?: Payload.chunksFor(Payload.MAX_FILE_BYTES)
        require(index in 0 until limit && len in 0..Payload.CHUNK_DATA) { "bad file chunk" }
        RandomAccessFile(dataFile(msgId), "rw").use { r ->
            r.seek(index.toLong() * Payload.CHUNK_DATA)
            r.write(data, off, len)
            r.fd.sync()
        }
        val have = have(msgId)
        val bits = if (have.size * 8 > index) have else have.copyOf(index / 8 + 1)
        bits[index / 8] = (bits[index / 8].toInt() or (1 shl (index % 8))).toByte()
        SafeFile.write(haveFile(msgId), bits)
        return if (h != null && complete(h)) h else null
    }

    fun have(msgId: Long): ByteArray = haveFile(msgId).takeIf { it.exists() }?.readBytes() ?: ByteArray(0)

    fun chunksHave(msgId: Long): Int = have(msgId).sumOf { Integer.bitCount(it.toInt() and 0xff) }

    private fun complete(h: Payload.FileHead): Boolean {
        val bits = have(h.msgId)
        for (i in 0 until h.chunks) {
            if (i / 8 >= bits.size || (bits[i / 8].toInt() shr (i % 8)) and 1 == 0) return false
        }
        RandomAccessFile(dataFile(h.msgId), "rw").use { it.setLength(h.size) }
        return true
    }

    fun finishFile(msgId: Long) {
        dataFile(msgId).delete()
        headFile(msgId).delete()
        haveFile(msgId).delete()
    }
}
