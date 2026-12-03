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
    fun `radio ids read the way Meshtastic shows them`() {
        assertEquals("!a1b2c3d4", radioIdText(0xA1B2C3D4L))
        assertEquals("!0000002a", radioIdText(42L))
    }
}
