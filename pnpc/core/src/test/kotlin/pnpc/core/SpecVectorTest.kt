package pnpc.core

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * The test vectors in docs/core-spec.md §9. The expected values were computed independently
 * (a short Python program with its own Poly1305), so this checks the Kotlin code against the spec.
 * The pad is a fixed pattern, pad[i] = (167·i + 13) mod 256: never use such a pad for real.
 */
class SpecVectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private val length = 4L shl 20
    private val pad = ByteArray(length.toInt()) { i -> ((i * 167 + 13) and 0xff).toByte() }

    private fun hex(b: ByteArray) = Hex.encode(b)

    @Test fun firstTextPacket() {
        val dir = tmp.newFolder("c")
        Contact.segDir(dir, 0).mkdirs()
        File(Contact.segDir(dir, 0), PadFile.chunkName(0)).writeBytes(pad)
        val c = Contact.create(dir, Dir.A, length, length, 128L * 1024) { 0L }

        assertEquals("0db45b02a950f79e45ec933ae1882fd6", c.outgoingMailbox().hex)
        assertEquals("ed943be28930d77e25cc731ac1680fb6", c.incomingMailboxes().single().hex)

        c.sendText(1L, "hi")
        val packet = c.outbox().single().file.readBytes()
        assertEquals(294, packet.size)
        assertEquals("01000000000000000000000001000000000000000000", hex(packet.copyOfRange(0, 22)))
        assertEquals("b4c5e4c7be3169442f363d8167fdad91", hex(packet.copyOfRange(278, 294)))
        assertEquals(
            "43c53cfa317307cecaf292047194dc30ecd6153d5a9fa3a121001b341d3270d9",
            hex(MessageDigest.getInstance("SHA-256").digest(packet)),
        )
    }

    @Test fun copyCheckCode() {
        val check = CopyCheck(ByteArray(32) { it.toByte() })
        check.update(pad)
        assertEquals("7718 0174", check.code())
    }
}
