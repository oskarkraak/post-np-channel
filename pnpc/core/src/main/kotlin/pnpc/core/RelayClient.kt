package pnpc.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * A relay address as people type it: host:port, optionally followed by #sha256 of the relay's TLS
 * certificate. Without a fingerprint, the first certificate seen is pinned (design §9.2).
 */
data class RelayAddress(val host: String, val port: Int, val pin: ByteArray?) {
    override fun toString(): String {
        val h = if (host.contains(':')) "[$host]" else host
        return "$h:$port" + (pin?.let { "#" + Hex.encode(it) } ?: "")
    }

    /** The same relay, ignoring the pin. */
    val endpoint: String get() = (if (host.contains(':')) "[$host]" else host) + ":$port"

    override fun equals(other: Any?) = other is RelayAddress && endpoint == other.endpoint
    override fun hashCode() = endpoint.hashCode()

    fun withPin(p: ByteArray) = RelayAddress(host, port, p)

    companion object {
        const val DEFAULT_PORT = 7443

        fun parse(text: String): RelayAddress {
            var s = text.trim()
            require(s.isNotEmpty()) { "empty relay address" }
            var pin: ByteArray? = null
            val hash = s.indexOf('#')
            if (hash >= 0) {
                val fp = s.substring(hash + 1).replace(":", "").replace(" ", "")
                pin = Hex.decode(fp.lowercase())
                require(pin.size == 32) { "the fingerprint after # must be 64 hex digits" }
                s = s.substring(0, hash)
            }
            s = s.removePrefix("pnpc://").trimEnd('/')
            val host: String
            var port = DEFAULT_PORT
            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                require(end > 0) { "bad IPv6 address" }
                host = s.substring(1, end)
                val rest = s.substring(end + 1)
                if (rest.startsWith(":")) port = rest.substring(1).toInt()
            } else {
                val colon = s.lastIndexOf(':')
                if (colon > 0 && s.indexOf(':') == colon) {
                    host = s.substring(0, colon)
                    port = s.substring(colon + 1).toInt()
                } else {
                    host = s
                }
            }
            require(host.isNotEmpty() && host.none { it.isWhitespace() || it == '/' }) { "bad host name" }
            require(port in 1..65535) { "bad port" }
            return RelayAddress(host, port, pin)
        }
    }
}

/** Frame types shared with the relay program. Frames are [type u8][length u32][payload]. */
object RelayProto {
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
    const val CALL_DATA_IN = 0x85
    const val CALL_GONE = 0x86
    const val PONG = 0x87
    const val ERROR = 0x88
    const val SUBSCRIBED = 0x89

    const val OK = 0
    const val BAD_TOKEN = 1
    const val FULL = 2
    const val TOO_LARGE = 3
    const val SLOW_DOWN = 4
}

/**
 * One TLS connection to a relay. A reader thread delivers everything to [Listener]; writes may come
 * from any thread.
 */
