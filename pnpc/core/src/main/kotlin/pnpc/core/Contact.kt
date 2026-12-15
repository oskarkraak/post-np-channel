package pnpc.core

import java.io.File
import java.io.FileInputStream

class OutOfPad(message: String) : Exception(message)
class ContactClosed : Exception("this contact is frozen or ended")

/** What a received packet means to the app. The sink must store it durably before returning. */
sealed class Event {
    data class Text(val msgId: Long, val text: String) : Event()
    /** A complete file. The sink must move or copy [file] before returning; it is deleted afterwards. */
    data class FileReceived(val head: Payload.FileHead, val file: File) : Event()
    data class FileProgress(val msgId: Long, val have: Int, val total: Int) : Event()
    data class Delivered(val msgId: Long) : Event()
    data class RelayMoved(val address: String) : Event()
    object PeerClosed : Event()
    data class Call(val type: Int, val callId: ByteArray, val extra: Long) : Event()
    data class CallAudio(val payload: ByteArray) : Event()
    data class BlocksReceived(val blocks: Int) : Event()
}

enum class Received { ACCEPTED, DUPLICATE, REJECTED }

/** A packet waiting to be posted to the relay. */
data class OutItem(val file: File, val reliable: Boolean, val seq: Long) {
    fun bytes(): ByteArray = file.readBytes()
}

data class Gauge(
    /** Pad left for sending, not counting the reserve. */
    val sendBytes: Long,
    /** Pad the peer has left for sending, as far as this phone knows. */
    val peerBytes: Long,
    val reserveBytes: Long,
    /** Bytes used per day over the last 30 days, both directions. */
    val perDay: Double,
) {
    /** Days until the pad runs out at the current rate, or null without recent use. */
    val daysLeft: Double? get() = if (perDay > 0) (sendBytes + peerBytes) / perDay else null
}

/**
 * The security core for one contact (design §7–§8): pad segments, block ownership, the ledger,
 * packet sealing and opening, acknowledgements and block handover. All methods are synchronized.
 */
