package pnpc.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random

/** Two contacts sharing one small pad: 4 MiB in 256 KiB chunks, 30 blocks of about 137 KiB. */
class PairFixture(val chunkSize: Long = 256L * 1024, val chunks: Int = 16, val minBlock: Long = 128L * 1024, seed: Long = 1) {
    val root: File = Files.createTempDirectory("pnpc-test").toFile()
    var now = 1_700_000_000_000L
    val clock = { now }
    val length = chunkSize * chunks
    val dirA = File(root, "a")
    val dirB = File(root, "b")
    var a: Contact
    var b: Contact

    init {
        val rnd = Random(seed)
        for (d in listOf(dirA, dirB)) Contact.segDir(d, 0).mkdirs()
        for (i in 0 until chunks) {
            val bytes = ByteArray(chunkSize.toInt()).also { rnd.nextBytes(it) }
            File(Contact.segDir(dirA, 0), PadFile.chunkName(i)).writeBytes(bytes)
            File(Contact.segDir(dirB, 0), PadFile.chunkName(i)).writeBytes(bytes)
        }
        a = Contact.create(dirA, Dir.A, length, chunkSize, minBlock, clock)
        b = Contact.create(dirB, Dir.B, length, chunkSize, minBlock, clock)
    }

    /** Delivers every packet in [from]'s outbox to [to]; returns the events. Reliable packets stay until acked. */
    fun deliver(from: Contact, to: Contact, events: MutableList<Event> = ArrayList()): MutableList<Event> {
        for (item in from.outbox()) {
            to.receive(item.bytes()) { events += it }
            from.posted(item)
        }
        to.commit()
        return events
    }

    fun close() {
        a.close()
        b.close()
        root.deleteRecursively()
    }
}

class CoreTest {
    private val fixtures = ArrayList<PairFixture>()
    private fun pair(seed: Long = 1, chunks: Int = 16): PairFixture = PairFixture(chunks = chunks, seed = seed).also { fixtures += it }

    @After
    fun cleanup() = fixtures.forEach { it.close() }

    @Test
    fun poly1305MatchesRfc8439() {
        // RFC 8439 section 2.5.2.
        val key = Hex.decode("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b")
        val tag = Mac.tag(key.copyOfRange(0, 16), key.copyOfRange(16, 32), "Cryptographic Forum Research Group".toByteArray())
        assertEquals("a8061dc1305136c6c22b8baf0c0127a9", Hex.encode(tag))
    }

    @Test
    fun layoutSplitsBlocksBetweenDirections() {
        val lay = SegmentLayout.forLength(8L shl 30)
        assertEquals(1024, lay.blockCount)
        assertEquals(511, lay.reserve(Dir.A))
        assertEquals(1023, lay.reserve(Dir.B))
        assertEquals(Dir.A, lay.originalOwner(0))
        assertEquals(Dir.B, lay.originalOwner(512))
        val small = SegmentLayout.forLength(100L shl 20)
        assertEquals(98, small.blockCount)
        assertTrue(small.blockSize >= SegmentLayout.MIN_BLOCK)
        assertEquals(-1, small.blockOf(0, 16))
        assertEquals(0, small.blockOf(SegmentLayout.SETUP_LEN.toLong(), 16))
        assertEquals(-1, small.blockOf(small.blockEnd(0) - 8, 16))
    }

    @Test
    fun mailboxesMatchAcrossThePair() {
        val f = pair()
        assertArrayEquals(f.a.outgoingMailbox().id, f.b.incomingMailboxes().single().id)
        assertArrayEquals(f.b.outgoingMailbox().id, f.a.incomingMailboxes().single().id)
        assertFalse(f.a.outgoingMailbox().id.contentEquals(f.b.outgoingMailbox().id))
        assertArrayEquals(f.a.contactTag(), f.b.contactTag())
    }

