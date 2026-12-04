package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioSendTextTest {

    private fun notDelivered(index: Int, reason: SendFailureReason, mayHaveArrived: Boolean) =
        radioReportText(Report.PartNotDelivered(index, COUNT, SendResult.Failed(reason), mayHaveArrived))

    @Test
    fun `only the exit's own answer is worded as sent`() {
        assertEquals("The exit says it sent it.", radioReportText(Report.ExitSaysSent))
        val others = listOf(Report.WrongAnswer, Report.NoAnswer, Report.TooLarge)
        assertTrue(others.none { radioReportText(it).contains("says it sent") })
    }

    @Test
    fun `a last part that may have arrived is never worded as nothing sent`() {
        for (reason in SendFailureReason.entries) {
            val text = notDelivered(index = COUNT - 1, reason = reason, mayHaveArrived = true)

            assertFalse("$reason: $text", text.contains("Nothing was sent"))
            assertTrue("$reason: $text", text.contains("It may or may not have been sent"))
        }
    }

    @Test
    fun `a part that never left the phone is worded as nothing sent`() {
        val text = notDelivered(index = COUNT - 1, reason = SendFailureReason.NOT_CONNECTED, mayHaveArrived = false)

        assertEquals("The radio is not connected. Nothing was sent.", text)
    }

    @Test
    fun `an earlier part that failed is worded as nothing sent`() {
        val text = notDelivered(index = 0, reason = SendFailureReason.NO_ACK, mayHaveArrived = true)

        assertEquals("Part 1 of 3 did not reach the exit radio. Nothing was sent.", text)
    }

    private companion object {
        const val COUNT = 3
    }
}