class Contact private constructor(
    val dir: File,
    private var st: LedgerState,
    private val clock: () -> Long,
) : AutoCloseable {
    private val pads = HashMap<Int, PadFile>()
    private val macKeys = HashMap<Pair<Int, Dir>, ByteArray>()
    private val ledgerFile = File(dir, "ledger.bin")
    private val outDir = File(dir, "out").apply { mkdirs() }
    val incoming = Incoming(File(dir, "in"))
    private var dirty = false
    private var forceAck = false

    /** Tests only: called at named points; throwing there simulates a crash. */
    internal var crashHook: ((String) -> Unit)? = null

    val role: Dir get() = st.role
    val peer: Dir get() = st.role.other()
    val frozen: Boolean @Synchronized get() = st.frozen
    val closed: Boolean @Synchronized get() = st.closed

    // ---- segments and setup values ----

    private fun pad(seg: Int): PadFile = pads.getOrPut(seg) {
        val s = st.segments[seg]
        check(!s.wiped) { "segment $seg is wiped" }
        PadFile(segDir(dir, seg), s.length, s.chunkSize)
    }

    private fun setup(seg: Int, at: Long, len: Int = 16): ByteArray = pad(seg).read(at, len)

    private fun macKey(seg: Int, d: Dir): ByteArray = macKeys.getOrPut(seg to d) { setup(seg, SegmentLayout.macKeyAt(d)) }

    private fun live(): List<SegState> = st.segments.filter { !it.wiped }

    /** Where this phone posts: the newest segment's mailbox for its own direction. */
    @Synchronized
    fun outgoingMailbox(): Mailbox {
        val s = live().lastOrNull() ?: throw ContactClosed()
        return Mailbox(setup(s.index, SegmentLayout.mailboxAt(role)), setup(s.index, SegmentLayout.tokenAt(role)))
    }

    /** Where this phone collects: the peer's mailbox in every segment that still has pad. */
    @Synchronized
    fun incomingMailboxes(): List<Mailbox> = live().map {
        Mailbox(setup(it.index, SegmentLayout.mailboxAt(peer)), setup(it.index, SegmentLayout.tokenAt(peer)))
    }

    /** Identifies the contact at top-ups; taken from the first segment. */
    @Synchronized
    fun contactTag(): ByteArray = setup(0, SegmentLayout.CONTACT_TAG_AT)

    val segmentCount: Int @Synchronized get() = st.segments.size

    // ---- allocation ----

    private fun blockEnd(seg: Int, block: Int): Long = st.segments[seg].layout.blockEnd(block)

    private fun nextBlock(reserve: Boolean): Pair<Int, Int>? {
        for (s in st.segments) {
            if (s.wiped) continue
            val lay = s.layout
            if (reserve) {
                val b = lay.reserve(role)
                if (!s.started[b]) return s.index to b
            } else {
                for (b in 0 until s.blockCount) {
                    if (s.owner[b].toInt() == role.code && !s.started[b] && !lay.isReserve(b)) return s.index to b
                }
            }
        }
        return null
    }

    /** Takes the next place in the pad for a packet of class [cls], or null if there is none. */
    private fun take(cls: PacketClass, allowReserve: Boolean): Pair<Int, Long>? {
        val need = cls.padNeed.toLong()
        if (st.curSeg >= 0 && !st.segments[st.curSeg].wiped && st.curPos + need <= blockEnd(st.curSeg, st.curBlock)) {
            val at = st.curSeg to st.curPos
            st.curPos += need
            return at
        }
        val next = nextBlock(reserve = false)
        if (next != null) {
            if (st.curSeg >= 0) waste(st.curSeg, st.curPos, blockEnd(st.curSeg, st.curBlock))
            val (seg, b) = next
            st.segments[seg].started[b] = true
            st.curSeg = seg
            st.curBlock = b
            st.curPos = st.segments[seg].layout.blockStart(b) + need
            return seg to st.segments[seg].layout.blockStart(b)
        }
        if (!allowReserve || cls != PacketClass.SMALL) return null
        if (st.resSeg >= 0 && !st.segments[st.resSeg].wiped && st.resPos + need <= blockEnd(st.resSeg, st.resBlock)) {
            val at = st.resSeg to st.resPos
            st.resPos += need
            return at
        }
        val r = nextBlock(reserve = true) ?: return null
        if (st.resSeg >= 0) waste(st.resSeg, st.resPos, blockEnd(st.resSeg, st.resBlock))
        st.segments[r.first].started[r.second] = true
        st.resSeg = r.first
        st.resBlock = r.second
        st.resPos = st.segments[r.first].layout.blockStart(r.second) + need
        return r.first to st.segments[r.first].layout.blockStart(r.second)
    }

    /** The unusable tail of a block is erased when the cursor leaves it. */
    private fun waste(seg: Int, from: Long, to: Long) {
        if (to > from && !st.segments[seg].wiped) st.eraseQueue += EraseRange(seg, from, (to - from).toInt())
    }

    private fun reserve(stream: Stream, classes: List<PacketClass>, allowReserve: Boolean): List<Pos> {
        val out = ArrayList<Pos>(classes.size)
        for (c in classes) {
            val (seg, off) = take(c, allowReserve) ?: throw OutOfPad("no pad left")
            out += Pos(stream, st.nextSeq[stream.code]++, seg, off, c)
        }
        return out
    }

    /** Whether packets of these classes fit, without changing anything. */
    @Synchronized
    fun canSend(small: Int, bulk: Int, allowReserve: Boolean = false): Boolean {
        val saved = snapshotCursor()
        try {
            repeat(small) { take(PacketClass.SMALL, allowReserve) ?: return false }
            repeat(bulk) { take(PacketClass.BULK, false) ?: return false }
            return true
        } finally {
            restoreCursor(saved)
        }
    }

    private fun snapshotCursor(): Any {
        val started = st.segments.map { it.started.copyOf() }
        return listOf(st.curSeg, st.curBlock, st.curPos, st.resSeg, st.resBlock, st.resPos, started, st.eraseQueue.size)
    }

    @Suppress("UNCHECKED_CAST")
    private fun restoreCursor(saved: Any) {
        val l = saved as List<Any>
        st.curSeg = l[0] as Int; st.curBlock = l[1] as Int; st.curPos = l[2] as Long
        st.resSeg = l[3] as Int; st.resBlock = l[4] as Int; st.resPos = l[5] as Long
        val started = l[6] as List<BooleanArray>
        st.segments.forEachIndexed { i, s -> started[i].copyInto(s.started) }
        val n = l[7] as Int
        while (st.eraseQueue.size > n) st.eraseQueue.removeAt(st.eraseQueue.size - 1)
    }

    // ---- sealing ----

    private fun header(p: Pos, ack: Long): ByteArray {
        val h = ByteArray(Wire.HEADER_LEN)
        h[0] = Wire.VERSION.toByte()
        h[1] = p.cls.code.toByte()
        h[2] = role.code.toByte()
        h[3] = p.stream.code.toByte()
        Bytes.putU16(h, 4, p.seg)
        Bytes.putU64(h, 6, p.offset)
        Bytes.putU32(h, 14, p.seq)
        Bytes.putU32(h, 18, ack)
        return h
    }

    private fun seal(p: Pos, payload: ByteArray): ByteArray {
        require(payload.size == p.cls.payloadLen)
        val ack = st.recvNext
        st.ackSent = maxOf(st.ackSent, ack)
        val h = header(p, ack)
        val key = pad(p.seg).read(p.offset, p.cls.padNeed)
        val n = p.cls.payloadLen
        val out = ByteArray(p.cls.wireLen)
        System.arraycopy(h, 0, out, 0, h.size)
        for (i in 0 until n) out[Wire.HEADER_LEN + i] = (payload[i].toInt() xor key[i].toInt()).toByte()
        val tag = Mac.tag(macKey(p.seg, role), key.copyOfRange(n, n + 16), out to Wire.HEADER_LEN + n)
        System.arraycopy(tag, 0, out, Wire.HEADER_LEN + n, 16)
        key.fill(0)
        st.eraseQueue += EraseRange(p.seg, p.offset, p.cls.padNeed)
        countUsage(p.cls.padNeed)
        return out
    }

    private fun outName(seq: Long, msgId: Long, last: Boolean) = "r-%012d-%016x-%d.pkt".format(seq, msgId, if (last) 1 else 0)

    private fun flushErase() {
        if (st.eraseQueue.isEmpty()) return
        val segs = HashSet<Int>()
        for (e in st.eraseQueue) {
            if (st.segments[e.seg].wiped) continue
            pad(e.seg).erase(e.offset, e.len)
            segs += e.seg
        }
        segs.forEach { pad(it).sync() }
        st.eraseQueue.clear()
    }

    private fun save() {
        st.save(ledgerFile)
        dirty = false
    }

    private fun checkOpen() {
        if (st.frozen || st.closed) throw ContactClosed()
    }

    /**
     * Encrypts a message's payloads into reliable packets in the outbox. Places in the pad are saved
     * before any packet exists; used pad is erased once its packet is in the outbox.
     */
    private fun sendReliable(msgId: Long, classes: List<PacketClass>, allowReserve: Boolean, payloadAt: (Int) -> ByteArray) {
        checkOpen()
        if (!canSend(classes.count { it == PacketClass.SMALL }, classes.count { it == PacketClass.BULK }, allowReserve)) {
            throw OutOfPad("not enough pad left for this message")
        }
        var i = 0
        while (i < classes.size) {
            val batch = classes.subList(i, minOf(classes.size, i + BATCH))
            val positions = reserve(Stream.RELIABLE, batch, allowReserve)
            st.pending += positions
            save()
            for ((k, p) in positions.withIndex()) {
                val idx = i + k
                crashHook?.invoke("build:$idx")
                val packet = seal(p, payloadAt(idx))
                SafeFile.write(File(outDir, outName(p.seq, msgId, idx == classes.size - 1)), packet)
            }
            crashHook?.invoke("erase")
            flushErase()
            st.pending.removeAll(positions.toSet())
            i += batch.size
        }
        maybeAskForBlocks()
        save()
    }

    @Synchronized
    fun sendText(msgId: Long, text: String) {
        val parts = Payload.textParts(msgId, text)
        sendReliable(msgId, parts.map { PacketClass.SMALL }, allowReserve = true) { parts[it] }
    }

    /** Pad bytes a file of [size] bytes uses, for the cost shown before sending. */
    fun fileCost(size: Long): Long = PacketClass.SMALL.padNeed + Payload.chunksFor(size).toLong() * PacketClass.BULK.padNeed

    @Synchronized
    fun canSendFile(size: Long): Boolean = canSend(1, Payload.chunksFor(size))

    @Synchronized
    fun sendFile(msgId: Long, kind: Int, name: String, mime: String, durationMs: Int, file: File) {
        val size = file.length()
        require(size <= Payload.MAX_FILE_BYTES) { "file too large" }
        val chunks = Payload.chunksFor(size)
        val head = Payload.fileHead(Payload.FileHead(msgId, kind, size, chunks, durationMs, name, mime))
        val classes = listOf(PacketClass.SMALL) + List(chunks) { PacketClass.BULK }
        FileInputStream(file).use { input ->
            val buf = ByteArray(Payload.CHUNK_DATA)
            sendReliable(msgId, classes, allowReserve = false) { idx ->
                if (idx == 0) {
                    head
                } else {
                    var n = 0
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    Payload.fileChunk(msgId, idx - 1, buf, 0, n)
                }
            }
        }
    }

    /** Control messages: relay moves, calls. They may use the reserve. */
    @Synchronized
    fun sendControl(payload: ByteArray) {
        sendReliable(0L, listOf(PacketClass.SMALL), allowReserve = true) { payload }
    }

    /** Ends the contact: a final authenticated "closed" packet, then the pad is wiped (design §7). */
    @Synchronized
    fun endContact() {
        if (!st.frozen && !st.closed) {
            try {
                sendControl(Payload.small(Payload.CLOSE))
            } catch (_: OutOfPad) {
            }
        }
        st.closed = true
        wipePads()
    }

    /** Freeze (J10): the remaining pad is wiped at once; only a new meeting restores the chat. */
    @Synchronized
    fun freeze() {
        st.frozen = true
        wipePads()
        outDir.listFiles()?.forEach { it.delete() }
    }

    private fun wipePads() {
        save()
        for (s in st.segments) {
            if (s.wiped) continue
            pads.remove(s.index)?.wipe() ?: SafeFile.wipeTree(segDir(dir, s.index))
            s.wiped = true
        }
        macKeys.clear()
        st.eraseQueue.clear()
        st.pending.clear()
        save()
    }

    // ---- acknowledgements ----

    /** True when the peer hasn't been told about everything that arrived. */
    @Synchronized
    fun needsAck(): Boolean = !st.frozen && !st.closed && (st.recvNext > st.ackSent || forceAck)

    /** Builds a standalone acknowledgement into the outbox, if one is needed and pad allows. */
    @Synchronized
    fun ackIfNeeded(): Boolean {
        if (!needsAck()) return false
        val p = try {
            reserve(Stream.UNRELIABLE, listOf(PacketClass.SMALL), allowReserve = true).single()
        } catch (_: OutOfPad) {
            return false
        }
        st.pending += p
        save()
        val packet = seal(p, Payload.small(Payload.ACK))
        SafeFile.write(File(outDir, "u-%012d.pkt".format(p.seq)), packet)
        flushErase()
        st.pending.remove(p)
        forceAck = false
        save()
        return true
    }

    /** Packets to post: unacknowledged reliable ones and standalone acks, oldest first. */
    @Synchronized
    fun outbox(): List<OutItem> {
        val files = outDir.listFiles()?.filter { it.name.endsWith(".pkt") } ?: return emptyList()
        return files.map { f ->
            val parts = f.name.removeSuffix(".pkt").split("-")
            OutItem(f, parts[0] == "r", parts[1].toLong())
        }.sortedWith(compareBy({ !it.reliable }, { it.seq }))
    }

    /** A standalone ack the relay has stored needs no further keeping. */
    @Synchronized
    fun posted(item: OutItem) {
        if (!item.reliable) item.file.delete()
    }

    /** Reliable packets not yet acknowledged. */
    @Synchronized
    fun unacked(): Int = outbox().count { it.reliable }

    private fun applyAck(ack: Long, sink: (Event) -> Unit) {
        if (ack <= st.peerAck || ack > st.nextSeq[Stream.RELIABLE.code]) return
        st.peerAck = ack
        for (f in outDir.listFiles().orEmpty()) {
            val n = f.name
            if (!n.startsWith("r-") || !n.endsWith(".pkt")) continue
            val parts = n.removeSuffix(".pkt").split("-")
            if (parts[1].toLong() < ack) {
                f.delete()
                val msgId = parts[2].toULong(16).toLong()
                if (parts[3] == "1" && msgId != 0L) sink(Event.Delivered(msgId))
            }
        }
    }

    // ---- receiving ----

    /**
     * Checks and opens one packet (design §8.3): header first, then the tag, then decryption.
     * A packet that fails changes nothing. Call [commit] after a batch to save state and erase pad.
     */
    @Synchronized
    fun receive(bytes: ByteArray, sink: (Event) -> Unit): Received {
        if (st.frozen || st.closed) return Received.REJECTED
        val cls = PacketClass.ofWireLen(bytes.size) ?: return Received.REJECTED
        if (Bytes.u8(bytes, 0) != Wire.VERSION || Bytes.u8(bytes, 1) != cls.code) return Received.REJECTED
        if (Bytes.u8(bytes, 2) != peer.code) return Received.REJECTED
        val stream = try { Stream.of(Bytes.u8(bytes, 3)) } catch (_: Exception) { return Received.REJECTED }
        val segIdx = Bytes.u16(bytes, 4)
        val offset = Bytes.u64(bytes, 6)
        val seq = Bytes.u32(bytes, 14)
        val ack = Bytes.u32(bytes, 18)
        if (segIdx >= st.segments.size) return Received.REJECTED
        val seg = st.segments[segIdx]
        if (seg.wiped) return Received.REJECTED
        val lay = seg.layout
        val block = lay.blockOf(offset, cls.padNeed)
        if (block < 0 || seg.owner[block].toInt() != peer.code) return Received.REJECTED
        if (block == lay.reserve(peer) && cls != PacketClass.SMALL) return Received.REJECTED
        if (stream == Stream.UNRELIABLE && cls == PacketClass.BULK) return Received.REJECTED
        if (stream == Stream.RELIABLE && cls == PacketClass.CALL) return Received.REJECTED
        val used = seg.consumed[block]
        if (used != null && used.overlaps(offset, offset + cls.padNeed)) {
            if (stream == Stream.RELIABLE) forceAck = true
            return Received.DUPLICATE
        }

        val n = cls.payloadLen
        val key = pad(segIdx).read(offset, cls.padNeed)
        val tag = Mac.tag(macKey(segIdx, peer), key.copyOfRange(n, n + 16), bytes to Wire.HEADER_LEN + n)
        if (!Bytes.equal(tag, bytes.copyOfRange(Wire.HEADER_LEN + n, Wire.HEADER_LEN + n + 16))) return Received.REJECTED

        val payload = ByteArray(n)
        for (i in 0 until n) payload[i] = (bytes[Wire.HEADER_LEN + i].toInt() xor key[i].toInt()).toByte()
        key.fill(0)

        if (stream == Stream.RELIABLE) {
            if (seq < st.recvNext || seq in st.recvAbove) {
                forceAck = true
                markConsumed(seg, block, offset, cls)
                return Received.DUPLICATE
            }
        }
        // From here on the packet is genuine and new.
        markConsumed(seg, block, offset, cls)
        if (stream == Stream.RELIABLE) {
            st.recvAbove += seq
            while (st.recvAbove.remove(st.recvNext)) st.recvNext++
        }
        try {
            applyAck(ack, sink)
            handle(cls, payload, sink)
        } catch (e: IllegalArgumentException) {
            // Authentic but malformed: the peer runs a different or broken version. Nothing to show.
        } catch (e: Exception) {
            // The sink couldn't store the event. Forget this batch, so its packets come again.
            reload()
            throw e
        }
        dirty = true
        return Received.ACCEPTED
    }

    private fun reload() {
        st = LedgerState.load(ledgerFile)
        dirty = false
        forceAck = false
        pads.values.forEach { it.close() }
        pads.clear()
        macKeys.clear()
    }

    private fun markConsumed(seg: SegState, block: Int, offset: Long, cls: PacketClass) {
        seg.consumed.getOrPut(block) { Intervals() }.add(offset, offset + cls.padNeed)
        st.eraseQueue += EraseRange(seg.index, offset, cls.padNeed)
        countUsage(cls.padNeed)
        dirty = true
    }

    private fun handle(cls: PacketClass, p: ByteArray, sink: (Event) -> Unit) {
        if (cls == PacketClass.CALL) {
            sink(Event.CallAudio(p))
            return
        }
        when (Bytes.u8(p, 0)) {
            Payload.NOOP, Payload.ACK -> {}
            Payload.TEXT -> {
                val msgId = Bytes.u64(p, 1)
                val len = Bytes.u16(p, 13)
                require(len <= Payload.TEXT_PER_PART)
                val text = incoming.textPart(msgId, Bytes.u16(p, 9), Bytes.u16(p, 11), p.copyOfRange(15, 15 + len))
                if (text != null) {
                    sink(Event.Text(msgId, text))
                    incoming.finishText(msgId)
                }
            }
            Payload.FILE_HEAD -> {
                val h = incoming.fileHead(p)
                if (h != null) fileDone(h, sink)
                else Payload.parseFileHead(p).let { sink(Event.FileProgress(it.msgId, incoming.chunksHave(it.msgId), it.chunks)) }
            }
            Payload.FILE_CHUNK -> {
                val msgId = Bytes.u64(p, 1)
                val index = Bytes.u32(p, 9).toInt()
                val len = Bytes.u32(p, 13).toInt()
                val h = incoming.fileChunk(msgId, index, p, 17, len)
                if (h != null) fileDone(h, sink)
                else incoming.head(msgId)?.let { sink(Event.FileProgress(msgId, incoming.chunksHave(msgId), it.chunks)) }
            }
            Payload.HANDOVER_REQUEST -> giveBlocks()
            Payload.HANDOVER -> takeBlocks(Payload.parseHandover(p), sink)
            Payload.MOVE_RELAY -> sink(Event.RelayMoved(Payload.parseMoveRelay(p)))
            Payload.CLOSE -> {
                sink(Event.PeerClosed)
                st.closed = true
                wipePads()
            }
            Payload.CALL_RING, Payload.CALL_ACCEPT, Payload.CALL_END ->
                sink(Event.Call(Bytes.u8(p, 0), p.copyOfRange(1, 17), Bytes.u64(p, 17)))
            else -> {}
        }
    }

    private fun fileDone(h: Payload.FileHead, sink: (Event) -> Unit) {
        sink(Event.FileReceived(h, incoming.dataFile(h.msgId)))
        incoming.finishFile(h.msgId)
    }

    /** Saves the state after a batch of received packets, then erases their pad. */
    @Synchronized
    fun commit() {
        if (!dirty && st.eraseQueue.isEmpty()) return
        save()
        flushErase()
        save()
    }

    // ---- block handover (design §7) ----

    private fun ourUnused(): List<Pair<Int, Int>> = st.segments.filter { !it.wiped }.flatMap { s ->
        val lay = s.layout
        (0 until s.blockCount).filter { s.owner[it].toInt() == role.code && !s.started[it] && !lay.isReserve(it) }.map { s.index to it }
    }

    private fun originalCount(): Int = st.segments.filter { !it.wiped }.sumOf { it.blockCount / 2 - 1 }

    /** Blocks the peer owns and hasn't visibly started; a rough idea of what it could give. */
    private fun peerSpare(): Int = st.segments.filter { !it.wiped }.sumOf { s ->
        val lay = s.layout
        (0 until s.blockCount).count { s.owner[it].toInt() == peer.code && !lay.isReserve(it) && s.consumed[it]?.isEmpty() != false }
    }

    private fun maybeAskForBlocks() {
        val now = clock()
        if (now < st.handoverQuietUntil) return
        if (st.handoverAskedAt != 0L && now - st.handoverAskedAt < ASK_AGAIN_MS) return
        // Ask when down to the last tenth of the original blocks (design §7).
        val unused = ourUnused().size
        if (unused > originalCount() / 10) return
        if (peerSpare() < 2) return
        val p = try {
            reserve(Stream.RELIABLE, listOf(PacketClass.SMALL), allowReserve = true).single()
        } catch (_: OutOfPad) {
            return
        }
        st.handoverAskedAt = now
        st.pending += p
        save()
        SafeFile.write(File(outDir, outName(p.seq, 0L, true)), seal(p, Payload.small(Payload.HANDOVER_REQUEST)))
        flushErase()
        st.pending.remove(p)
    }

    /** Hands over half of this phone's unused blocks, newest first, saved as given away before sending. */
    private fun giveBlocks() {
        val unused = ourUnused()
        val give = unused.takeLast(unused.size / 2)
        val ranges = ArrayList<Payload.Range>()
        for ((seg, b) in give.reversed()) {
            val last = ranges.lastOrNull()
            if (last != null && last.segment == seg && last.first == b + 1) {
                ranges[ranges.size - 1] = Payload.Range(seg, b, last.count + 1)
            } else {
                if (ranges.size == Payload.MAX_RANGES) break
                ranges += Payload.Range(seg, b, 1)
            }
        }
        for (r in ranges) for (b in r.first until r.first + r.count) st.segments[r.segment].owner[b] = peer.code.toByte()
        val payload = Payload.handover(ranges)
        try {
            val p = reserve(Stream.RELIABLE, listOf(PacketClass.SMALL), allowReserve = true).single()
            st.pending += p
            save()
            SafeFile.write(File(outDir, outName(p.seq, 0L, true)), seal(p, payload))
            flushErase()
            st.pending.remove(p)
        } catch (_: OutOfPad) {
            for (r in ranges) for (b in r.first until r.first + r.count) st.segments[r.segment].owner[b] = role.code.toByte()
        }
    }

    private fun takeBlocks(ranges: List<Payload.Range>, sink: (Event) -> Unit) {
        val blocks = ArrayList<Pair<SegState, Int>>()
        for (r in ranges) {
            val s = st.segments.getOrNull(r.segment) ?: return
            if (s.wiped) return
            val lay = s.layout
            for (b in r.first until r.first + r.count) {
                if (b !in 0 until s.blockCount || lay.isReserve(b)) return
                if (s.owner[b].toInt() != peer.code || s.consumed[b]?.isEmpty() == false) return
                blocks += s to b
            }
        }
        for ((s, b) in blocks) s.owner[b] = role.code.toByte()
        st.handoverAskedAt = 0L
        if (blocks.isEmpty()) st.handoverQuietUntil = clock() + QUIET_MS
        sink(Event.BlocksReceived(blocks.size))
    }

    // ---- calls ----

    /**
     * Builds call-audio packets from pad reserved in batches of 10 seconds, so the ledger is written (with an
     * fsync, under the contact's lock) rarely enough not to stall the 40 ms sender. A crash wastes at most one
     * batch, which recovery erases.
     */
    inner class CallSender : AutoCloseable {
        private val batch = ArrayDeque<Pos>()

        /** One sealed packet for 160 bytes of audio, or null when no pad is left. */
        fun frame(payload: ByteArray): ByteArray? = synchronized(this@Contact) {
            if (st.frozen || st.closed) return null
            if (batch.isEmpty()) {
                flushErase()
                val got = ArrayList<Pos>()
                for (i in 0 until CALL_BATCH) {
                    val (seg, off) = take(PacketClass.CALL, false) ?: break
                    got += Pos(Stream.UNRELIABLE, st.nextSeq[Stream.UNRELIABLE.code]++, seg, off, PacketClass.CALL)
                }
                if (got.isEmpty()) return null
                st.pending += got
                save()
                batch.addAll(got)
            }
            val p = batch.removeFirst()
            st.pending.remove(p)
            seal(p, payload)
        }

        override fun close() = synchronized(this@Contact) {
            for (p in batch) {
                st.pending.remove(p)
                st.eraseQueue += EraseRange(p.seg, p.offset, p.cls.padNeed)
            }
            batch.clear()
            if (!st.segments.all { it.wiped }) flushErase()
            save()
        }
    }

    // ---- gauge ----

    private fun countUsage(n: Int) {
        val day = (clock() / 86_400_000L).toInt()
        st.usage[day] = (st.usage[day] ?: 0L) + n
    }

    @Synchronized
    fun gauge(): Gauge {
        var send = 0L
        var peerLeft = 0L
        var reserve = 0L
        for (s in st.segments) {
            if (s.wiped) continue
            val lay = s.layout
            for (b in 0 until s.blockCount) {
                val owner = s.owner[b].toInt()
                if (b == lay.reserve(role)) {
                    reserve += if (!s.started[b]) s.blockSize else if (st.resSeg == s.index && st.resBlock == b) lay.blockEnd(b) - st.resPos else 0
                } else if (owner == role.code && !lay.isReserve(b)) {
                    send += when {
                        !s.started[b] -> s.blockSize
                        st.curSeg == s.index && st.curBlock == b -> lay.blockEnd(b) - st.curPos
                        else -> 0
                    }
                } else if (owner == peer.code && !lay.isReserve(b)) {
                    peerLeft += s.blockSize - (s.consumed[b]?.total() ?: 0L)
                }
            }
        }
        val today = (clock() / 86_400_000L).toInt()
        val recent = st.usage.filterKeys { it > today - 30 }
        val first = recent.keys.minOrNull()
        val days = if (first == null) 0 else maxOf(7, today - first + 1)
        val perDay = if (days > 0) recent.values.sum().toDouble() / days else 0.0
        return Gauge(send, peerLeft, reserve, perDay)
    }

    @Synchronized
    override fun close() {
        if (dirty) save()
        pads.values.forEach { it.close() }
        pads.clear()
    }

    /** Recovery after a crash (design §8.3): no reliable seq stays a hole, no used pad stays unerased. */
    private fun recover() {
        if (st.pending.isEmpty() && st.eraseQueue.isEmpty()) return
        val existing = outDir.listFiles().orEmpty().map { it.name }
        outDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
        for (p in st.pending.toList()) {
            if (st.segments[p.seg].wiped) continue
            if (p.stream == Stream.RELIABLE && p.seq >= st.peerAck) {
                val prefix = "r-%012d-".format(p.seq)
                if (existing.none { it.startsWith(prefix) && it.endsWith(".pkt") }) {
                    val noop = ByteArray(p.cls.payloadLen)
                    SafeFile.write(File(outDir, outName(p.seq, 0L, true)), seal(p, noop))
                    continue
                }
            }
            st.eraseQueue += EraseRange(p.seg, p.offset, p.cls.padNeed)
        }
        st.pending.clear()
        flushErase()
        save()
    }

    companion object {
        const val BATCH = 64
        /** 10 seconds of call frames, one every 40 ms. */
        const val CALL_BATCH = 250
        const val ASK_AGAIN_MS = 6 * 3_600_000L
        const val QUIET_MS = 24 * 3_600_000L

        fun segDir(dir: File, seg: Int) = File(dir, "seg-$seg")

        /**
         * Creates a contact from a pad whose chunk files are already in `seg-0`. [role] is A for the
         * phone that was USB host. [minBlock] is lowered only in tests.
         */
        fun create(dir: File, role: Dir, length: Long, chunkSize: Long, minBlock: Long = SegmentLayout.MIN_BLOCK, clock: () -> Long = System::currentTimeMillis): Contact {
            check(!File(dir, "ledger.bin").exists()) { "contact exists" }
            val st = LedgerState(role)
            st.segments += newSegment(0, length, chunkSize, minBlock)
            st.save(File(dir, "ledger.bin"))
            return Contact(dir, st, clock)
        }

        fun open(dir: File, clock: () -> Long = System::currentTimeMillis): Contact {
            val st = LedgerState.load(File(dir, "ledger.bin"))
            return Contact(dir, st, clock).also { synchronized(it) { it.recover() } }
        }

        private fun newSegment(index: Int, length: Long, chunkSize: Long, minBlock: Long): SegState {
            val lay = SegmentLayout.forLength(length, minBlock)
            val owner = ByteArray(lay.blockCount) { lay.originalOwner(it).code.toByte() }
            return SegState(index, length, chunkSize, lay.blockCount, lay.blockSize, owner, BooleanArray(lay.blockCount))
        }
    }

    /** Adds a top-up whose chunk files are already in `seg-<n>` (J9). Returns the segment index. */
    @Synchronized
    fun addSegment(length: Long, chunkSize: Long, minBlock: Long = SegmentLayout.MIN_BLOCK): Int {
        checkOpen()
        val idx = st.segments.size
        check(segDir(dir, idx).isDirectory) { "top-up pad missing" }
        st.segments += newSegment(idx, length, chunkSize, minBlock)
        st.handoverAskedAt = 0L
        st.handoverQuietUntil = 0L
        save()
        return idx
    }

    @Synchronized
    fun nextSegmentDir(): File = segDir(dir, st.segments.size)
}

/** A relay mailbox: 16-byte ID and 16-byte access token, both from the pad. */
class Mailbox(val id: ByteArray, val token: ByteArray) {
    val hex: String get() = Hex.encode(id)
    override fun equals(other: Any?) = other is Mailbox && id.contentEquals(other.id)
    override fun hashCode() = id.contentHashCode()
}
