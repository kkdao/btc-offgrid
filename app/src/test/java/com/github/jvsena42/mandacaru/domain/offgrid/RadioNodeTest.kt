package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioNodeTest {

    private fun heardAgo(seconds: Long) = RadioNode(1, "Radio", hasKey = true, lastHeard = NOW - seconds).heardText(NOW)

    @Test
    fun `the time since a radio was heard is shown in the largest whole unit`() {
        assertEquals("heard just now", heardAgo(59))
        assertEquals("heard 1 min ago", heardAgo(60))
        assertEquals("heard 59 min ago", heardAgo(3_599))
        assertEquals("heard 1 h ago", heardAgo(3_600))
        assertEquals("heard 23 h ago", heardAgo(86_399))
        assertEquals("heard 1 d ago", heardAgo(86_400))
        assertEquals("heard 3 d ago", heardAgo(3 * 86_400))
    }

    @Test
    fun `a radio clock a little ahead still reads as just now`() {
        assertEquals("heard just now", heardAgo(-300))
    }

    @Test
    fun `no time is shown when it is unknown or well ahead of the phone`() {
        assertNull(RadioNode(1, "Radio", hasKey = true).heardText(NOW))
        assertNull(heardAgo(-301))
    }

    private companion object {
        const val NOW = 1_800_000_000L
    }
}
