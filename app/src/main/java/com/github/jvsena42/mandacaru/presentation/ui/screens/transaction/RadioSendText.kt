package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Step
import com.github.jvsena42.mandacaru.domain.offgrid.RelayError
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.ServerCheck
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker

/** What a radio send is doing, in plain words, for the confirm sheet and the radio log. */
fun radioStepText(step: Step): String = when (step) {
    is Step.SendingPart -> {
        val again = if (step.attempt > 1) ", try ${step.attempt}" else ""
        "Sending part ${step.index + 1} of ${step.count}$again"
    }
    is Step.OpeningAgain -> "The exit radio has not confirmed the start of the send, try ${step.attempt}"
    is Step.PartDelivered -> "Part ${step.index + 1} of ${step.count} reached the exit radio"
    is Step.PartFailed -> "Part ${step.index + 1} of ${step.count} was not confirmed (${step.failure.reason})"
    Step.WaitingForExit -> "Waiting for the exit's answer"
    Step.AskingAgain -> "No answer yet, asking the exit again"
    Step.IgnoredUnencrypted -> "Ignored a message under the exit's radio id: it was not encrypted to this radio"
    is Step.ExitAnswered -> "The exit answered"
}

/**
 * How far a radio send has got, for its bar: the share of parts the exit radio has, or null
 * once all are there and only the exit's answer is waited for. [now] stays for a step that
 * says nothing about the parts.
 */
fun radioStepFraction(step: Step, now: Float?): Float? = when (step) {
    is Step.SendingPart -> step.index.toFloat() / step.count
    is Step.OpeningAgain -> 0f
    is Step.PartDelivered -> (step.index + 1).toFloat() / step.count
    is Step.PartFailed -> step.index.toFloat() / step.count
    Step.WaitingForExit, Step.AskingAgain -> null
    Step.IgnoredUnencrypted -> now
    is Step.ExitAnswered -> null
}

/** How a radio send ended. "Sent" is only ever worded as what the exit says. */
fun radioReportText(report: Report): String = when (report) {
    Report.ExitSaysSent -> "The exit says it sent it."
    is Report.ExitRefused -> refusedText(report)
    Report.WrongAnswer -> "The exit answered with another transaction id. Do not rely on this exit."
    is Report.PartNotDelivered -> notDeliveredText(report)
    Report.NoAnswer ->
        "The exit radio got every part but no answer came back. It may or may not have been sent. " +
            "Sending the same transaction again is safe."
    Report.TooLarge -> "This transaction is too large for the radio link (limit ${TxChunker.MAX_TX_BYTES} bytes)."
}

private fun refusedText(report: Report.ExitRefused): String {
    // The exit's bitcoin server stopped it before its node got it: one of two fixed phrases.
    if (report.error == RelayError.REJECTED_BY_NODE && report.detail in STOP_PHRASES) {
        return "The exit stopped it: ${report.detail}. It did not give this try to its node."
    }
    val why = when (report.error) {
        // Not a refusal: the exit asked its node and does not know what the node did.
        RelayError.OUTCOME_UNKNOWN ->
            return "The exit could not tell whether its node took the transaction. " +
                "It may or may not have been sent. $SAFE_AGAIN"
        // A late busy answer to an earlier press reads the same, and an earlier try may have been sent.
        RelayError.TOO_MANY_REQUESTS ->
            return "The exit reported it was busy and turned down a request for this transaction. Try again in a minute."
        RelayError.NOT_A_TRANSACTION -> "it could not read the transaction."
        RelayError.NOT_FULLY_SIGNED -> "the transaction is not fully signed."
        RelayError.REJECTED_BY_NODE -> "its node refused the transaction."
        RelayError.NODE_NOT_READY -> "its node is not ready. Try again later."
        // About that submission only: the exit or this phone may have changed network since.
        RelayError.WRONG_NETWORK -> "its node was running another bitcoin network:"
        RelayError.UNKNOWN -> "no reason given."
    }
    // The answer names the transaction, not the press: it can be a late one to an earlier try,
    // and another try may have been sent.
    return "The exit reports that a submission of this transaction was not sent: $why ${report.detail}".trim()
}

