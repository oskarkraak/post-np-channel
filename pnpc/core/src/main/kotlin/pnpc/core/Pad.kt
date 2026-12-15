package pnpc.core

import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import java.io.File
import java.io.RandomAccessFile

/**
 * One pad segment, stored as numbered chunk files of [chunkSize] bytes (design §7). Pads are read by
 * offset and never held in memory. Chunk files let pairing move pad material by renaming files.
 */
class PadFile(val dir: File, val length: Long, val chunkSize: Long) : AutoCloseable {
    private val open = LinkedHashMap<Int, RandomAccessFile>(8, 0.75f, true)
    private val dirty = HashSet<Int>()

    init {
        require(length > 0 && chunkSize > 0 && length % chunkSize == 0L) { "pad length must be whole chunks" }
    }

    val chunks: Int get() = (length / chunkSize).toInt()

    fun chunkFile(i: Int): File = File(dir, chunkName(i))

    @Synchronized
    private fun raf(i: Int): RandomAccessFile {
        open[i]?.let { return it }
        if (open.size >= 4) {
            val eldest = open.entries.first()
            if (eldest.key in dirty) {
                eldest.value.fd.sync()
                dirty.remove(eldest.key)
            }
            eldest.value.close()
            open.remove(eldest.key)
        }
        val f = chunkFile(i)
        check(f.exists()) { "pad chunk missing: ${f.name}" }
        val r = RandomAccessFile(f, "rw")
        open[i] = r
        return r
    }

    private inline fun forRange(offset: Long, len: Int, action: (chunk: Int, at: Long, pos: Int, n: Int) -> Unit) {
        require(offset >= 0 && len >= 0 && offset + len <= length) { "range outside the pad" }
        var pos = 0
        while (pos < len) {
            val o = offset + pos
            val chunk = (o / chunkSize).toInt()
            val at = o % chunkSize
            val n = minOf((chunkSize - at).toLong(), (len - pos).toLong()).toInt()
            action(chunk, at, pos, n)
            pos += n
        }
    }

    @Synchronized
    fun read(offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        forRange(offset, len) { chunk, at, pos, n ->
            val r = raf(chunk)
            r.seek(at)
            r.readFully(out, pos, n)
        }
        return out
    }

    /** Overwrites used pad with zeros. Call [sync] to make it durable. */
    @Synchronized
    fun erase(offset: Long, len: Int) {
        val zeros = ByteArray(minOf(len, 1 shl 16))
        forRange(offset, len) { chunk, at, _, n ->
            val r = raf(chunk)
            r.seek(at)
            var left = n
            while (left > 0) {
                val k = minOf(left, zeros.size)
                r.write(zeros, 0, k)
                left -= k
            }
            dirty += chunk
        }
    }

    @Synchronized
    fun sync() {
        for (c in dirty) open[c]?.fd?.sync()
        dirty.clear()
    }

    @Synchronized
    override fun close() {
        sync()
        open.values.forEach { it.close() }
        open.clear()
    }

    /** Overwrites the whole segment and deletes it (freeze, end of contact). */
    @Synchronized
    fun wipe() {
        open.values.forEach { it.close() }
        open.clear()
        dirty.clear()
        SafeFile.wipeTree(dir)
    }

    companion object {
        fun chunkName(i: Int) = "%06d.pad".format(i)
    }
}

/**
 * Where things live in a segment (design §7): a 256-byte setup part, then equal blocks. The first
 * half of the blocks belongs to A, the second half to B; the last original block of each half is
 * that direction's reserve.
 */
class SegmentLayout(val length: Long, val blockCount: Int, val blockSize: Long) {
    init {
        require(blockCount >= 2 && blockCount % 2 == 0)
        require(blockSize >= PacketClass.BULK.padNeed)
        require(SETUP_LEN + blockCount * blockSize <= length)
    }

    fun blockStart(i: Int): Long = SETUP_LEN + i * blockSize
    fun blockEnd(i: Int): Long = blockStart(i) + blockSize

    /** The block that holds [offset, offset + len), or -1 if the range isn't inside one block. */
    fun blockOf(offset: Long, len: Int): Int {
        if (offset < SETUP_LEN || len <= 0) return -1
        val i = ((offset - SETUP_LEN) / blockSize)
        if (i >= blockCount) return -1
        return if (offset + len <= blockEnd(i.toInt())) i.toInt() else -1
    }

    fun originalOwner(i: Int): Dir = if (i < blockCount / 2) Dir.A else Dir.B
    fun reserve(d: Dir): Int = if (d == Dir.A) blockCount / 2 - 1 else blockCount - 1
    fun isReserve(i: Int): Boolean = i == reserve(Dir.A) || i == reserve(Dir.B)

    companion object {
        const val SETUP_LEN = 256
        const val MAX_BLOCKS = 1024
        const val MIN_BLOCK = 1L shl 20

        // Setup part (design §7): mailbox IDs, access tokens and Poly1305 hash keys per direction.
        fun mailboxAt(d: Dir) = if (d == Dir.A) 0L else 32L
        fun tokenAt(d: Dir) = if (d == Dir.A) 16L else 48L
        fun macKeyAt(d: Dir) = if (d == Dir.A) 64L else 80L
        const val CONTACT_TAG_AT = 96L

        /** 1,024 blocks, or fewer for small pads so each is at least [minBlock]; always an even number. */
        fun forLength(length: Long, minBlock: Long = MIN_BLOCK): SegmentLayout {
            val usable = length - SETUP_LEN
            var count = minOf(MAX_BLOCKS.toLong(), usable / minBlock).toInt()
            count -= count % 2
            require(count >= 2) { "pad too small: need at least ${SETUP_LEN + 2 * minBlock} bytes" }
            return SegmentLayout(length, count, usable / count)
        }
    }
}

/**
 * Wegman–Carter authentication with Poly1305 (design §8.2): the hash key r stays fixed for one
 * direction of one segment, and every packet gets a fresh 16-byte mask s from the pad. This is
 * RFC 8439's one-time Poly1305 with key r || s, computed by Bouncy Castle.
 */
object Mac {
    fun tag(r: ByteArray, s: ByteArray, vararg parts: Pair<ByteArray, Int>): ByteArray {
        require(r.size == 16 && s.size == 16)
        val mac = Poly1305()
        mac.init(KeyParameter(r + s))
        for ((b, len) in parts) mac.update(b, 0, len)
        val out = ByteArray(16)
        mac.doFinal(out, 0)
        return out
    }

    fun tag(r: ByteArray, s: ByteArray, message: ByteArray): ByteArray = tag(r, s, message to message.size)
}

/** A streaming Poly1305 over a whole pad, for the copy check at pairing (design §6). */
class CopyCheck(key: ByteArray) {
    private val mac = Poly1305().apply {
        require(key.size == 32)
        init(KeyParameter(key))
    }

    fun update(b: ByteArray, off: Int = 0, len: Int = b.size) = mac.update(b, off, len)

    /** The code both people compare: eight digits from the 128-bit hash. */
    fun code(): String {
        val out = ByteArray(16)
        mac.doFinal(out, 0)
        var v = 0L
        for (i in 0 until 5) v = (v shl 8) or (out[i].toLong() and 0xff)
        val n = v % 100_000_000L
        return "%04d %04d".format(n / 10_000, n % 10_000)
    }
}
