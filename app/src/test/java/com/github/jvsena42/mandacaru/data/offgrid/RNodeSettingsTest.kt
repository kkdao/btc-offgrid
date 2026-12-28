package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.RadioRegions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RNodeSettingsTest {

    @Test
    fun `every channel lies inside the band of its region`() {
        assertEquals(listOf("PH_915", "JP"), RNodeSettings.BY_REGION.keys.toList())
        for ((region, settings) in RNodeSettings.BY_REGION) {
            val (from, to) = RadioRegions.BANDS.getValue(region)
            val half = settings.bandwidthHz / 2
            assertTrue(region, settings.frequencyHz - half >= from.toDouble() * 1_000_000)
            assertTrue(region, settings.frequencyHz + half <= to.toDouble() * 1_000_000)
        }
    }

    @Test
    fun `the power stays within what each region allows`() {
        assertEquals(mapOf("PH_915" to 22, "JP" to 13), RNodeSettings.BY_REGION.mapValues { it.value.powerDbm })
    }
}
