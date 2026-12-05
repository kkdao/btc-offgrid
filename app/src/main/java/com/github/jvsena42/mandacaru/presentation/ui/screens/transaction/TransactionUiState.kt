package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.compose.runtime.Stable
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetTransactionResponse
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction

@Stable
data class TransactionUiState(
    val transactionId: String = "",
    val searchResult: GetTransactionResponse? = null,
    val isSearchLoading: Boolean = false,
    val rawTxHex: String = "",
    val broadcastResult: String = "",
    val isBroadcasting: Boolean = false,
    val errorMessage: String = "",
    val isScannerVisible: Boolean = false,
    val scanProgress: Float = 0f,
    val scanError: String = "",
    val isDecoding: Boolean = false,
    val decodedTx: DecodedTransaction? = null,
    val isSendingByRadio: Boolean = false,
    val radioProgress: String = "",
    val radioResult: String = "",
    val isRadioResultGood: Boolean = false,
    /** No node runs on this phone, so only a send by radio can carry a transaction. */
    val isNodeOff: Boolean = false,
)

/** Where a send by radio stands, for the confirm sheet. */
@Stable
data class RadioSendUi(
    val isSending: Boolean = false,
    val progress: String = "",
    val result: String = "",
    val isResultGood: Boolean = false,
)