    @Test
    fun textRoundTripAndDelivery() {
        val f = pair()
        val long = "Hallo, wie geht's? ".repeat(40)
        f.a.sendText(7, "hi")
        f.a.sendText(8, long)
        val ev = f.deliver(f.a, f.b)
        assertEquals(listOf("hi", long), ev.filterIsInstance<Event.Text>().map { it.text })
        assertEquals(1 + Payload.textParts(8, long).size, f.a.unacked())
        assertTrue(f.b.needsAck())
        assertTrue(f.b.ackIfNeeded())
        val back = f.deliver(f.b, f.a)
        assertEquals(setOf(7L, 8L), back.filterIsInstance<Event.Delivered>().map { it.msgId }.toSet())
        assertEquals(0, f.a.unacked())
        assertFalse(f.b.needsAck())
        assertTrue(f.b.outbox().isEmpty())
    }

    @Test
    fun fileRoundTrip() {
        val f = pair()
        val data = ByteArray(200_000).also { Random(5).nextBytes(it) }
        val src = File(f.root, "photo.jpg").apply { writeBytes(data) }
        f.a.sendFile(42, Payload.KIND_PHOTO, "photo.jpg", "image/jpeg", 0, src)
        assertEquals(1 + Payload.chunksFor(data.size.toLong()), f.a.outbox().size)
        var got: ByteArray? = null
        val ev = ArrayList<Event>()
        for (item in f.a.outbox().reversed()) { // reverse order: chunks before the header
            f.b.receive(item.bytes()) { e ->
                ev += e
                if (e is Event.FileReceived) {
                    assertEquals("photo.jpg", e.head.name)
                    assertEquals(Payload.KIND_PHOTO, e.head.kind)
                    got = e.file.readBytes()
                }
            }
        }
        f.b.commit()
        assertArrayEquals(data, got)
        assertTrue(f.b.incoming.dir.listFiles()!!.isEmpty())
    }

    @Test
    fun tamperedPacketChangesNothing() {
        val f = pair()
        f.a.sendText(1, "secret")
        val good = f.a.outbox().single().bytes()
        for (pos in listOf(3, 6, 13, 30, good.size - 1)) {
            val bad = good.copyOf()
            bad[pos] = (bad[pos].toInt() xor 1).toByte()
            assertEquals(Received.REJECTED, f.b.receive(bad) { fail("no event for a forged packet") })
        }
        f.b.commit()
        val ev = ArrayList<Event>()
        assertEquals(Received.ACCEPTED, f.b.receive(good) { ev += it })
        assertEquals("secret", (ev.single() as Event.Text).text)
    }

    @Test
    fun replayIsADuplicateAndAsksForAnAck() {
        val f = pair()
        f.a.sendText(1, "once")
        val p = f.a.outbox().single().bytes()
        val ev = ArrayList<Event>()
        assertEquals(Received.ACCEPTED, f.b.receive(p) { ev += it })
        f.b.commit()
        assertTrue(f.b.ackIfNeeded())
        f.deliver(f.b, f.a)
        assertFalse(f.b.needsAck())
        assertEquals(Received.DUPLICATE, f.b.receive(p) { ev += it })
        assertEquals(1, ev.size)
        assertTrue(f.b.needsAck())
    }

    @Test
    fun ownPacketsAndOtherContactsAreRejected() {
        val f = pair()
        val other = pair(seed = 2)
        f.a.sendText(1, "x")
        val p = f.a.outbox().single().bytes()
        assertEquals(Received.REJECTED, f.a.receive(p) {})
        assertEquals(Received.REJECTED, other.b.receive(p) {})
        assertEquals(Received.REJECTED, f.b.receive(p.copyOf(p.size - 1)) {})
    }

    @Test
    fun outOfOrderPacketsAckCumulatively() {
        val f = pair()
        for (i in 1..5L) f.a.sendText(i, "m$i")
        val items = f.a.outbox()
        for (i in listOf(4, 2, 0, 3, 1)) f.b.receive(items[i].bytes()) {}
        f.b.commit()
        assertTrue(f.b.ackIfNeeded())
        val ev = f.deliver(f.b, f.a)
        assertEquals((1..5L).toSet(), ev.filterIsInstance<Event.Delivered>().map { it.msgId }.toSet())
    }

