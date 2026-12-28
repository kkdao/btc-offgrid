package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OffgridCodecStampTest {

    private val stamp = OffgridMessage.Stamp(time = 0x6B49D200L, nonce = 0x01020304)
    private val txid = ByteArray(OffgridCodec.TXID_BYTES) { (it + 1).toByte() }
    private val opening = OffgridMessage.Open(sessionId = 0x1A2B3C4D, count = 2, attempt = 0xBEEF, network = OffgridNetwork.SIGNET.code)
    private val asks = listOf(
        opening,
        OffgridMessage.Ask(0x1A2B3C4D, 0xBEEF, OffgridNetwork.SIGNET.code),
        OffgridMessage.StatusAsk(0xBEEF),
        OffgridMessage.ConfirmAsk(0xBEEF, OffgridNetwork.SIGNET.code, txid),
    )

    private fun stamped(ask: OffgridMessage) = OffgridCodec.encode(OffgridMessage.Stamped(ask, stamp))

    @Test
    fun `a stamped opening is version 3 and type 10, session id, attempt, count, network, time, number`() {
        val expected = byteArrayOf(
            0x3A, 0x1A, 0x2B, 0x3C, 0x4D, 0xBE.toByte(), 0xEF.toByte(), 2, 2,
            0x6B, 0x49, 0xD2.toByte(), 0x00, 1, 2, 3, 4,
        )

        assertArrayEquals(expected, stamped(opening))
    }

    @Test
    fun `a stamped ask is the plain ask with version 3 and eight more bytes`() {
        for (ask in asks.drop(1)) {
            val plain = OffgridCodec.encode(ask)
            val bytes = stamped(ask)

            assertEquals(plain.size + OffgridCodec.STAMP_BYTES, bytes.size)
            assertEquals("version 3", 3, (bytes[0].toInt() and 0xFF) ushr 4)
            assertEquals("the same type", plain[0].toInt() and 0x0F, bytes[0].toInt() and 0x0F)
            assertArrayEquals(plain.copyOfRange(1, plain.size), bytes.copyOfRange(1, plain.size))
            assertArrayEquals(byteArrayOf(0x6B, 0x49, 0xD2.toByte(), 0x00, 1, 2, 3, 4), bytes.copyOfRange(plain.size, bytes.size))
        }
    }

    @Test
    fun `the stamped asks are 17, 16, 15 and 48 bytes, far inside one radio message`() {
        assertEquals(listOf(17, 16, 15, 48), asks.map { stamped(it).size })
        assertTrue(asks.all { stamped(it).size <= TxChunker.MESH_MESSAGE_BYTES })
    }

    @Test
    fun `a stamped ask goes and comes back whole`() {
        for (ask in asks) {
            val back = OffgridCodec.decode(stamped(ask)) as OffgridMessage.Stamped

            assertEquals(stamp.time, back.stamp.time)
            assertEquals(stamp.nonce, back.stamp.nonce)
            assertEquals(ask.sessionId, back.sessionId)
            assertEquals(ask.attempt, back.attempt)
            assertEquals(ask::class, back.ask::class)
            // Read and written again it is the same bytes: there is one way to write an ask.
            assertArrayEquals(stamped(ask), OffgridCodec.encode(back))
        }
        val back = (OffgridCodec.decode(stamped(opening)) as OffgridMessage.Stamped).ask as OffgridMessage.Open
        assertEquals(listOf(2, OffgridNetwork.SIGNET.code), listOf(back.count, back.network))
    }

    @Test
    fun `a time in the top half of its four bytes comes back as it went`() {
        val late = OffgridMessage.Stamp(OffgridMessage.Stamp.MAX_TIME, -1)

        val back = OffgridCodec.decode(OffgridCodec.encode(OffgridMessage.Stamped(asks[2], late))) as OffgridMessage.Stamped

        assertEquals(OffgridMessage.Stamp.MAX_TIME, back.stamp.time)
        assertEquals(-1, back.stamp.nonce)
    }

    @Test
    fun `what a stamp is worked out over is the message without its number`() {
        for (ask in asks) {
            val bytes = stamped(ask)

            assertArrayEquals(bytes.copyOf(bytes.size - Int.SIZE_BYTES), OffgridCodec.stampedBody(ask, stamp.time))
        }
    }

    @Test
    fun `only an ask carries a stamp`() {
        val part = OffgridMessage.TxPart(1, 0, 1, byteArrayOf(1))
        val status = OffgridMessage.Status(1, 1)

        assertThrows(IllegalArgumentException::class.java) { OffgridMessage.Stamped(part, stamp) }
        assertThrows(IllegalArgumentException::class.java) { OffgridMessage.Stamped(status, stamp) }
        assertThrows(IllegalArgumentException::class.java) { OffgridCodec.stampedBody(part, stamp.time) }
        // Version 3 of any other type is no message.
        val asPart = OffgridCodec.encode(part).also { it[0] = 0x31 } + ByteArray(OffgridCodec.STAMP_BYTES)
        val asStatus = OffgridCodec.encode(status).also { it[0] = 0x35 } + ByteArray(OffgridCodec.STAMP_BYTES)
        assertNull(OffgridCodec.decode(asPart))
        assertNull(OffgridCodec.decode(asStatus))
    }

    @Test
    fun `an opening with no stamp is no message`() {
        val plain = stamped(opening).copyOf(9).also { it[0] = 0x2A }

        assertNull(OffgridCodec.decode(plain))
        assertThrows(IllegalArgumentException::class.java) { OffgridCodec.encode(opening) }
    }

    @Test
    fun `a stamped ask of the wrong size or with an impossible count is dropped`() {
        for (ask in asks) {
            val bytes = stamped(ask)

            assertNull(OffgridCodec.decode(bytes + 0))
            assertNull(OffgridCodec.decode(bytes.copyOf(bytes.size - 1)))
        }
        assertNull("shorter than a header and a stamp", OffgridCodec.decode(byteArrayOf(0x34) + ByteArray(13)))
        assertNull("no parts", OffgridCodec.decode(stamped(opening).also { it[7] = 0 }))
        assertNull("too many parts", OffgridCodec.decode(stamped(opening).also { it[7] = (OffgridCodec.MAX_PARTS + 1).toByte() }))
        assertNull("a status ask names no transaction", OffgridCodec.decode(stamped(asks[2]).also { it[4] = 1 }))
    }

    @Test
    fun `encoding refuses an opening or a time that could not be decoded again`() {
        val bad = listOf(
            OffgridMessage.Open(1, 0, 1, 1),
            OffgridMessage.Open(1, OffgridCodec.MAX_PARTS + 1, 1, 1),
            OffgridMessage.Open(1, 1, 1, 256),
        )

        bad.forEach { assertThrows(IllegalArgumentException::class.java) { stamped(it) } }
        assertThrows(IllegalArgumentException::class.java) { OffgridCodec.stampedBody(opening, -1) }
        assertThrows(IllegalArgumentException::class.java) { OffgridCodec.stampedBody(opening, OffgridMessage.Stamp.MAX_TIME + 1) }
    }

    @Test
    fun `every stamped ask names format version 3 in its first byte`() {
        // 0.1.2-beta and 0.1.3-beta read version 2 only: their decode returns null at once for
        // any other version in the first byte, so an old exit drops these and an old sender
        // never mistakes one for an answer. That old code is not run here.
        assertTrue(asks.all { (stamped(it)[0].toInt() and 0xFF) ushr 4 == 3 })
    }
}