private fun notDeliveredText(report: Report.PartNotDelivered): String {
    val part = "Part ${report.index + 1} of ${report.count}"
    val what = when (report.failure.reason) {
        SendFailureReason.NOT_CONNECTED ->
            if (report.failure.mayHaveLeft) "The radio disconnected before $part was confirmed." else "The radio is not connected."
        // A key error from the mesh does not say which radio reported it, or why.
        SendFailureReason.KEY_UNKNOWN ->
            if (report.failure.mayHaveLeft) {
                "The mesh reported a private encryption error for $part. $KEY_ADVICE"
            } else {
                "A usable key for the exit radio was unavailable for this send. $KEY_ADVICE"
            }
        SendFailureReason.KEY_CHANGED -> KEY_CHANGED_TEXT
        // Only about the last try of this part: an earlier try of it may have left.
        SendFailureReason.KEY_UNREADABLE ->
            "This phone couldn't read the key it keeps for the exit radio at part ${report.index + 1} of ${report.count}."
        SendFailureReason.TOO_LARGE -> "$part is too large for this radio."
        else -> "$part was not confirmed by the exit radio."
    }
    // Only about this try: no part of it can have got to the exit radio. An earlier try may
    // have been sent, so this never says the transaction was not.
    val outcome = when {
        report.isUncertain -> "No answer came. It may or may not have been sent. $SAFE_AGAIN"
        report.reachedNothing -> "No part was sent on this try."
        // The exit may still hold the other parts from an earlier try, so what it did is not known.
        else -> "This try stopped there; whether the exit sent it is not known. $SAFE_AGAIN"
    }
    return "$what $outcome"
}

private val STOP_PHRASES = setOf(ServerCheck.ABSURD_FEE, ServerCheck.BAD_SCRIPT)
/** Why nothing goes to an exit whose key is not the one it had before. */
internal const val KEY_CHANGED_TEXT = "The exit radio's key has changed. See the Radio tab before sending to it."

/** The phone's own storage failed, not the radios: moving them closer would not help. */
internal const val KEY_UNREADABLE_TEXT =
    "This phone couldn't read the key it keeps for the exit radio, so the exit was not asked. Try again in a moment."
private const val SAFE_AGAIN = "Sending the same transaction again is safe."
private const val KEY_ADVICE = "Leave both radios switched on near each other for a minute, then try again."

/** The line under the exit's answer for its server test, and whether it is a warning. */
fun radioCheckText(note: CheckNote): Pair<String, Boolean> = when (note) {
    CheckNote.CHECKED -> "The exit's server tested it first and found nothing wrong." to false
    CheckNote.NOT_CHECKED -> "The exit sent it without a server test." to true
    CheckNote.MISSING_COINS -> "The exit's server didn't know its coins, so it may not have checked the signatures. The exit sent it anyway." to true
    else -> {
        val unsure = if (note.isBeforeSignatures) ", and it may not have checked the signatures" else ""
        "The exit's server warned: ${note.phrase}$unsure. The exit sent it anyway." to true
    }
}

/** The log line for a server test [note]: neutral, since it may come before the exit's answer, or without it. */
fun radioCheckLog(note: CheckNote): String =
    "Sender: note from the exit's server test, ${if (note == CheckNote.CHECKED) "nothing wrong" else note.phrase}"

/** [this] with the exit's server test [note] for [rawHex], if that is still the sheet's transaction. */
fun TransactionUiState.withCheck(rawHex: String, note: CheckNote): TransactionUiState {
    if (decodedTx?.rawHex != rawHex) return this
    val (text, warning) = radioCheckText(note)
    return copy(radioCheck = text, isRadioCheckWarning = warning)
}
