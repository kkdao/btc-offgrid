package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.compose.runtime.Stable
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction

@Stable
data class TransactionUiState(
    /** The draft built on this phone that [decodedTx] was checked against; null when none was pending. */
    val checkedDraftId: String? = null,
    val transactionId: String = "",
    val searchResult: GetTransactionResponse? = null,
    val isSearchLoading: Boolean = false,
    val rawTxHex: String = "",
    val broadcastResult: String = "",
    val isBroadcasting: Boolean = false,
    val errorMessage: String = "",
    /** Why the last send of the confirm sheet's own transaction from this phone didn't go, or may not have. */
    val sheetSendProblem: String = "",
    /**
     * Warnings about sends with no confirm sheet to show them, one card each, oldest first: each
     * stays until closed, or until its transaction is sent.
     */
    val sendNotices: List<SendNotice> = emptyList(),
    /**
     * Asks for the sent transaction of a draft to be recorded: the only place that is told, on
     * its card and in any open confirm sheet, and only while that draft waits for it.
     */
    val recordNote: RecordNote? = null,
    val isScannerVisible: Boolean = false,
    /** Which opening of the scanner is showing; a scan only lands in the one it was made in. */
    val scannerOpening: Int = 0,
    val scanProgress: Float = 0f,
    val scanError: String = "",
    val isDecoding: Boolean = false,
    val decodedTx: DecodedTransaction? = null,
    /** The send would pay an address an earlier one may still pay too: asked before it goes. */
    val payAgain: PayAgain? = null,
    val isSendingByRadio: Boolean = false,
    /** A radio send can still be stopped: no answer from the exit has come yet. */
    val canStopRadio: Boolean = false,
    val radioProgress: String = "",
    /** How far the parts have got, 0 to 1; null while only the exit's answer is waited for. */
    val radioFraction: Float? = 0f,
    val radioResult: String = "",
    /** What the exit's server test said about the transaction it sent, "" until it says. */
    val radioCheck: String = "",
    /** True when [radioCheck] is a warning. */
    val isRadioCheckWarning: Boolean = false,
    /** The exit [radioResult] came from; null when nothing went out. */
    val radioResultExit: RadioId? = null,
    val isRadioResultGood: Boolean = false,
    /** No node runs on this phone, so only a send by radio can carry a transaction. */
    val isNodeOff: Boolean = false,
) {
    /** [radioCheck] only once the exit said it sent the transaction: the line speaks of a send. */
    val shownRadioCheck: String get() = if (isRadioResultGood) radioCheck else ""

    /** Something is being sent now, or the exit said it sent this one. */
    val isBusyOrSent: Boolean get() = isSendingByRadio || isBroadcasting || isRadioResultGood

    fun withoutMessage(shown: String) = if (errorMessage == shown) copy(errorMessage = "") else this

    fun withoutResult(shown: String) = if (broadcastResult == shown) copy(broadcastResult = "") else this
}

/** Where a send by radio stands, for the confirm sheet. */
@Stable
data class RadioSendUi(
    val isSending: Boolean = false,
    val progress: String = "",
    /** 0 to 1 as the parts reach the exit radio; null draws a bar with no end, for the exit's answer. */
    val fraction: Float? = 0f,
    val result: String = "",
    val isResultGood: Boolean = false,
    /** The send can still be stopped: the exit hasn't answered. */
    val canStop: Boolean = false,
    /** What the exit's server test said, "" for nothing heard. */
    val check: String = "",
    val isCheckWarning: Boolean = false,
)

/** How a send was tried. */
enum class SendWay { NODE, RADIO }

/** [text] about one try at sending [txid] by [way], through radio [exit] if any; [id] tells this card from any other. */
data class SendNotice(val id: Long, val txid: String, val way: SendWay, val text: String, val exit: RadioId? = null)

/** [text] asks for the sent transaction of draft [draftId] to be recorded. */
data class RecordNote(val draftId: String, val text: String)
