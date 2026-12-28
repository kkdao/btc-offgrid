package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Step
import com.github.jvsena42.mandacaru.domain.offgrid.RelayError
import com.github.jvsena42.mandacaru.domain.offgrid.ServerCheck
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioSendTextTest {

    @Test
    fun `the bar fills as parts reach the exit radio, then waits with no end for its answer`() {
        assertEquals(0f, radioStepFraction(Step.SendingPart(0, 4, 1), null))
        assertEquals(0.5f, radioStepFraction(Step.PartDelivered(1, 4), 0.25f))
        assertEquals(1f, radioStepFraction(Step.PartDelivered(3, 4), 0.75f))
        assertNull(radioStepFraction(Step.WaitingForExit, 1f))
        assertNull(radioStepFraction(Step.AskingAgain, null))
        assertEquals(0.5f, radioStepFraction(Step.IgnoredUnencrypted, 0.5f))
    }

    private fun notDelivered(index: Int, reason: SendFailureReason, mayHaveArrived: Boolean) =
        radioReportText(Report.PartNotDelivered(index, COUNT, SendResult.Failed(reason), mayHaveArrived))

    @Test
    fun `only the exit's own answer is worded as sent`() {
        assertEquals("The exit says it sent it.", radioReportText(Report.ExitSaysSent))
        val others = listOf(Report.WrongAnswer, Report.NoAnswer, Report.TooLarge) +
            RelayError.entries.map { Report.ExitRefused(it, "says it sent it") } +
            SendFailureReason.entries.flatMap { reason ->
                listOf(true, false).map { Report.PartNotDelivered(COUNT - 1, COUNT, SendResult.Failed(reason), it) }
            }
        for (report in others) assertFalse("$report", radioReportText(report).startsWith("The exit says it sent"))
    }

    @Test
    fun `an exit that does not know what its node did is not worded as a refusal`() {
        val text = radioReportText(Report.ExitRefused(RelayError.OUTCOME_UNKNOWN, ""))

        assertEquals(
            "The exit could not tell whether its node took the transaction. " +
                "It may or may not have been sent. Sending the same transaction again is safe.",
            text,
        )
    }

    @Test
    fun `a refusal for another network names the exit's network`() {
        val text = radioReportText(Report.ExitRefused(RelayError.WRONG_NETWORK, "signet"))

        assertEquals(
            "The exit reports that a submission of this transaction was not sent: " +
                "its node was running another bitcoin network: signet",
            text,
        )
    }

    @Test
    fun `a refusal is worded as about a submission, with the exit's reason`() {
        val text = radioReportText(Report.ExitRefused(RelayError.REJECTED_BY_NODE, "missing inputs"))

        assertEquals(
            "The exit reports that a submission of this transaction was not sent: its node refused the transaction. missing inputs",
            text,
        )
    }

    @Test
    fun `a busy exit is worded as a request turned down, not as the transaction's fate`() {
        val text = radioReportText(Report.ExitRefused(RelayError.TOO_MANY_REQUESTS, "Try again in a minute."))

        assertEquals("The exit reported it was busy and turned down a request for this transaction. Try again in a minute.", text)
    }

    @Test
    fun `a last part that may have arrived is never worded as nothing sent`() {
        for (reason in SendFailureReason.entries) {
            val text = notDelivered(index = COUNT - 1, reason = reason, mayHaveArrived = true)

            assertFalse("$reason: $text", text.contains("No part was sent on this try"))
            assertTrue("$reason: $text", text.contains("It may or may not have been sent"))
        }
    }

    @Test
    fun `a first part that never left the phone is worded as nothing sent`() {
        val text = notDelivered(index = 0, reason = SendFailureReason.NOT_CONNECTED, mayHaveArrived = false)

        assertEquals("The radio is not connected. No part was sent on this try.", text)
    }

    @Test
    fun `nothing sent is never said once a part of this try may have got to the exit radio`() {
        for (reason in SendFailureReason.entries) {
            val unconfirmedFirst = notDelivered(index = 0, reason = reason, mayHaveArrived = true)
            val afterDeliveredParts = notDelivered(index = 1, reason = reason, mayHaveArrived = false)

            assertFalse("$reason: $unconfirmedFirst", unconfirmedFirst.contains("No part was sent on this try"))
            assertFalse("$reason: $afterDeliveredParts", afterDeliveredParts.contains("No part was sent on this try"))
        }
    }

    @Test
    fun `a key this phone could not read is said as that, not as a radio out of reach`() {
        val text = notDelivered(index = 0, reason = SendFailureReason.KEY_UNREADABLE, mayHaveArrived = false)

        val words = "This phone couldn't read the key it keeps for the exit radio, so the send stopped at part 1 of 3."
        assertTrue(text, text.startsWith(words))
        assertFalse(text, text.contains("not confirmed by the exit radio"))
        // An earlier try of that part may have left: nothing here says it was not sent.
        val afterATryThatLeft = notDelivered(index = 0, reason = SendFailureReason.KEY_UNREADABLE, mayHaveArrived = true)
        assertTrue(afterATryThatLeft, afterATryThatLeft.startsWith(words))
        assertFalse(afterATryThatLeft, afterATryThatLeft.contains("not sent"))
        assertFalse(afterATryThatLeft, afterATryThatLeft.contains("No part was sent"))
    }

    @Test
    fun `an earlier part that was not confirmed makes no claim that it did not arrive`() {
        val text = notDelivered(index = 0, reason = SendFailureReason.NO_ACK, mayHaveArrived = true)

        val expected = "Part 1 of 3 was not confirmed by the exit radio. This try stopped there; " +
            "whether the exit sent it is not known. Sending the same transaction again is safe."
        assertEquals(expected, text)
    }

    @Test
    fun `a radio lost on the way is not worded as never connected`() {
        val lost = Report.PartNotDelivered(0, COUNT, SendResult.Failed(SendFailureReason.NOT_CONNECTED, mayHaveLeft = true), true)

        assertTrue(radioReportText(lost).startsWith("The radio disconnected before Part 1 of 3 was confirmed."))
    }

    @Test
    fun `only this phone's own key check says which radio lacks a key`() {
        val own = Report.PartNotDelivered(0, COUNT, SendResult.Failed(SendFailureReason.KEY_UNKNOWN, mayHaveLeft = false))
        val fromMesh = Report.PartNotDelivered(0, COUNT, SendResult.Failed(SendFailureReason.KEY_UNKNOWN, mayHaveLeft = true), true)

        assertTrue(radioReportText(own).startsWith("A usable key for the exit radio was unavailable for this send."))
        val text = radioReportText(fromMesh)
        assertFalse(text, text.contains("This radio"))
        assertTrue(text, text.startsWith("The mesh reported a private encryption error for Part 1 of 3."))
    }

    private companion object {
        const val COUNT = 3
    }

    @Test
    fun `a stop by the exit's server says nothing was broadcast, in the exit's fixed words only`() {
        assertEquals(
            "The exit stopped it: Fee is absurdly high. It did not give this try to its node.",
            radioReportText(Report.ExitRefused(RelayError.REJECTED_BY_NODE, ServerCheck.ABSURD_FEE)),
        )
        assertEquals(
            "The exit stopped it: A signature or script is wrong. It did not give this try to its node.",
            radioReportText(Report.ExitRefused(RelayError.REJECTED_BY_NODE, ServerCheck.BAD_SCRIPT)),
        )
        // Any other text from an exit stays worded as a refusal by its node.
        assertTrue(radioReportText(Report.ExitRefused(RelayError.REJECTED_BY_NODE, "Fee is absurdly high, send more")).startsWith("The exit reports"))
    }

    @Test
    fun `the exit's answer step has its own words and leaves the bar waiting`() {
        assertEquals("The exit answered", radioStepText(Step.ExitAnswered(Report.ExitSaysSent)))
        assertEquals(null, radioStepFraction(Step.ExitAnswered(Report.ExitSaysSent), 0.5f))
    }

    @Test
    fun `missing coins and no test at all are worded apart`() {
        assertEquals("The exit sent it without a server test.", radioCheckText(CheckNote.NOT_CHECKED).first)
        assertTrue(radioCheckText(CheckNote.MISSING_COINS).first.contains("didn't know its coins, so it may not have checked the signatures"))
    }

    @Test
    fun `a warning that comes before the signatures are looked at says so`() {
        val early = listOf(CheckNote.FEE_TOO_LOW, CheckNote.CONFLICT, CheckNote.NON_STANDARD, CheckNote.NOT_FINAL, CheckNote.OTHER)
        early.forEach { assertTrue("$it", radioCheckText(it).first.contains("may not have checked the signatures")) }
        listOf(CheckNote.CHECKED, CheckNote.ALREADY_KNOWN).forEach { assertTrue("$it", "signatures" !in radioCheckText(it).first) }
    }
}
