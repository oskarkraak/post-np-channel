package pnpc.core

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * This phone's contribution to its next pad (design §5–§6): complete chunk files, a partly filled
 * chunk, and a 32-byte copy-check key that is generated first and never sent before pairing.
 */
class Contribution(val dir: File, val chunkSize: Long = CHUNK) {
    init {
        dir.mkdirs()
    }

    private val keyFile = File(dir, "check.key")
    private val partFile = File(dir, "current.part")

    fun chunks(): List<File> =
        dir.listFiles()?.filter { it.name.startsWith("c-") && it.name.endsWith(".pad") && it.length() == chunkSize }?.sortedBy { it.name } ?: emptyList()

    /** Bytes ready for a pad: whole chunks only. */
    fun readyBytes(): Long = chunks().size * chunkSize

    fun totalBytes(): Long = readyBytes() + (if (partFile.exists()) partFile.length() else 0L)

    fun hasCheckKey(): Boolean = keyFile.exists() && keyFile.length() == 32L

    fun checkKey(): ByteArray = keyFile.readBytes().also { require(it.size == 32) }

    fun dropCheckKey() = SafeFile.wipe(keyFile)

    /**
     * Wipes leftovers of a pairing that was interrupted: the chunks listed in the lock, which had
     * started to cross the cable (design §6: what was sent never comes back). Chunks that weren't
     * sent are still pristine and stay.
     */
    fun recover() {
        val lock = File(dir, LOCK)
        if (!lock.exists()) return
        lock.readLines().filter { it.isNotBlank() }.forEach { SafeFile.wipe(File(dir, it.trim())) }
        lock.delete()
    }

    /** Wipes everything, for example when the user deletes a prepared pad. */
    fun wipeAll() {
        dir.listFiles()?.forEach { SafeFile.wipe(it) }
    }

    /** Appends extractor output: first the check key, then pad bytes. */
    inner class Writer : AutoCloseable {
        private var out: FileOutputStream? = null
        private var inPart = if (partFile.exists()) partFile.length() else 0L

        @Synchronized
        fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var n = len
            if (!hasCheckKey()) {
                val have = if (keyFile.exists()) keyFile.readBytes() else ByteArray(0)
                val take = minOf(n, 32 - have.size)
                val key = have + b.copyOfRange(o, o + take)
                if (key.size == 32) SafeFile.write(keyFile, key) else keyFile.writeBytes(key)
                o += take
                n -= take
            }
            while (n > 0) {
                val stream = out ?: FileOutputStream(partFile, true).also { out = it }
                val take = minOf(n.toLong(), chunkSize - inPart).toInt()
                stream.write(b, o, take)
                inPart += take
                o += take
                n -= take
                if (inPart == chunkSize) {
                    stream.fd.sync()
                    stream.close()
                    out = null
                    val next = (chunks().lastOrNull()?.name?.substring(2, 8)?.toInt() ?: -1) + 1
                    partFile.renameTo(File(dir, "c-%06d.pad".format(next)))
                    SafeFile.syncDir(dir)
                    inPart = 0
                }
            }
        }

        @Synchronized
        override fun close() {
            out?.let {
                it.fd.sync()
                it.close()
            }
            out = null
        }
    }

    companion object {
        const val CHUNK = 16L shl 20
        const val LOCK = "pairing.lock"
    }
}

/** A message link between two phones: the USB cable, or an in-memory pipe in tests. */
interface Link : AutoCloseable {
    fun send(message: ByteArray)
    /** Blocks until a message arrives; throws on timeout or a closed link. */
    fun receive(timeoutMs: Long): ByteArray
}

class PairingFailed(message: String) : Exception(message)

/**
 * The pairing ceremony (design §6): both phones send their contribution, both compute
 * pad = A ⊕ B in place, then they check the copy with a key revealed only afterwards.
 */
