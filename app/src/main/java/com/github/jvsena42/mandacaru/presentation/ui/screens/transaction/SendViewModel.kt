package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SendRefusal
import com.github.jvsena42.mandacaru.data.wallet.SendRequest
import com.github.jvsena42.mandacaru.data.wallet.SpendableCheck
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.WalletSummary
import com.github.jvsena42.mandacaru.data.wallet.bdkNetworkNamed
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.domain.wallet.parsePaymentText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.bitcoindevkit.Network

/**
 * Builds a transaction with no internet, from the coins the wallet saved while the phone's node
 * could see them, and holds it for the signer.
 */
class SendViewModel(
    private val descriptors: StateFlow<WalletDescriptorStatus>,
    private val preferences: PreferencesDataSource,
    /** The phone's own node's Electrum server, for example tcp://127.0.0.1:60601. */
    private val electrumUrl: suspend () -> String,
    private val isNodeRunning: () -> Boolean,
    /** This run started with no node (Sender only), so the node never answers. */
    private val isSenderOnly: suspend () -> Boolean,
    private val store: OfflineWalletStore,
    private val pending: PendingSend,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SendUiState(built = pending.built.value))
    val uiState = _uiState.asStateFlow()

    private var spendable: SpendableDescriptor? = null
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            descriptors.map { it.isKnown to it.descriptors }.distinctUntilChanged().collect { load() }
        }
        viewModelScope.launch {
            // Cleared once the transaction is sent: the card starts over and shows the coins left.
            pending.built.collect { built ->
                if (built == null && _uiState.value.built != null) {
                    _uiState.update { it.copy(built = null, isQrVisible = false) }
                    load()
                }
            }
        }
    }

    fun onAction(action: SendAction) {
        when (action) {
            SendAction.OnRefresh -> load()
            is SendAction.OnAddressChanged ->
                if (action.text.trim().startsWith("bitcoin:", ignoreCase = true)) {
                    onAction(SendAction.OnPaymentScanned(action.text))
                } else {
                    _uiState.update { it.copy(address = action.text, error = "") }
                }
            is SendAction.OnPaymentScanned -> {
                val payment = parsePaymentText(action.text)
                _uiState.update {
                    it.copy(
                        address = payment.address,
                        amount = payment.amountSats?.toString() ?: it.amount,
                        isSendAll = if (payment.amountSats != null) false else it.isSendAll,
                        error = "",
                    )
                }
            }
            is SendAction.OnAmountChanged -> _uiState.update { it.copy(amount = action.text.filter(Char::isDigit), error = "") }
            is SendAction.OnSendAllChanged -> _uiState.update { it.copy(isSendAll = action.on, error = "") }
            is SendAction.OnFeeRateChanged -> _uiState.update { it.copy(feeRate = action.text.filter(Char::isDigit), error = "") }
            SendAction.OnBuild -> build()
            SendAction.OnShowQr -> _uiState.update { it.copy(isQrVisible = it.built != null) }
            SendAction.OnDismissQr -> _uiState.update { it.copy(isQrVisible = false) }
            SendAction.OnStartOver -> {
                pending.clear()
                _uiState.update { it.copy(built = null, isQrVisible = false, error = "") }
            }
        }
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val status = descriptors.value
            val network = bdkNetworkNamed(
                runSuspendCatching { preferences.getString(PreferenceKeys.CURRENT_NETWORK, BITCOIN) }.getOrDefault(""),
            )
            val senderOnly = runSuspendCatching { isSenderOnly() }.getOrDefault(false)
            val wallet = when {
                network == null -> SendWallet.Unusable(SendWallet.Reason.OTHER_NETWORK)
                senderOnly -> savedDescriptor(network)?.let { pick(listOf(SpendableDescriptor.check(it, network))) }
                    ?: SendWallet.NoneSaved
                !status.isKnown -> SendWallet.Loading
                status.descriptors.isEmpty() -> SendWallet.NoWallet
                else -> pick(status.descriptors.map { SpendableDescriptor.check(it, network) })
            }
            spendable = (wallet as? SendWallet.Picked)?.descriptor
            val picked = spendable
            if (picked == null) {
                _uiState.update { it.copy(wallet = wallet, isSyncing = false, syncNote = "") }
                return@launch
            }
            if (!senderOnly) saveDescriptor(picked)
            val saved = store.summary(picked).getOrNull()
            val nodeUp = !senderOnly && isNodeRunning()
            _uiState.update {
                it.copy(
                    wallet = SendWallet.Ready(saved, picked.hasKeyOrigin),
                    isSyncing = nodeUp,
                    syncNote = if (nodeUp) "" else NOTE_NODE_OFF,
                )
            }
            if (!nodeUp) return@launch
            val url = runSuspendCatching { electrumUrl() }.getOrNull()
            val synced = url?.let { store.sync(picked, it) }
            val fresh = synced?.getOrNull()
            _uiState.update {
                it.copy(
                    wallet = SendWallet.Ready(fresh ?: saved, picked.hasKeyOrigin),
                    isSyncing = false,
                    syncNote = if (fresh != null) "" else NOTE_SYNC_FAILED + (synced?.exceptionOrNull()?.message?.let { m -> " ($m)" } ?: ""),
                )
            }
        }
    }

    private suspend fun savedLines(): List<String> =
        runSuspendCatching { preferences.getString(PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS, "") }
            .getOrDefault("")
            .lines()
            .filter { it.isNotBlank() }

    private suspend fun savedDescriptor(network: Network): String? =
        savedLines().firstOrNull { it.substringBefore(' ') == network.name }?.substringAfter(' ')

    // Remembered for Sender only runs, which have no node to list the wallet's descriptors.
    private suspend fun saveDescriptor(picked: SpendableDescriptor) {
        val line = picked.network.name + " " + picked.text
        val lines = savedLines()
        if (line in lines) return
        val kept = lines.filter { it.substringBefore(' ') != picked.network.name }
        runSuspendCatching {
            preferences.setString(PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS, (kept + line).joinToString("\n"))
        }
    }

    // The first wallet the app can spend from; if there is none, why the first one can't.
    private fun pick(checks: List<SpendableCheck>): SendWallet {
        checks.firstOrNull { it is SpendableCheck.Usable }?.let {
            return SendWallet.Picked((it as SpendableCheck.Usable).descriptor)
        }
        val reason = when {
            checks.any { it is SpendableCheck.NotSingleKey } -> SendWallet.Reason.NOT_SINGLE_KEY
            checks.any { it is SpendableCheck.NoChangePath } -> SendWallet.Reason.NO_CHANGE_PATH
            else -> SendWallet.Reason.OTHER_NETWORK
        }
        return SendWallet.Unusable(reason)
    }

    private fun build() {
        val state = _uiState.value
        val picked = spendable ?: return
        if (state.isBuilding) return
        val amount = if (state.isSendAll) null else state.amount.toLongOrNull()
        val feeRate = state.feeRate.toLongOrNull()
        val problem = when {
            state.address.isBlank() -> "Type, paste or scan the address to pay."
            !state.isSendAll && amount == null -> "Type the amount in sats, or pick send all."
            feeRate == null -> "Type the fee rate in sat/vB."
            else -> null
        }
        if (problem != null || feeRate == null) {
            _uiState.update { it.copy(error = problem.orEmpty()) }
            return
        }
        _uiState.update { it.copy(isBuilding = true, error = "") }
        viewModelScope.launch {
            store.build(picked, SendRequest(state.address, amount, feeRate))
                .onSuccess { built ->
                    pending.set(built, picked)
                    _uiState.update { it.copy(isBuilding = false, built = built) }
                }
                .onFailure { e ->
                    val text = if (e is SendRefusal) e.message.orEmpty() else "Couldn't build the transaction: ${e.message}"
                    _uiState.update { it.copy(isBuilding = false, error = text) }
                }
            // The change address the build used is saved, so refresh what the card shows.
            store.summary(picked).getOrNull()?.let { summary ->
                _uiState.update { it.copy(wallet = SendWallet.Ready(summary, picked.hasKeyOrigin)) }
            }
        }
    }

    private companion object {
        const val BITCOIN = "BITCOIN"
        const val NOTE_NODE_OFF =
            "This phone's node isn't running, so these are the coins the wallet saved before."
        const val NOTE_SYNC_FAILED =
            "Couldn't read the coins from this phone's node, so these are the coins the wallet saved before."
    }
}

