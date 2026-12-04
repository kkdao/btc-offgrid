package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TxChunkerTest {

    private fun tx(size: Int) = ByteArray(size) { (it * 31 + size).toByte() }

    private fun rebuild(rawTx: ByteArray, maxMessageBytes: Int): ByteArray {
        val reassembler = TxReassembler { 0L }
        val outcomes = TxChunker.split(rawTx, maxMessageBytes).map { part ->
            // Through the bytes that go on the air, not only the objects.
            val decoded = OffgridCodec.decode(OffgridCodec.encode(part)) as OffgridMessage.TxPart
            reassembler.accept(sender = 1L, part = decoded)
        }
        return (outcomes.last() as TxReassembler.Outcome.Complete).rawTx
    }

    @Test
    fun `the session id is the first four bytes of the SHA-256`() {
        // SHA-256("abc") = ba7816bf 8f01cfea ...
        assertEquals(0xBA7816BF.toInt(), TxChunker.sessionIdOf("abc".toByteArray()))
    }

    @Test
    fun `transactions of every size split and rebuild over the mesh message size`() {
        for (size in listOf(1, 211, 212, 213, 424, 425, 1000, 4096)) {
            val rawTx = tx(size)

            assertArrayEquals("size $size", rawTx, rebuild(rawTx, TxChunker.MESH_MESSAGE_BYTES))
        }
    }

    @Test
    fun `part counts follow 210 bytes per mesh message`() {
        fun count(size: Int) = TxChunker.split(tx(size), TxChunker.MESH_MESSAGE_BYTES).size

        assertEquals(1, count(1))
        assertEquals(1, count(210))
        assertEquals(2, count(211))
        assertEquals(5, count(1000))
        assertEquals(20, count(4096))
    }

    @Test
    fun `a simple payment fits one message on a private channel`() {
        // One input and two outputs, all native segwit, is 222 bytes.
        val parts = TxChunker.split(tx(222), TxChunker.DIRECT_MESSAGE_BYTES)

        assertEquals(1, parts.size)
        assertEquals(231, OffgridCodec.encode(parts.single()).size)
        assertEquals(2, TxChunker.split(tx(223), TxChunker.DIRECT_MESSAGE_BYTES).size)
    }

    @Test
    fun `no encoded part is larger than the message size`() {
        val parts = TxChunker.split(tx(1000), TxChunker.MESH_MESSAGE_BYTES)

        assertTrue(parts.all { OffgridCodec.encode(it).size <= TxChunker.MESH_MESSAGE_BYTES })
        assertEquals(List(5) { it }, parts.map { it.index })
        assertTrue(parts.all { it.count == 5 && it.sessionId == TxChunker.sessionIdOf(tx(1000)) })
    }

    @Test
    fun `an empty or oversize transaction is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            TxChunker.split(ByteArray(0), TxChunker.MESH_MESSAGE_BYTES)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TxChunker.split(tx(4097), TxChunker.MESH_MESSAGE_BYTES)
        }
    }

    @Test
    fun `a message size that cannot work is refused`() {
        assertThrows(IllegalArgumentException::class.java) { TxChunker.split(tx(10), 9) }
        assertThrows(IllegalArgumentException::class.java) { TxChunker.split(tx(10), 234) }
        // 33 parts of one byte each.
        assertThrows(IllegalArgumentException::class.java) { TxChunker.split(tx(33), 10) }
        assertEquals(32, TxChunker.split(tx(32), 10).size)
    }
}