class Pairing(
    private val link: Link,
    private val isHost: Boolean,
    private val contribution: Contribution,
    /** For a top-up: this phone's role and the contact's tag. Null for a new contact. */
    private val topUp: Pair<Dir, ByteArray>?,
    /** Relay address entered on this phone, if any. */
    private val relay: String?,
    private val progress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    private val piece: Int = PIECE,
) {
    data class Hello(val chunks: Int, val chunkSize: Long, val hasKey: Boolean, val role: Dir, val tag: ByteArray?, val relay: String?)

    /** After the copy: what both people compare, and what the contact needs. */
    class Copied(val code: String, val chunks: List<File>, val length: Long, val chunkSize: Long, val role: Dir, val relay: String?)

    private var copied: Copied? = null

    private fun hello(): ByteArray {
        val r = (relay ?: "").toByteArray(StandardCharsets.UTF_8)
        require(r.size <= 250)
        val b = ByteArray(5 + 2 + 4 + 8 + 1 + 1 + 1 + 16 + 2 + r.size)
        b[0] = HELLO
        "PNPC".toByteArray().copyInto(b, 1)
        Bytes.putU16(b, 5, VERSION)
        Bytes.putU32(b, 7, contribution.chunks().size.toLong())
        Bytes.putU64(b, 11, contribution.chunkSize)
        b[19] = if (contribution.hasCheckKey()) 1 else 0
        val role = topUp?.first ?: if (isHost) Dir.A else Dir.B
        b[20] = role.code.toByte()
        b[21] = if (topUp != null) 1 else 0
        topUp?.second?.copyInto(b, 22)
        Bytes.putU16(b, 38, r.size)
        r.copyInto(b, 40)
        return b
    }

    private fun parseHello(b: ByteArray): Hello {
        if (b.size < 40 || b[0] != HELLO || String(b, 1, 4) != "PNPC") throw PairingFailed("The other phone isn't running PNPC pairing.")
        if (Bytes.u16(b, 5) != VERSION) throw PairingFailed("The two phones run different PNPC versions. Update both first.")
        val rl = Bytes.u16(b, 38)
        return Hello(
            chunks = Bytes.u32(b, 7).toInt(),
            chunkSize = Bytes.u64(b, 11),
            hasKey = b[19].toInt() == 1,
            role = Dir.of(b[20].toInt()),
            tag = if (b[21].toInt() == 1) b.copyOfRange(22, 38) else null,
            relay = if (rl > 0) String(b, 40, rl, StandardCharsets.UTF_8) else null,
        )
    }

    private fun expect(type: Byte, timeoutMs: Long = TIMEOUT_MS): ByteArray {
        val m = link.receive(timeoutMs)
        if (m.isEmpty()) throw PairingFailed("Empty message from the other phone.")
        if (m[0] == ABORT) throw PairingFailed("The other phone cancelled: " + String(m, 1, m.size - 1, StandardCharsets.UTF_8))
        if (m[0] != type) throw PairingFailed("Unexpected message from the other phone.")
        return m
    }

    /** Swaps contributions and computes the check code. Blocks for the whole copy. */
    fun copy(): Copied {
        contribution.recover()
        link.send(hello())
        val peer = parseHello(expect(HELLO))
        val mineRole = topUp?.first ?: if (isHost) Dir.A else Dir.B
        if (peer.chunkSize != contribution.chunkSize) throw PairingFailed("The phones store pads differently. Update both to the same PNPC version.")
        if (peer.role == mineRole) throw PairingFailed("Both phones claim the same role. Start again on both phones.")
        if ((topUp == null) != (peer.tag == null)) throw PairingFailed("One phone is adding a contact, the other is topping one up. Start the same action on both phones.")
        if (topUp != null && !Bytes.equal(topUp.second, peer.tag!!)) throw PairingFailed("These phones don't share this contact.")
        val relayAddr = if (topUp != null) null else {
            val mine = relay?.takeIf { it.isNotBlank() }
            val theirs = peer.relay?.takeIf { it.isNotBlank() }
            when {
                mine == null && theirs == null -> throw PairingFailed("Enter the relay address on one of the phones.")
                mine == null -> theirs
                theirs == null -> mine
                else -> if (isHost) mine else theirs
            }
        }
        val k = minOf(contribution.chunks().size, peer.chunks)
        if (k < 1) throw PairingFailed("Not enough pad prepared. Each phone needs at least ${contribution.chunkSize shr 20} MB.")
        val keySender = when {
            isHost && contribution.hasCheckKey() -> true
            !isHost && peer.hasKey -> false
            !isHost && contribution.hasCheckKey() -> true
            isHost && peer.hasKey -> false
            else -> throw PairingFailed("No copy-check key on either phone. Prepare a little more pad first.")
        }

        val own = contribution.chunks().takeLast(k)
        // Chunks whose bytes have started to leave this phone. Only these are wiped if pairing
        // fails; the rest were never sent and stay for the next attempt.
        val sent = ArrayList<File>()
        try {
            transfer(own, sent)
            val key: ByteArray
            if (keySender) {
                key = contribution.checkKey()
                link.send(byteArrayOf(KEY) + key)
                contribution.dropCheckKey()
            } else {
                key = expect(KEY).copyOfRange(1, 33)
            }
            val check = CopyCheck(key)
            val buf = ByteArray(1 shl 20)
            val total = k * contribution.chunkSize
            var done = 0L
            for (f in own) {
                f.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        check.update(buf, 0, n)
                        done += n
                        progress("check", done, total)
                    }
                }
            }
            key.fill(0)
            val c = Copied(check.code(), own, total, contribution.chunkSize, mineRole, relayAddr)
            copied = c
            return c
        } catch (e: Exception) {
            discard(sent)
            throw e
        }
    }

    /** Records [sent] in the lock, synced, so that recovery after a crash wipes exactly these. */
    private fun lock(sent: List<File>) {
        FileOutputStream(File(contribution.dir, Contribution.LOCK)).use { out ->
            out.write(sent.joinToString("\n") { it.name }.toByteArray(StandardCharsets.UTF_8))
            out.fd.sync()
        }
    }

    private fun transfer(own: List<File>, sent: MutableList<File>) {
        val total = own.size * contribution.chunkSize
        require(contribution.chunkSize % piece == 0L)
        val queue = ArrayBlockingQueue<ByteArray>(4)
        val failure = AtomicReference<Throwable?>(null)
        val pieces = own.size * (contribution.chunkSize / piece)
        val sender = Thread({
            try {
                for (i in 0 until pieces) {
                    val p = queue.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: throw PairingFailed("timed out")
                    link.send(p)
                }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }, "pairing-send").apply { isDaemon = true; start() }

        var done = 0L
        val buf = ByteArray(piece)
        for (f in own) {
            // Mark the chunk before its first byte is read for sending.
            sent += f
            lock(sent)
            RandomAccessFile(f, "rw").use { r ->
                var at = 0L
                while (at < contribution.chunkSize) {
                    r.seek(at)
                    r.readFully(buf)
                    val msg = ByteArray(1 + piece)
                    msg[0] = DATA
                    buf.copyInto(msg, 1)
                    while (!queue.offer(msg, 1, TimeUnit.SECONDS)) failure.get()?.let { throw PairingFailed("Sending failed: ${it.message}") }
                    val got = expect(DATA)
                    if (got.size != 1 + piece) throw PairingFailed("Bad data from the other phone.")
                    for (i in 0 until piece) buf[i] = (buf[i].toInt() xor got[1 + i].toInt()).toByte()
                    r.seek(at)
                    r.write(buf)
                    at += piece
                    done += piece
                    progress("copy", done, total)
                }
                r.fd.sync()
            }
        }
        buf.fill(0)
        sender.join(TIMEOUT_MS)
        failure.get()?.let { throw PairingFailed("Sending failed: ${it.message}") }
    }

    /**
     * Sends this person's answer and waits for the other's. Returns true when both confirmed the codes
     * match; the caller then moves [Copied.chunks] into the contact. Otherwise the pad is wiped.
     */
    fun finish(match: Boolean): Boolean {
        val c = copied ?: throw IllegalStateException("copy first")
        try {
            if (!match) {
                link.send(byteArrayOf(ABORT) + "the codes don't match".toByteArray())
                discard(c.chunks)
                return false
            }
            link.send(byteArrayOf(CONFIRM))
            expect(CONFIRM, CONFIRM_TIMEOUT_MS)
            return true
        } catch (e: Exception) {
            discard(c.chunks)
            if (e is PairingFailed) throw e
            throw PairingFailed("The connection broke before both phones confirmed.")
        }
    }

    /** Moves the confirmed pad chunks into [target] as segment files and clears the lock. */
    fun install(target: File) {
        val c = copied ?: throw IllegalStateException("copy first")
        target.mkdirs()
        c.chunks.forEachIndexed { i, f ->
            check(f.renameTo(File(target, PadFile.chunkName(i)))) { "could not move pad chunk" }
        }
        SafeFile.syncDir(target)
        File(contribution.dir, Contribution.LOCK).delete()
    }

    private fun discard(chunks: List<File>) {
        chunks.forEach { SafeFile.wipe(it) }
        File(contribution.dir, Contribution.LOCK).delete()
    }

    fun cancel(reason: String) {
        try {
            link.send(byteArrayOf(ABORT) + reason.toByteArray())
        } catch (_: Exception) {
        }
    }

    companion object {
        const val VERSION = 1
        const val PIECE = 256 * 1024
        const val TIMEOUT_MS = 60_000L
        const val CONFIRM_TIMEOUT_MS = 10 * 60_000L
        const val HELLO: Byte = 1
        const val DATA: Byte = 2
        const val KEY: Byte = 3
        const val CONFIRM: Byte = 4
        const val ABORT: Byte = 5
    }
}
