package pnpc.app.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.ParcelFileDescriptor
import pnpc.core.Link
import pnpc.core.PairingFailed
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Messages over USB bulk transfers (design §6). Each transfer carries one frame,
 * [length u16][flags u8][data], at most 16 KB, and never a multiple of 512 bytes long, so the
 * other side's read ends exactly at the frame's end without relying on zero-length packets.
 */
abstract class FramedLink : Link {
    private val messages = LinkedBlockingQueue<Any>()
    @Volatile protected var closed = false

    /** Writes one whole transfer. */
    protected abstract fun writeTransfer(b: ByteArray, len: Int)

    /** Reads one whole transfer into [buf]; returns its length, or -1 when the link is gone. */
    protected abstract fun readTransfer(buf: ByteArray): Int

    protected fun startReader() {
        Thread({
            val buf = ByteArray(TRANSFER)
            var msg = java.io.ByteArrayOutputStream()
            try {
                while (!closed) {
                    val n = readTransfer(buf)
                    if (n < 0) throw IOException("the cable was disconnected")
                    if (n < 3) continue
                    val len = ((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff)
                    if (3 + len > n) throw IOException("broken frame from the other phone")
                    msg.write(buf, 3, len)
                    if (buf[2].toInt() and 1 == 1) {
                        messages.put(msg.toByteArray())
                        msg = java.io.ByteArrayOutputStream()
                    }
                }
            } catch (e: Exception) {
                if (!closed) messages.put(e)
            }
        }, "usb-read").apply { isDaemon = true; start() }
    }

    @Synchronized
    override fun send(message: ByteArray) {
        if (closed) throw IOException("link closed")
        val frame = ByteArray(TRANSFER)
        var at = 0
        do {
            val n = minOf(DATA, message.size - at)
            frame[0] = (n ushr 8).toByte()
            frame[1] = n.toByte()
            frame[2] = if (at + n == message.size) 1 else 0
            System.arraycopy(message, at, frame, 3, n)
            var total = 3 + n
            if (total % 512 == 0) frame[total++] = 0
            writeTransfer(frame, total)
            at += n
        } while (at < message.size)
    }

    override fun receive(timeoutMs: Long): ByteArray {
        val m = messages.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw PairingFailed("The other phone stopped answering.")
        if (m is Exception) throw PairingFailed(m.message ?: "the cable link failed")
        return m as ByteArray
    }

    companion object {
        const val TRANSFER = 16384
        const val DATA = 16000
    }
}

/** This phone is USB host: it talks to the other phone through bulk endpoints. */
class HostLink(private val conn: UsbDeviceConnection, private val iface: UsbInterface, private val inEp: UsbEndpoint, private val outEp: UsbEndpoint) : FramedLink() {
    init {
        startReader()
    }

    override fun writeTransfer(b: ByteArray, len: Int) {
        val n = conn.bulkTransfer(outEp, b, len, 15_000)
        if (n != len) throw IOException("USB write failed")
    }

    override fun readTransfer(buf: ByteArray): Int = conn.bulkTransfer(inEp, buf, buf.size, 0)

    override fun close() {
        closed = true
        runCatching { conn.releaseInterface(iface) }
        runCatching { conn.close() }
    }
}

/** This phone is the USB accessory: Android hands over a file descriptor for the link. */
class AccessoryLink(private val pfd: ParcelFileDescriptor) : FramedLink() {
    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)

    init {
        startReader()
    }

    override fun writeTransfer(b: ByteArray, len: Int) {
        output.write(b, 0, len)
    }

    override fun readTransfer(buf: ByteArray): Int = input.read(buf)

    override fun close() {
        closed = true
        runCatching { pfd.close() }
    }
}

/** Android Open Accessory: the host phone switches the other phone into accessory mode. */
object Aoa {
    const val MANUFACTURER = "PNPC"
    const val MODEL = "PNPC Pairing"
    private const val GOOGLE = 0x18D1

    fun isAccessory(d: UsbDevice): Boolean = d.vendorId == GOOGLE && d.productId in 0x2D00..0x2D05

    /** Asks the device to restart as a PNPC accessory. Returns false if it doesn't speak AOA. */
    fun switchToAccessory(conn: UsbDeviceConnection): Boolean {
        val v = ByteArray(2)
        val r = conn.controlTransfer(UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR, 51, 0, 0, v, 2, 2000)
        if (r != 2 || (v[0].toInt() or (v[1].toInt() shl 8)) < 1) return false
        val strings = listOf(MANUFACTURER, MODEL, "PNPC pad transfer", "1", "https://github.com/oskarkraak/post-np-channel", "1")
        for ((i, s) in strings.withIndex()) {
            val b = (s + "\u0000").toByteArray()
            if (conn.controlTransfer(UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR, 52, 0, i, b, b.size, 2000) < 0) return false
        }
        return conn.controlTransfer(UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR, 53, 0, 0, null, 0, 2000) >= 0
    }

    /** Opens the bulk endpoints of a device already in accessory mode. */
    fun open(conn: UsbDeviceConnection, d: UsbDevice): HostLink {
        val iface = d.getInterface(0)
        check(conn.claimInterface(iface, true)) { "could not claim the USB interface" }
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val e = iface.getEndpoint(i)
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
        }
        return HostLink(conn, iface, inEp ?: error("no bulk IN endpoint"), outEp ?: error("no bulk OUT endpoint"))
    }
}
