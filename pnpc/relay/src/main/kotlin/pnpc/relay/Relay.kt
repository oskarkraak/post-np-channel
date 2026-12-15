package pnpc.relay

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/** Frame types; the same numbers as RelayProto in the app's core. */
object Proto {
    const val VERSION = 1
    const val MAX_FRAME = 1 shl 20
    const val HELLO = 0x01
    const val SUB = 0x02
    const val POST = 0x03
    const val DONE = 0x04
    const val CALL_JOIN = 0x05
    const val CALL_DATA = 0x06
    const val CALL_LEAVE = 0x07
    const val PING = 0x08
    const val WELCOME = 0x81
    const val POSTED = 0x82
    const val MSG = 0x83
    const val CALL_READY = 0x84
    const val CALL_DATA_OUT = 0x85
    const val CALL_GONE = 0x86
    const val PONG = 0x87
    const val ERROR = 0x88
    const val SUBSCRIBED = 0x89
    const val OK = 0
    const val BAD_TOKEN = 1
    const val FULL = 2
    const val TOO_LARGE = 3
    const val SLOW_DOWN = 4

    /** The largest PNPC packet: header 22 + 65,536 + tag 16. */
    const val MAX_PACKET = 22 + 65_536 + 16
}

data class Config(
    val port: Int = 7443,
    val dataDir: File = File("pnpc-relay-data"),
    val bind: String? = null,
    val maxMailboxBytes: Long = 4L shl 30,
    val maxTotalBytes: Long = 100L shl 30,
    val expireMs: Long = 30L * 86_400_000L,
    val forgetMailboxMs: Long = 90L * 86_400_000L,
    val maxConnectionsPerIp: Int = 32,
    /** Posting rate per connection: sustained bytes per second and burst. */
    val postRate: Long = 16L shl 20,
    val postBurst: Long = 128L shl 20,
    val readTimeoutMs: Int = 150_000,
)

private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

private fun u32(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 4) v = (v shl 8) or (b[off + i].toLong() and 0xff)
    return v
}

private fun u64(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xff)
    return v
}

private fun be64(v: Long) = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }
private fun be32(v: Long) = ByteArray(4) { (v ushr (24 - 8 * it)).toByte() }

/**
 * Packets waiting in one mailbox, on disk until the recipient says they are safely stored
 * (design §9.2). The access token is set by whoever uses the mailbox first.
 */
class Box(val dir: File) {
    var nextId: Long = 1
    var bytes: Long = 0
    val subscribers = HashSet<Subscription>()
    /** Stored packet IDs, in order. Guarded by this box. */
    val ids = java.util.TreeSet<Long>()

    init {
        dir.mkdirs()
        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
        for (f in dir.listFiles().orEmpty().filter { it.name.endsWith(".pkt") }) {
            val id = f.name.removeSuffix(".pkt").toLong(16)
            ids += id
            nextId = maxOf(nextId, id + 1)
            bytes += f.length()
        }
    }

    fun file(id: Long) = File(dir, "%016x.pkt".format(id))
    private val tokenFile = File(dir, "token")

    fun checkToken(token: ByteArray): Boolean {
        if (!tokenFile.exists()) {
            tokenFile.writeBytes(token)
            return true
        }
        val ok = MessageDigest.isEqual(tokenFile.readBytes(), token)
        if (ok) tokenFile.setLastModified(System.currentTimeMillis())
        return ok
    }

    fun store(packet: ByteArray): Long {
        val id = nextId++
        val tmp = File(dir, "%016x.tmp".format(id))
        FileOutputStream(tmp).use {
            it.write(packet)
            it.fd.sync()
        }
        Files.move(tmp.toPath(), file(id).toPath(), StandardCopyOption.ATOMIC_MOVE)
        ids += id
        bytes += packet.size
        return id
    }

    /** Deletes one packet; returns the bytes freed. */
    fun delete(id: Long): Long {
        if (!ids.remove(id)) return 0
        val f = file(id)
        val n = f.length()
        f.delete()
        bytes -= n
        return n
    }

