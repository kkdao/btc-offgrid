package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ConfirmAsker
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitCheck
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.ExitChecker
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.RadioHolds
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.Flow
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatch
import com.github.jvsena42.mandacaru.data.offgrid.PaymentWatchState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.data.wallet.BuiltMatch
import com.github.jvsena42.mandacaru.data.wallet.TENTHS
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.HistoryLine
import com.github.jvsena42.mandacaru.data.wallet.OfflineSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineWalletStore
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.ReadProgress
import com.github.jvsena42.mandacaru.data.wallet.ReceiveAddress
import com.github.jvsena42.mandacaru.data.wallet.SendRefusal
import com.github.jvsena42.mandacaru.data.wallet.scriptHexOf
import com.github.jvsena42.mandacaru.data.wallet.signedBytesAtMost
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker
import com.github.jvsena42.mandacaru.data.wallet.SendRequest
import com.github.jvsena42.mandacaru.data.wallet.SpendableCheck
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.SavedWallets
import com.github.jvsena42.mandacaru.data.wallet.WalletChoice
import com.github.jvsena42.mandacaru.data.wallet.WalletSummary
import com.github.jvsena42.mandacaru.data.wallet.bdkNetworkNamed
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.WalletDescriptorStatus
import com.github.jvsena42.mandacaru.domain.settings.TorMode
import com.github.jvsena42.mandacaru.domain.settings.getTorMode
import com.github.jvsena42.mandacaru.domain.wallet.parsePaymentText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.bitcoindevkit.Address
import org.bitcoindevkit.BlockHash
import org.bitcoindevkit.BlockId
import org.bitcoindevkit.Network
import org.bitcoindevkit.Psbt

/**
 * Builds a transaction with no internet, from the coins the wallet saved while the phone's node
 * could see them, and holds it for the signer.
 */
