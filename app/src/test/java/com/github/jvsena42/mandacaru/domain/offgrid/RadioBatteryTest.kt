package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBatteryTest {

    @Test
    fun `a reading shows the percent and the voltage`() {
        assertEquals("62% (3.80 V)", RadioBattery(62, 3.8f).text())
    }

    @Test
    fun `a percent above 100 reads as charging or no battery`() {
        val battery = RadioBattery(101, 4.21f)

        assertTrue(battery.isOnPower)
        assertEquals("charging or no battery (4.21 V)", battery.text())
        assertFalse(RadioBattery(100, 4.19f).isOnPower)
    }

    @Test
    fun `a reading with one part missing shows the other`() {
        assertEquals("3.80 V", RadioBattery(null, 3.8f).text())
        assertEquals("62%", RadioBattery(62, null).text())
    }

    @Test
    fun `a battery is low at 20 percent and under`() {
        assertTrue(RadioBattery(20, 3.42f).isLow)
        assertTrue(RadioBattery(0, 3.1f).isLow)
        assertFalse(RadioBattery(21, 3.43f).isLow)
        assertFalse("charging is not low", RadioBattery(101, 3.3f).isLow)
        assertFalse("no percent, no verdict", RadioBattery(null, 3.3f).isLow)
    }
}
