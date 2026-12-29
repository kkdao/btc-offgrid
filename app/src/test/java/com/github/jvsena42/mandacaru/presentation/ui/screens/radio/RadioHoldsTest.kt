package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioHoldsTest {

    private val exit = RadioId.meshtastic(0xA1B2C3D4L)
    private val link = FakeRadioLink()
    private val keys = MutableStateFlow<Map<RadioId, String>>(emptyMap())
    private val picked = MutableStateFlow<RadioId?>(exit)

    private suspend fun now() = radioHolds(link, keys, picked).first()

    @Test
    fun `a radio with no region set holds a send, one that has not said its region does not`() = runTest {
        link.nodes.value = listOf(RadioNode(exit, "Exit", hasKey = true, key = "08"))
        for ((region, isMissing) in listOf("JP" to false, null to false, REGION_UNSET to true)) {
            link.ownRadio.value = OwnRadio(link.ownId, "Radio", region)
            assertEquals(RadioHolds(isRegionMissing = isMissing), now())
        }
    }

    @Test
    fun `only another key than the one kept for the picked exit holds a send`() = runTest {
        link.nodes.value = listOf(RadioNode(exit, "Exit", hasKey = true, key = "08"))
        assertEquals(RadioHolds(), now())
        keys.value = mapOf(exit to "08")
        assertEquals(RadioHolds(), now())
        keys.value = mapOf(exit to "07")
        assertEquals(RadioHolds(isExitKeyChanged = true), now())
        picked.value = null
        assertEquals(RadioHolds(), now())
    }

    @Test
    fun `an exit the radio has no key for holds a send, also when it knew it before`() = runTest {
        keys.value = mapOf(exit to "08")
        link.nodes.value = listOf(RadioNode(exit, "Exit", hasKey = true, key = "08"))
        assertEquals(RadioHolds(), now())
        // The radio connected again and its list came back without the exit, or without its key.
        for (list in listOf(emptyList(), listOf(RadioNode(exit, "Exit", hasKey = false)))) {
            link.nodes.value = list
            assertEquals(RadioHolds(isExitKeyMissing = true), now())
        }
        // The Reticulum library looks its exits up itself.
        picked.value = RadioId.reticulum("ab".repeat(16))
        assertEquals(RadioHolds(), now())
    }
}