data class SendUiState(
    val wallet: SendWallet = SendWallet.Loading,
    val isSyncing: Boolean = false,
    /** Why the coins shown may be old; empty when they are what the node has now. */
    val syncNote: String = "",
    val address: String = "",
    val amount: String = "",
    val isSendAll: Boolean = false,
    val feeRate: String = "",
    val isBuilding: Boolean = false,
    val error: String = "",
    val built: BuiltSend? = null,
    val isQrVisible: Boolean = false,
) {
    /**
     * Whether the card is worth showing. With no wallet it shows only where the app asks for one
     * ([needsDescriptor]): an exit phone never has a wallet and needs no card.
     */
    fun isShown(needsDescriptor: Boolean): Boolean = wallet != SendWallet.NoWallet || needsDescriptor

    /**
     * The fee is more than a tenth of what goes to the recipient, or the rate is above
     * [HIGH_FEE_RATE], which catches a typo on a large send where the share stays small.
     */
    val isFeeHigh: Boolean
        get() = built?.let { b ->
            val paid = b.outputs.filter { it.kind != OutputKind.CHANGE }.sumOf { it.sats }
            b.feeSats * FEE_SHARE_LIMIT > paid || b.feeRateSatPerVb > HIGH_FEE_RATE
        } ?: false

    private companion object {
        const val FEE_SHARE_LIMIT = 10
        const val HIGH_FEE_RATE = 100L
    }
}

sealed interface SendWallet {
    data object Loading : SendWallet

    /** No descriptor is loaded into the node yet. */
    data object NoWallet : SendWallet

    /** No node runs (Sender only) and no wallet was saved while one did. */
    data object NoneSaved : SendWallet

    data class Unusable(val reason: Reason) : SendWallet

    /** [summary] is null when the saved file could not be read. */
    data class Ready(val summary: WalletSummary?, val hasKeyOrigin: Boolean) : SendWallet

    /** Picked, not yet read; never shown. */
    data class Picked(val descriptor: SpendableDescriptor) : SendWallet

    enum class Reason { NOT_SINGLE_KEY, NO_CHANGE_PATH, OTHER_NETWORK }
}

sealed interface SendAction {
    data object OnRefresh : SendAction
    data class OnAddressChanged(val text: String) : SendAction
    data class OnPaymentScanned(val text: String) : SendAction
    data class OnAmountChanged(val text: String) : SendAction
    data class OnSendAllChanged(val on: Boolean) : SendAction
    data class OnFeeRateChanged(val text: String) : SendAction
    data object OnBuild : SendAction
    data object OnShowQr : SendAction
    data object OnDismissQr : SendAction
    data object OnStartOver : SendAction
}