    @Test
    fun noPadByteIsUsedTwice() {
        val f = pair()
        val ranges = ArrayList<Triple<Int, Long, Int>>()
        fun collect(c: Contact) {
            for (item in c.outbox()) {
                val b = item.bytes()
                val cls = PacketClass.ofWireLen(b.size)!!
                ranges += Triple(Bytes.u16(b, 4), Bytes.u64(b, 6), cls.padNeed)
            }
        }
        val src = File(f.root, "f.bin").apply { writeBytes(ByteArray(300_000)) }
        repeat(20) { f.a.sendText(it.toLong(), "text $it") }
        f.a.sendFile(100, Payload.KIND_FILE, "f.bin", "application/octet-stream", 0, src)
        repeat(20) { f.b.sendText(200L + it, "reply $it") }
        collect(f.a)
        collect(f.b)
        val sorted = ranges.sortedWith(compareBy({ it.first }, { it.second }))
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val cur = sorted[i]
            if (prev.first == cur.first) assertTrue("overlap at ${cur.second}", prev.second + prev.third <= cur.second)
        }
        assertTrue(sorted.all { it.second >= SegmentLayout.SETUP_LEN })
    }

    @Test
    fun usedPadIsErasedOnBothSides() {
        val f = pair()
        f.a.sendText(1, "erase me")
        val p = f.a.outbox().single().bytes()
        val offset = Bytes.u64(p, 6)
        val padA = PadFile(Contact.segDir(f.dirA, 0), f.length, f.chunkSize)
        assertTrue(Bytes.isZero(padA.read(offset, PacketClass.SMALL.padNeed)))
        val padB = PadFile(Contact.segDir(f.dirB, 0), f.length, f.chunkSize)
        assertFalse(Bytes.isZero(padB.read(offset, PacketClass.SMALL.padNeed)))
        f.b.receive(p) {}
        f.b.commit()
        assertTrue(Bytes.isZero(padB.read(offset, PacketClass.SMALL.padNeed)))
        padA.close()
        padB.close()
    }

    @Test
    fun crashMidSendLeavesNoHoles() {
        val f = pair()
        val src = File(f.root, "f.bin").apply { writeBytes(ByteArray(150_000) { it.toByte() }) }
        f.a.crashHook = { if (it == "build:2") throw IllegalStateException("crash") }
        try {
            f.a.sendFile(9, Payload.KIND_FILE, "f.bin", "x", 0, src)
            fail("expected the simulated crash")
        } catch (_: IllegalStateException) {
        }
        // The phone restarts: the ledger on disk is all that survives.
        f.a = Contact.open(f.dirA, f.clock)
        val seqs = f.a.outbox().filter { it.reliable }.map { it.seq }
        assertEquals(listOf(0L, 1L, 2L, 3L), seqs) // header, chunk 0, then no-ops for the two unbuilt packets
        // The app sends the message again; the receiver gets everything and acks all of it.
        f.a.sendFile(9, Payload.KIND_FILE, "f.bin", "x", 0, src)
        val ev = f.deliver(f.a, f.b)
        assertEquals(1, ev.filterIsInstance<Event.FileReceived>().size)
        assertTrue(f.b.ackIfNeeded())
        f.deliver(f.b, f.a)
        assertEquals(0, f.a.unacked())
    }

    @Test
    fun crashAfterBuildingErasesOnRecovery() {
        val f = pair()
        f.a.crashHook = { if (it == "erase") throw IllegalStateException("crash") }
        try {
            f.a.sendText(1, "almost")
            fail()
        } catch (_: IllegalStateException) {
        }
        f.a = Contact.open(f.dirA, f.clock)
        val p = f.a.outbox().single().bytes()
        val pad = PadFile(Contact.segDir(f.dirA, 0), f.length, f.chunkSize)
        assertTrue(Bytes.isZero(pad.read(Bytes.u64(p, 6), PacketClass.SMALL.padNeed)))
        pad.close()
        val ev = f.deliver(f.a, f.b)
        assertEquals("almost", (ev.single() as Event.Text).text)
    }

    @Test
    fun runningOutUsesTheReserveForTextOnly() {
        val f = pair()
        val big = File(f.root, "big.bin").apply { writeBytes(ByteArray(65_519 * 2)) }
        var sent = 0
        while (f.a.canSendFile(big.length())) {
            f.a.sendFile(1000L + sent, Payload.KIND_FILE, "big", "x", 0, big)
            sent++
        }
        assertTrue(sent > 0)
        try {
            f.a.sendFile(1, Payload.KIND_FILE, "big", "x", 0, big)
            fail("expected OutOfPad")
        } catch (_: OutOfPad) {
        }
        // Text still goes, from the reserve, until even that runs out.
        var texts = 0
        try {
            while (true) {
                f.a.sendText(5000L + texts, "meet on friday?")
                texts++
            }
        } catch (_: OutOfPad) {
        }
        assertTrue(texts > 100)
        val g = f.a.gauge()
        assertEquals(0L, g.reserveBytes / PacketClass.SMALL.padNeed)
        // The receiver accepts reserve text.
        val ev = f.deliver(f.a, f.b)
        assertEquals(texts, ev.filterIsInstance<Event.Text>().size)
    }

    @Test
    fun handoverMovesUnusedBlocks() {
        val f = pair()
        val big = File(f.root, "big.bin").apply { writeBytes(ByteArray(65_519)) }
        // A sends until it is low and asks for more blocks.
        var n = 0
        while (f.a.canSendFile(big.length())) {
            f.a.sendFile(n.toLong() + 1, Payload.KIND_FILE, "b", "x", 0, big)
            n++
        }
        val before = f.b.gauge().sendBytes
        val ev = f.deliver(f.a, f.b) // includes the handover request
        f.deliver(f.b, f.a, ev)      // B's handover arrives at A
        val got = ev.filterIsInstance<Event.BlocksReceived>().single().blocks
        assertTrue(got > 0)
        assertTrue(f.b.gauge().sendBytes < before)
        assertTrue(f.a.gauge().sendBytes > 0)
        // A uses the new blocks and B accepts packets from them.
        f.a.sendFile(999, Payload.KIND_FILE, "b", "x", 0, big)
        val ev2 = f.deliver(f.a, f.b)
        assertEquals(1, ev2.filterIsInstance<Event.FileReceived>().size)
        // B still sends from what it kept.
        f.b.sendText(1, "still here")
        assertEquals("still here", (f.deliver(f.b, f.a).filterIsInstance<Event.Text>().single()).text)
    }

    @Test
    fun handoverOfForeignBlocksIsIgnored() {
        val f = pair()
        // B claims to give A's own blocks: A must ignore it.
        f.b.sendControl(Payload.handover(listOf(Payload.Range(0, 0, 3))))
        val ev = f.deliver(f.b, f.a)
        assertTrue(ev.none { it is Event.BlocksReceived })
    }

    @Test
    fun freezeWipesAndRejects() {
        val f = pair()
        f.a.sendText(1, "before")
        f.b.freeze()
        assertTrue(f.b.frozen)
        assertEquals(Received.REJECTED, f.b.receive(f.a.outbox().single().bytes()) {})
        assertFalse(Contact.segDir(f.dirB, 0).exists())
        try {
            f.b.sendText(2, "after")
            fail()
        } catch (_: ContactClosed) {
        }
        // Still frozen after a restart.
        f.b.close()
        f.b = Contact.open(f.dirB, f.clock)
        assertTrue(f.b.frozen)
    }

    @Test
    fun endingAContactWipesBothSides() {
        val f = pair()
        f.a.endContact()
        assertTrue(f.a.closed)
        assertFalse(Contact.segDir(f.dirA, 0).exists())
        val ev = f.deliver(f.a, f.b)
        assertTrue(ev.contains(Event.PeerClosed))
        assertTrue(f.b.closed)
        assertFalse(Contact.segDir(f.dirB, 0).exists())
    }

    @Test
    fun callAudioFlowsAndIsNotAcked() {
        val f = pair()
        val sender = f.a.CallSender()
        val frames = (0 until 30).map { i -> sender.frame(ByteArray(160) { i.toByte() })!! }
        sender.close()
        val got = ArrayList<ByteArray>()
        for (p in frames.shuffled(Random(3))) assertEquals(Received.ACCEPTED, f.b.receive(p) { if (it is Event.CallAudio) got += it.payload })
        f.b.commit()
        assertEquals(30, got.size)
        assertFalse(f.b.needsAck())
        assertEquals(Received.DUPLICATE, f.b.receive(frames[0]) {})
        assertFalse(f.b.needsAck())
    }

    @Test
    fun relayMoveAndCallSignalsArrive() {
        val f = pair()
        f.a.sendControl(Payload.moveRelay("relay.example.org:7443"))
        val callId = ByteArray(16) { 7 }
        f.a.sendControl(Payload.call(Payload.CALL_RING, callId, 123))
        val ev = f.deliver(f.a, f.b)
        assertEquals("relay.example.org:7443", (ev[0] as Event.RelayMoved).address)
        val ring = ev[1] as Event.Call
        assertEquals(Payload.CALL_RING, ring.type)
        assertArrayEquals(callId, ring.callId)
        assertEquals(123L, ring.extra)
    }

    @Test
    fun ledgerSurvivesRestart() {
        val f = pair()
        f.a.sendText(1, "one")
        f.deliver(f.a, f.b)
        f.b.close()
        f.b = Contact.open(f.dirB, f.clock)
        assertEquals(Received.DUPLICATE, f.b.receive(f.a.outbox().single().bytes()) {})
        f.a.sendText(2, "two")
        val ev = f.deliver(f.a, f.b)
        assertEquals("two", (ev.single() as Event.Text).text)
    }

    @Test
    fun gaugeEstimatesTimeLeft() {
        val f = pair()
        val g0 = f.a.gauge()
        assertNull(g0.daysLeft)
        assertTrue(g0.sendBytes > 0 && g0.peerBytes > 0 && g0.reserveBytes > 0)
        f.a.sendText(1, "x")
        val g1 = f.a.gauge()
        assertNotNull(g1.daysLeft)
        assertTrue(g1.sendBytes < g0.sendBytes)
    }

    @Test
    fun topUpAddsASegmentWithNewMailboxes() {
        val f = pair()
        val rnd = Random(9)
        for (d in listOf(f.dirA, f.dirB)) Contact.segDir(d, 1).mkdirs()
        for (i in 0 until 8) {
            val bytes = ByteArray(f.chunkSize.toInt()).also { rnd.nextBytes(it) }
            File(Contact.segDir(f.dirA, 1), PadFile.chunkName(i)).writeBytes(bytes)
            File(Contact.segDir(f.dirB, 1), PadFile.chunkName(i)).writeBytes(bytes)
        }
        val old = f.a.outgoingMailbox()
        f.a.addSegment(8 * f.chunkSize, f.chunkSize, f.minBlock)
        f.b.addSegment(8 * f.chunkSize, f.chunkSize, f.minBlock)
        assertNotEquals(Hex.encode(old.id), Hex.encode(f.a.outgoingMailbox().id))
        assertEquals(2, f.b.incomingMailboxes().size)
        f.a.sendText(1, "after top-up")
        assertEquals("after top-up", (f.deliver(f.a, f.b).single() as Event.Text).text)
    }

    @Test
    fun relayAddressParsing() {
        val fp = "ab".repeat(32)
        val a = RelayAddress.parse("relay.example.org:9000#$fp")
        assertEquals("relay.example.org", a.host)
        assertEquals(9000, a.port)
        assertEquals(fp, Hex.encode(a.pin!!))
        assertEquals("relay.example.org:9000#$fp", a.toString())
        assertEquals(RelayAddress.DEFAULT_PORT, RelayAddress.parse("10.0.2.2").port)
        assertEquals("::1", RelayAddress.parse("[::1]:7443").host)
        for (bad in listOf("", "host:0", "host#1234", "a b:1")) {
            try {
                RelayAddress.parse(bad)
                fail("accepted $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun packetFileRoundTrip() {
        val f = pair()
        f.a.sendText(1, "via email")
        val file = File(f.root, "x.pnpc")
        val mb = f.a.outgoingMailbox()
        PacketFile.write(file, f.a.outbox().map { mb.id to it.bytes() })
        val items = file.inputStream().use { PacketFile.read(it) }
        assertArrayEquals(mb.id, items.single().first)
        val ev = ArrayList<Event>()
        f.b.receive(items.single().second) { ev += it }
        assertEquals("via email", (ev.single() as Event.Text).text)
    }
}
