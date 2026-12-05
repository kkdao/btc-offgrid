package com.github.jvsena42.mandacaru.domain.offgrid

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
                "00:00:00 Exit: answer for !0000002a: not sent, REJECTED_BY_NODE ab12ab12… already known",
                "00:00:00 Sender: sending AB12AB12… (220 bytes) to !a1b2c3d4",
                "00:00:00 Sender: 02000200…",
            ),
            log.lines.value,
        )
    }

    @Test
    fun `hex shorter than a txid stays as it is`() {
        val log = RadioLog(nowMs = { 0L }, zone = ZoneOffset.UTC)
        val almost = "ab".repeat(31) + "a"

        log.add("Radio: region JP for !a1b2c3d4 sent, $almost")

        assertEquals("00:00:00 Radio: region JP for !a1b2c3d4 sent, $almost", log.lines.value.single())
    }

    @Test
    fun `radio ids read the way Meshtastic shows them`() {
        assertEquals("!a1b2c3d4", radioIdText(0xA1B2C3D4L))
        assertEquals("!0000002a", radioIdText(42L))
    }
}