    val lastUsed: Long get() = if (tokenFile.exists()) tokenFile.lastModified() else dir.lastModified()
}

/** A connection's interest in one mailbox; it pushes stored packets in order. */
class Subscription(val conn: Connection, val box: Box, val boxId: ByteArray) {
    @Volatile var cursor = 0L
    private val wake = Object()
    @Volatile private var pending = true
    @Volatile var active = true

    fun poke() {
        synchronized(wake) {
            pending = true
            wake.notifyAll()
        }
    }

    fun run() {
        try {
            while (active && conn.open) {
                synchronized(wake) {
                    while (!pending && active && conn.open) wake.wait(30_000)
                    pending = false
                }
                while (active && conn.open) {
                    val id = synchronized(box) { box.ids.higher(cursor) } ?: break
                    val data = try { box.file(id).readBytes() } catch (_: Exception) { null }
                    cursor = id
                    if (data != null) conn.sendBulk(Proto.MSG, boxId + be64(id) + data)
                }
            }
        } catch (_: InterruptedException) {
        }
    }
}

/** Two phones in one call; audio is forwarded and never stored. */
class Room(val id: String) {
    val members = ArrayList<Connection>(2)
    val created = System.currentTimeMillis()
}

class Connection(val relay: Relay, val socket: Socket) {
    @Volatile var open = true
    private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))
    private val urgent = LinkedBlockingQueue<ByteArray>(256)
    private val bulk = LinkedBlockingQueue<ByteArray>(32)
    val subs = ConcurrentHashMap<String, Subscription>()
    val rooms = HashSet<String>()
    private var allowance: Double
    private var lastRefill = System.nanoTime()

    init {
        allowance = relay.config.postBurst.toDouble()
    }

    private fun frame(type: Int, payload: ByteArray): ByteArray {
        val b = ByteArray(5 + payload.size)
        b[0] = type.toByte()
        be32(payload.size.toLong()).copyInto(b, 1)
        payload.copyInto(b, 5)
        return b
    }

    /** Control messages and call audio; never blocks the reader for long. */
    fun send(type: Int, payload: ByteArray) {
        if (!open) return
        if (!urgent.offer(frame(type, payload), 5, TimeUnit.SECONDS)) close()
    }

    /** Stored packets; waits while the phone is slow to read. */
    fun sendBulk(type: Int, payload: ByteArray) {
        while (open) {
            if (bulk.offer(frame(type, payload), 1, TimeUnit.SECONDS)) return
        }
    }

    private fun writeLoop() {
        try {
            while (open) {
                val f = urgent.poll() ?: bulk.poll() ?: urgent.poll(200, TimeUnit.MILLISECONDS)
                if (f == null) continue
                out.write(f)
                if (urgent.isEmpty() && bulk.isEmpty()) out.flush()
            }
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    fun run() {
        Thread({ writeLoop() }, "relay-write").apply { isDaemon = true; start() }
        try {
            socket.soTimeout = relay.config.readTimeoutMs
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
            val t0 = input.readUnsignedByte()
            val l0 = input.readInt()
            if (t0 != Proto.HELLO || l0 != 2) return
            val v = input.readUnsignedShort()
            if (v != Proto.VERSION) {
                send(Proto.ERROR, byteArrayOf(1) + "unsupported version".toByteArray())
                return
            }
            send(Proto.WELCOME, byteArrayOf(0, Proto.VERSION.toByte()))
            while (open) {
                val type = input.readUnsignedByte()
                val len = input.readInt()
                if (len < 0 || len > Proto.MAX_FRAME) return
                val p = ByteArray(len)
                input.readFully(p)
                handle(type, p)
            }
        } catch (_: EOFException) {
        } catch (_: SocketTimeoutException) {
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    private fun refill() {
        val now = System.nanoTime()
        allowance = minOf(relay.config.postBurst.toDouble(), allowance + (now - lastRefill) / 1e9 * relay.config.postRate)
        lastRefill = now
    }

    private fun handle(type: Int, p: ByteArray) {
        when (type) {
            Proto.PING -> send(Proto.PONG, ByteArray(0))
            Proto.SUB -> {
                if (p.size != 32) return
                val id = p.copyOfRange(0, 16)
                val status = relay.subscribe(this, id, p.copyOfRange(16, 32))
                send(Proto.SUBSCRIBED, id + byteArrayOf(status.toByte()))
            }
            Proto.POST -> {
                if (p.size < 36) return
                val req = p.copyOfRange(0, 4)
                val packet = p.copyOfRange(36, p.size)
                refill()
                val status = when {
                    packet.isEmpty() || packet.size > Proto.MAX_PACKET -> Proto.TOO_LARGE
                    allowance < packet.size -> Proto.SLOW_DOWN
                    else -> relay.post(p.copyOfRange(4, 20), p.copyOfRange(20, 36), packet)
                }
                if (status == Proto.OK) allowance -= packet.size
                send(Proto.POSTED, req + byteArrayOf(status.toByte()))
            }
            Proto.DONE -> if (p.size == 40) relay.done(p.copyOfRange(0, 16), p.copyOfRange(16, 32), u64(p, 32))
            Proto.CALL_JOIN -> if (p.size == 16) relay.join(this, hex(p), p)
            Proto.CALL_DATA -> if (p.size in 17..1024) relay.callData(this, hex(p.copyOfRange(0, 16)), p)
            Proto.CALL_LEAVE -> if (p.size == 16) relay.leave(this, hex(p))
        }
    }

    fun close() {
        if (!open) return
        open = false
        try { socket.close() } catch (_: Exception) {}
        relay.disconnected(this)
    }
}

/** The relay (design §9.2): mailboxes stored until delivered, live call forwarding, nothing else. */
class Relay(val config: Config) : AutoCloseable {
    private val boxesDir = File(config.dataDir, "mailboxes").apply { mkdirs() }
    private val boxes = ConcurrentHashMap<String, Box>()
    private val rooms = ConcurrentHashMap<String, Room>()
    private val perIp = ConcurrentHashMap<InetAddress, AtomicInteger>()
    private val total = AtomicLong()
    private var server: ServerSocket? = null
    private val sweeper = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-sweep").apply { isDaemon = true } }
    val connections: MutableSet<Connection> = ConcurrentHashMap.newKeySet()
    lateinit var fingerprint: ByteArray
        private set
    val port: Int get() = server?.localPort ?: config.port

    init {
        for (d in boxesDir.listFiles().orEmpty()) {
            if (d.isDirectory && d.name.length == 32) {
                val b = Box(d)
                boxes[d.name] = b
                total.addAndGet(b.bytes)
            }
        }
    }

    private fun box(id: ByteArray): Box = boxes.computeIfAbsent(hex(id)) { Box(File(boxesDir, it)) }

    fun subscribe(c: Connection, id: ByteArray, token: ByteArray): Int {
        val b = box(id)
        val sub: Subscription
        synchronized(b) {
            if (!b.checkToken(token)) return Proto.BAD_TOKEN
            c.subs.remove(hex(id))?.let { it.active = false; b.subscribers.remove(it); it.poke() }
            sub = Subscription(c, b, id)
            b.subscribers += sub
            c.subs[hex(id)] = sub
        }
        Thread({ sub.run() }, "relay-push").apply { isDaemon = true; start() }
        return Proto.OK
    }

    fun post(id: ByteArray, token: ByteArray, packet: ByteArray): Int {
        val b = box(id)
        val subs: List<Subscription>
        synchronized(b) {
            if (!b.checkToken(token)) return Proto.BAD_TOKEN
            if (b.bytes + packet.size > config.maxMailboxBytes) return Proto.FULL
            if (total.get() + packet.size > config.maxTotalBytes) return Proto.FULL
            b.store(packet)
            total.addAndGet(packet.size.toLong())
            subs = b.subscribers.toList()
        }
        subs.forEach { it.poke() }
        return Proto.OK
    }

    fun done(id: ByteArray, token: ByteArray, item: Long) {
        val b = boxes[hex(id)] ?: return
        synchronized(b) {
            if (!b.checkToken(token)) return
            total.addAndGet(-b.delete(item))
        }
    }

    fun join(c: Connection, key: String, raw: ByteArray) {
        val room = rooms.computeIfAbsent(key) { Room(it) }
        val others: List<Connection>
        synchronized(room) {
            if (c in room.members) return
            if (room.members.size >= 2) {
                c.send(Proto.CALL_GONE, raw)
                return
            }
            room.members += c
            synchronized(c.rooms) { c.rooms += key }
            others = room.members.toList()
        }
        if (others.size == 2) others.forEach { it.send(Proto.CALL_READY, raw) }
    }

    fun callData(c: Connection, key: String, p: ByteArray) {
        val room = rooms[key] ?: return
        val other = synchronized(room) { room.members.firstOrNull { it !== c }.takeIf { c in room.members } } ?: return
        other.send(Proto.CALL_DATA_OUT, p)
    }

    fun leave(c: Connection, key: String) {
        val room = rooms[key] ?: return
        val raw = hexBytes(key)
        val others: List<Connection>
        synchronized(room) {
            if (!room.members.remove(c)) return
            others = room.members.toList()
            if (room.members.isEmpty()) rooms.remove(key)
        }
        synchronized(c.rooms) { c.rooms -= key }
        others.forEach { it.send(Proto.CALL_GONE, raw) }
    }

    private fun hexBytes(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    fun disconnected(c: Connection) {
        connections.remove(c)
        perIp[c.socket.inetAddress]?.decrementAndGet()
        for ((k, s) in c.subs) {
            s.active = false
            boxes[k]?.let { b -> synchronized(b) { b.subscribers.remove(s) } }
            s.poke()
        }
        c.subs.clear()
        synchronized(c.rooms) { c.rooms.toList() }.forEach { leave(c, it) }
    }

    /** Deletes packets nobody collected within the expiry time, and forgets long-unused mailboxes. */
    fun sweep(now: Long = System.currentTimeMillis()) {
        for ((k, b) in boxes) {
            synchronized(b) {
                for (id in b.ids.toList()) if (now - b.file(id).lastModified() > config.expireMs) total.addAndGet(-b.delete(id))
                if (b.ids.isEmpty() && b.subscribers.isEmpty() && now - b.lastUsed > config.forgetMailboxMs) {
                    b.dir.listFiles()?.forEach { it.delete() }
                    b.dir.delete()
                    boxes.remove(k)
                }
            }
        }
        for ((k, r) in rooms) {
            synchronized(r) { if (r.members.size < 2 && now - r.created > 300_000) rooms.remove(k) }
        }
    }

    fun start(keystore: File, password: CharArray) {
        val ks = KeyStore.getInstance("PKCS12")
        keystore.inputStream().use { ks.load(it, password) }
        val alias = ks.aliases().toList().first()
        fingerprint = MessageDigest.getInstance("SHA-256").digest(ks.getCertificate(alias).encoded)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, null)
        val s = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        s.reuseAddress = true
        s.bind(java.net.InetSocketAddress(config.bind?.let { InetAddress.getByName(it) }, config.port), 128)
        server = s
        sweeper.scheduleAtFixedRate({ try { sweep() } catch (_: Exception) {} }, 1, 60, TimeUnit.MINUTES)
        Thread({ acceptLoop(s) }, "relay-accept").apply { isDaemon = false; start() }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val sock = try { s.accept() } catch (_: Exception) { if (s.isClosed) return else continue }
            val n = perIp.computeIfAbsent(sock.inetAddress) { AtomicInteger() }.incrementAndGet()
            if (n > config.maxConnectionsPerIp) {
                perIp[sock.inetAddress]?.decrementAndGet()
                try { sock.close() } catch (_: Exception) {}
                continue
            }
            val c = Connection(this, sock)
            connections += c
            Thread({ c.run() }, "relay-conn").apply { isDaemon = true; start() }
        }
    }

    override fun close() {
        try { server?.close() } catch (_: Exception) {}
        connections.toList().forEach { it.close() }
        sweeper.shutdownNow()
    }
}
