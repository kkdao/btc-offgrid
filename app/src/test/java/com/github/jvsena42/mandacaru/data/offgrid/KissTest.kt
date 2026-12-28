package com.github.jvsena42.mandacaru.data.offgrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class KissTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `special bytes are written as two`() {
        assertArrayEquals(
            bytes(0xC0, 0x00, 0x01, 0xDB, 0xDC, 0xDB, 0xDD, 0xDC, 0xC0),
            Kiss.encode(0, bytes(0x01, 0xC0, 0xDB, 0xDC)),
        )
    }

    @Test
    fun `every byte comes back whatever pieces it arrives in`() {
        val payload = ByteArray(508) { it.toByte() }
        val wire = Kiss.encode(0x00, payload) + Kiss.encode(0x23, bytes(0xC0))
        for (size in listOf(1, 2, 3, 20, 244, wire.size)) {
            val decoder = Kiss.Decoder()
            val frames = wire.toList().chunked(size).flatMap { decoder.feed(it.toByteArray()) }
            assertEquals("pieces of $size", listOf(0x00, 0x23), frames.map { it.command })
            assertArrayEquals(payload, frames[0].payload)
            assertArrayEquals(bytes(0xC0), frames[1].payload)
        }
    }

    @Test
    fun `one end mark between two frames is enough`() {
        val frames = Kiss.Decoder().feed(bytes(0xC0, 0x01, 0x07, 0xC0, 0x02, 0x08, 0xC0))
        assertEquals(listOf(1, 2), frames.map { it.command })
    }

    @Test
    fun `noise and frames too long are dropped and the next one is read`() {
        val decoder = Kiss.Decoder()
        assertEquals(0, decoder.feed(bytes(1, 2, 3)).size)
        assertEquals(0, decoder.feed(bytes(0xC0) + ByteArray(5000) { 1 } + bytes(0xC0)).size)
        assertEquals(listOf(9), decoder.feed(Kiss.encode(9, bytes(1))).map { it.command })
    }
}
