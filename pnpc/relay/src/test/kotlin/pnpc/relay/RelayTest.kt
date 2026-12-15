package pnpc.relay

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import pnpc.core.Contact
import pnpc.core.Dir
import pnpc.core.Event
import pnpc.core.Mailbox
import pnpc.core.PadFile
import pnpc.core.RelayAddress
import pnpc.core.RelayConnection
import pnpc.core.RelayProto
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RelayTest {
    private val root: File = Files.createTempDirectory("pnpc-relay").toFile()
    private val relays = ArrayList<Relay>()
    private val conns = ArrayList<RelayConnection>()

    @After
    fun cleanup() {
        conns.forEach { it.close() }
        relays.forEach { it.close() }
        root.deleteRecursively()
    }

    private fun relay(config: Config = Config(port = 0, dataDir = File(root, "data"))): Relay =
        startRelay(config).also { relays += it }

    /** Collects everything a connection receives. */
    class Recorder : RelayConnection.Listener {
        val messages = LinkedBlockingQueue<Triple<ByteArray, Long, ByteArray>>()
        val posted = LinkedBlockingQueue<Int>()
        val subscribed = LinkedBlockingQueue<Int>()
        val calls = LinkedBlockingQueue<String>()
        val audio = LinkedBlockingQueue<ByteArray>()
        val closed = LinkedBlockingQueue<String>()
        var pinned: ByteArray? = null
        override fun onMessage(conn: RelayConnection, mailbox: ByteArray, itemId: Long, packet: ByteArray) { messages.put(Triple(mailbox, itemId, packet)) }
        override fun onPosted(conn: RelayConnection, req: Int, status: Int) { posted.put(status) }
        override fun onSubscribed(conn: RelayConnection, mailbox: ByteArray, status: Int) { subscribed.put(status) }
        override fun onCallReady(conn: RelayConnection, callId: ByteArray) { calls.put("ready") }
        override fun onCallGone(conn: RelayConnection, callId: ByteArray) { calls.put("gone") }
        override fun onCallData(conn: RelayConnection, callId: ByteArray, data: ByteArray) { audio.put(data) }
        override fun onPinned(conn: RelayConnection, fingerprint: ByteArray) { pinned = fingerprint }
        override fun onClosed(conn: RelayConnection, error: Throwable?) { closed.put(error?.message ?: "closed") }
    }

    private fun connect(r: Relay, rec: Recorder, pin: ByteArray? = r.fingerprint): RelayConnection =
        RelayConnection(RelayAddress("127.0.0.1", r.port, pin), rec).also { it.connect(); conns += it }

    private fun mb(n: Int) = Mailbox(ByteArray(16) { n.toByte() }, ByteArray(16) { (n + 100).toByte() })

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(10, TimeUnit.SECONDS) ?: throw AssertionError("nothing arrived")

    @Test
    fun storesUntilDeliveredThenDeletes() {
        val r = relay()
        val sender = Recorder()
        val s = connect(r, sender)
        s.post(mb(1), ByteArray(300) { 1 })
        s.post(mb(1), ByteArray(300) { 2 })
        assertEquals(RelayProto.OK, sender.posted.next())
        assertEquals(RelayProto.OK, sender.posted.next())

        val rec = Recorder()
        val c = connect(r, rec)
        c.subscribe(mb(1))
        assertEquals(RelayProto.OK, rec.subscribed.next())
        val first = rec.messages.next()
        val second = rec.messages.next()
        assertEquals(1.toByte(), first.third[0])
        assertEquals(2.toByte(), second.third[0])
        c.done(mb(1), first.second)
        // Reconnect without acknowledging the second: only it comes again.
        c.close()
        Thread.sleep(200)
        val rec2 = Recorder()
        val c2 = connect(r, rec2)
        c2.subscribe(mb(1))
        assertEquals(RelayProto.OK, rec2.subscribed.next())
        val again = rec2.messages.next()
        assertEquals(2.toByte(), again.third[0])
        c2.done(mb(1), again.second)
        // Live delivery while subscribed.
        s.post(mb(1), ByteArray(300) { 3 })
        assertEquals(3.toByte(), rec2.messages.next().third[0])
        Thread.sleep(200)
        assertTrue(rec2.messages.isEmpty())
    }

    @Test
    fun wrongTokenIsRefused() {
        val r = relay()
        val rec = Recorder()
        val c = connect(r, rec)
        c.post(mb(2), ByteArray(10))
        assertEquals(RelayProto.OK, rec.posted.next())
        c.post(Mailbox(mb(2).id, ByteArray(16)), ByteArray(10))
        assertEquals(RelayProto.BAD_TOKEN, rec.posted.next())
        c.subscribe(Mailbox(mb(2).id, ByteArray(16)))
        assertEquals(RelayProto.BAD_TOKEN, rec.subscribed.next())
        c.post(mb(2), ByteArray(70_000))
        assertEquals(RelayProto.TOO_LARGE, rec.posted.next())
    }

    @Test
    fun packetsSurviveARestartAndExpire() {
        val data = File(root, "persist")
        val r1 = relay(Config(port = 0, dataDir = data))
        val rec = Recorder()
        val c = connect(r1, rec)
        c.post(mb(3), ByteArray(100) { 9 })
        assertEquals(RelayProto.OK, rec.posted.next())
        c.close()
        r1.close()
        relays.remove(r1)
        val r2 = relay(Config(port = 0, dataDir = data))
        assertArrayEquals(r1.fingerprint, r2.fingerprint) // same key after a restart
        val rec2 = Recorder()
        val c2 = connect(r2, rec2)
        c2.subscribe(mb(3))
        assertEquals(9.toByte(), rec2.messages.next().third[0])
        c2.close()
        r2.sweep(System.currentTimeMillis() + 31L * 86_400_000L)
        val rec3 = Recorder()
        val c3 = connect(r2, rec3)
        c3.subscribe(mb(3))
        assertEquals(RelayProto.OK, rec3.subscribed.next())
        Thread.sleep(300)
        assertTrue(rec3.messages.isEmpty())
    }

    @Test
    fun pinningAndTrustOnFirstUse() {
        val r = relay()
        val rec = Recorder()
        connect(r, rec, pin = null)
        assertArrayEquals(r.fingerprint, rec.pinned)
        try {
            connect(r, Recorder(), pin = ByteArray(32))
            fail("a wrong pin must fail")
        } catch (_: Exception) {
        }
    }

    @Test
    fun callAudioIsForwarded() {
        val r = relay()
        val ra = Recorder()
        val rb = Recorder()
        val a = connect(r, ra)
        val b = connect(r, rb)
        val call = ByteArray(16) { 5 }
        a.callJoin(call)
        b.callJoin(call)
        assertEquals("ready", ra.calls.next())
        assertEquals("ready", rb.calls.next())
        a.callData(call, ByteArray(214) { 1 })
        assertEquals(214, rb.audio.next().size)
        b.callData(call, ByteArray(214) { 2 })
        assertEquals(2.toByte(), ra.audio.next()[0])
        a.callLeave(call)
        assertEquals("gone", rb.calls.next())
    }

    /** Two contacts talk through the relay, as the app does. */
    @Test
    fun contactsTalkThroughTheRelay() {
        val r = relay()
        val chunk = 256L * 1024
        val rnd = Random(4)
        val da = File(root, "ca")
        val db = File(root, "cb")
        for (d in listOf(da, db)) Contact.segDir(d, 0).mkdirs()
        for (i in 0 until 8) {
            val bytes = ByteArray(chunk.toInt()).also { rnd.nextBytes(it) }
            File(Contact.segDir(da, 0), PadFile.chunkName(i)).writeBytes(bytes)
            File(Contact.segDir(db, 0), PadFile.chunkName(i)).writeBytes(bytes)
        }
        val a = Contact.create(da, Dir.A, 8 * chunk, chunk, 128L * 1024)
        val b = Contact.create(db, Dir.B, 8 * chunk, chunk, 128L * 1024)
        a.sendText(1, "hello through the relay")
        val ra = Recorder()
        val ca = connect(r, ra)
        for (item in a.outbox()) ca.post(a.outgoingMailbox(), item.bytes())
        assertEquals(RelayProto.OK, ra.posted.next())

        val rb = Recorder()
        val cb = connect(r, rb)
        val inbox = b.incomingMailboxes().single()
        cb.subscribe(inbox)
        val (box, id, packet) = rb.messages.next()
        assertArrayEquals(inbox.id, box)
        val events = ArrayList<Event>()
        b.receive(packet) { events += it }
        b.commit()
        cb.done(inbox, id)
        assertEquals("hello through the relay", (events.single() as Event.Text).text)
        a.close()
        b.close()
    }
}
