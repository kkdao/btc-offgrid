package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioRegionsTest {

    private val all = RadioRegions.BANDS.keys

    @Test
    fun `a region is shown with its band`() {
        assertEquals("915 to 918 MHz", RadioRegions.bandText("PH_915"))
        assertEquals("PH_915, 915 to 918 MHz", RadioRegions.describe("PH_915"))
        assertEquals("LORA_24", RadioRegions.describe("LORA_24"))
    }

    @Test
    fun `a country is found by part of its name, its usual region first`() {
        val found = RadioRegions.choices("phil", all)

        assertEquals(
            listOf(RadioRegions.Choice("Philippines", "PH_915"), RadioRegions.Choice("Philippines", "PH_868")),
            found,
        )
    }

    @Test
    fun `a region the radio cannot set is not offered`() {
        val found = RadioRegions.choices("Philippines", setOf("PH_868"))

        assertEquals(listOf(RadioRegions.Choice("Philippines", "PH_868")), found)
    }

    @Test
    fun `an empty search lists every country`() {
        val countries = RadioRegions.choices("", all).map { it.country }.toSet()

        assertEquals(RadioRegions.COUNTRIES.map { it.first }.toSet(), countries)
    }

    @Test
    fun `every country's region has a band`() {
        RadioRegions.COUNTRIES.flatMap { it.second }.forEach { assertTrue(it, it in RadioRegions.BANDS) }
    }
}
