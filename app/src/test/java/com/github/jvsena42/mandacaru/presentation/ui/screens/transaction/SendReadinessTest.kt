package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.offgrid.EXIT_RATES_MAX_AGE_MS
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.exitRateOffer
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.RadioHolds
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.exitCheckOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendReadinessTest {

    private val exit = RadioId.meshtastic(0xA1B2C3D4L)
    private val rates = ExitFeeRates.Heard(exit, OffgridNetwork.BITCOIN, 50, 30, 10, fetchedAtMs = 0L)

    private fun answered(network: OffgridNetwork?, hasNode: Boolean = true) =
        exitCheckOf(exit, OffgridSender.ExitStatus.Answered(network, hasNode), OffgridNetwork.BITCOIN)

    private val ready = SendUiState(
        isRadioConnected = true, isExitPicked = true, exitRates = rates, exitCheck = answered(OffgridNetwork.BITCOIN),
    )

    @Test
    fun `everything there is four ticks`() {
        assertEquals(
            listOf(ReadyLine.RADIO_ON, ReadyLine.EXIT_ANSWERED, ReadyLine.NETWORK_SAME, ReadyLine.RATES_HERE),
            readiness(ready, nowMs = 0L),
        )
    }

    @Test
    fun `a new phone is told what to do first`() {
        assertEquals(
            listOf(ReadyLine.RADIO_OFF, ReadyLine.EXIT_NONE, ReadyLine.NETWORK_UNKNOWN, ReadyLine.RATES_NONE),
            readiness(SendUiState(), nowMs = 0L),
        )
    }

    @Test
    fun `what the exit said does not count while the radio is not connected`() {
        val lines = readiness(ready.copy(isRadioConnected = false), nowMs = 0L)
        // The rates it sent stay for their half hour: this radio can only be out of reach for now.
        assertEquals(
            listOf(ReadyLine.RADIO_OFF, ReadyLine.EXIT_NEEDS_RADIO, ReadyLine.NETWORK_UNKNOWN, ReadyLine.RATES_HERE), lines,
        )
    }

    @Test
    fun `a radio with no region set is not ready, whatever the exit said before`() {
        val lines = readiness(ready.copy(radioHolds = RadioHolds(isRegionMissing = true)), nowMs = 0L)
        assertEquals(listOf(ReadyLine.RADIO_NO_REGION, ReadyLine.EXIT_NEEDS_RADIO, ReadyLine.NETWORK_UNKNOWN), lines.take(3))
    }

    @Test
    fun `an exit with another key than before is not ready, whatever it said before`() {
        val lines = readiness(ready.copy(radioHolds = RadioHolds(isExitKeyChanged = true)), nowMs = 0L)
        assertEquals(listOf(ReadyLine.RADIO_ON, ReadyLine.EXIT_NEW_KEY, ReadyLine.NETWORK_UNKNOWN), lines.take(3))
    }

    @Test
    fun `an exit whose key the radio does not know is not ready, whatever it said before`() {
        val lines = readiness(ready.copy(radioHolds = RadioHolds(isExitKeyMissing = true)), nowMs = 0L)
        assertEquals(listOf(ReadyLine.RADIO_ON, ReadyLine.EXIT_NO_KEY, ReadyLine.NETWORK_UNKNOWN), lines.take(3))
    }

    @Test
    fun `an exit that did not answer, or on another network, or with no node, is not ready`() {
        val silent = exitCheckOf(exit, OffgridSender.ExitStatus.NoAnswer, OffgridNetwork.BITCOIN)
        assertEquals(ReadyLine.EXIT_SILENT, readiness(ready.copy(exitCheck = silent), 0L)[1])
        assertEquals(ReadyLine.NETWORK_UNKNOWN, readiness(ready.copy(exitCheck = silent), 0L)[2])
        for (check in listOf(answered(OffgridNetwork.SIGNET), answered(OffgridNetwork.BITCOIN, hasNode = false), answered(null))) {
            val lines = readiness(ready.copy(exitCheck = check), 0L)
            assertEquals(ReadyLine.EXIT_ANSWERED, lines[1])
            assertEquals(ReadyLine.NETWORK_WRONG, lines[2])
        }
    }

    @Test
    fun `while the exit is asked nothing old counts, and rates end with their age`() {
        val lines = readiness(ready.copy(isAskingExit = true), 0L)
        assertEquals(listOf(ReadyLine.EXIT_ASKING, ReadyLine.NETWORK_UNKNOWN), lines.subList(1, 3))
        assertEquals(ReadyLine.RATES_HERE, readiness(ready, EXIT_RATES_MAX_AGE_MS - 1).last())
        assertEquals(ReadyLine.RATES_NONE, readiness(ready, EXIT_RATES_MAX_AGE_MS).last())
    }

    @Test
    fun `a rate is compared with the exit's as both are shown`() {
        val offer = exitRateOffer(rates, nowMs = 0L)
        assertEquals(RateAgainstExit.BELOW, rateAgainstExit(29, offer))
        assertEquals(RateAgainstExit.ENOUGH, rateAgainstExit(30, offer))
        // Built at 3.0 and a little under it by the size: shown as 3.0, so not called lower.
        assertEquals(RateAgainstExit.ENOUGH, rateAgainstExit(tenthsOf(2.96), offer))
        assertEquals(RateAgainstExit.BELOW, rateAgainstExit(tenthsOf(2.94), offer))
    }

    @Test
    fun `nothing is compared with a rate over the cap, too old or not there`() {
        assertNull(rateAgainstExit(10, exitRateOffer(rates.copy(halfHourTenths = 2_001, fastTenths = 3_000), 0L)))
        assertNull(rateAgainstExit(10, exitRateOffer(rates, EXIT_RATES_MAX_AGE_MS)))
        assertNull(rateAgainstExit(10, null))
        assertNull(rateAgainstExit(null, exitRateOffer(rates, 0L)))
    }
}