@Suppress("LongParameterList") // The rest are test hooks with a phone's defaults.
class SendViewModel(
    private val descriptors: StateFlow<WalletDescriptorStatus>,
    private val preferences: PreferencesDataSource,
    /** The node running on this phone, with its network and Electrum server; null when none runs. */
    private val runningNode: () -> RunningNode?,
    /** This run started with no node (Sender only), so the node never answers. */
    private val isSenderOnly: suspend () -> Boolean,
    private val store: OfflineWalletStore,
    private val pending: PendingSend,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    /** How long the card waits for the node to count as running; with no end on a phone. */
    private val nodeWaitLimit: Duration = Duration.INFINITE,
    /**
     * Reads a signet wallet's coins from ordinary signet nodes; null to read them from this
     * phone's node instead, as on other networks.
     */
    private val readFromPeers: (suspend (SpendableDescriptor, (ReadProgress) -> Unit) -> Result<WalletSummary>)? =
        { spendable, onProgress -> store.syncFromPeers(spendable, SIGNET_START, PEERS_LIMIT, onProgress) },
    /** True while the Wi-Fi only setting holds the app off the internet until Wi-Fi comes. */
    private val waitingForWifi: StateFlow<Boolean> = MutableStateFlow(false),
    /** The wallets kept on this phone, the one in use first. */
    private val wallets: SavedWallets = SavedWallets(preferences),
    /** The fee rates the picked exit last sent for this phone's network, or null. */
    private val exitRates: Flow<ExitFeeRates.Heard?> = flowOf(null),
    /** Asks the picked exit for its fee rates; shared with the Radio tab. Null for no radio. */
    private val exitChecker: ExitChecker? = null,
    /** True while a radio is connected and an exit is picked, so the exit can be asked. */
    private val canAskExit: Flow<Boolean> = flowOf(false),
    /** True while this phone is itself an exit: it picks no exit, so it is not told to. */
    private val isExit: Flow<Boolean> = flowOf(false),
    /** Asks the picked exit whether a send is in a block; null for no radio. */
    private val confirmAsker: ConfirmAsker? = null,
    /** The picked exit: what an exit said shows only while that exit is the one picked. */
    private val exitId: Flow<RadioId?> = flowOf(null),
    /** Whether this phone's radio is connected now. */
    private val isRadioConnected: Flow<Boolean> = flowOf(false),
    /** What keeps a send from going out although the radio is connected. */
    private val radioHolds: Flow<RadioHolds> = flowOf(RadioHolds()),
    /** Has the exit watch the receive addresses given out; null for no radio. */
    paymentWatch: PaymentWatch? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SendUiState(built = pending.built.value))
    val uiState = _uiState.asStateFlow()

    private val watching = WalletWatch(paymentWatch)

    private var spendable: SpendableDescriptor? = null
    // The wallet a build or speed it up runs for, until its draft is kept: the card stays on it.
    private var building: SpendableDescriptor? = null
    private var loadJob: Job? = null
    private var nodeWait: Job? = null
    // The exit picked now, so an answer from one picked before is never shown as this one's.
    @Volatile private var exitNow: RadioId? = null
    // The ask that owns the busy state; one left behind by an exit switch may still be ending.
    private var confirmToken: Any? = null
    private var confirmJob: Job? = null

    init {
        viewModelScope.launch {
            descriptors.map { it.isKnown to it.descriptors }.distinctUntilChanged().collect { load() }
        }
        viewModelScope.launch { exitRates.collect { heard -> _uiState.update { it.copy(exitRates = heard) } } }
        viewModelScope.launch { canAskExit.collect { can -> _uiState.update { it.copy(canAskExit = can) } } }
        viewModelScope.launch { isExit.collect { on -> _uiState.update { it.copy(isExit = on) } } }
        viewModelScope.launch { isRadioConnected.collect { on -> _uiState.update { it.copy(isRadioConnected = on) } } }
        viewModelScope.launch { radioHolds.collect { holds -> _uiState.update { it.copy(radioHolds = holds) } } }
        viewModelScope.launch { exitId.collect { exit -> _uiState.update { it.copy(isExitPicked = exit != null) } } }
        viewModelScope.launch { watching.changes.collect { _uiState.update { it.copy(watch = watching.shown(spendable)) } } }
        exitChecker?.let { checker ->
            viewModelScope.launch { checker.isChecking.collect { on -> _uiState.update { it.copy(isAskingExit = on) } } }
            viewModelScope.launch {
                combine(checker.last, exitId) { check, exit -> check?.takeIf { it.exitId == exit } }
                    .collect { check -> _uiState.update { it.copy(exitAskText = check?.text.orEmpty()) } }
            }
            viewModelScope.launch {
                // Through another radio the exit can be out of reach, so it has to answer again.
                combine(checker.last, exitId, checker.radioChanges) { check, exit, changes ->
                    check?.takeIf { it.exitId == exit && it.radioChanges == changes }
                }.collect { check -> _uiState.update { it.copy(exitCheck = check) } }
            }
        }
        exitChecker?.let { checker ->
            viewModelScope.launch {
                // A radio picked for this phone, or none: a question that left through the radio
                // before no longer holds the buttons, and a late answer to it is not shown.
                checker.radioChanges.drop(1).collect {
                    letGoOfQuestion()
                    _uiState.update { it.copy(askingConfirmTxid = null) }
                }
            }
        }
        viewModelScope.launch {
            // Another exit picked, or a new key accepted for this one: what it said about sends
            // before no longer shows.
            val keyAccepts = exitChecker?.keyAccepts ?: MutableStateFlow(emptyMap())
            combine(exitId, keyAccepts) { exit, accepts -> exit to accepts[exit] }.distinctUntilChanged().collect { (exit, _) ->
                exitNow = exit
                // An ask still waiting on the old exit no longer holds the buttons, so the new one
                // can be asked at once; whatever the old one hears or does later is dropped.
                letGoOfQuestion()
                _uiState.update { it.copy(confirmTexts = emptyMap(), askingConfirmTxid = null) }
            }
        }
        viewModelScope.launch {
            // A wallet loaded or removed in Settings shows here at once, Sender only included.
            wallets.version.drop(1).collect { load() }
        }
        viewModelScope.launch {
            pending.draft.collect { draft ->
                _uiState.update {
                    it.copy(
                        isSentNotRecorded = draft?.sentHex != null,
                        hold = draft?.hold,
                        isTooBigForRadio = draft != null && (signedBytesAtMost(draft) ?: 0) > TxChunker.MAX_TX_BYTES,
                        // The signer's QR only for a draft still to be signed.
                        isQrVisible = it.isQrVisible && draft?.hold == null && draft?.sentHex == null,
                    )
                }
            }
        }
        viewModelScope.launch {
            combine(pending.draft, pending.tried.all) { draft, tried -> tried.any { it.id == draft?.id } }
                .collect { maybe -> _uiState.update { it.copy(isMaybeSent = maybe) } }
        }
        viewModelScope.launch {
            // A scanned send was kept, forgotten or recorded: the coins and what the next build does may differ.
            pending.tried.all.drop(1).collect { if (pending.current() == null) showSaved() }
        }
        viewModelScope.launch {
            // Sent: the form no longer offers to pay the same again.
            pending.paid.collect { scripts -> _uiState.update { it.withoutPayee(scripts, spendable?.network) } }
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

    private fun askExit(action: SendAction.ExitAskAction) {
        when (action) {
            SendAction.OnAskExitRates -> exitChecker?.let { viewModelScope.launch { it.check() } }
            is SendAction.OnAskConfirmed -> askConfirmed(action.txid)
        }
    }

    private fun letGoOfQuestion() {
        confirmToken = null
        confirmJob?.cancel()
    }

    private fun askConfirmed(txid: String) {
        val asker = confirmAsker ?: return
        val askedExit = exitNow ?: return
        if (_uiState.value.askingConfirmTxid != null) return
        _uiState.update { it.copy(askingConfirmTxid = txid) }
        val token = Any()
        confirmToken = token
        // Read from the counts themselves: they move with the tap, the collectors above a moment later.
        val radio = exitChecker?.radioChanges?.value
        val key = exitChecker?.keyAccepts?.value?.get(askedExit)
        val isWanted = {
            confirmToken === token && exitChecker?.radioChanges?.value == radio &&
                exitChecker?.keyAccepts?.value?.get(askedExit) == key
        }
        confirmJob = viewModelScope.launch {
            val text = try {
                asker.ask(txid, askedExit, isWanted)
            } finally {
                if (confirmToken === token) _uiState.update { it.copy(askingConfirmTxid = null) }
            }
            if (text != null && isWanted()) {
                confirmToken = null
                _uiState.update { it.copy(confirmTexts = it.confirmTexts + (txid to text)) }
            }
        }
    }

    fun onAction(action: SendAction) {
        when (action) {
            SendAction.OnRefresh -> load(asked = true)
            is SendAction.WalletAction -> changeWallet(action)
            is SendAction.ReceiveAction -> onReceive(action)
            is SendAction.OnAddressChanged -> onAddressChanged(action.text)
            is SendAction.OnPaymentScanned -> onPaymentScanned(action.text)
            is SendAction.OnBump -> bump(action.txid, action.feeRate)
            // Kept as typed: a build refuses what isn't a whole number, rather than guessing.
            is SendAction.OnAmountChanged -> _uiState.update { it.copy(amount = action.text, error = "") }
            is SendAction.OnSendAllChanged -> _uiState.update { it.copy(isSendAll = action.on, error = "") }
            is SendAction.OnFeeRateChanged -> _uiState.update { it.copy(feeRate = action.text, error = "") }
            is SendAction.ExitAskAction -> askExit(action)
            SendAction.OnBuild -> build()
            is SendAction.OnPayAgain -> {
                _uiState.update { it.copy(payAgain = null) }
                if (action.yes) build(payAgain = true)
            }
            SendAction.OnShowQr -> _uiState.update { it.withQr(DRAFT_OTHER_NETWORK) }
            SendAction.OnDismissQr -> _uiState.update { it.copy(isQrVisible = false) }
            SendAction.OnStartOver -> startOver()
        }
    }

    private fun onPaymentScanned(text: String) {
        // A new payee starts with no amount: nothing typed for the last one carries over.
        val payment = parsePaymentText(text)
        _uiState.update {
            it.copy(
                address = payment.address,
                amount = payment.amountSats?.toString().orEmpty(),
                isSendAll = false,
                error = payment.problem.orEmpty(),
            )
        }
    }

    private fun startOver() {
        // A draft that can't be removed stays, with its buttons, rather than coming back later.
        val isSending = pending.isSending()
        val cleared = !isSending && pending.clear()
        _uiState.update {
            when {
                cleared -> it.copy(built = null, isQrVisible = false, error = "")
                isSending -> it.copy(error = SENDING)
                else -> it.copy(error = NOT_CLEARED)
            }
        }
        // The card goes back to the wallet in use now, which may have changed while it waited.
        if (cleared) load()
    }

    /**
     * Builds the waiting send [txid] again at the fee rate typed, for the signer, as a draft
     * like any build: the signer signs it, and it is sent and recorded the same way.
     */
    private fun bump(txid: String, feeRateText: String) {
        val picked = spendable ?: return
        if (_uiState.value.isBuilding) return
        if (draftWaits()) return
        val feeRate = feeRateTenths(feeRateText)
        if (feeRate == null) {
            _uiState.update { it.copy(bumpError = FEE_RATE_FORMAT, bumpTxid = txid) }
            return
        }
        _uiState.update { it.copy(isBuilding = true, error = "", bumpError = "", bumpTxid = txid) }
        building = picked
        viewModelScope.launch { keepBuilt(picked, store.bump(picked, txid, feeRate), isBump = true) }
    }

    private fun onAddressChanged(text: String) {
        if (text.trim().startsWith("bitcoin:", ignoreCase = true)) {
            onAction(SendAction.OnPaymentScanned(text))
            return
        }
        _uiState.update {
            if (isAnotherPayee(it.address, text)) {
                it.copy(address = text, amount = "", isSendAll = false, error = "")
            } else {
                it.copy(address = text, error = "")
            }
        }
    }

    /**
     * Shows the wallet in use and reads its coins. [asked] is a tap on Read the coins again: a
     * Sender only phone reads signet coins only then, as it is usually offline.
     */
    private fun load(asked: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val status = descriptors.value
            val network = bdkNetworkNamed(
                runSuspendCatching { preferences.getString(PreferenceKeys.CURRENT_NETWORK, BITCOIN) }.getOrDefault(""),
            )
            val senderOnly = runSuspendCatching { isSenderOnly() }.getOrDefault(false)
            retryRecording()
            checkRestoredDraft()
            // The node lists the descriptors of the network it runs, which may not be the one picked.
            val node = if (senderOnly) null else runningNode()
            if (!senderOnly && node == null) waitForNode()
            if (network != null && node?.network == network.name && status.isKnown) {
                // Wallets loaded into the node before the app kept its own list; usable ones first.
                val usableFirst = status.descriptors.sortedBy { SpendableDescriptor.check(it, network) !is SpendableCheck.Usable }
                wallets.importOnce(network, usableFirst.map { keptText(it, network) })
            }
            val kept = network?.let { wallets.list(it) }
            // A waiting draft, or a build still running, keeps its wallet in use whatever the list
            // says now, on whatever network it was built: the card shows the coins and name of the
            // wallet whose coins it spends. One of another network is held from the signer below.
            val draftWallet = pending.current()?.wallet ?: building
            val wallet = walletToShow(network, draftWallet, kept, senderOnly, node, status)
            val picked = (wallet as? SendWallet.Picked)?.descriptor
            val drafted = picked?.takeIf { draftWallet != null }
            val listed = kept.orEmpty().mapIndexed { i, text ->
                WalletChoice.of(text, network, isInUse = if (drafted != null) text == drafted.text else i == 0)
            }
            // A draft's wallet no longer in the list is still named, with its warnings.
            val choices = if (drafted != null && listed.none { it.isInUse }) {
                listOf(WalletChoice.of(drafted.text, drafted.network, isInUse = true)) + listed
            } else {
                listed
            }
            if (picked != spendable) _uiState.update { it.copy(receive = null, receiveWallet = null) }
            spendable = picked
            _uiState.update { it.copy(watch = watching.shown(picked)) }
            val otherNetwork = network != null && picked != null && picked.network != network
            _uiState.update {
                it.copy(
                    isDraftOtherNetwork = otherNetwork,
                    isQrVisible = it.isQrVisible && !otherNetwork,
                )
            }
            if (picked == null) {
                _uiState.update { it.copy(wallet = wallet, wallets = choices, history = emptyList(), isSyncing = false, syncNote = "") }
            } else {
                _uiState.update { it.copy(wallets = choices) }
                readCoins(picked, node, senderOnly, asked)
            }
        }
    }

    // The wallet the card shows: a waiting draft's, else the first kept, else why there is none.
    private suspend fun walletToShow(
        network: Network?,
        draftWallet: SpendableDescriptor?,
        kept: List<String>?,
        senderOnly: Boolean,
        node: RunningNode?,
        status: WalletDescriptorStatus,
    ): SendWallet {
        return when {
            network == null -> SendWallet.Unusable(SendWallet.Reason.OTHER_NETWORK)
            draftWallet != null -> SendWallet.Picked(draftWallet)
            kept == null -> SendWallet.SavedUnreadable
            kept.isNotEmpty() -> pick(listOf(SpendableDescriptor.check(kept.first(), network)))
            senderOnly -> SendWallet.NoneSaved
            // Once the node's wallets were copied in, an empty list means the user removed
            // them: the node's copy doesn't put one back.
            wallets.imported(network) != false -> SendWallet.NoWallet
            node != null && node.network != network.name -> SendWallet.Unusable(SendWallet.Reason.NODE_OTHER_NETWORK)
            !status.isKnown -> SendWallet.Loading
            // Its descriptors are copied in once the node counts as running; until then the
            // card shows what its first usable one saved.
            status.descriptors.isNotEmpty() -> pick(status.descriptors.map { SpendableDescriptor.check(it, network) })
            else -> SendWallet.NoWallet
        }
    }

    /**
     * Puts another kept wallet in use, or removes one, then shows the one in use. Refused while
     * a built transaction waits: it spends the coins of the wallet it was built from.
     */
    private fun changeWallet(action: SendAction.WalletAction) {
        viewModelScope.launch {
            val state = _uiState.value
            if (pending.current() != null || state.built != null || state.isBuilding) {
                _uiState.update { it.copy(error = WALLET_BUSY) }
                return@launch
            }
            val network = bdkNetworkNamed(
                runSuspendCatching { preferences.getString(PreferenceKeys.CURRENT_NETWORK, BITCOIN) }.getOrDefault(""),
            ) ?: return@launch
            val changed = when (action) {
                is SendAction.OnUseWallet -> wallets.use(network, action.descriptor)
                is SendAction.OnRemoveWallet -> wallets.remove(network, action.descriptor)
                    .also { isRemoved -> if (isRemoved) watching.forget(action.descriptor, network) }
            }
            if (!changed) {
                _uiState.update { it.copy(error = WALLET_NOT_CHANGED) }
                return@launch
            }
            _uiState.update { it.copy(error = "") }
            load()
        }
    }

    // Hides the receive address, or shows the wallet in use's next unpaid receive address, shown with its key and number so the
    // signer can confirm the address is its own.
    private fun onReceive(action: SendAction.ReceiveAction) {
        if (action == SendAction.OnDismissReceive) {
            _uiState.update { it.copy(receive = null) }
            return
        }
        if (action is SendAction.OnWatchWanted) {
            val (wallet, address) = spendable to _uiState.value.receive?.address
            viewModelScope.launch { watching.setWanted(action.isWanted, wallet, address) }
            return
        }
        val picked = spendable ?: return
        if (_uiState.value.isReceiveWaiting) return
        _uiState.update { it.copy(isReceiveWaiting = true) }
        viewModelScope.launch {
            val address = store.receiveAddress(picked, watching.paid(picked))
            // Before it shows, so that the page never says it is not waited for.
            if (spendable == picked) address.onSuccess { watching.watch(picked, it.address) }
            // Another wallet put in use meanwhile: its name must not be shown beside this address.
            if (spendable != picked) {
                _uiState.update { it.copy(isReceiveWaiting = false) }
                return@launch
            }
            val from = WalletChoice.of(picked.text, picked.network, isInUse = true)
            _uiState.update { state ->
                address.fold(
                    onSuccess = { state.copy(receive = it, receiveWallet = from, error = "", isReceiveWaiting = false) },
                    onFailure = { e ->
                        state.copy(
                            error = RECEIVE_FAILED + (e.message?.let { m -> " ($m)" }.orEmpty()),
                            isReceiveWaiting = false,
                        )
                    },
                )
            }
        }
    }

    // The descriptor as the app keeps it: written the same way whoever gave it, so one wallet
    // is kept once.
    private fun keptText(descriptor: String, network: Network): String =
        (SpendableDescriptor.check(descriptor, network) as? SpendableCheck.Usable)?.descriptor?.text ?: descriptor

    /**
     * The node may answer for its descriptors before it counts as running: once it does, the
     * card reads again, so it syncs and remembers the wallet with no tap. It waits as long as
     * the card is there ([nodeWaitLimit]), however long the node takes to start.
     */
    private fun waitForNode() {
        if (nodeWait?.isActive == true) return
        nodeWait = viewModelScope.launch {
            var waited = Duration.ZERO
            while (runningNode() == null) {
                if (waited >= nodeWaitLimit) return@launch
                delay(NODE_WAIT)
                waited += NODE_WAIT
            }
            load()
        }
    }

    /**
     * Records a sent transaction whose coins couldn't be marked spent when it went, kept with
     * its draft; the draft is cleared once that works.
     */
    private suspend fun retryRecording() {
        // A send still under way records it itself; trying here too would record it twice.
        if (pending.isSending()) return
        val draft = pending.current() ?: return
        val sentHex = draft.sentHex ?: return
        val problem = when {
            BuiltMatch.differences(sentHex, draft.built, draft.wallet).isNotEmpty() -> RECORD_NOT_THIS_ONE
            store.applySent(draft.wallet, sentHex, nowSeconds()).isFailure -> RECORD_FAILED
            // Already gone: the send that went recorded it and cleared it first.
            !pending.clear(draft) && pending.current()?.id == draft.id -> NOT_CLEARED
            else -> return
        }
        _uiState.update { it.copy(error = problem) }
    }

    /**
     * A pending draft is described again from its PSBT with its own wallet open, when the card
     * loads and again after each read of the coins: it must spend only that wallet's unspent
     * coins, as the PSBT states them, none a new build would leave out for now, and show the
     * same outputs, change included. The fee rate is worked out again and shown. One that
     * doesn't agree is removed, as what it shows can't be trusted, or held from sending if it
     * can't be; one that can't be checked is held until a check passes. A sent one is checked
     * by [retryRecording] instead: its coins are spent. Each outcome applies only if the draft
     * is still pending and unsent: a send while the check ran wins.
     */
    private suspend fun checkRestoredDraft() {
        val draft = pending.current()?.takeIf { it.sentHex == null && it.hold != PendingSend.Hold.RECEIPT_UNREADABLE }
            ?: return
        val described = store.withWallet(draft.wallet) { wallet, _ ->
            Psbt(draft.built.psbtBase64).use { psbt ->
                val replaces = draft.built.replacesTxid
                // One that says it replaces a waiting send must still do so, in full.
                val usable = OfflineSend.spendsOnlyOwnCoins(psbt, wallet, replaces) && !OfflineSend.spendsHeldCoin(psbt, wallet) &&
                    (replaces == null || OfflineSend.replacesFaithfully(psbt, wallet, replaces))
                if (usable) OfflineSend.describe(psbt, wallet, draft.wallet.network).copy(replacesTxid = replaces) else null
            }
        }
        val again = described.getOrNull()
        // Worked out before it is cleared: clearing loads the card again, which ends this.
        val why = goneText(draft)
        val isTold = why == DRAFT_WENT
        when {
            described.isFailure -> pending.hold(draft, PendingSend.Hold.UNCHECKED)
            again != null && again == draft.built.copy(feeRateSatPerVb = again.feeRateSatPerVb) -> {
                if (pending.hold(draft, null)) showFeeRate(draft, again)
            }
            pending.clearUnsent(draft) -> {
                if (isTold) pending.tried.remove(draft.id)
                _uiState.update {
                    val now = it.copy(built = null, isQrVisible = false, error = why)
                    // It may have paid them already: the form doesn't offer the same payment again.
                    if (why == DRAFT_MISMATCH) now else now.copy(address = "", amount = "", isSendAll = false)
                }
            }
            else -> pending.hold(draft, PendingSend.Hold.MISMATCH)
        }
    }

    // Why a draft that no longer matches its wallet was removed. One that may have gone out is never
    // told to be built again: the wallet may have just read it as sent.
    private suspend fun goneText(draft: PendingSend.Draft): String {
        val tried = pending.tried.all.value.firstOrNull { it.id == draft.id } ?: return DRAFT_MISMATCH
        val isInWallet = store.history(draft.wallet).getOrNull().orEmpty().any { it.txid in tried.txids }
        return if (isInWallet) DRAFT_WENT else DRAFT_MAYBE_WENT
    }

    // The same draft, its fee rate worked out by this version: shown under the same id, saved
    // if it can be (the old rate in the saved copy is worked out again on the next load).
    private fun showFeeRate(draft: PendingSend.Draft, again: BuiltSend) {
        if (again.feeRateSatPerVb == draft.built.feeRateSatPerVb) return
        pending.replaceBuilt(draft, again)
        _uiState.update { if (it.built == draft.built) it.copy(built = again) else it }
    }

    /**
     * Says when a send that may have gone did go, as [picked]'s wallet now shows, and takes its
     * payee and amount off the form: what was left there after Start over would pay it again.
     * Told once; until then no build runs ([SendRefusal.LastWent]).
     */
    private suspend fun tellWent(picked: SpendableDescriptor) {
        // One that can't go any more holds no later payment up.
        store.overtaken(picked).filter { it.id != pending.current()?.id }.forEach { pending.tried.remove(it.id) }
        val went = store.wentOut(picked).filter { it.id != pending.current()?.id }
        if (went.isEmpty() || spendable != picked) return
        _uiState.update {
            it.withoutPayee(went.flatMap { send -> send.pays }, picked.network).copy(error = SendRefusal.LastWent().message.orEmpty())
        }
        went.forEach { pending.tried.remove(it.id) }
    }

    // What the wallet in use holds now, read from its file.
    private suspend fun showSaved() {
        val picked = spendable ?: return
        val replaces = store.replacesTried(picked)
        val summary = store.summary(picked).getOrNull() ?: return
        val history = store.history(picked).getOrNull() ?: return
        if (spendable != picked) return
        _uiState.update {
            val ready = it.wallet as? SendWallet.Ready ?: return@update it
            it.copy(isReplacingTried = replaces, history = history, wallet = ready.copy(summary = summary))
        }
    }

    /**
     * Shows the coins [picked] saved, then reads them again: on signet with [readFromPeers] from
     * ordinary nodes, as this phone's node can't count on signet's few proof servers to sync;
     * on other networks from
     * [node], the node running on this phone, if it runs on the wallet's network. A Sender only
     * run reads signet coins only when [asked], and other networks' never.
     */
    private suspend fun readCoins(picked: SpendableDescriptor, node: RunningNode?, senderOnly: Boolean, asked: Boolean) {
        val peers = readFromPeers.takeIf { picked.network == Network.SIGNET && (!senderOnly || asked) }
        val fromPeers = peers != null
        // Only a node on the wallet's own network is asked, at the address it was started with,
        // and only its listing is remembered for Sender only runs.
        val nodeUp = node != null && node.network == picked.network.name && node.electrumAddress.isNotEmpty()
        val reading = fromPeers || nodeUp
        val saved = store.summary(picked).getOrNull()
        val readAt = wallets.readAt(picked.fileKey)
        // With nothing read yet, the card already says to read the coins: no "saved before".
        val offNote = notReadingNote(senderOnly, picked.network, node).takeUnless { saved == null && it == NOTE_TAP_TO_READ }.orEmpty()
        val savedHistory = store.history(picked).getOrNull().orEmpty()
        tellWent(picked)
        val replaces = store.replacesTried(picked)
        _uiState.update {
            it.copy(
                isReplacingTried = replaces,
                wallet = SendWallet.Ready(saved, picked.hasKeyOrigin, readAt),
                history = savedHistory,
                isSyncing = reading,
                readProgress = null,
                syncNote = if (reading) "" else offNote,
            )
        }
        if (!reading) return
        val synced = readNow(picked, peers, node)
        val now = nowSeconds()
        if (synced.isSuccess) {
            wallets.markRead(picked.fileKey, now)
            tellWent(picked)
        }
        val fresh = synced.getOrNull()
        val freshHistory = if (fresh != null) store.history(picked).getOrNull().orEmpty() else savedHistory
        val stillReplaces = store.replacesTried(picked)
        val failed = synced.exceptionOrNull()?.message?.let { m -> " ($m)" }.orEmpty()
        val failNote = if (fromPeers) NOTE_PEERS_FAILED else NOTE_SYNC_FAILED
        _uiState.update {
            it.copy(
                wallet = SendWallet.Ready(fresh ?: saved, picked.hasKeyOrigin, if (fresh != null) now else readAt),
                history = freshHistory,
                isReplacingTried = stillReplaces,
                isSyncing = false,
                readProgress = null,
                syncNote = if (fresh != null) "" else failNote + failed,
            )
        }
        // The read may show a coin of the draft spent by now, or still waiting for a block.
        if (fresh != null) checkRestoredDraft()
    }

    private suspend fun readNow(
        picked: SpendableDescriptor,
        peers: (suspend (SpendableDescriptor, (ReadProgress) -> Unit) -> Result<WalletSummary>)?,
        node: RunningNode?,
    ): Result<WalletSummary> = when {
        peers == null -> store.sync(picked, "tcp://${node?.electrumAddress}")
        else -> peersBlocked()?.let { Result.failure(IllegalStateException(it)) }
            ?: peers(picked) { progress -> _uiState.update { it.copy(readProgress = progress) } }
    }

    // Why the coins shown weren't read now.
    private fun notReadingNote(senderOnly: Boolean, network: Network, node: RunningNode?): String = when {
        senderOnly && network == Network.SIGNET -> NOTE_TAP_TO_READ
        node == null -> NOTE_NODE_OFF
        else -> NOTE_NODE_OTHER_NETWORK
    }

    // Why the read from peers can't go now, or null. It doesn't go through Tor, and with Wi-Fi only
    // set it waits for Wi-Fi, as the app isn't held off mobile data before then.
    private suspend fun peersBlocked(): String? {
        if (withTimeoutOrNull(WIFI_WAIT) { waitingForWifi.first { !it } } == null) return NO_WIFI
        // Read after the wait, so a Tor setting changed meanwhile counts.
        return when (runSuspendCatching { preferences.getTorMode() }.getOrNull()) {
            null -> TOR_UNREAD
            TorMode.ALL -> TOR_ALL_PEERS
            else -> null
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

    private fun build(payAgain: Boolean = false) {
        val state = _uiState.value
        val picked = spendable ?: return
        if (state.isBuilding) return
        if (draftWaits()) return
        val amount = if (state.isSendAll) null else wholeNumber(state.amount)
        val feeRate = feeRateTenths(state.feeRate)
        val problem = when {
            state.address.isBlank() -> "Type, paste or scan the address to pay."
            !state.isSendAll && amount == null -> "Type the amount as a whole number of sats, or pick send all."
            feeRate == null -> FEE_RATE_FORMAT
            else -> null
        }
        if (problem != null || feeRate == null) {
            _uiState.update { it.copy(error = problem.orEmpty()) }
            return
        }
        _uiState.update { it.copy(isBuilding = true, error = "", bumpError = "") }
        building = picked
        viewModelScope.launch { keepBuilt(picked, store.build(picked, SendRequest(state.address, amount, feeRate, payAgain))) }
    }

    // A draft still to be sent or recorded is never replaced by a new build: its receipt is
    // what records the send once it goes.
    private fun draftWaits(): Boolean {
        if (pending.current() == null) return false
        _uiState.update { it.copy(error = SENDING_OR_START_OVER) }
        return true
    }

    private suspend fun keepBuilt(picked: SpendableDescriptor, result: Result<BuiltSend>, isBump: Boolean = false) {
        result
            .onSuccess { built ->
                // Not kept means not checked after a restart, so it isn't offered to the signer.
                pending.setIfNone(built, picked)
                    .onSuccess { _uiState.update { it.copy(isBuilding = false, built = built) } }
                    .onFailure { e ->
                        _uiState.update { it.copy(isBuilding = false, error = "$NOT_KEPT (${e.message})") }
                    }
            }
            .onFailure { e ->
                if (e is SendRefusal.LastWent) tellWent(picked)
                if (e is SendRefusal.MayPayTwice) {
                    // Asked in a dialog of its own: the form keeps what was typed.
                    _uiState.update { it.copy(isBuilding = false, payAgain = PayAgain(e.earlierTxid)) }
                    return@onFailure
                }
                val text = if (e is SendRefusal) e.message.orEmpty() else "Couldn't build the transaction: ${e.message}"
                // A speed up's refusal shows by its own button, not under the send form.
                _uiState.update { if (isBump) it.copy(isBuilding = false, bumpError = text) else it.copy(isBuilding = false, error = text) }
            }
        building = null
        // The change address the build used is saved, so refresh what the card shows.
        store.summary(picked).getOrNull()?.takeIf { spendable == picked }?.let { summary ->
            _uiState.update {
                val readAt = (it.wallet as? SendWallet.Ready)?.readAt
                it.copy(wallet = SendWallet.Ready(summary, picked.hasKeyOrigin, readAt))
            }
        }
    }

    /**
     * Another payee: the field cleared, pasted over, or a whole address edited. Its amount and
     * send all start empty, whatever the two share. The same text again, spaces aside, or an
     * address that pays the same script (an address in capitals), is the same payee.
     */
    private fun isAnotherPayee(old: String, text: String): Boolean {
        val oldScript = scriptOf(old)
        val isSame = text.trim() == old.trim() || (oldScript != null && oldScript.contentEquals(scriptOf(text)))
        return !isSame && (text.isEmpty() || isAddress(old) || (!text.startsWith(old) && !old.startsWith(text)))
    }

    private companion object {
        const val FEE_RATE_FORMAT = "Type the fee rate in sat/vB with at most one decimal, like 1, 2.5 or 0.1."
        const val BITCOIN = "BITCOIN"
        const val NOTE_NODE_OTHER_NETWORK =
            "This phone's node runs on another network than the one picked in Settings, so these are the" +
                " coins the wallet saved before. Restart the node to read them again."
        const val NOTE_TAP_TO_READ =
            "These are the coins this phone saved before. To read them again, connect to Wi-Fi and tap Read the coins again."
        const val RECEIVE_FAILED = "Couldn't get a receive address from the wallet on this phone."
        const val DRAFT_OTHER_NETWORK =
            "This transaction was built on another network than the one picked in Settings. Pick that network to sign it, or start over."
        const val SENDING_OR_START_OVER = "Send or start over the built transaction before building another."
        const val WALLET_BUSY = "Send or start over the built transaction before changing the wallet."
        const val WALLET_NOT_CHANGED = "Couldn't change the wallets kept on this phone. Try again."
        const val NOT_KEPT =
            "Couldn't save the built transaction on this phone, so it isn't shown for signing. Try again"
        const val MILLIS_PER_SECOND = 1000L
        val NODE_WAIT = 5.seconds
        const val RECORD_NOT_THIS_ONE =
            "The saved sent transaction isn't the one built here, so it wasn't recorded. Read the coins again while online."
        const val RECORD_FAILED =
            "The wallet on this phone still couldn't mark the sent transaction's coins spent. Tap Read the coins again to try again."
        const val DRAFT_MISMATCH =
            "The saved built transaction didn't match this wallet, so it was removed. Build it again."
        const val DRAFT_WENT =
            "The built transaction was sent: it is in the recent transactions now. Don't send it again."
        const val DRAFT_MAYBE_WENT =
            "The built transaction no longer matches this wallet's coins, so it was removed. It may have been sent:" +
                " look in the recent transactions before you pay again."
        const val SENDING = "It is being sent now. Start over once that send has ended."
        const val NOT_CLEARED =
            "Couldn't remove the saved copy of the built transaction; it may come back after a restart."
        const val NOTE_NODE_OFF =
            "This phone's node isn't running, so these are the coins the wallet saved before."
        const val NOTE_SYNC_FAILED =
            "Couldn't read the coins from this phone's node, so these are the coins the wallet saved before."
        const val NOTE_PEERS_FAILED =
            "Couldn't read the coins from the network's nodes, so these are the coins the wallet saved before."
        const val TOR_ALL_PEERS = "Tor for every peer is on, and this read doesn't go through Tor"
        const val TOR_UNREAD = "Couldn't read the Tor setting, and this read doesn't go through Tor"
        const val NO_WIFI = "No Wi-Fi, and mobile data is off in Settings"
        val WIFI_WAIT = 20.seconds
        // A first read on a phone can take several passes over the same blocks.
        val PEERS_LIMIT = 30.minutes

        // Floresta 0.9.1's own signet checkpoint (chainparams.rs, assume-valid and assume-utreexo):
        // a first read from signet nodes starts there, so coins received before it aren't found.
        val SIGNET_START = BlockId(
            296_870u,
            BlockHash.fromString("000000068d38e9cfa53268a08b32dab55118a58e5212729b016ee3c9c66387a6"),
        )
    }
}

data class SendUiState(
    val wallet: SendWallet = SendWallet.Loading,
    /** The wallets kept on this phone for the picked network, the one in use first. */
    val wallets: List<WalletChoice> = emptyList(),
    val isSyncing: Boolean = false,
    /** The receive address on show; null when none is. */
    val receive: ReceiveAddress? = null,
    /** A waiting draft was built on another network than the one picked: not offered to the signer. */
    val isDraftOtherNetwork: Boolean = false,
    /** The wallet [receive] comes from, named on the sheet. */
    val receiveWallet: WalletChoice? = null,
    /** What the exit watches for the wallet in use. */
    val watch: PaymentWatchState = PaymentWatchState(),
    // Receive was tapped and waits for the wallet, which a coin read holds until it ends.
    val isReceiveWaiting: Boolean = false,
    /** The wallet's transactions as last read, waiting ones first. */
    val history: List<HistoryLine> = emptyList(),
    /** How far a read from the network's nodes is; null when none reports. */
    val readProgress: ReadProgress? = null,
    /** Why the coins shown may be old; empty when they are what the node has now. */
    val syncNote: String = "",
    val address: String = "",
    val amount: String = "",
    val isSendAll: Boolean = false,
    val feeRate: String = "",
    /** The fee rates the picked exit last sent, offered beside the fee rate field; null for none. */
    val exitRates: ExitFeeRates.Heard? = null,
    /** A radio is connected and an exit picked: the form offers to ask it for fee rates. */
    val canAskExit: Boolean = false,
    /** This phone is itself an exit, so it has no exit to pick or ask. */
    val isExit: Boolean = false,
    val isAskingExit: Boolean = false,
    /** What the exit said when last asked, "" for nothing yet. */
    val exitAskText: String = "",
    /** The last check of the exit picked now, through the radio picked now, or null. */
    val exitCheck: ExitCheck? = null,
    val isRadioConnected: Boolean = false,
    val radioHolds: RadioHolds = RadioHolds(),
    val isExitPicked: Boolean = false,
    /** The send being asked about by radio, one at a time, or null. */
    val askingConfirmTxid: String? = null,
    /** What the exit said about each send asked about, by txid. */
    val confirmTexts: Map<String, String> = emptyMap(),
    val isBuilding: Boolean = false,
    /** The build would pay an address an earlier send may still pay too: asked before it is made. */
    val payAgain: PayAgain? = null,
    val error: String = "",
    /** Why the last speed up of [bumpTxid] built nothing; shown by its button. */
    val bumpError: String = "",
    val bumpTxid: String? = null,
    val built: BuiltSend? = null,
    /** [built] was sent, but the wallet hasn't marked its coins spent yet: no new send of it. */
    val isSentNotRecorded: Boolean = false,
    /** [built] left this phone, or may have, with no word that it went. */
    val isMaybeSent: Boolean = false,
    /** A send started over may have gone out: the next build spends one of its coins, so only one can go through. */
    val isReplacingTried: Boolean = false,
    /** Why [built] can't be shown to the signer or sent now, or null. */
    val hold: PendingSend.Hold? = null,
    val isQrVisible: Boolean = false,
    /** [built] may be too big for the radio once signed: told before it is signed. */
    val isTooBigForRadio: Boolean = false,
) {
    /**
     * Whether the card is worth showing. With no wallet it shows only where the app asks for one
     * ([needsDescriptor]): an exit phone never has a wallet and needs no card.
     */
    fun isShown(needsDescriptor: Boolean): Boolean = built != null || wallet != SendWallet.NoWallet || needsDescriptor

    /** With the signer's QR on show, when [built] may be signed now; else [otherNetwork] says why not. */
    fun withQr(otherNetwork: String): SendUiState =
        if (isDraftOtherNetwork) {
            copy(isQrVisible = false, error = otherNetwork)
        } else {
            copy(isQrVisible = built != null && hold == null && !isSentNotRecorded)
        }

    /** The rate is above [HIGH_FEE_RATE]: most likely a typo, worth a warning. */
    val isFeeRateHigh: Boolean
        get() = built?.let { it.feeRateSatPerVb > HIGH_FEE_RATE } ?: false

    /**
     * The fee as a whole percent of what is paid out, when it is more than a tenth: normal for a
     * small send, as the fee follows the size, so said plainly rather than as a warning. Null otherwise.
     */
    val feeSharePercent: Long?
        get() = built?.let { b ->
            val paid = b.outputs.filter { it.kind != OutputKind.CHANGE }.sumOf { it.sats }
            if (paid > 0 && b.feeSats * FEE_SHARE_LIMIT > paid) (b.feeSats * PERCENT + paid / 2) / paid else null
        }

    private companion object {
        const val FEE_SHARE_LIMIT = 10
        const val HIGH_FEE_RATE = 100L
        const val PERCENT = 100L
    }
}

sealed interface SendWallet {
    data object Loading : SendWallet

    /** No descriptor is loaded into the node yet. */
    data object NoWallet : SendWallet

    /** No node runs (Sender only) and no wallet was saved while one did. */
    data object NoneSaved : SendWallet

    /** No node runs (Sender only) and the saved wallets couldn't be read; not the same as none. */
    data object SavedUnreadable : SendWallet

    data class Unusable(val reason: Reason) : SendWallet

    /** [summary] is null when the saved file could not be read. */
    /** [readAt] is when the coins were last read, in seconds; null when never on this phone. */
    data class Ready(val summary: WalletSummary?, val hasKeyOrigin: Boolean, val readAt: Long? = null) : SendWallet

    /** Picked, not yet read; never shown. */
    data class Picked(val descriptor: SpendableDescriptor) : SendWallet

    enum class Reason { NOT_SINGLE_KEY, NO_CHANGE_PATH, OTHER_NETWORK, NODE_OTHER_NETWORK }
}

sealed interface SendAction {
    data object OnRefresh : SendAction

    /** Build the waiting send [txid] again at the fee rate [feeRate], as typed. */
    data class OnBump(val txid: String, val feeRate: String) : SendAction
    /** Showing or hiding the receive address. */
    sealed interface ReceiveAction : SendAction
    data object OnShowReceive : ReceiveAction
    data object OnDismissReceive : ReceiveAction

    /** Whether to be told by the exit when an address given out is paid. */
    data class OnWatchWanted(val isWanted: Boolean) : ReceiveAction

    /** A change to the wallets kept on this phone. */
    sealed interface WalletAction : SendAction

    /** Puts this kept wallet in use. */
    data class OnUseWallet(val descriptor: String) : WalletAction

    /** Forgets this kept wallet. */
    data class OnRemoveWallet(val descriptor: String) : WalletAction
    data class OnAddressChanged(val text: String) : SendAction
    data class OnPaymentScanned(val text: String) : SendAction
    data class OnAmountChanged(val text: String) : SendAction
    data class OnSendAllChanged(val on: Boolean) : SendAction
    data class OnFeeRateChanged(val text: String) : SendAction

    /** Something asked of the picked exit by radio. */
    sealed interface ExitAskAction : SendAction

    /** Ask the picked exit by radio for its fee rates. */
    data object OnAskExitRates : ExitAskAction

    /** Ask the picked exit by radio whether [txid] is in a block yet. */
    data class OnAskConfirmed(val txid: String) : ExitAskAction
    data object OnBuild : SendAction

    /** The answer to [SendUiState.payAgain]: [yes] builds it all the same. */
    data class OnPayAgain(val yes: Boolean) : SendAction
    data object OnShowQr : SendAction
    data object OnDismissQr : SendAction
    data object OnStartOver : SendAction
}

/**
 * A fee rate as typed, in tenths of a sat/vB: "2" is 20, "0.1" is 1, "2,5" is 25 (a comma as
 * some keyboards type it). Null for anything else: more than one decimal, a sign, or no digits.
 */
internal fun feeRateTenths(text: String): Long? {
    val match = FEE_RATE.matchEntire(text.trim()) ?: return null
    val whole = match.groupValues[1].toLongOrNull() ?: return null
    val tenth = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLong() ?: 0L
    return whole * TENTHS + tenth
}

private val FEE_RATE = Regex("([0-9]{1,6})(?:[.,]([0-9]))?")

private val WHOLE = Regex("[0-9]{1,15}")

// Digits only, as typed: "1.5" or "-1000" is not read as 15 or 1000.
private fun wholeNumber(text: String): Long? = text.trim().takeIf { WHOLE.matches(it) }?.toLongOrNull()

// The output script [text] pays, on the first network it reads as an address on; null if none.
private fun scriptOf(text: String): ByteArray? = Network.entries.firstNotNullOfOrNull { n ->
    runCatching { Address(text.trim(), n).use { it.scriptPubkey().toBytes() } }.getOrNull()
}

private fun isAddress(text: String): Boolean =
    text.isNotBlank() && Network.entries.any { n -> runCatching { Address(text.trim(), n).close() }.isSuccess }
