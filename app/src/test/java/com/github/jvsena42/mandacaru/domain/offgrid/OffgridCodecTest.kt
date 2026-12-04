package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OffgridCodecTest {

    private val sessionId = 0x1A2B3C4D

    @Test
    fun `a transaction part is laid out as version and type, session id, index, count, data`() {
        val bytes = OffgridCodec.encode(
            OffgridMessage.TxPart(sessionId, index = 2, count = 5, data = byteArrayOf(9, 8, 7)),
        )

        assertArrayEquals(byteArrayOf(0x11, 0x1A, 0x2B, 0x3C, 0x4D, 2, 5, 9, 8, 7), bytes)
    }

    @Test
    fun `a transaction part survives a round trip`() {
        val data = ByteArray(226) { it.toByte() }

        val decoded = OffgridCodec.decode(
            OffgridCodec.encode(OffgridMessage.TxPart(sessionId, index = 31, count = 32, data = data)),
        ) as OffgridMessage.TxPart

        assertEquals(sessionId, decoded.sessionId)
        assertEquals(31, decoded.index)
        assertEquals(32, decoded.count)
        assertArrayEquals(data, decoded.data)
    }

    @Test
    fun `a sent result carries the txid`() {
        val txid = ByteArray(32) { (it + 1).toByte() }

        val bytes = OffgridCodec.encode(OffgridMessage.Sent(sessionId, txid))
        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Sent

        assertEquals(38, bytes.size)
        assertEquals(0x12, bytes[0].toInt())
        assertEquals(0, bytes[5].toInt())
        assertEquals(sessionId, decoded.sessionId)
        assertArrayEquals(txid, decoded.txid)
    }

    @Test
    fun `a failed result carries the error and its text`() {
        val decoded = OffgridCodec.decode(
            OffgridCodec.encode(
                OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, "min relay fee not met"),
            ),
        ) as OffgridMessage.Failed

        assertEquals(sessionId, decoded.sessionId)
        assertEquals(RelayError.REJECTED_BY_NODE, decoded.error)
        assertEquals("min relay fee not met", decoded.detail)
    }

    @Test
    fun `a long error text is cut on a character boundary`() {
        val bytes = OffgridCodec.encode(
            OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, "é".repeat(100)),
        )
        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Failed

        assertEquals(6 + 120, bytes.size)
        assertEquals("é".repeat(60), decoded.detail)
    }

    @Test
    fun `control characters are removed from a received error text`() {
        val bytes = byteArrayOf(0x12, 0, 0, 0, 1, 3) + "a\nb\u0007c\u001B[31m".toByteArray()

        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Failed

        assertEquals("abc[31m", decoded.detail)
    }

    @Test
    fun `an error code this version does not know decodes as unknown`() {
        val decoded = OffgridCodec.decode(byteArrayOf(0x12, 0, 0, 0, 1, 77)) as OffgridMessage.Failed

        assertEquals(RelayError.UNKNOWN, decoded.error)
    }

    @Test
    fun `an ask is version and type then the session id, nothing more`() {
        val bytes = OffgridCodec.encode(OffgridMessage.Ask(sessionId))

        assertArrayEquals(byteArrayOf(0x13, 0x1A, 0x2B, 0x3C, 0x4D), bytes)
        val decoded = OffgridCodec.decode(bytes)
        assertTrue("got $decoded", decoded is OffgridMessage.Ask && decoded.sessionId == sessionId)
        assertNull(OffgridCodec.decode(bytes + 0))
    }

    @Test
    fun `messages that are too short or too long are dropped`() {
        assertNull(OffgridCodec.decode(ByteArray(0)))
        assertNull(OffgridCodec.decode(byteArrayOf(0x11, 0, 0, 0, 1)))
        // A result with no status byte.
        assertNull(OffgridCodec.decode(byteArrayOf(0x12, 0, 0, 0, 1)))
        // A transaction part with a header and no data.
        assertNull(OffgridCodec.decode(byteArrayOf(0x11, 0, 0, 0, 1, 0, 1)))
        assertNull(OffgridCodec.decode(byteArrayOf(0x11, 0, 0, 0, 1, 0, 1) + ByteArray(227)))
        assertTrue(
            OffgridCodec.decode(byteArrayOf(0x11, 0, 0, 0, 1, 0, 1) + ByteArray(226)) is OffgridMessage.TxPart,
        )
    }

    @Test
    fun `an unknown version or type is dropped`() {
        val tail = byteArrayOf(0, 0, 0, 1, 0, 1, 42)

        assertNull(OffgridCodec.decode(byteArrayOf(0x21) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x01) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x14) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x10) + tail))
        assertTrue(OffgridCodec.decode(byteArrayOf(0x11) + tail) is OffgridMessage.TxPart)
    }

    @Test
    fun `a part with an impossible index or count is dropped`() {
        fun part(index: Int, count: Int) =
            OffgridCodec.decode(byteArrayOf(0x11, 0, 0, 0, 1, index.toByte(), count.toByte(), 42))

        assertNull(part(index = 0, count = 0))
        assertNull(part(index = 1, count = 1))
        assertNull(part(index = 5, count = 3))
        assertNull(part(index = 0, count = 33))
        assertNull(part(index = 0, count = 255))
        assertTrue(part(index = 31, count = 32) is OffgridMessage.TxPart)
    }

    @Test
    fun `a sent result whose txid is not 32 bytes is dropped`() {
        val head = byteArrayOf(0x12, 0, 0, 0, 1, 0)

        assertNull(OffgridCodec.decode(head))
        assertNull(OffgridCodec.decode(head + ByteArray(31)))
        assertNull(OffgridCodec.decode(head + ByteArray(33)))
        assertTrue(OffgridCodec.decode(head + ByteArray(32)) is OffgridMessage.Sent)
    }

    @Test
    fun `a failed result with an oversize text is dropped`() {
        val head = byteArrayOf(0x12, 0, 0, 0, 1, 3)

        assertNull(OffgridCodec.decode(head + ByteArray(121) { 'a'.code.toByte() }))
        assertTrue(OffgridCodec.decode(head + ByteArray(120) { 'a'.code.toByte() }) is OffgridMessage.Failed)
    }

    @Test
    fun `encoding refuses a part that could not be decoded again`() {
        fun encode(index: Int, count: Int, size: Int) =
            OffgridCodec.encode(OffgridMessage.TxPart(sessionId, index, count, ByteArray(size)))

        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 0, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 2, count = 2, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 33, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 1, size = 0) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 1, size = 227) }
        assertThrows(IllegalArgumentException::class.java) {
            OffgridCodec.encode(OffgridMessage.Sent(sessionId, ByteArray(31)))
        }
    }
}
