package pnpc.app

import pnpc.core.Link
import pnpc.core.PairingFailed
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Debug builds only: pairing over a TCP socket, so two emulators without USB can pair for testing.
 * Release builds have no such code (src/release has a stub). Never use this with real pads: the
 * pad would travel over a network.
 */
object DebugHooks {
    const val ENABLED = true
    const val PORT = 47123

    /**
     * Fills the prepared pad with SecureRandom output, for emulators, which have no raw camera.
     * Such pad is only as strong as the phone's own generator: for testing only.
     */
    fun fillTestPad(c: pnpc.core.Contribution, bytes: Long) {
        val rnd = java.security.SecureRandom()
        val buf = ByteArray(1 shl 20)
        c.Writer().use { w ->
            var left = bytes
            while (left > 0) {
                val n = minOf(left, buf.size.toLong()).toInt()
                rnd.nextBytes(buf)
                w.write(buf, 0, n)
                left -= n
            }
        }
    }

    /** Listens when [host] is null, otherwise connects. */
    fun tcpLink(host: String?): Link {
        val s = if (host == null) {
            ServerSocket().use { server ->
                server.reuseAddress = true
                server.bind(InetSocketAddress(PORT))
                server.soTimeout = 120_000
                server.accept()
            }
        } else {
            Socket().apply { connect(InetSocketAddress(host, PORT), 15_000) }
        }
        return TcpLink(s)
    }

    private class TcpLink(private val s: Socket) : Link {
        private val out = DataOutputStream(s.getOutputStream().buffered(1 shl 16))
        private val queue = LinkedBlockingQueue<Any>()

        init {
            Thread({
                try {
                    val i = DataInputStream(s.getInputStream().buffered(1 shl 16))
                    while (true) {
                        val n = i.readInt()
                        val b = ByteArray(n)
                        i.readFully(b)
                        queue.put(b)
                    }
                } catch (e: Exception) {
                    queue.put(e)
                }
            }, "debug-link").apply { isDaemon = true; start() }
        }

        @Synchronized
        override fun send(message: ByteArray) {
            out.writeInt(message.size)
            out.write(message)
            out.flush()
        }

        override fun receive(timeoutMs: Long): ByteArray {
            val m = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw PairingFailed("timeout")
            if (m is Exception) throw PairingFailed(m.message ?: "link closed")
            return m as ByteArray
        }

        override fun close() {
            runCatching { s.close() }
        }
    }
}
