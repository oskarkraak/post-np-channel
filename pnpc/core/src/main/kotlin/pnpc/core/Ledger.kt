package pnpc.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.TreeMap
import java.util.TreeSet
import java.util.zip.CRC32

/** Sorted, disjoint byte ranges [start, end). */
class Intervals {
    internal val map = TreeMap<Long, Long>()

    fun overlaps(start: Long, end: Long): Boolean {
        val below = map.floorEntry(start)
        if (below != null && below.value > start) return true
        val next = map.ceilingKey(start)
        return next != null && next < end
    }

    fun add(start: Long, end: Long) {
        var s = start
        var e = end
        map.floorEntry(s)?.let { if (it.value >= s) { s = it.key; e = maxOf(e, it.value) } }
        while (true) {
            val n = map.ceilingEntry(s) ?: break
            if (n.key > e) break
            e = maxOf(e, n.value)
            map.remove(n.key)
        }
        map[s] = e
    }

    fun total(): Long = map.entries.sumOf { it.value - it.key }
    fun isEmpty(): Boolean = map.isEmpty()
}

/** Per-segment bookkeeping. */
class SegState(
    val index: Int,
    val length: Long,
    val chunkSize: Long,
    val blockCount: Int,
    val blockSize: Long,
    /** Current owner of each block, as this phone sees it. */
    val owner: ByteArray,
    /** Blocks this phone has started sending from; they are never handed over. */
    val started: BooleanArray,
    /** Receive side: pad ranges of the peer's packets already used, per block. */
    val consumed: HashMap<Int, Intervals> = HashMap(),
    var wiped: Boolean = false,
) {
    val layout: SegmentLayout get() = SegmentLayout(length, blockCount, blockSize)
}

/** A reserved place in the pad for one packet. */
data class Pos(val stream: Stream, val seq: Long, val seg: Int, val offset: Long, val cls: PacketClass)

data class EraseRange(val seg: Int, val offset: Long, val len: Int)

/**
 * The crash-safe ledger of one contact (design §7). The whole state is small, and every change is
 * saved with [SafeFile.write] before it matters: before a packet leaves, and before used pad is erased.
 */
class LedgerState(var role: Dir) {
    val segments = ArrayList<SegState>()
    val nextSeq = LongArray(2)

    // Send cursor in ordinary blocks, and a separate one in reserve blocks.
    var curSeg = -1
    var curBlock = -1
    var curPos = 0L
    var resSeg = -1
    var resBlock = -1
    var resPos = 0L

    /** Reserved but possibly not yet built; recovery turns reliable ones into no-op packets. */
    val pending = ArrayList<Pos>()
    /** Used pad still to be overwritten. */
    val eraseQueue = ArrayList<EraseRange>()

    /** All of our reliable packets with seq below this are acknowledged. */
    var peerAck = 0L
    /** All of the peer's reliable packets with seq below this have arrived. */
    var recvNext = 0L
    val recvAbove = TreeSet<Long>()
    /** The ack value last sent to the peer. */
    var ackSent = 0L

    var handoverAskedAt = 0L
    var handoverQuietUntil = 0L
    var frozen = false
    var closed = false

    /** Pad bytes used per day (days since the epoch), both directions, for the gauge. */
    val usage = TreeMap<Int, Long>()

