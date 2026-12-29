package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioChoiceTest {
    private var stored: String? = null
    private fun choice() = RadioChoice({ stored }, { stored = it; true })

    @Test
    fun `Meshtastic is used until another kind is chosen, also when the choice does not read`() {
        assertEquals(RadioKind.MESHTASTIC, choice().inUse)
        stored = "SMOKE_SIGNALS"
        assertEquals(RadioKind.MESHTASTIC, choice().inUse)
    }

    @Test
    fun `a new choice applies from the next start on`() {
        val now = choice()
        assertTrue(now.choose(RadioKind.RETICULUM))
        assertEquals(RadioKind.MESHTASTIC, now.inUse)
        assertEquals(RadioKind.RETICULUM, now.chosen.value)
        assertEquals(RadioKind.RETICULUM, choice().inUse)
    }

    @Test
    fun `a choice that could not be kept does not stand`() {
        // Android's own copy takes it, and would write it along with the next setting.
        val choice = RadioChoice({ stored }, { stored = it; false })
        assertFalse(choice.choose(RadioKind.RETICULUM))
        assertEquals(RadioKind.MESHTASTIC, choice.chosen.value)
        assertEquals(RadioKind.MESHTASTIC.name, stored)
    }
}
