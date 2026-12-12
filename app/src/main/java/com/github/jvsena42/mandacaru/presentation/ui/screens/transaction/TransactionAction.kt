package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

sealed interface TransactionAction {
    data class OnSearchChanged(val transactionId: String) : TransactionAction
    /** The snackbar showing [shown] has ended. */
    data class ClearSnackBarMessage(val shown: String) : TransactionAction
    /** The success snackbar showing [shown] has ended. */
    data class ClearBroadcastResult(val shown: String) : TransactionAction

    /** The person closed the send notice card [id]. */
    data class OnDismissSendNotice(val id: Long) : TransactionAction

    /** The person closed the card asking for a sent transaction to be recorded. */
    data object OnDismissRecordNote : TransactionAction
    data class OnRawTxChanged(val rawTx: String) : TransactionAction
    data object OnClickBroadcast : TransactionAction
    data object OnClickScan : TransactionAction
    data object OnDismissScanner : TransactionAction
    /** A QR frame the camera of scanner [opening] read. */
    data class OnQrFrameScanned(val payload: String, val opening: Int) : TransactionAction
    data class OnScanPasteSubmitted(val text: String) : TransactionAction
    data object OnConfirmBroadcast : TransactionAction
    data object OnSendByRadio : TransactionAction

    /** Stop a radio send before the exit answers. */
    data object OnStopRadioSend : TransactionAction
    /** The answer to [TransactionUiState.payAgain]: [yes] sends it all the same. */
    data class OnPayAgain(val yes: Boolean) : TransactionAction
    data object OnDismissConfirmation : TransactionAction
}
