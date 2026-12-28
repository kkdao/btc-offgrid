package com.github.jvsena42.mandacaru.presentation.ui.screens.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DestinationsTest {

    @Test
    fun `a tab asked for by name is found`() {
        assertEquals(Destinations.RADIO, Destinations.asked("RADIO"))
        Destinations.entries.forEach { assertEquals(it, Destinations.asked(it.name)) }
    }

    @Test
    fun `no name or an unknown name asks for no tab`() {
        assertNull(Destinations.asked(null))
        assertNull(Destinations.asked(""))
        assertNull(Destinations.asked("radio"))
        assertNull(Destinations.asked("Radio tab"))
    }
}
