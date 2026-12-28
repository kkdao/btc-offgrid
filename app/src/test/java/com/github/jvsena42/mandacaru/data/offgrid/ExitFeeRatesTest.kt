package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.feeRateTenths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ExitFeeRatesTest {

    private var now = 10_000_000L
    private var wall = 1_700_000_000_000L
    private val holder = ExitFeeRates(elapsedMs = { now }, wallMs = { wall })

    private fun heard(fast: Int = 30, halfHour: Int = 15, minimum: Int = 1, fetchedAtMs: Long = now) =
        ExitFeeRates.Heard(EXIT, OffgridNetwork.SIGNET, fast, halfHour, minimum, fetchedAtMs)

    @Test
    fun `the time the exit fetched them is counted back from the age it sent`() {
        holder.put(EXIT, OffgridNetwork.SIGNET, OffgridMessage.FeeRates(1, OffgridNetwork.SIGNET.code, 30, 15, 5, 1, 120))

        assertEquals(heard(fetchedAtMs = now - 120_000).copy(fetchedAtWallMs = wall - 120_000), holder.last.value)
    }

    @Test
    fun `use it fills exactly the tenths offered, as the field reads them`() {
        for (tenths in listOf(1, 9, 10, 15, 20, 1_999, 2_000)) {
            assertEquals(tenths.toLong(), feeRateTenths(feeRateText(tenths)))
        }
        assertEquals("1.5", feeRateText(15))
    }

    @Test
    fun `rates hide at 30 minutes old`() {
        assertEquals(15, exitRateOffer(heard(fetchedAtMs = now - EXIT_RATES_MAX_AGE_MS + 1), now)!!.halfHourTenths)
        assertNull(exitRateOffer(heard(fetchedAtMs = now - EXIT_RATES_MAX_AGE_MS), now))
        assertNull(exitRateOffer(null, now))
    }

    @Test
    fun `a half hour rate above 10 sat per vB is marked for a warning`() {
        assertEquals(100, EXIT_RATE_WARN_TENTHS)
        assertFalse(exitRateOffer(heard(fast = 3_000, halfHour = 15), now)!!.isHigh)
        assertFalse(exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_WARN_TENTHS), now)!!.isHigh)
        assertTrue(exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_WARN_TENTHS + 1), now)!!.isHigh)
        assertTrue(exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_CAP_TENTHS), now)!!.isHigh)
        // A rate that is hidden has nothing to warn about.
        assertFalse(exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_CAP_TENTHS + 1), now)!!.isHigh)
    }

    @Test
    fun `a minimum above 10 sat per vB is marked for a warning too`() {
        assertFalse(exitRateOffer(heard(fast = 3_000, halfHour = 15, minimum = EXIT_RATE_WARN_TENTHS), now)!!.isMinimumHigh)
        val high = exitRateOffer(heard(fast = 3_000, halfHour = 15, minimum = EXIT_RATE_WARN_TENTHS + 1), now)!!
        assertTrue(high.isMinimumHigh)
        // Each line warns for itself: the half hour rate here is a plain one.
        assertFalse(high.isHigh)
        assertTrue(exitRateOffer(heard(fast = 3_000, halfHour = 15, minimum = EXIT_RATE_CAP_TENTHS), now)!!.isMinimumHigh)
        // A minimum that is ignored has nothing to warn about.
        assertFalse(exitRateOffer(heard(fast = 3_000, halfHour = 15, minimum = EXIT_RATE_CAP_TENTHS + 1), now)!!.isMinimumHigh)
    }

    @Test
    fun `a half hour rate above 200 sat per vB is never offered`() {
        assertEquals(EXIT_RATE_CAP_TENTHS, exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_CAP_TENTHS), now)!!.halfHourTenths)
        assertNull(exitRateOffer(heard(fast = 3_000, halfHour = EXIT_RATE_CAP_TENTHS + 1), now)!!.halfHourTenths)
    }

    @Test
    fun `a minimum above the fast rate or above 200 sat per vB is ignored`() {
        assertEquals(1, exitRateOffer(heard(), now)!!.minimumTenths)
        assertNull(exitRateOffer(heard(fast = 30, minimum = 31), now)!!.minimumTenths)
        assertNull(exitRateOffer(heard(fast = 3_000, halfHour = 15, minimum = EXIT_RATE_CAP_TENTHS + 1), now)!!.minimumTenths)
        assertNull(exitRateOffer(heard(fast = 3_000, halfHour = 3_000, minimum = 3_000), now))
    }

    @Test
    fun `a clock set back does not keep old rates on offer, and the offer is read again at the moment of use`() {
        holder.put(EXIT, OffgridNetwork.SIGNET, OffgridMessage.FeeRates(1, OffgridNetwork.SIGNET.code, 30, 15, 5, 1, 0))
        wall -= 3_600_000
        now += EXIT_RATES_MAX_AGE_MS - 1
        assertEquals(15, holder.offerNow()!!.halfHourTenths)

        now += 1
        assertNull(holder.offerNow())
    }

    @Test
    fun `clear drops only the rates of that exit`() {
        holder.put(EXIT, OffgridNetwork.SIGNET, OffgridMessage.FeeRates(1, OffgridNetwork.SIGNET.code, 30, 15, 5, 1, 0))
        holder.clear(EXIT + 1)
        assertEquals(EXIT, holder.last.value!!.exitId)

        holder.clear(EXIT)
        assertNull(holder.last.value)
    }

    private companion object {
        val EXIT = mesh(0xE817L)
    }
}