class RelayConnection(
    val address: RelayAddress,
    private val listener: Listener,
    private val connectTimeoutMs: Int = 15_000,
) : AutoCloseable {
    interface Listener {
        fun onMessage(conn: RelayConnection, mailbox: ByteArray, itemId: Long, packet: ByteArray)
        fun onPosted(conn: RelayConnection, req: Int, status: Int) {}
        fun onSubscribed(conn: RelayConnection, mailbox: ByteArray, status: Int) {}
        fun onCallReady(conn: RelayConnection, callId: ByteArray) {}
        fun onCallData(conn: RelayConnection, callId: ByteArray, data: ByteArray) {}
        fun onCallGone(conn: RelayConnection, callId: ByteArray) {}
        /** The certificate's fingerprint, the first time a relay without a pin is used. */
        fun onPinned(conn: RelayConnection, fingerprint: ByteArray) {}
        fun onClosed(conn: RelayConnection, error: Throwable?) {}
    }

    private var socket: SSLSocket? = null
    private var out: DataOutputStream? = null
    private val reqIds = AtomicInteger()
    @Volatile var connected = false
        private set
    @Volatile private var closing = false

    /** The relay certificate's SHA-256, after connecting. */
    @Volatile var fingerprint: ByteArray? = null
        private set

    fun connect() {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException()
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) throw CertificateException("no certificate")
                val fp = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                val pin = address.pin
                if (pin != null && !MessageDigest.isEqual(pin, fp)) {
                    throw CertificateException("The relay's certificate doesn't match the pinned fingerprint.")
                }
                fingerprint = fp
            }
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(trust), null)
        val s = ctx.socketFactory.createSocket() as SSLSocket
        try {
            s.connect(InetSocketAddress(address.host, address.port), connectTimeoutMs)
            s.soTimeout = connectTimeoutMs
            s.tcpNoDelay = true
            s.startHandshake()
            val o = DataOutputStream(BufferedOutputStream(s.outputStream, 1 shl 16))
            val i = DataInputStream(BufferedInputStream(s.inputStream, 1 shl 16))
            socket = s
            out = o
            send(RelayProto.HELLO, ByteArray(2).also { Bytes.putU16(it, 0, RelayProto.VERSION) })
            val type = i.readUnsignedByte()
            val len = i.readInt()
            if (type != RelayProto.WELCOME || len !in 2..64) throw java.io.IOException("not a PNPC relay")
            i.readFully(ByteArray(len))
            s.soTimeout = READ_TIMEOUT_MS
            connected = true
            if (address.pin == null) fingerprint?.let { listener.onPinned(this, it) }
            Thread({ readLoop(i) }, "relay-read").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun readLoop(i: DataInputStream) {
        var error: Throwable? = null
        try {
            while (true) {
                val type = i.readUnsignedByte()
                val len = i.readInt()
                if (len < 0 || len > RelayProto.MAX_FRAME) throw java.io.IOException("bad frame from relay")
                val p = ByteArray(len)
                i.readFully(p)
                dispatch(type, p)
            }
        } catch (e: EOFException) {
        } catch (e: Throwable) {
            if (!closing) error = e
        } finally {
            connected = false
            try { socket?.close() } catch (_: Exception) {}
            listener.onClosed(this, error)
        }
    }

    private fun dispatch(type: Int, p: ByteArray) {
        when (type) {
            RelayProto.MSG -> listener.onMessage(this, p.copyOfRange(0, 16), Bytes.u64(p, 16), p.copyOfRange(24, p.size))
            RelayProto.POSTED -> listener.onPosted(this, Bytes.u32(p, 0).toInt(), Bytes.u8(p, 4))
            RelayProto.SUBSCRIBED -> listener.onSubscribed(this, p.copyOfRange(0, 16), Bytes.u8(p, 16))
            RelayProto.CALL_READY -> listener.onCallReady(this, p.copyOfRange(0, 16))
            RelayProto.CALL_DATA_IN -> listener.onCallData(this, p.copyOfRange(0, 16), p.copyOfRange(16, p.size))
            RelayProto.CALL_GONE -> listener.onCallGone(this, p.copyOfRange(0, 16))
            RelayProto.PONG -> {}
            RelayProto.ERROR -> throw java.io.IOException("relay error: " + String(p, 1, p.size - 1, StandardCharsets.UTF_8))
        }
    }

    private fun send(type: Int, payload: ByteArray) {
        val o = out ?: throw java.io.IOException("not connected")
        synchronized(o) {
            o.writeByte(type)
            o.writeInt(payload.size)
            o.write(payload)
            o.flush()
        }
    }

    fun subscribe(mb: Mailbox) = send(RelayProto.SUB, mb.id + mb.token)

    /** Posts a packet; the relay answers with [Listener.onPosted] for the returned request ID. */
    fun post(mb: Mailbox, packet: ByteArray): Int {
        val req = reqIds.incrementAndGet()
        val head = ByteArray(4).also { Bytes.putU32(it, 0, req.toLong()) }
        send(RelayProto.POST, head + mb.id + mb.token + packet)
        return req
    }

    fun done(mb: Mailbox, itemId: Long) =
        send(RelayProto.DONE, mb.id + mb.token + ByteArray(8).also { Bytes.putU64(it, 0, itemId) })

    fun callJoin(callId: ByteArray) = send(RelayProto.CALL_JOIN, callId)
    fun callData(callId: ByteArray, data: ByteArray) = send(RelayProto.CALL_DATA, callId + data)
    fun callLeave(callId: ByteArray) = send(RelayProto.CALL_LEAVE, callId)
    fun ping() = send(RelayProto.PING, ByteArray(0))

    override fun close() {
        closing = true
        connected = false
        try { socket?.close() } catch (_: Exception) {}
    }

    companion object {
        /** The relay pings are answered; a silent connection is dropped after this long. */
        const val READ_TIMEOUT_MS = 90_000
    }
}

/**
 * Packets exported as a file, for any other carrier (design §9.4): a magic line, then records of
 * [mailbox 16][length u32][packet].
 */
object PacketFile {
    private val MAGIC = "PNPCPKT1".toByteArray()

    fun write(file: File, items: List<Pair<ByteArray, ByteArray>>) {
        DataOutputStream(BufferedOutputStream(file.outputStream())).use { o ->
            o.write(MAGIC)
            for ((mb, p) in items) {
                require(mb.size == 16)
                o.write(mb)
                o.writeInt(p.size)
                o.write(p)
            }
        }
    }

    fun read(input: java.io.InputStream): List<Pair<ByteArray, ByteArray>> {
        val i = DataInputStream(BufferedInputStream(input))
        val magic = ByteArray(8)
        i.readFully(magic)
        require(magic.contentEquals(MAGIC)) { "not a PNPC packet file" }
        val out = ArrayList<Pair<ByteArray, ByteArray>>()
        while (true) {
            val mb = ByteArray(16)
            val n = i.read(mb)
            if (n <= 0) break
            if (n < 16) i.readFully(mb, n, 16 - n)
            val len = i.readInt()
            require(len in 1..PacketClass.BULK.wireLen) { "bad packet length" }
            val p = ByteArray(len)
            i.readFully(p)
            out += mb to p
        }
        return out
    }
}
