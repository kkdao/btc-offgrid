package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

class RadioLogTest {

    @Test
    fun `lines carry the time and only the last fifty are kept`() {
        var now = 0L
        val log = RadioLog(nowMs = { now }, zone = ZoneOffset.UTC)

        repeat(RadioLog.MAX_LINES + 5) {
            now = it * 1_000L
            log.add("event $it")
        }

        val lines = log.lines.value
        assertEquals(RadioLog.MAX_LINES, lines.size)
        assertEquals("00:00:05 event 5", lines.first())
        assertEquals("00:00:54 event 54", lines.last())
    }

    @Test
    fun `a txid or a transaction never stays whole in a line, wherever the text came from`() {
        val log = RadioLog(nowMs = { 0L }, zone = ZoneOffset.UTC)
        val txid = "ab12".repeat(16)
        val upperTxid = "AB12".repeat(16)
        val rawTx = "0200".repeat(60)

        log.add("Exit: answer for !0000002a: not sent, REJECTED_BY_NODE $txid already known")
        log.add("Sender: sending $upperTxid (220 bytes) to !a1b2c3d4")
        log.add("Sender: $rawTx")

        assertEquals(
            listOf(
                "00:00:00 Exit: answer for !0000002a: not sent, REJECTED_BY_NODE ab12… already known",
                "00:00:00 Sender: sending AB12… (220 bytes) to !a1b2c3d4",
                "00:00:00 Sender: 0200…",
            ),
            log.lines.value,
        )
    }

    @Test
    fun `a clipped txid or an address is cut too, and a radio id stays`() {
        val log = RadioLog(nowMs = { 0L }, zone = ZoneOffset.UTC)
        fun logged(text: String) = log.run { add(text); lines.value.last().removePrefix("00:00:00 ") }

        assertEquals("Radio: region JP for !a1b2c3d4 sent", logged("Radio: region JP for !a1b2c3d4 sent"))
        assertEquals("not sent, abab…", logged("not sent, " + "ab".repeat(31) + "a"))
        assertEquals("not sent, abab…", logged("not sent, " + "ab".repeat(8)))
        assertEquals("not sent, abab…", logged("not sent, ababababa"))
        // As short as an older address gets.
        assertEquals("pays 1111…", logged("pays 1111111111111111111114oLvT2"))
        assertEquals("pays tb1q… twice", logged("pays tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx twice"))
        assertEquals("pays BC1Q…", logged("pays BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4"))
        assertEquals("pays 1A1z…", logged("pays 1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"))
    }

    @Test
    fun `radio ids read the way Meshtastic shows them`() {
        assertEquals("!a1b2c3d4", radioIdText(mesh(0xA1B2C3D4L)))
        assertEquals("!0000002a", radioIdText(mesh(42L)))
    }
}
