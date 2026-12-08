package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.wallet.BuiltMatch
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.QrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.ScanState
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Suppress("LongParameterList")
class TransactionViewModel(
    private val florestaRpc: FlorestaRpc,
    private val qrScanner: QrTransactionScanner,
    private val transactionDecoder: TransactionDecoder,
    private val radioLink: RadioLink,
    private val offgridSettings: OffgridSettings,
    private val radioLog: RadioLog,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** A transaction built on this phone: a signed one must be that one, or nothing is sent. */
    private val pending: PendingSend = PendingSend(),
    /** Marks the coins of a sent transaction built here as spent in the wallet [descriptor]. */
    private val onBuiltSent: suspend (descriptor: SpendableDescriptor, signedRawHex: String) -> Unit = { _, _ -> },
) : ViewModel() {

    private val _uiState = MutableStateFlow(TransactionUiState())
    val uiState = _uiState.asStateFlow()

    private var searchJob: Job? = null
    private var scanErrorJob: Job? = null

    init {
        viewModelScope.launch {
            offgridSettings.nodeOff.collect { isNodeOff -> _uiState.update { it.copy(isNodeOff = isNodeOff == true) } }
        }
    }

    fun onAction(action: TransactionAction) {
        when (action) {
            is TransactionAction.OnSearchChanged -> {
                _uiState.update {
                    it.copy(transactionId = action.transactionId, errorMessage = "")
                }
                debouncedSearch()
            }
            TransactionAction.ClearSnackBarMessage -> {
                _uiState.update { it.copy(errorMessage = "") }
            }
            TransactionAction.ClearBroadcastResult -> {
                _uiState.update { it.copy(broadcastResult = "") }
            }
            is TransactionAction.OnRawTxChanged -> {
                _uiState.update { it.copy(rawTxHex = action.rawTx, broadcastResult = "") }
            }
            TransactionAction.OnClickBroadcast -> broadcastPasted(_uiState.value.rawTxHex)
            TransactionAction.OnClickScan -> openScanner()
            TransactionAction.OnDismissScanner -> closeScanner()
            is TransactionAction.OnQrFrameScanned -> handleScannedFrame(action.payload)
            is TransactionAction.OnScanPasteSubmitted -> handleScannedFrame(action.text)
            TransactionAction.OnConfirmBroadcast -> {
                val hex = _uiState.value.decodedTx?.rawHex ?: return
                broadcastTransaction(hex, clearInput = false)
            }
            TransactionAction.OnSendByRadio -> sendByRadio()
            TransactionAction.OnDismissConfirmation -> _uiState.update {
                // A radio send takes a while; its sheet stays until the answer is in.
                if (it.isSendingByRadio) it else it.copy(decodedTx = null, radioProgress = "", radioResult = "")
            }
        }
    }

    /**
     * Sends the scanned transaction to the chosen exit by radio. The transaction id the exit
     * answers with is compared with the one this phone computed from the scanned transaction.
     */
    private fun sendByRadio() {
        val state = _uiState.value
        val decoded = state.decodedTx ?: return
        if (state.isSendingByRadio || state.isBroadcasting) return
        val exit = offgridSettings.exitId.value
        val payload = radioPayload(decoded)
        val problem = when {
            radioLink.state.value !is RadioState.Connected -> "Connect a radio on the Radio screen first."
            exit == null -> "Pick the exit on the Radio screen first."
            payload == null -> "Couldn't read this transaction."
            else -> null
        }
        if (problem != null || exit == null || payload == null) {
            _uiState.update { it.copy(radioResult = problem.orEmpty(), isRadioResultGood = false) }
            return
        }
        val (rawTx, txid) = payload
        _uiState.update { it.copy(isSendingByRadio = true, radioProgress = "Starting", radioResult = "") }
        viewModelScope.launch(ioDispatcher) {
            val network = runSuspendCatching { offgridSettings.network() }.getOrNull()
            if (network == null) {
                _uiState.update {
                    it.copy(
                        isSendingByRadio = false,
                        radioProgress = "",
                        radioResult = "Couldn't read this phone's bitcoin network setting.",
                        isRadioResultGood = false,
                    )
                }
                return@launch
            }
            val on = network.name.lowercase()
            radioLog.add("Sender: sending ${decoded.txid} (${rawTx.size} bytes, $on) to ${radioIdText(exit)}")
            val report = OffgridSender(radioLink, network).send(exit, rawTx, txid) { step ->
                val text = radioStepText(step)
                radioLog.add("Sender: $text")
                _uiState.update { it.copy(radioProgress = text) }
            }
            val text = radioReportText(report)
            radioLog.add("Sender: $text")
            if (report == OffgridSender.Report.ExitSaysSent) recordIfBuilt(decoded.rawHex)
            _uiState.update {
                it.copy(
                    isSendingByRadio = false,
                    radioProgress = "",
                    radioResult = text,
                    isRadioResultGood = report == OffgridSender.Report.ExitSaysSent,
                )
            }
        }
    }

    /** The raw transaction and its 32 byte id, or null when either cannot be read. */
    @OptIn(ExperimentalStdlibApi::class)
    private fun radioPayload(decoded: DecodedTransaction): Pair<ByteArray, ByteArray>? {
        val rawTx = runCatching { decoded.rawHex.hexToByteArray() }.getOrNull()
        val txid = runCatching { decoded.txid.hexToByteArray() }.getOrNull()
        return if (rawTx != null && txid?.size == OffgridCodec.TXID_BYTES) rawTx to txid else null
    }

    private fun openScanner() {
        scanErrorJob?.cancel()
        qrScanner.reset()
        _uiState.update {
            it.copy(
                isScannerVisible = true,
                scanProgress = 0f,
                scanError = "",
                decodedTx = null,
                broadcastResult = "",
            )
        }
    }

    private fun closeScanner() {
        scanErrorJob?.cancel()
        qrScanner.reset()
        _uiState.update { it.copy(isScannerVisible = false, scanProgress = 0f, scanError = "") }
    }

    private fun handleScannedFrame(payload: String) {
        val current = _uiState.value
        if (current.isDecoding || current.decodedTx != null || current.scanError.isNotEmpty()) return
        when (val state = qrScanner.ingest(payload)) {
            is ScanState.Idle -> Unit
            is ScanState.InProgress ->
                _uiState.update { it.copy(scanProgress = state.progress, scanError = "") }
            is ScanState.Error -> showScanError(state.reason)
            is ScanState.Complete -> decodePayload(state)
        }
    }

    private fun decodePayload(complete: ScanState.Complete) {
        _uiState.update { it.copy(isDecoding = true, scanError = "") }
        viewModelScope.launch(ioDispatcher) {
            transactionDecoder.decode(complete.payload, complete.transport)
                .onSuccess { decoded ->
                    notTheBuiltOne(decoded.rawHex)?.let { problem ->
                        showScanError(problem)
                        return@launch
                    }
                    _uiState.update {
                        // What a radio send said belongs to the transaction it was about.
                        it.copy(
                            decodedTx = decoded,
                            isScannerVisible = false,
                            isDecoding = false,
                            scanProgress = 0f,
                            radioProgress = "",
                            radioResult = "",
                            isRadioResultGood = false,
                        )
                    }
                }
                .onFailure { error ->
                    Log.e(TAG, "decode error: ${error.message}", error)
                    showScanError(error.message ?: "Couldn't decode the QR code")
                }
        }
    }

    /**
     * Null when nothing was built on this phone, or when [signedRawHex] is the built transaction
     * with its signatures; otherwise what differs. Every way to a transaction the app sends, the
     * scan and the pasted one, passes here first.
     */
    private fun notTheBuiltOne(signedRawHex: String): String? {
        val built = pending.built.value ?: return null
        val differences = BuiltMatch.differences(signedRawHex, built)
        if (differences.isEmpty()) return null
        return "This isn't the transaction built on this phone. " + differences.joinToString(" ") +
            " Nothing was sent. To send another one, tap Start over on the Send card first."
    }

    /**
     * After [signedRawHex] was sent: if it is the transaction built here, its coins are marked
     * spent in the wallet and the Send card starts over. A send that may or may not have gone
     * keeps it pending, so the same transaction can be sent again.
     */
    private suspend fun recordIfBuilt(signedRawHex: String) {
        val built = pending.built.value ?: return
        if (BuiltMatch.differences(signedRawHex, built).isNotEmpty()) return
        pending.descriptor?.let { wallet -> runSuspendCatching { onBuiltSent(wallet, signedRawHex) } }
        pending.clear()
    }

    private fun showScanError(reason: String) {
        scanErrorJob?.cancel()
        _uiState.update { it.copy(scanError = reason, scanProgress = 0f, isDecoding = false) }
        scanErrorJob = viewModelScope.launch {
            delay(SCAN_ERROR_COOLDOWN)
            qrScanner.reset()
            _uiState.update { it.copy(scanError = "", scanProgress = 0f) }
        }
    }

    private fun debouncedSearch() {
        searchJob?.cancel()
        searchJob = viewModelScope.launch(ioDispatcher) {
            delay(500.milliseconds)

            val txId = _uiState.value.transactionId.trim()

            if (txId.isEmpty()) {
                _uiState.update { it.copy(isSearchLoading = false, searchResult = null) }
                return@launch
            }

            if (!txId.matches(SEARCH_REGEX)) {
                _uiState.update {
                    it.copy(isSearchLoading = false, errorMessage = "Invalid transaction ID format")
                }
                return@launch
            }

            _uiState.update { it.copy(isSearchLoading = true) }

            florestaRpc.getTransaction(txId).collect { result ->
                result.onSuccess { data ->
                    Log.d(TAG, "getTransaction: success")
                    _uiState.update {
                        it.copy(searchResult = data, isSearchLoading = false)
                    }
                }.onFailure { error ->
                    Log.e(TAG, "getTransaction error: ${error.message}")
                    if (error.message == "Transaction not found") {
                        florestaRpc.getBlockchainInfo().collect { infoResult ->
                            infoResult.onSuccess { info ->
                                val syncPercent =
                                    (info.result.progress * PERCENTAGE_MULTIPLIER).toInt()
                                val msg = if (info.result.ibd) {
                                    "Node is still syncing ($syncPercent%)." +
                                        " Transaction may appear once the relevant block is processed."
                                } else {
                                    "Transaction not found"
                                }
                                _uiState.update {
                                    it.copy(errorMessage = msg, isSearchLoading = false, searchResult = null)
                                }
                            }.onFailure {
                                _uiState.update {
                                    it.copy(errorMessage = "Transaction not found", isSearchLoading = false, searchResult = null)
                                }
                            }
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                errorMessage = error.message ?: "Failed to fetch transaction",
                                isSearchLoading = false,
                                searchResult = null
                            )
                        }
                    }
                }
            }
        }
    }

    // The node accepts unsigned transactions (it has no UTXO set to check them against), so a
    // pasted one goes through the same signed-ness check as a scanned one.
    @OptIn(ExperimentalStdlibApi::class)
    private fun broadcastPasted(rawHex: String) {
        // Hex copied from a terminal or a chat often arrives wrapped across lines
        val hex = rawHex.filterNot { it.isWhitespace() }
        if (hex.isEmpty()) return
        if (!hex.matches(BROADCAST_REGEX) || hex.length % 2 != 0) {
            _uiState.update { it.copy(errorMessage = "Invalid hex format") }
            return
        }
        transactionDecoder.decode(hex.hexToByteArray(), ScanTransport.SINGLE)
            .onSuccess { decoded ->
                val problem = notTheBuiltOne(decoded.rawHex)
                if (problem != null) {
                    _uiState.update { it.copy(errorMessage = problem) }
                } else {
                    broadcastTransaction(decoded.rawHex, clearInput = true)
                }
            }
            .onFailure { error ->
                _uiState.update {
                    it.copy(errorMessage = error.message ?: "Couldn't read this transaction.")
                }
            }
    }

    private fun broadcastTransaction(rawHex: String, clearInput: Boolean) {
        // A second tap while the node call runs would send it again.
        if (_uiState.value.isBroadcasting) return
        val hex = rawHex.trim()
        if (hex.isEmpty()) return

        if (!hex.matches(BROADCAST_REGEX)) {
            _uiState.update { it.copy(errorMessage = "Invalid hex format") }
            return
        }

        _uiState.update { it.copy(isBroadcasting = true, broadcastResult = "") }

        viewModelScope.launch(ioDispatcher) {
            florestaRpc.sendRawTransaction(hex).collect { result ->
                result.onSuccess { data ->
                    Log.d(TAG, "broadcast: success")
                    recordIfBuilt(hex)
                    _uiState.update {
                        it.copy(
                            broadcastResult = data.result,
                            isBroadcasting = false,
                            decodedTx = null,
                            rawTxHex = if (clearInput) "" else it.rawTxHex,
                            radioProgress = "",
                            radioResult = "",
                            isRadioResultGood = false,
                        )
                    }
                }.onFailure { error ->
                    Log.e(TAG, "broadcast: failed")
                    _uiState.update {
                        it.copy(
                            errorMessage = error.message ?: "Failed to broadcast transaction",
                            isBroadcasting = false
                        )
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        searchJob?.cancel()
        scanErrorJob?.cancel()
    }

    companion object {
        private const val TAG = "TransactionViewModel"
        private const val PERCENTAGE_MULTIPLIER = 100
        private val SEARCH_REGEX = Regex("^[a-fA-F0-9]{64}$")
        private val BROADCAST_REGEX = Regex("^[a-fA-F0-9]+$")
        private val SCAN_ERROR_COOLDOWN = 10.seconds
    }
}
