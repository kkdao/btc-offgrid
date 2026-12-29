package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.fakes.FakeSecretBox
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HourOfSendingTest {
    private val preferences = MapPreferences()
    private var now = 1_700_000_000_000L
    private val europe = RNodeSettings.BY_REGION.getValue("EU_868")

    private fun hour() = HourOfSending(ReticulumState(preferences, FakeSecretBox())) { now }

    /** How many of the largest packets may go out, one after the other. */
    private suspend fun HourOfSending.fill(): Int {
        var count = 0
        while (take(RNode.MAX_PACKET, europe)) count++
        return count
    }

    @Test
    fun `a packet takes as long as the data sheet says`() {
        // 255 bytes at spreading factor 11, 250 kHz and 4 of 5: 30.25 symbols and 47 times 5, of 8.192 ms.
        assertEquals(2173, HourOfSending.airtimeMs(254, europe))
        assertEquals("two frames", 4346, HourOfSending.airtimeMs(508, europe))
        assertEquals("a second frame of one byte", 2462, HourOfSending.airtimeMs(255, europe))
    }

    @Test
    fun `no more than six minutes of any hour are sent`() = runTest {
        val hour = hour()
        val first = hour.fill()
        assertTrue(first * HourOfSending.airtimeMs(RNode.MAX_PACKET, europe) in 350_000..360_000)
        now += 59 * MINUTE
        assertEquals(0, hour.fill())
        now += 7 * MINUTE
        assertEquals(first, hour.fill())
    }

    @Test
    fun `an app that starts again still knows what was sent`() = runTest {
        hour().fill()
        now += MINUTE
        assertFalse(hour().take(RNode.MAX_PACKET, europe))
    }

    @Test
    fun `a clock that is set back does not give a new hour`() = runTest {
        hour().fill()
        now -= 24 * 60 * MINUTE
        assertFalse(hour().take(RNode.MAX_PACKET, europe))
        now += 66 * MINUTE
        assertTrue(hour().take(RNode.MAX_PACKET, europe))
    }

    @Test
    fun `nothing is sent while the count can't be read or kept`() = runTest {
        val hour = hour()
        preferences.failReads = true
        assertTrue(runSuspendCatching { hour.take(1, europe) }.isFailure)
        preferences.failReads = false
        preferences.isFull = true
        assertTrue(runSuspendCatching { hour.take(1, europe) }.isFailure)
        preferences.isFull = false
        assertTrue(hour.take(1, europe))
    }

    @Test
    fun `room for many packets is more than room for one`() = runTest {
        val hour = hour()
        val all = hour.fill()
        now += 70 * MINUTE
        repeat(all - 16) { assertTrue(hour.take(RNode.MAX_PACKET, europe)) }
        assertTrue(hour.hasRoomFor(16, europe))
        assertTrue(hour.hasRoomFor(16, europe))
        repeat(16) { assertTrue(hour.take(RNode.MAX_PACKET, europe)) }
        assertFalse(hour.hasRoomFor(1, europe))
    }

    @Test
    fun `a region with no limit is not counted`() = runTest {
        val philippines = RNodeSettings.BY_REGION.getValue("PH_915")
        repeat(1_000) { assertTrue(hour().take(RNode.MAX_PACKET, philippines)) }
        assertTrue(preferences.strings.isEmpty())
    }

    private companion object {
        const val MINUTE = 60_000L
    }
}