    fun encode(): ByteArray {
        val bo = ByteArrayOutputStream()
        val o = DataOutputStream(bo)
        o.writeLong(MAGIC)
        o.writeByte(role.code)
        o.writeBoolean(frozen)
        o.writeBoolean(closed)
        o.writeLong(nextSeq[0]); o.writeLong(nextSeq[1])
        o.writeInt(curSeg); o.writeInt(curBlock); o.writeLong(curPos)
        o.writeInt(resSeg); o.writeInt(resBlock); o.writeLong(resPos)
        o.writeLong(peerAck); o.writeLong(recvNext); o.writeLong(ackSent)
        o.writeInt(recvAbove.size); recvAbove.forEach { o.writeLong(it) }
        o.writeLong(handoverAskedAt); o.writeLong(handoverQuietUntil)
        o.writeInt(segments.size)
        for (s in segments) {
            o.writeInt(s.index); o.writeLong(s.length); o.writeLong(s.chunkSize)
            o.writeInt(s.blockCount); o.writeLong(s.blockSize); o.writeBoolean(s.wiped)
            o.write(s.owner)
            for (b in s.started) o.writeBoolean(b)
            o.writeInt(s.consumed.size)
            for ((block, iv) in s.consumed) {
                o.writeInt(block); o.writeInt(iv.map.size)
                for ((a, b) in iv.map) { o.writeLong(a); o.writeLong(b) }
            }
        }
        o.writeInt(pending.size)
        for (p in pending) {
            o.writeByte(p.stream.code); o.writeLong(p.seq); o.writeInt(p.seg); o.writeLong(p.offset); o.writeByte(p.cls.code)
        }
        o.writeInt(eraseQueue.size)
        for (e in eraseQueue) { o.writeInt(e.seg); o.writeLong(e.offset); o.writeInt(e.len) }
        while (usage.size > 40) usage.pollFirstEntry()
        o.writeInt(usage.size)
        for ((d, n) in usage) { o.writeInt(d); o.writeLong(n) }
        o.flush()
        val body = bo.toByteArray()
        val crc = CRC32().apply { update(body) }.value
        return body + ByteArray(8).also { Bytes.putU64(it, 0, crc) }
    }

    fun save(file: File) = SafeFile.write(file, encode())

    companion object {
        private const val MAGIC = 0x504e50434c444731L // "PNPCLDG1"

        fun load(file: File): LedgerState {
            val all = file.readBytes()
            require(all.size > 8) { "ledger truncated" }
            val body = all.copyOf(all.size - 8)
            val crc = CRC32().apply { update(body) }.value
            check(crc == Bytes.u64(all, all.size - 8)) { "ledger checksum mismatch" }
            val i = DataInputStream(ByteArrayInputStream(body))
            check(i.readLong() == MAGIC) { "not a PNPC ledger" }
            val s = LedgerState(Dir.of(i.readUnsignedByte()))
            s.frozen = i.readBoolean()
            s.closed = i.readBoolean()
            s.nextSeq[0] = i.readLong(); s.nextSeq[1] = i.readLong()
            s.curSeg = i.readInt(); s.curBlock = i.readInt(); s.curPos = i.readLong()
            s.resSeg = i.readInt(); s.resBlock = i.readInt(); s.resPos = i.readLong()
            s.peerAck = i.readLong(); s.recvNext = i.readLong(); s.ackSent = i.readLong()
            repeat(i.readInt()) { s.recvAbove += i.readLong() }
            s.handoverAskedAt = i.readLong(); s.handoverQuietUntil = i.readLong()
            repeat(i.readInt()) {
                val index = i.readInt(); val length = i.readLong(); val chunk = i.readLong()
                val count = i.readInt(); val size = i.readLong(); val wiped = i.readBoolean()
                val owner = ByteArray(count).also { i.readFully(it) }
                val started = BooleanArray(count) { i.readBoolean() }
                val seg = SegState(index, length, chunk, count, size, owner, started, wiped = wiped)
                repeat(i.readInt()) {
                    val block = i.readInt()
                    val iv = Intervals()
                    repeat(i.readInt()) { iv.map[i.readLong()] = i.readLong() }
                    seg.consumed[block] = iv
                }
                s.segments += seg
            }
            repeat(i.readInt()) {
                s.pending += Pos(Stream.of(i.readUnsignedByte()), i.readLong(), i.readInt(), i.readLong(), PacketClass.of(i.readUnsignedByte()))
            }
            repeat(i.readInt()) { s.eraseQueue += EraseRange(i.readInt(), i.readLong(), i.readInt()) }
            repeat(i.readInt()) { s.usage[i.readInt()] = i.readLong() }
            return s
        }
    }
}
