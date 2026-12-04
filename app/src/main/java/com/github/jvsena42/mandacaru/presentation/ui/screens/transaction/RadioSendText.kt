package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Step
import com.github.jvsena42.mandacaru.domain.offgrid.RelayError
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker

/** What a radio send is doing, in plain words, for the confirm sheet and the radio log. */
fun radioStepText(step: Step): String = when (step) {
    is Step.SendingPart -> {
        val again = if (step.attempt > 1) ", try ${step.attempt}" else ""
        "Sending part ${step.index + 1} of ${step.count}$again"
    }
    is Step.PartDelivered -> "Part ${step.index + 1} of ${step.count} reached the exit radio"
    is Step.PartFailed -> "Part ${step.index + 1} of ${step.count} was not confirmed (${step.failure.reason})"
    Step.WaitingForExit -> "Waiting for the exit's answer"
    Step.AskingAgain -> "No answer yet, asking the exit again"
    Step.IgnoredUnencrypted -> "Ignored a message under the exit's radio id: it was not encrypted to this radio"
}

/** How a radio send ended. "Sent" is only ever worded as what the exit says. */
fun radioReportText(report: Report): String = when (report) {
    Report.ExitSaysSent -> "The exit says it sent it."
    is Report.ExitRefused -> "The exit did not send it: ${refusalText(report.error)} ${report.detail}".trim()
    Report.WrongAnswer -> "The exit answered with another transaction id. Do not rely on this exit."
    is Report.PartNotDelivered -> notDeliveredText(report)
    Report.NoAnswer ->
        "The exit radio got every part but no answer came back. It may or may not have been sent. " +
            "Sending the same transaction again is safe."
    Report.TooLarge -> "This transaction is too large for the radio link (limit ${TxChunker.MAX_TX_BYTES} bytes)."
}

private fun refusalText(error: RelayError): String = when (error) {
    RelayError.NOT_A_TRANSACTION -> "it could not read the transaction."
    RelayError.NOT_FULLY_SIGNED -> "the transaction is not fully signed."
    RelayError.REJECTED_BY_NODE -> "its node refused the transaction."
    RelayError.NODE_NOT_READY -> "its node is not ready. Try again later."
    RelayError.TOO_MANY_REQUESTS -> "it is busy. Try again in a minute."
    RelayError.UNKNOWN -> "no reason given."
}

private fun notDeliveredText(report: Report.PartNotDelivered): String {
    val part = "Part ${report.index + 1} of ${report.count}"
    val reason = report.failure.reason
    return when {
        // Checked first: a later try failing for another reason does not undo an earlier one that may have arrived.
        report.isUncertain ->
            "$part was not confirmed by the exit radio and no answer came. It may or may not have been sent. " +
                "Sending the same transaction again is safe."
        reason == SendFailureReason.NOT_CONNECTED -> "The radio is not connected. Nothing was sent."
        reason == SendFailureReason.KEY_UNKNOWN ->
            "This radio does not know the exit radio's key yet. Leave both radios switched on near each other " +
                "for a minute, then try again. Nothing was sent."
        reason == SendFailureReason.TOO_LARGE -> "$part is too large for this radio. Nothing was sent."
        else -> "$part did not reach the exit radio. Nothing was sent."
    }
}
