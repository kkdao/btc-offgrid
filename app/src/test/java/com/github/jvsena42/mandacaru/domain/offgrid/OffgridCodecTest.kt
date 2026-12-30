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
    fun `a status ask and its answer go and come back whole`() {
        val ask = OffgridCodec.decode(OffgridCodec.encode(OffgridMessage.StatusAsk(attempt = 513)))
        val status = OffgridCodec.decode(OffgridCodec.encode(OffgridMessage.Status(attempt = 513, network = OffgridNetwork.SIGNET.code)))

        assertEquals(513, (ask as OffgridMessage.StatusAsk).attempt)
        assertEquals(513, (status as OffgridMessage.Status).attempt)
        assertEquals(OffgridNetwork.SIGNET.code, status.network)
    }

    @Test
    fun `a status ask or answer of the wrong size or naming a transaction is dropped`() {
        val ask = OffgridCodec.encode(OffgridMessage.StatusAsk(1))
        val status = OffgridCodec.encode(OffgridMessage.Status(1, 1))
        val askWithSession = ask.copyOf().also { it[4] = 1 }

        org.junit.Assert.assertNull(OffgridCodec.decode(ask + 0))
        org.junit.Assert.assertNull(OffgridCodec.decode(status + 0))
        org.junit.Assert.assertNull(OffgridCodec.decode(status.copyOf(status.size - 1)))
        org.junit.Assert.assertNull(OffgridCodec.decode(askWithSession))
    }

    @Test
    fun `fee rates go and come back whole`() {
        val sent = OffgridMessage.FeeRates(
            attempt = 513,
            network = OffgridNetwork.SIGNET.code,
            fastTenths = 25,
            halfHourTenths = 9,
            hourTenths = 3,
            minimumTenths = 1,
            ageSeconds = 1799,
        )

        val back = OffgridCodec.decode(OffgridCodec.encode(sent)) as OffgridMessage.FeeRates

        assertEquals(513, back.attempt)
        assertEquals(OffgridNetwork.SIGNET.code, back.network)
        assertEquals(listOf(25, 9, 3, 1), listOf(back.fastTenths, back.halfHourTenths, back.hourTenths, back.minimumTenths))
        assertEquals(1799, back.ageSeconds)
    }

    @Test
    fun `fee rates are a new type 6 of version 2, so builds that know only types 1 to 5 drop them`() {
        val bytes = OffgridCodec.encode(OffgridMessage.FeeRates(1, 2, 100_000, 9, 3, 1, 0))

        // beta.1 (v0.1.0-beta.1) and beta.2 (2de40b7) decode types 1 to 5 only and give null
        // for any other type of version 2.
        assertEquals(0x26, bytes[0].toInt() and 0xFF)
        assertEquals(26, bytes.size)
    }

    @Test
    fun `fee rates of the wrong size, naming a transaction, or out of range are dropped`() {
        val good = OffgridCodec.encode(OffgridMessage.FeeRates(1, 2, 25, 9, 3, 1, 0))
        val withSession = good.copyOf().also { it[4] = 1 }
        val zeroRate = good.copyOf().also { for (i in 8..11) it[i] = 0 }
        val hugeRate = good.copyOf().also { it[8] = 0x7F }

        assertNull(OffgridCodec.decode(good + 0))
        assertNull(OffgridCodec.decode(good.copyOf(good.size - 1)))
        assertNull(OffgridCodec.decode(withSession))
        assertNull(OffgridCodec.decode(zeroRate))
        assertNull(OffgridCodec.decode(hugeRate))
    }

    @Test
    fun `encoding refuses fee rates that could not be decoded again`() {
        assertThrows(IllegalArgumentException::class.java) {
            OffgridCodec.encode(OffgridMessage.FeeRates(1, 2, 100_001, 9, 3, 1, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            OffgridCodec.encode(OffgridMessage.FeeRates(1, 2, 25, 9, 3, 0, 0))
        }
    }

    @Test
    fun `existing messages are byte for byte what beta 2 sends`() {
        @OptIn(ExperimentalStdlibApi::class)
        fun hex(message: OffgridMessage) = OffgridCodec.encode(message).toHexString()

        assertEquals("24000000000201", hex(OffgridMessage.StatusAsk(513)))
        assertEquals("2500000000020102", hex(OffgridMessage.Status(513, 2)))
        assertEquals("231a2b3c4d020102", hex(OffgridMessage.Ask(sessionId, 513, 2)))
    }

    @Test
    fun `a transaction part is laid out as version and type, session id, attempt, index, count, network, data`() {
        val bytes = OffgridCodec.encode(
            OffgridMessage.TxPart(
                sessionId,
                index = 2,
                count = 5,
                data = byteArrayOf(9, 8, 7),
                attempt = 0xBEEF,
                network = OffgridNetwork.SIGNET.code,
            ),
        )

        assertArrayEquals(byteArrayOf(0x21, 0x1A, 0x2B, 0x3C, 0x4D, 0xBE.toByte(), 0xEF.toByte(), 2, 5, 2, 9, 8, 7), bytes)
    }

    @Test
    fun `a transaction part survives a round trip`() {
        val data = ByteArray(223) { it.toByte() }

        val decoded = OffgridCodec.decode(
            OffgridCodec.encode(
                OffgridMessage.TxPart(sessionId, index = 31, count = 32, data = data, attempt = 0xFFFF, network = 0xFF),
            ),
        ) as OffgridMessage.TxPart

        assertEquals(sessionId, decoded.sessionId)
        assertEquals(0xFFFF, decoded.attempt)
        assertEquals(31, decoded.index)
        assertEquals(32, decoded.count)
        assertEquals(0xFF, decoded.network)
        assertArrayEquals(data, decoded.data)
    }

    @Test
    fun `a sent result carries the txid`() {
        val txid = ByteArray(32) { (it + 1).toByte() }

        val bytes = OffgridCodec.encode(OffgridMessage.Sent(sessionId, txid, attempt = 7))
        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Sent

        assertEquals(40, bytes.size)
        assertEquals(0x22, bytes[0].toInt())
        assertEquals(0, bytes[7].toInt())
        assertEquals(sessionId, decoded.sessionId)
        assertEquals(7, decoded.attempt)
        assertArrayEquals(txid, decoded.txid)
    }

    @Test
    fun `a failed result carries the error and its text`() {
        val decoded = OffgridCodec.decode(
            OffgridCodec.encode(
                OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, "min relay fee not met", attempt = 300),
            ),
        ) as OffgridMessage.Failed

        assertEquals(sessionId, decoded.sessionId)
        assertEquals(300, decoded.attempt)
        assertEquals(RelayError.REJECTED_BY_NODE, decoded.error)
        assertEquals("min relay fee not met", decoded.detail)
    }

    @Test
    fun `a long error text is cut on a character boundary`() {
        val bytes = OffgridCodec.encode(
            OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, "é".repeat(100)),
        )
        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Failed

        assertEquals(8 + 120, bytes.size)
        assertEquals("é".repeat(60), decoded.detail)
    }

    @Test
    fun `control characters are removed from a received error text`() {
        val bytes = byteArrayOf(0x22, 0, 0, 0, 1, 0, 0, 3) + "a\nb\u0007c\u001B[31m".toByteArray()

        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Failed

        assertEquals("abc[31m", decoded.detail)
    }

    @Test
    fun `an error code this version does not know decodes as unknown`() {
        val decoded = OffgridCodec.decode(byteArrayOf(0x22, 0, 0, 0, 1, 0, 0, 77)) as OffgridMessage.Failed

        assertEquals(RelayError.UNKNOWN, decoded.error)
    }

    @Test
    fun `an ask is version and type, session id, attempt and network, nothing more`() {
        val bytes = OffgridCodec.encode(OffgridMessage.Ask(sessionId, attempt = 0x0102, network = OffgridNetwork.SIGNET.code))

        assertArrayEquals(byteArrayOf(0x23, 0x1A, 0x2B, 0x3C, 0x4D, 1, 2, 2), bytes)
        val decoded = OffgridCodec.decode(bytes) as OffgridMessage.Ask
        assertEquals(sessionId, decoded.sessionId)
        assertEquals(0x0102, decoded.attempt)
        assertEquals(OffgridNetwork.SIGNET.code, decoded.network)
        assertNull(OffgridCodec.decode(bytes + 0))
        assertNull(OffgridCodec.decode(bytes.copyOf(7)))
    }

    @Test
    fun `messages that are too short or too long are dropped`() {
        assertNull(OffgridCodec.decode(ByteArray(0)))
        assertNull(OffgridCodec.decode(byteArrayOf(0x21, 0, 0, 0, 1, 0)))
        assertNull(OffgridCodec.decode(byteArrayOf(0x21, 0, 0, 0, 1, 0, 0)))
        // A result with no status byte.
        assertNull(OffgridCodec.decode(byteArrayOf(0x22, 0, 0, 0, 1, 0, 0)))
        // A transaction part with its whole ten byte header and no data.
        val partHeader = byteArrayOf(0x21, 0, 0, 0, 1, 0, 0, 0, 1, 1)
        assertNull(OffgridCodec.decode(partHeader))
        assertTrue(OffgridCodec.decode(partHeader + ByteArray(1)) is OffgridMessage.TxPart)
        assertNull(OffgridCodec.decode(partHeader + ByteArray(224)))
        assertTrue(OffgridCodec.decode(partHeader + ByteArray(223)) is OffgridMessage.TxPart)
    }

    @Test
    fun `an unknown version or type is dropped`() {
        val tail = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 1, 42)

        // Version 1, before the attempt, is dropped too.
        assertNull(OffgridCodec.decode(byteArrayOf(0x11) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x31) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x01) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x24) + tail))
        assertNull(OffgridCodec.decode(byteArrayOf(0x20) + tail))
        assertTrue(OffgridCodec.decode(byteArrayOf(0x21) + tail) is OffgridMessage.TxPart)
    }

    @Test
    fun `a part with an impossible index or count is dropped`() {
        fun part(index: Int, count: Int) =
            OffgridCodec.decode(byteArrayOf(0x21, 0, 0, 0, 1, 0, 0, index.toByte(), count.toByte(), 1, 42))

        assertNull(part(index = 0, count = 0))
        assertNull(part(index = 1, count = 1))
        assertNull(part(index = 5, count = 3))
        assertNull(part(index = 0, count = 33))
        assertNull(part(index = 0, count = 255))
        assertTrue(part(index = 31, count = 32) is OffgridMessage.TxPart)
    }

    @Test
    fun `a sent result whose txid is not 32 bytes is dropped`() {
        val head = byteArrayOf(0x22, 0, 0, 0, 1, 0, 0, 0)

        assertNull(OffgridCodec.decode(head))
        assertNull(OffgridCodec.decode(head + ByteArray(31)))
        assertNull(OffgridCodec.decode(head + ByteArray(33)))
        assertTrue(OffgridCodec.decode(head + ByteArray(32)) is OffgridMessage.Sent)
    }

    @Test
    fun `a failed result with an oversize text is dropped`() {
        val head = byteArrayOf(0x22, 0, 0, 0, 1, 0, 0, 3)

        assertNull(OffgridCodec.decode(head + ByteArray(121) { 'a'.code.toByte() }))
        assertTrue(OffgridCodec.decode(head + ByteArray(120) { 'a'.code.toByte() }) is OffgridMessage.Failed)
    }

    @Test
    fun `a server test note round trips, and an unknown note or size is dropped`() {
        for (note in CheckNote.entries) {
            val back = OffgridCodec.decode(OffgridCodec.encode(OffgridMessage.Checked(77, note, 5))) as OffgridMessage.Checked
            assertEquals(note, back.note)
            assertEquals(77, back.sessionId)
            assertEquals(5, back.attempt)
        }
        val bytes = OffgridCodec.encode(OffgridMessage.Checked(77, CheckNote.CHECKED, 5))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[7] = 99 }))
        assertEquals(null, OffgridCodec.decode(bytes + 0))
    }

    @Test
    fun `a confirm ask and its answer round trip, and damaged ones are dropped`() {
        val txid = ByteArray(32) { it.toByte() }
        val ask = OffgridCodec.decode(OffgridCodec.encode(OffgridMessage.ConfirmAsk(9, 3, txid))) as OffgridMessage.ConfirmAsk
        assertEquals(9, ask.attempt)
        assertEquals(3, ask.network)
        assertArrayEquals(txid, ask.txid)
        val bytes = OffgridCodec.encode(OffgridMessage.Confirmation(9, txid, TxState.CONFIRMED, 840_000))
        val back = OffgridCodec.decode(bytes) as OffgridMessage.Confirmation
        assertEquals(TxState.CONFIRMED, back.state)
        assertEquals(840_000, back.height)
        assertArrayEquals(txid, back.txid)
        // An unknown state, a height beside a waiting state, a cut message: all dropped.
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[7] = 9 }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[7] = TxState.WAITING.code.toByte() }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf(bytes.size - 1)))
    }

    @Test
    fun `a watch ask is read only inside a stamp, and damaged ones are dropped`() {
        val ask = OffgridMessage.WatchAsk(9, 2, ByteArray(32) { it.toByte() }, known = listOf(-1L, 7L), waiting = listOf(3))
        val stamped = OffgridCodec.encode(OffgridMessage.Stamped(ask, OffgridMessage.Stamp(time = 1_798_000_000, nonce = 5)))
        val back = (OffgridCodec.decode(stamped) as OffgridMessage.Stamped).ask as OffgridMessage.WatchAsk
        assertEquals(listOf<Any>(9, 2, listOf(-1L, 7L), listOf(3)), listOf(back.attempt, back.network, back.known, back.waiting))
        assertArrayEquals(ask.scriptHash, back.scriptHash)
        assertThrows(IllegalArgumentException::class.java) { OffgridCodec.encode(ask) }
        val (known, waiting) = List(OffgridMessage.WatchAsk.MAX_KNOWN) { it.toLong() } to List(OffgridMessage.WatchAsk.MAX_WAITING) { -it }
        val largest = OffgridMessage.WatchAsk(9, 2, ByteArray(32), known, waiting)
        val bytes = OffgridCodec.encode(OffgridMessage.Stamped(largest, OffgridMessage.Stamp(1_798_000_000, 5)))
        assertTrue("${bytes.size}", bytes.size <= TxChunker.MESH_MESSAGE_BYTES)
        val whole = (OffgridCodec.decode(bytes) as OffgridMessage.Stamped).ask as OffgridMessage.WatchAsk
        assertEquals(known to waiting, whole.known to whole.waiting)
        // More than there may be of each, and a count that is not there.
        assertThrows(IllegalArgumentException::class.java) {
            OffgridCodec.encode(OffgridMessage.Stamped(OffgridMessage.WatchAsk(9, 2, ByteArray(32), known + 1), OffgridMessage.Stamp(1_798_000_000, 5)))
        }
        for (count in 0..255) {
            val read = OffgridCodec.decode(bytes.copyOf().also { it[40] = count.toByte() }) as? OffgridMessage.Stamped
            assertEquals("$count", count == known.size, read?.ask is OffgridMessage.WatchAsk)
        }
        for (cut in 1 until stamped.size) OffgridCodec.decode(stamped.copyOf(cut))?.let { short ->
            // Four bytes less is an ask that names one payment less, whole in itself but for its stamp.
            assertTrue("$cut", (stamped.size - cut) % 4 == 0 && (short as OffgridMessage.Stamped).ask is OffgridMessage.WatchAsk)
        }
    }

    @Test
    fun `watch news round trips, and one of the wrong shape is dropped`() {
        val txid = ByteArray(32) { 5 }
        val bytes = OffgridCodec.encode(OffgridMessage.WatchNews(-3, WatchNote.SEEN, txid, 10_000, 4, network = 3))
        val back = OffgridCodec.decode(bytes) as OffgridMessage.WatchNews
        assertEquals(listOf<Any>(-3, WatchNote.SEEN, 10_000L, 4, 3), listOf(back.sessionId, back.note, back.sats, back.attempt, back.network))
        assertArrayEquals(txid, back.txid)
        val gone = OffgridCodec.encode(OffgridMessage.WatchNews(-3, WatchNote.GONE, txid))
        assertEquals(WatchNote.GONE, (OffgridCodec.decode(gone) as OffgridMessage.WatchNews).note)
        assertEquals("gone has no amount", null, OffgridCodec.decode(gone.copyOf().also { it[48] = 1 }))
        // An unknown note, an amount beside a note about no payment, a negative or impossible amount, a cut one.
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[7] = 9 }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[7] = WatchNote.WATCHING.code.toByte() }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[41] = -1 }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf().also { it[41] = 1 }))
        assertEquals(null, OffgridCodec.decode(bytes.copyOf(bytes.size - 1)))
    }

    @Test
    fun `encoding refuses a part that could not be decoded again`() {
        fun encode(index: Int, count: Int, size: Int) =
            OffgridCodec.encode(OffgridMessage.TxPart(sessionId, index, count, ByteArray(size)))

        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 0, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 2, count = 2, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 33, size = 1) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 1, size = 0) }
        assertThrows(IllegalArgumentException::class.java) { encode(index = 0, count = 1, size = 224) }
        assertThrows(IllegalArgumentException::class.java) {
            OffgridCodec.encode(OffgridMessage.Sent(sessionId, ByteArray(31)))
        }
    }
}
