package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test
    fun `an exit's radio that is out of reach at the start is tried until it is there`() = runTest {
        val states = ArrayDeque(listOf(RadioState.Failed("out of reach"), RadioState.Failed("out of reach"), RadioState.Connected))
        link.onConnect = { link.state.value = states.removeFirst() }

        keepTryingLastRadio(link) { ADDRESS }

        assertEquals(3, link.connectedTo.size)
        assertEquals(2 * 60_000L, testScheduler.currentTime)
    }

    @Test
    fun `a radio the user turned away from is not tried again`() = runTest {
        for (state in listOf(RadioState.Disconnected, RadioState.Connecting)) {
            link.connectedTo.clear()
            link.state.value = RadioState.Disconnected
            link.onConnect = { link.state.value = RadioState.Failed("out of reach") }
            val trying = launch { keepTryingLastRadio(link) { ADDRESS } }
            runCurrent()
            link.state.value = state
            trying.join()

            assertEquals(1, link.connectedTo.size)
        }
    }

    @Test
    fun `a radio the user tapped meanwhile is left to them, also when it fails`() = runTest {
        link.onConnect = { link.state.value = RadioState.Failed("out of reach") }
        val trying = launch { keepTryingLastRadio(link) { ADDRESS } }
        runCurrent()
        link.state.value = RadioState.Connecting
        runCurrent()
        link.state.value = RadioState.Failed("out of reach too")
        trying.join()

        assertEquals(1, link.connectedTo.size)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `a disconnect while the address is read is not undone`() = runTest {
        link.onConnect = { link.state.value = RadioState.Failed("out of reach") }
        var reads = 0

        keepTryingLastRadio(link) {
            if (reads++ == 1) link.state.value = RadioState.Disconnected
            ADDRESS
        }

        assertEquals(2, reads)
        assertEquals(1, link.connectedTo.size)
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:01"
    }
}
