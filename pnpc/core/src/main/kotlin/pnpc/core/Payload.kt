package pnpc.core

import java.nio.charset.StandardCharsets

/**
 * What goes inside the encrypted payload of a packet. Every payload starts with a type byte and is
 * zero-padded to its packet class.
 */
object Payload {
    const val NOOP = 0x00
    const val TEXT = 0x01
    const val FILE_HEAD = 0x02
    const val FILE_CHUNK = 0x03
    const val ACK = 0x10
    const val HANDOVER_REQUEST = 0x11
    const val HANDOVER = 0x12
    const val MOVE_RELAY = 0x13
    const val CLOSE = 0x14
    const val CALL_RING = 0x20
    const val CALL_ACCEPT = 0x21
    const val CALL_END = 0x22

    /** Text bytes per SMALL packet: 256 minus type, message ID, part, parts and length. */
    const val TEXT_PER_PART = 256 - 15
    /** File bytes per BULK packet: 65,536 minus type, message ID, index and length. */
    const val CHUNK_DATA = 65_536 - 17
    const val MAX_FILE_BYTES = 4L shl 30
    const val MAX_TEXT_PARTS = 64

    const val KIND_PHOTO = 1
    const val KIND_FILE = 2
    const val KIND_VOICE = 3

    const val END_HANGUP = 0
    const val END_DECLINE = 1
    const val END_BUSY = 2
    const val END_TIMEOUT = 3

    fun small(type: Int, body: (ByteArray) -> Unit = {}): ByteArray {
        val b = ByteArray(PacketClass.SMALL.payloadLen)
        b[0] = type.toByte()
        body(b)
        return b
    }

    fun textParts(msgId: Long, text: String): List<ByteArray> {
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        val parts = maxOf(1, (utf8.size + TEXT_PER_PART - 1) / TEXT_PER_PART)
        require(parts <= MAX_TEXT_PARTS) { "text too long: at most ${MAX_TEXT_PARTS * TEXT_PER_PART} bytes" }
        return (0 until parts).map { p ->
            val from = p * TEXT_PER_PART
            val n = minOf(TEXT_PER_PART, utf8.size - from)
            small(TEXT) { b ->
                Bytes.putU64(b, 1, msgId)
                Bytes.putU16(b, 9, p)
                Bytes.putU16(b, 11, parts)
                Bytes.putU16(b, 13, n)
                System.arraycopy(utf8, from, b, 15, n)
            }
        }
    }

    data class FileHead(
        val msgId: Long, val kind: Int, val size: Long, val chunks: Int, val durationMs: Int,
        val name: String, val mime: String,
    )

    fun fileHead(h: FileHead): ByteArray {
        val name = h.name.toByteArray(StandardCharsets.UTF_8).let { if (it.size > 120) it.copyOf(120) else it }
        val mime = h.mime.toByteArray(StandardCharsets.UTF_8).let { if (it.size > 80) it.copyOf(80) else it }
        return small(FILE_HEAD) { b ->
            Bytes.putU64(b, 1, h.msgId)
            b[9] = h.kind.toByte()
            Bytes.putU64(b, 10, h.size)
            Bytes.putU32(b, 18, h.chunks.toLong())
            Bytes.putU32(b, 22, h.durationMs.toLong())
            b[26] = name.size.toByte()
            System.arraycopy(name, 0, b, 27, name.size)
            b[27 + name.size] = mime.size.toByte()
            System.arraycopy(mime, 0, b, 28 + name.size, mime.size)
        }
    }

    fun parseFileHead(b: ByteArray): FileHead {
        val nameLen = Bytes.u8(b, 26)
        require(nameLen <= 120)
        val mimeLen = Bytes.u8(b, 27 + nameLen)
        require(mimeLen <= 80)
        val h = FileHead(
            msgId = Bytes.u64(b, 1),
            kind = Bytes.u8(b, 9),
            size = Bytes.u64(b, 10),
            chunks = Bytes.u32(b, 18).toInt(),
            durationMs = Bytes.u32(b, 22).toInt(),
            name = String(b, 27, nameLen, StandardCharsets.UTF_8),
            mime = String(b, 28 + nameLen, mimeLen, StandardCharsets.UTF_8),
        )
        require(h.size in 0..MAX_FILE_BYTES && h.chunks == chunksFor(h.size)) { "inconsistent file header" }
        return h
    }

    fun chunksFor(size: Long): Int = maxOf(1L, (size + CHUNK_DATA - 1) / CHUNK_DATA).toInt()

    fun fileChunk(msgId: Long, index: Int, data: ByteArray, off: Int, len: Int): ByteArray {
        require(len in 0..CHUNK_DATA)
        val b = ByteArray(PacketClass.BULK.payloadLen)
        b[0] = FILE_CHUNK.toByte()
        Bytes.putU64(b, 1, msgId)
        Bytes.putU32(b, 9, index.toLong())
        Bytes.putU32(b, 13, len.toLong())
        System.arraycopy(data, off, b, 17, len)
        return b
    }

    /** Block ranges handed over: (segment, first block, count). */
    data class Range(val segment: Int, val first: Int, val count: Int)

    const val MAX_RANGES = 40

    fun handover(ranges: List<Range>): ByteArray {
        require(ranges.size <= MAX_RANGES)
        return small(HANDOVER) { b ->
            b[1] = ranges.size.toByte()
            ranges.forEachIndexed { i, r ->
                Bytes.putU16(b, 2 + 6 * i, r.segment)
                Bytes.putU16(b, 4 + 6 * i, r.first)
                Bytes.putU16(b, 6 + 6 * i, r.count)
            }
        }
    }

    fun parseHandover(b: ByteArray): List<Range> {
        val n = Bytes.u8(b, 1)
        require(n <= MAX_RANGES)
        return (0 until n).map { i -> Range(Bytes.u16(b, 2 + 6 * i), Bytes.u16(b, 4 + 6 * i), Bytes.u16(b, 6 + 6 * i)) }
    }

    fun moveRelay(address: String): ByteArray {
        val a = address.toByteArray(StandardCharsets.UTF_8)
        require(a.size <= 250) { "relay address too long" }
        return small(MOVE_RELAY) { b ->
            Bytes.putU16(b, 1, a.size)
            System.arraycopy(a, 0, b, 3, a.size)
        }
    }

    fun parseMoveRelay(b: ByteArray): String {
        val n = Bytes.u16(b, 1)
        require(n <= 250)
        return String(b, 3, n, StandardCharsets.UTF_8)
    }

    fun call(type: Int, callId: ByteArray, extra: Long = 0): ByteArray {
        require(callId.size == 16)
        return small(type) { b ->
            System.arraycopy(callId, 0, b, 1, 16)
            Bytes.putU64(b, 17, extra)
        }
    }
}
