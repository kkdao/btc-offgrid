package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LastRadioTest {

    private val link = FakeRadioLink().apply { state.value = RadioState.Disconnected }

    @Test
    fun `the radio last picked is connected again`() = runTest {
        reconnectLastRadio(link, ADDRESS)

        assertEquals(listOf(FoundRadio(name = null, address = ADDRESS, rssi = null)), link.connectedTo)
    }

    @Test
    fun `a radio that failed last time is tried again`() = runTest {
        link.state.value = RadioState.Failed("No connection")

        reconnectLastRadio(link, ADDRESS)

        assertEquals(ADDRESS, link.connectedTo.single().address)
    }

    @Test
    fun `nothing is connected when no radio was picked`() = runTest {
        reconnectLastRadio(link, null)

        assertTrue(link.connectedTo.isEmpty())
    }

    @Test
    fun `a radio already connected or connecting is left alone`() = runTest {
        for (busy in listOf(RadioState.Connected, RadioState.Connecting)) {
            link.state.value = busy

            reconnectLastRadio(link, ADDRESS)
        }

        assertTrue(link.connectedTo.isEmpty())
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:01"
    }
}
