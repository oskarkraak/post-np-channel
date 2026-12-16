package pnpc.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Two ends of an in-memory cable. */
class PipeLink(private val inbox: LinkedBlockingQueue<ByteArray>, private val outbox: LinkedBlockingQueue<ByteArray>) : Link {
    override fun send(message: ByteArray) {
        outbox.put(message.copyOf())
    }

    override fun receive(timeoutMs: Long): ByteArray =
        inbox.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw PairingFailed("timeout")

    override fun close() {}

    companion object {
        fun pair(): Pair<PipeLink, PipeLink> {
            val ab = LinkedBlockingQueue<ByteArray>()
            val ba = LinkedBlockingQueue<ByteArray>()
            return PipeLink(ba, ab) to PipeLink(ab, ba)
        }
    }
}

class PairingTest {
    private val chunk = 256L * 1024
    private val root: File = Files.createTempDirectory("pnpc-pair").toFile()
    private val pool = Executors.newFixedThreadPool(2)

    private fun contribution(name: String, chunks: Int, seed: Long): Contribution {
        val c = Contribution(File(root, name), chunk)
        val rnd = Random(seed)
        c.Writer().use { w ->
            val buf = ByteArray(10_000)
            var left = 32 + chunks * chunk
            while (left > 0) {
                rnd.nextBytes(buf)
                val n = minOf(left, buf.size.toLong()).toInt()
                w.write(buf, 0, n)
                left -= n
            }
        }
        return c
    }

    private fun xorOf(a: List<File>, b: List<File>): List<ByteArray> = a.zip(b).map { (x, y) ->
        val xa = x.readBytes()
        val yb = y.readBytes()
        ByteArray(xa.size) { (xa[it].toInt() xor yb[it].toInt()).toByte() }
    }

    @Test
    fun bothPhonesEndWithTheSamePad() {
        val host = contribution("host", 3, 1)
        val dev = contribution("dev", 2, 2)
        assertTrue(host.hasCheckKey() && dev.hasCheckKey())
        val expected = xorOf(host.chunks().takeLast(2), dev.chunks().takeLast(2))
        val (l1, l2) = PipeLink.pair()
        val p1 = Pairing(l1, true, host, null, "relay.example.org", piece = 64 * 1024)
        val p2 = Pairing(l2, false, dev, null, null, piece = 64 * 1024)
        val f1 = pool.submit(Callable { p1.copy() })
        val f2 = pool.submit(Callable { p2.copy() })
        val c1 = f1.get(60, TimeUnit.SECONDS)
        val c2 = f2.get(60, TimeUnit.SECONDS)
        assertEquals(c1.code, c2.code)
        assertEquals(Dir.A, c1.role)
        assertEquals(Dir.B, c2.role)
        assertEquals("relay.example.org", c1.relay)
        assertEquals("relay.example.org", c2.relay)
        assertEquals(2 * chunk, c1.length)
        val ok1 = pool.submit(Callable { p1.finish(true) })
        val ok2 = pool.submit(Callable { p2.finish(true) })
        assertTrue(ok1.get(10, TimeUnit.SECONDS) && ok2.get(10, TimeUnit.SECONDS))
        val t1 = File(root, "contact1/seg-0")
        val t2 = File(root, "contact2/seg-0")
        p1.install(t1)
        p2.install(t2)
        for (i in 0 until 2) {
            assertArrayEquals(expected[i], File(t1, PadFile.chunkName(i)).readBytes())
            assertArrayEquals(expected[i], File(t2, PadFile.chunkName(i)).readBytes())
        }
        assertEquals(1, host.chunks().size) // the host keeps its spare chunk for next time
        assertFalse(host.hasCheckKey())     // the key was sent, so it's gone
        assertTrue(dev.hasCheckKey())
        // The pads work as contacts.
        val a = Contact.create(File(root, "contact1"), c1.role, c1.length, c1.chunkSize, 64L * 1024)
        val b = Contact.create(File(root, "contact2"), c2.role, c2.length, c2.chunkSize, 64L * 1024)
        a.sendText(1, "paired")
        val ev = ArrayList<Event>()
        for (item in a.outbox()) b.receive(item.bytes()) { ev += it }
        assertEquals("paired", (ev.single() as Event.Text).text)
    }

    @Test
    fun mismatchWipesThePad() {
        val host = contribution("h2", 1, 3)
        val dev = contribution("d2", 1, 4)
        val (l1, l2) = PipeLink.pair()
        val p1 = Pairing(l1, true, host, null, "r:1", piece = 64 * 1024)
        val p2 = Pairing(l2, false, dev, null, "r:1", piece = 64 * 1024)
        val f1 = pool.submit(Callable { p1.copy() })
        val f2 = pool.submit(Callable { p2.copy() })
        f1.get(60, TimeUnit.SECONDS)
        f2.get(60, TimeUnit.SECONDS)
        val r1 = pool.submit(Callable { p1.finish(false) })
        val r2 = pool.submit(Callable { runCatching { p2.finish(true) } })
        assertFalse(r1.get(10, TimeUnit.SECONDS))
        assertTrue(r2.get(10, TimeUnit.SECONDS).exceptionOrNull() is PairingFailed)
        assertEquals(0, host.chunks().size)
        assertEquals(0, dev.chunks().size)
    }

