package com.github.jvsena42.mandacaru.presentation.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ClockTextTest {
    private val zone = ZoneId.of("Asia/Manila")
    private fun ms(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `a time of another day has its day in front`() {
        val now = ms("2026-12-29T00:05")
        assertEquals("00:01", clockText(ms("2026-12-29T00:01"), now, zone))
        assertEquals("Dec 28, 23:59", clockText(ms("2026-12-28T23:59"), now, zone))
        assertEquals("Dec 29, 00:01", clockText(ms("2025-12-29T00:01"), now, zone))
    }
}
