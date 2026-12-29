package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.RadioRegions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RNodeSettingsTest {

    @Test
    fun `every channel lies inside the band of its region`() {
        assertEquals(RadioRegions.BANDS.keys, RNodeSettings.BY_REGION.keys)
        for ((region, settings) in RNodeSettings.BY_REGION) {
            val (from, to) = RadioRegions.BANDS.getValue(region)
            val half = settings.bandwidthHz / 2
            assertTrue(region, settings.frequencyHz - half >= from.toDouble() * 1_000_000)
            assertTrue(region, settings.frequencyHz + half <= to.toDouble() * 1_000_000)
        }
    }

    @Test
    fun `the power stays within what each region allows`() {
        // The power limits of the Meshtastic firmware, src/mesh/RadioInterface.cpp. Its row for
        // KZ_863 says 30, but the note above that row says 25 mW, which is 14.
        val allowed = mapOf(
            "US" to 30, "EU_433" to 10, "EU_868" to 27, "CN" to 19, "JP" to 13, "ANZ" to 30, "RU" to 20, "KR" to 23,
            "TW" to 27, "IN" to 30, "NZ_865" to 36, "TH" to 27, "UA_433" to 10, "MY_433" to 20, "MY_919" to 27,
            "SG_923" to 20, "PH_868" to 14, "PH_915" to 24, "KZ_433" to 10, "KZ_863" to 14, "NP_865" to 30, "BR_902" to 30,
        )
        assertEquals(allowed.mapValues { minOf(it.value, 22) }, RNodeSettings.BY_REGION.mapValues { it.value.powerDbm })
    }

    @Test
    fun `where the time to send is limited the radio gets that limit`() {
        val limited = RNodeSettings.BY_REGION.filterValues { it.hourPercent != 100 }.mapValues { it.value.hourPercent }
        assertEquals(mapOf("EU_433" to 10, "EU_868" to 10, "TH" to 10, "UA_433" to 10), limited)
    }
}