    @Test
    fun noRelayAndWrongContactAreRefused() {
        for (case in 0..1) {
            val host = contribution("h3-$case", 1, 5)
            val dev = contribution("d3-$case", 1, 6)
            val (l1, l2) = PipeLink.pair()
            val p1 = if (case == 0) Pairing(l1, true, host, null, null) else Pairing(l1, true, host, Dir.A to ByteArray(16) { 1 }, null)
            val p2 = if (case == 0) Pairing(l2, false, dev, null, "") else Pairing(l2, false, dev, Dir.B to ByteArray(16) { 2 }, null)
            val f1 = pool.submit(Callable { runCatching { p1.copy() } })
            val f2 = pool.submit(Callable { runCatching { p2.copy() } })
            assertTrue(f1.get(10, TimeUnit.SECONDS).exceptionOrNull() is PairingFailed)
            assertTrue(f2.get(10, TimeUnit.SECONDS).exceptionOrNull() is PairingFailed)
            assertEquals(1, host.chunks().size) // nothing was used
        }
    }

    /** A cable that is pulled after [sendsBeforeCut] messages from this end; both ends then fail. */
    private class CutLink(
        private val inner: PipeLink,
        private val cut: java.util.concurrent.atomic.AtomicBoolean,
        private val sendsBeforeCut: Int,
    ) : Link {
        private var sends = 0
        override fun send(message: ByteArray) {
            if (cut.get() || ++sends > sendsBeforeCut) {
                cut.set(true)
                throw PairingFailed("cable pulled")
            }
            inner.send(message)
        }

        override fun receive(timeoutMs: Long): ByteArray {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (cut.get()) throw PairingFailed("cable pulled")
                try {
                    return inner.receive(20)
                } catch (_: PairingFailed) {
                }
            }
            throw PairingFailed("timeout")
        }

        override fun close() {}
    }

    @Test
    fun brokenCableKeepsUnsentPad() {
        val host = contribution("h5", 3, 8)
        val dev = contribution("d5", 3, 9)
        val before = (host.chunks() + dev.chunks()).associate { it.path to it.readBytes() }
        val (l1, l2) = PipeLink.pair()
        val cut = java.util.concurrent.atomic.AtomicBoolean(false)
        // 64 KiB pieces, so 4 per chunk. The host gets out HELLO and all of chunk 1, then the
        // cable goes while it sends the first piece of chunk 2.
        val p1 = Pairing(CutLink(l1, cut, 1 + 4), true, host, null, "r:1", piece = 64 * 1024)
        val p2 = Pairing(CutLink(l2, cut, Int.MAX_VALUE), false, dev, null, null, piece = 64 * 1024)
        val f1 = pool.submit(Callable { runCatching { p1.copy() } })
        val f2 = pool.submit(Callable { runCatching { p2.copy() } })
        assertTrue(f1.get(60, TimeUnit.SECONDS).exceptionOrNull() is PairingFailed)
        assertTrue(f2.get(60, TimeUnit.SECONDS).exceptionOrNull() is PairingFailed)
        // The host had started on chunks 1 and 2, so only chunk 3 is left, untouched.
        assertEquals(1, host.chunks().size)
        // The other phone may have read one piece further, but whatever is left is untouched.
        assertTrue(dev.chunks().isNotEmpty())
        for (f in host.chunks() + dev.chunks()) assertArrayEquals(before[f.path], f.readBytes())
        assertTrue(host.hasCheckKey() && dev.hasCheckKey()) // no key was sent
        assertFalse(File(host.dir, Contribution.LOCK).exists())
        // What is left pairs normally.
        val (m1, m2) = PipeLink.pair()
        val q1 = pool.submit(Callable { Pairing(m1, true, host, null, "r:1", piece = 64 * 1024).copy() })
        val q2 = pool.submit(Callable { Pairing(m2, false, dev, null, null, piece = 64 * 1024).copy() })
        assertEquals(q1.get(60, TimeUnit.SECONDS).code, q2.get(60, TimeUnit.SECONDS).code)
    }

    @Test
    fun interruptedPairingIsWipedOnRecovery() {
        val c = contribution("h4", 2, 7)
        File(c.dir, Contribution.LOCK).writeText(c.chunks().last().name)
        c.recover()
        assertEquals(1, c.chunks().size)
        try {
            Contribution(File(root, "empty"), chunk).checkKey()
            fail()
        } catch (_: Exception) {
        }
    }
}
