package com.github.jvsena42.mandacaru.presentation.ui.screens.settings

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.common.CoroutineDispatchers
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.AppUpdateRepository
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.GeoIpDatabaseRepository
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.data.WalletDescriptorRepository
import com.github.jvsena42.mandacaru.data.wallet.SavedWallets
import com.github.jvsena42.mandacaru.data.wallet.SpendableCheck
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.bdkNetworkNamed
import org.bitcoindevkit.Network
import com.github.jvsena42.mandacaru.domain.floresta.WalletSearch
import com.github.jvsena42.mandacaru.domain.floresta.walletYear
import com.github.jvsena42.mandacaru.domain.geoip.isPeerFlagsEnabled
import com.github.jvsena42.mandacaru.domain.logs.LogExport
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.AddNodeCommand
import com.github.jvsena42.mandacaru.domain.model.getElectrumPort
import com.github.jvsena42.mandacaru.domain.model.getNetwork
import com.github.jvsena42.mandacaru.domain.model.getRpcPort
import com.github.jvsena42.mandacaru.domain.scan.DescriptorQrScanner
import com.github.jvsena42.mandacaru.domain.scan.DescriptorScanState
import com.github.jvsena42.mandacaru.domain.settings.ElectrumPortInput
import com.github.jvsena42.mandacaru.domain.settings.electrumPortFor
import com.github.jvsena42.mandacaru.domain.settings.electrumServerAddress
import com.github.jvsena42.mandacaru.domain.settings.getCustomElectrumPort
import com.github.jvsena42.mandacaru.domain.settings.getSelectedNetwork
import com.github.jvsena42.mandacaru.domain.settings.isAdvancedFeaturesEnabled
import com.github.jvsena42.mandacaru.domain.settings.parseElectrumPort
import com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils
import com.github.jvsena42.mandacaru.presentation.utils.EventFlow
import com.github.jvsena42.mandacaru.presentation.utils.EventFlowImpl
import com.github.jvsena42.mandacaru.presentation.utils.PeerAddressValidator
import com.github.jvsena42.mandacaru.presentation.utils.RestartRequests
import com.github.jvsena42.mandacaru.presentation.utils.removeSpaces
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.florestad.Network as FlorestaNetwork


@Suppress("LongParameterList")
class SettingsViewModel(
    private val florestaRpc: FlorestaRpc,
    private val preferencesDataSource: PreferencesDataSource,
    private val appUpdateRepository: AppUpdateRepository,
    private val geoIpDatabaseRepository: GeoIpDatabaseRepository,
    private val descriptorScanner: DescriptorQrScanner,
    private val walletDescriptorRepository: WalletDescriptorRepository,
    @field:SuppressLint("StaticFieldLeak") private val context: Context,
    /** The running network's node log; mainnet and signet each keep their own. */
    private val logFile: suspend () -> File?,
    /** Whether this phone is an exit, which is never asked for a wallet. */
    private val exitMode: Flow<Boolean> = flowOf(false),
    private val dispatchers: CoroutineDispatchers = CoroutineDispatchers(),
    /** This run started with no node (Sender only): a wallet is kept on the phone only. */
    private val isSenderOnly: suspend () -> Boolean = { false },
    /** The wallets the send card builds from, the one in use first. */
    private val savedWallets: SavedWallets = SavedWallets(preferencesDataSource),
    /** Whether the running node has a Tor proxy, so it can reach a .onion peer. */
    private val canReachOnion: () -> Boolean = { false },
    /** Shared with the service that runs the searches. */
    private val walletSearch: WalletSearch = WalletSearch(preferencesDataSource),
    private val restarts: RestartRequests = RestartRequests(),
) : ViewModel(), EventFlow<SettingsEvents> by EventFlowImpl() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState = _uiState.asStateFlow()

    private var nodeAddressValidationJob: Job? = null
    private var descriptorScanErrorJob: Job? = null
    private var rescanPollJob: Job? = null
    private var wasRescanning = false
    private val onSettingNotKept: () -> Unit = {
        _uiState.update { it.copy(snackBarMessage = SETTING_NOT_KEPT, isLoading = false) }
    }

    init {
        viewModelScope.launch {
            val birthdayYear = preferencesDataSource.walletYear()
            val useAlsoMobileData = preferencesDataSource
                .getBoolean(PreferenceKeys.USE_ALSO_MOBILE_DATA, false)
            val enableAdvancedFeatures = preferencesDataSource.isAdvancedFeaturesEnabled()
            val isPeerFlagsEnabled = preferencesDataSource.isPeerFlagsEnabled()
            val isNodeOff = runSuspendCatching { isSenderOnly() }.getOrDefault(false)
            _uiState.update {
                it.copy(
                    isNodeOff = isNodeOff,
                    selectedNetwork = preferencesDataSource.getString(
                        PreferenceKeys.CURRENT_NETWORK,
                        FlorestaNetwork.BITCOIN.name
                    ),
                    walletBirthdayYear = birthdayYear,
                    useAlsoMobileData = useAlsoMobileData,
                    enableAdvancedFeatures = enableAdvancedFeatures,
                    isPeerFlagsEnabled = isPeerFlagsEnabled,
                )
            }
            updateElectrumAddress()
        }
        observeDescriptors()
        // Read again whenever the list changes, on this screen or the send card.
        viewModelScope.launch {
            savedWallets.version.collect {
                val kept = savedWallets.listFor(preferencesDataSource)
                _uiState.update { it.copy(keptWallets = kept) }
            }
        }
        observeUpdateStatus()
        observeRescanState()
    }

    /**
     * Polls the node for rescan state so the Rescan button reflects the real
     * background scan (driven by `rescan_in_progress` from `getblockchaininfo`)
     * instead of a fixed timer. Also surfaces a completion message and catches
     * rescans started elsewhere (e.g. the auto-rescan after a descriptor load).
     */
    private fun observeRescanState() {
        rescanPollJob?.cancel()
        rescanPollJob = viewModelScope.launch(dispatchers.io) {
            while (true) {
                val info = florestaRpc.getBlockchainInfo().firstOrNull()?.getOrNull()?.result
                if (info != null) {
                    val running = info.rescanInProgress
                    _uiState.update {
                        it.copy(
                            isRescanning = running,
                            rescanBlocksProcessed = info.rescanBlocksProcessed,
                            rescanBlocksTotal = info.rescanBlocksTotal,
                        )
                    }
                    if (wasRescanning && !running) {
                        _uiState.update { it.copy(snackBarMessage = "Rescan complete") }
                    }
                    wasRescanning = running
                }
                delay(RESCAN_POLL_INTERVAL_MS.milliseconds)
            }
        }
    }

    private fun observeUpdateStatus() {
        viewModelScope.launch { appUpdateRepository.refresh(force = true) }
        viewModelScope.launch {
            appUpdateRepository.updateStatus.collect { status ->
                _uiState.update { it.copy(updateStatus = status) }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun onAction(action: SettingsAction) {
        when (action) {
            is SettingsAction.OnDescriptorChanged -> {
                _uiState.update {
                    it.copy(descriptorText = DescriptorUtils.sanitize(action.descriptor))
                }
            }

            is SettingsAction.OnClickUpdateDescriptor -> updateDescriptor()

            SettingsAction.OnClickScanDescriptor -> openDescriptorScanner()
            SettingsAction.OnDismissDescriptorScanner -> closeDescriptorScanner()
            is SettingsAction.OnDescriptorQrFrameScanned -> handleDescriptorFrame(action.raw)
            SettingsAction.OnConfirmScannedDescriptor -> confirmScannedDescriptor()
            SettingsAction.OnDismissScannedDescriptor -> _uiState.update {
                it.copy(pendingScannedDescriptor = null)
            }

            is SettingsAction.OnClickShareDescriptor -> _uiState.update {
                it.copy(descriptorToShare = action.descriptor)
            }

            SettingsAction.OnDismissDescriptorShareSheet -> _uiState.update {
                it.copy(descriptorToShare = null)
            }

            SettingsAction.OnClickRescan -> rescan()
            SettingsAction.ClearSnackBarMessage -> _uiState.update { it.copy(snackBarMessage = "") }
            SettingsAction.OnClickConnectNode -> connectNode()
            is SettingsAction.OnNodeAddressChanged -> {
                _uiState.update {
                    it.copy(
                        nodeAddress = action.address.removeSpaces(),
                        nodeAddressError = null,
                        isNodeAddressValid = false,
                    )
                }
                debouncedValidateNodeAddress()
            }

            is SettingsAction.OnNetworkSelected -> handleNetworkSelected(action)
            SettingsAction.ToggleDescriptorsExpanded -> _uiState.update {
                it.copy(
                    isDescriptorsExpanded = !it.isDescriptorsExpanded
                )
            }

            SettingsAction.ExpandDescriptors -> _uiState.update {
                it.copy(isDescriptorsExpanded = true)
            }

            SettingsAction.ToggleNetworkExpanded -> _uiState.update {
                it.copy(isNetworkExpanded = !it.isNetworkExpanded)
            }

            SettingsAction.ToggleNodeExpanded -> _uiState.update {
                it.copy(isNodeExpanded = !it.isNodeExpanded)
            }

            SettingsAction.ToggleAboutExpanded -> toggleAboutExpanded()

            SettingsAction.OnClickGetUpdate -> getUpdate()

            SettingsAction.OnClickCheckForUpdates -> checkForUpdates()

            SettingsAction.ToggleDonateExpanded -> _uiState.update {
                it.copy(isDonateExpanded = !it.isDonateExpanded)
            }

            SettingsAction.OnClickExportLogs -> exportLogs()

            SettingsAction.ToggleBirthdayExpanded -> _uiState.update {
                it.copy(isBirthdayExpanded = !it.isBirthdayExpanded)
            }

            SettingsAction.OnClickLoadYear -> _uiState.update { it.copy(isLoadYearPickerOpen = true) }

            SettingsAction.OnDismissLoadYear -> _uiState.update { it.copy(isLoadYearPickerOpen = false) }

            is SettingsAction.OnLoadYearSelected -> _uiState.update {
                it.copy(isLoadYearPickerOpen = false, loadFromYear = action.year.takeIf { y -> y < it.walletBirthdayYear })
            }

            SettingsAction.OnClickChangeBirthdayYear -> _uiState.update {
                it.copy(isBirthdayPickerOpen = true)
            }

            SettingsAction.OnDismissBirthdayPicker -> _uiState.update {
                it.copy(isBirthdayPickerOpen = false)
            }

            is SettingsAction.OnBirthdayYearSelected -> _uiState.update {
                it.copy(isBirthdayPickerOpen = false, pendingBirthdayYear = action.year)
            }

            SettingsAction.OnCancelBirthdayRestart -> _uiState.update {
                it.copy(pendingBirthdayYear = null)
            }

            SettingsAction.OnConfirmBirthdayRestart -> _uiState.value.pendingBirthdayYear?.let { year ->
                viewModelScope.launch(dispatchers.io) {
                    searchFromAndRestart(year) {
                        walletSearch.askFrom(it)
                        true
                    }
                }
            }
            SettingsAction.ToggleDataUsageExpanded -> _uiState.update {
                it.copy(isDataUsageExpanded = !it.isDataUsageExpanded)
            }
            is SettingsAction.OnToggleMobileData -> handleMobileDataToggled(action)
            SettingsAction.TogglePeerFlagsExpanded -> _uiState.update { it.copy(isPeerFlagsExpanded = !it.isPeerFlagsExpanded) }
            is SettingsAction.OnTogglePeerFlags -> handlePeerFlagsToggled(action)
            is SettingsAction.OnToggleAdvancedFeatures -> handleAdvancedFeaturesToggled(action)
            SettingsAction.ToggleDeveloperToolsExpanded -> _uiState.update {
                it.copy(isDeveloperToolsExpanded = !it.isDeveloperToolsExpanded)
            }

            SettingsAction.OnClickViewLogs -> viewModelScope.sendEvent(
                SettingsEvents.OpenDeveloperLogs
            )

            is SettingsAction.OnElectrumPortChanged -> _uiState.update {
                it.copy(
                    electrumPortText = action.port.filter(Char::isDigit).take(MAX_PORT_DIGITS),
                    electrumPortError = null,
                )
            }

            SettingsAction.OnClickApplyElectrumPort -> applyElectrumPortAndRestart()
        }
    }

    /** Saves a switch that needs no restart. False when the phone could not, which is then said. */
    private suspend fun isKept(key: PreferenceKeys, value: Boolean): Boolean =
        runSuspendCatching { preferencesDataSource.setBoolean(key, value) }.onFailure { onSettingNotKept() }.isSuccess

    private fun handlePeerFlagsToggled(action: SettingsAction.OnTogglePeerFlags) {
        viewModelScope.launch(dispatchers.io) {
            // Persist first: both branches below read the preference back.
            if (!isKept(PreferenceKeys.GEOIP_FLAGS_ENABLED, action.enabled)) return@launch
            _uiState.update { it.copy(isPeerFlagsEnabled = action.enabled) }

            if (action.enabled) {
                // Fetch now rather than leaving the user flagless until the next launch.
                geoIpDatabaseRepository.refresh()
            } else {
                geoIpDatabaseRepository.deleteDatabase()
            }
        }
    }

    private fun handleAdvancedFeaturesToggled(action: SettingsAction.OnToggleAdvancedFeatures) {
        viewModelScope.launch(dispatchers.io) {
            if (!isKept(PreferenceKeys.ENABLE_ADVANCED_FEATURES, action.enabled)) return@launch
            _uiState.update {
                it.copy(
                    enableAdvancedFeatures = action.enabled,
                    isDeveloperToolsExpanded = action.enabled && it.isDeveloperToolsExpanded,
                )
            }
        }
    }

    private fun handleMobileDataToggled(action: SettingsAction.OnToggleMobileData) {
        viewModelScope.launch(dispatchers.io) {
            restarts.saveAndAsk(onSettingNotKept) {
                preferencesDataSource.setBoolean(
                    PreferenceKeys.USE_ALSO_MOBILE_DATA,
                    action.enabled
                )
                _uiState.update { it.copy(useAlsoMobileData = action.enabled, isLoading = true) }
            }
        }
    }

    private fun toggleAboutExpanded() {
        val willExpand = !_uiState.value.isAboutExpanded
        _uiState.update { it.copy(isAboutExpanded = willExpand) }
        if (willExpand) {
            viewModelScope.launch { appUpdateRepository.markUpdateSeen() }
        }
    }

    private fun getUpdate() {
        val status = _uiState.value.updateStatus
        viewModelScope.sendEvent(SettingsEvents.OpenReleasePage(status.releasePageUrl))
    }

    private fun checkForUpdates() {
        viewModelScope.launch { appUpdateRepository.refresh(force = true) }
    }

    /**
     * The birthday is where Floresta starts rescans from, but it does not rescan already loaded
     * descriptors when it changes, so a search is asked for with it. Not stopped half way when the
     * screen goes: the node would run on with the year before.
     * Whether [ask] saved the year, and the restart is asked for.
     */
    private suspend fun searchFromAndRestart(year: Int, ask: suspend (Int) -> Boolean): Boolean = restarts.saving {
        val isSaved = runSuspendCatching { ask(year) }.getOrElse {
            _uiState.update { it.copy(snackBarMessage = YEAR_NOT_KEPT, pendingBirthdayYear = null, isLoading = false) }
            false
        }
        if (isSaved) {
            _uiState.update {
                it.copy(walletBirthdayYear = year, pendingBirthdayYear = null, loadFromYear = null, isLoading = true)
            }
            restarts.askSoon()
        }
        isSaved
    }

    fun handleNetworkSelected(action: SettingsAction.OnNetworkSelected) {
        viewModelScope.launch(dispatchers.io) {
            restarts.saveAndAsk(onSettingNotKept) {
                //TODO MOVE TO A REPOSITORY
                // One write: a network without its port reaches no node.
                preferencesDataSource.setAll(
                    mapOf(
                        PreferenceKeys.CURRENT_NETWORK to action.network,
                        PreferenceKeys.CURRENT_RPC_PORT to action.network.getNetwork().getRpcPort(),
                    )
                )
                _uiState.update { it.copy(selectedNetwork = action.network, isLoading = true) }
                // Only shown: the setting is saved by now.
                runSuspendCatching { updateElectrumAddress() }
            }
        }
    }

    private suspend fun updateElectrumAddress() {
        val network = preferencesDataSource.getSelectedNetwork()
        val port = preferencesDataSource.electrumPortFor(network)
        val customPort = preferencesDataSource.getCustomElectrumPort()
        _uiState.update {
            it.copy(
                electrumAddress = electrumServerAddress(port),
                electrumPortText = customPort,
                savedElectrumPort = customPort,
                defaultElectrumPort = network.getElectrumPort(),
                electrumPortError = parseElectrumPort(customPort, network).errorRes(),
            )
        }
    }

    private fun applyElectrumPortAndRestart() {
        val state = _uiState.value
        if (state.isLoading) return
        val parsed = parseElectrumPort(state.electrumPortText, state.selectedNetwork.getNetwork())
        val portToSave = when (parsed) {
            ElectrumPortInput.Default -> ""
            is ElectrumPortInput.Custom -> parsed.port.toString()
            else -> {
                _uiState.update { it.copy(electrumPortError = parsed.errorRes()) }
                return
            }
        }
        if (portToSave == state.savedElectrumPort) {
            _uiState.update { it.copy(electrumPortText = portToSave, electrumPortError = null) }
            return
        }
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(dispatchers.io) {
            restarts.saveAndAsk(onSettingNotKept) {
                preferencesDataSource.setString(PreferenceKeys.CUSTOM_ELECTRUM_PORT, portToSave)
                // Only shown: the setting is saved by now.
                runSuspendCatching { updateElectrumAddress() }
            }
        }
    }

    private fun observeDescriptors() {
        viewModelScope.launch {
            // An exit only broadcasts for other phones, so it is never asked for a wallet.
            combine(walletDescriptorRepository.status, exitMode) { status, isExit -> status to isExit }
                .collect { (status, isExit) ->
                    _uiState.update {
                        it.copy(
                            descriptors = status.descriptors,
                            needsDescriptor = status.needsDescriptor && !isExit,
                        )
                    }
                }
        }
    }

    private fun debouncedValidateNodeAddress() {
        nodeAddressValidationJob?.cancel()
        nodeAddressValidationJob = viewModelScope.launch {
            delay(VALIDATION_DEBOUNCE_MS.milliseconds)
            val address = _uiState.value.nodeAddress
            val result = PeerAddressValidator.validate(address, allowOnion = canReachOnion())
            _uiState.update {
                when (result) {
                    PeerAddressValidator.Result.Valid -> it.copy(
                        isNodeAddressValid = true,
                        nodeAddressError = null,
                    )
                    PeerAddressValidator.Result.Empty -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = null,
                    )
                    PeerAddressValidator.Result.InvalidIpv4 -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = R.string.node_address_error_invalid_ipv4,
                    )
                    PeerAddressValidator.Result.InvalidIpv6 -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = R.string.node_address_error_invalid_ipv6,
                    )
                    PeerAddressValidator.Result.InvalidPort -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = R.string.node_address_error_invalid_port,
                    )
                    PeerAddressValidator.Result.InvalidFormat -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = R.string.node_address_error_invalid_format,
                    )
                    PeerAddressValidator.Result.OnionNeedsTor -> it.copy(
                        isNodeAddressValid = false,
                        nodeAddressError = R.string.node_address_error_onion_needs_tor,
                    )
                }
            }
        }
    }

    private fun connectNode() {
        if (!_uiState.value.isNodeAddressValid) return
        val address = _uiState.value.nodeAddress
        if (address.isEmpty()) return
        _uiState.update { it.copy(isLoading = true) }
        viewModelScope.launch(dispatchers.io) {
            val onetryResult = florestaRpc.addNode(address, AddNodeCommand.ONETRY).firstOrNull()

            onetryResult?.onSuccess { data ->
                Log.d(TAG, "connectNode: onetry ok: $data")
                _uiState.update {
                    it.copy(
                        nodeAddress = "",
                        nodeAddressError = null,
                        isNodeAddressValid = false,
                        snackBarMessage = "Attempting connection to $address…"
                    )
                }
                florestaRpc.addNode(address, AddNodeCommand.ADD).firstOrNull()
                    ?.onFailure { Log.w(TAG, "connectNode: add (persist) failed: ${it.message}") }
            }?.onFailure { error ->
                Log.d(TAG, "connectNode: onetry failed: ${error.message}")
                _uiState.update { it.copy(snackBarMessage = error.message.toString()) }
            }

            delay(2.seconds)
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    private fun updateDescriptor() {
        loadDescriptorString(_uiState.value.descriptorText) {
            _uiState.update { it.copy(descriptorText = "") }
        }
    }

    private fun loadDescriptorString(input: String, onSuccess: () -> Unit = {}) {
        viewModelScope.launch(dispatchers.io) {
            val rejection = withContext(dispatchers.default) { descriptorRejection(input) }
            if (rejection != null) {
                _uiState.update { it.copy(snackBarMessage = rejection) }
                return@launch
            }

            val descriptor = withContext(dispatchers.default) {
                DescriptorUtils.wrapDescriptorIfNeeded(input)
            }
            val network = preferencesDataSource.pickedNetwork()
            // Text that reads as no wallet, a key cut short among others, or a wallet of
            // another network than the one picked, is neither kept nor handed to the node.
            loadRefusal(descriptor, network)?.let { refusal ->
                _uiState.update { it.copy(snackBarMessage = refusal) }
                return@launch
            }
            _uiState.update { it.copy(isLoading = true) }
            // Finished also when the app is closed meanwhile, and waited for by a restart: the node can
            // have the wallet by then, and without its year the older coins would never be looked for.
            val end = restarts.saving { keepAndLoad(descriptor, network, onSuccess) }
            if (end == LoadEnd.DONE) return@launch
            // The node has it; the send card needs the phone's copy too.
            if (end == LoadEnd.LOADED) runSuspendCatching { walletDescriptorRepository.refresh() }
            delay(2.seconds)
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    private suspend fun keepAndLoad(descriptor: String, network: Network?, onSuccess: () -> Unit): LoadEnd {
        // Kept by the app first, and put in use on the send card, so it works with no node.
        val kept = network?.let { savedWallets.keepInUse(descriptor, it) } ?: false
        if (runSuspendCatching { isSenderOnly() }.getOrDefault(false)) {
            if (kept) onSuccess()
            val shown = savedWallets.listFor(preferencesDataSource)
            _uiState.update {
                it.copy(snackBarMessage = if (kept) "Wallet loaded" else WALLET_NOT_KEPT, keptWallets = shown, isLoading = false)
            }
            return LoadEnd.DONE
        }
        // A year picked meanwhile is for the next wallet.
        val olderYear = _uiState.value.run { loadFromYear?.takeIf { isLoadYearAsked } }
        var isLoaded = false
        // A call that fails before it answers still ends the wait.
        runSuspendCatching {
            florestaRpc.loadDescriptor(descriptor).collect { result ->
                result.onSuccess { _ ->
                    isLoaded = true
                    onSuccess()
                    _uiState.update { it.copy(snackBarMessage = if (kept) "Wallet loaded" else LOADED_NOT_KEPT) }
                    Log.d(TAG, "loadDescriptorString: success")
                }.onFailure { error ->
                    // One the node has already can still ask for an older year.
                    isLoaded = isAlreadyLoaded(error)
                    Log.d(TAG, "loadDescriptorString: failed")
                    _uiState.update { it.copy(snackBarMessage = loadFailureText(error)) }
                }
            }
        }.onFailure { error ->
            _uiState.update { it.copy(snackBarMessage = loadFailureText(error)) }
        }
        if (!isLoaded) return LoadEnd.REFUSED
        // Only once the node has the wallet: the restart is for looking up its older coins. An
        // older year set meanwhile still stands.
        val isRestarting = olderYear != null && searchFromAndRestart(olderYear, walletSearch::askFromEarlier)
        return if (isRestarting) LoadEnd.DONE else LoadEnd.LOADED
    }

    /** How handing a wallet to the node ended. [DONE]: nothing is left to do or show on this page. */
    private enum class LoadEnd { DONE, LOADED, REFUSED }

    private fun openDescriptorScanner() {
        descriptorScanErrorJob?.cancel()
        descriptorScanner.reset()
        _uiState.update {
            it.copy(
                isDescriptorScanSheetOpen = true,
                descriptorScanProgress = 0f,
                descriptorScanError = "",
                pendingScannedDescriptor = null,
            )
        }
    }

    private fun closeDescriptorScanner() {
        descriptorScanErrorJob?.cancel()
        descriptorScanner.reset()
        _uiState.update {
            it.copy(
                isDescriptorScanSheetOpen = false,
                descriptorScanProgress = 0f,
                descriptorScanError = "",
            )
        }
    }

    private fun handleDescriptorFrame(raw: String) {
        val current = _uiState.value
        if (current.pendingScannedDescriptor != null || current.descriptorScanError.isNotEmpty()) return
        when (val state = descriptorScanner.ingest(raw)) {
            is DescriptorScanState.Idle -> Unit
            is DescriptorScanState.InProgress -> _uiState.update {
                it.copy(descriptorScanProgress = state.progress, descriptorScanError = "")
            }
            is DescriptorScanState.Error -> showDescriptorScanError(state.reason)
            is DescriptorScanState.Complete -> onDescriptorScanned(state.descriptor)
        }
    }

    private fun onDescriptorScanned(descriptor: String) {
        val wrapped = DescriptorUtils.wrapDescriptorIfNeeded(descriptor)
        _uiState.update {
            it.copy(
                isDescriptorScanSheetOpen = false,
                descriptorScanProgress = 0f,
                descriptorScanError = "",
                pendingScannedDescriptor = PendingDescriptor(
                    descriptor = wrapped,
                    summary = DescriptorUtils.summarize(wrapped),
                ),
            )
        }
    }

    private fun confirmScannedDescriptor() {
        val pending = _uiState.value.pendingScannedDescriptor ?: return
        _uiState.update { it.copy(pendingScannedDescriptor = null) }
        loadDescriptorString(pending.descriptor)
    }

    private fun showDescriptorScanError(reason: String) {
        descriptorScanErrorJob?.cancel()
        _uiState.update { it.copy(descriptorScanError = reason, descriptorScanProgress = 0f) }
        descriptorScanErrorJob = viewModelScope.launch {
            delay(SCAN_ERROR_COOLDOWN_MS.milliseconds)
            descriptorScanner.reset()
            _uiState.update { it.copy(descriptorScanError = "", descriptorScanProgress = 0f) }
        }
    }

    private fun rescan() {
        if (_uiState.value.descriptors.isEmpty() || _uiState.value.isRescanning) return
        viewModelScope.launch(dispatchers.io) {
            florestaRpc.rescan().collect { result ->
                result.onSuccess { data ->
                    // Optimistically reflect the running state; observeRescanState
                    // takes over from here (progress + completion message).
                    wasRescanning = true
                    _uiState.update {
                        it.copy(isRescanning = true, snackBarMessage = "Rescan started")
                    }
                    Log.d(TAG, "rescan: Success: $data")
                }.onFailure { error ->
                    Log.d(TAG, "rescan: Fail: ${error.message}")
                    _uiState.update { it.copy(snackBarMessage = error.message.toString()) }
                }
            }
        }
    }

    private fun exportLogs() {
        viewModelScope.launch(dispatchers.io) {
            val logFile = logFile()
            if (logFile == null || !logFile.exists()) {
                _uiState.update {
                    it.copy(snackBarMessage = context.getString(R.string.log_file_not_found))
                }
                return@launch
            }

            val cachedLog = LogExport.copyForSharing(logFile, File(context.cacheDir, "logs"))

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                cachedLog
            )
            viewModelScope.sendEvent(SettingsEvents.OnExportLogs(uri))
        }
    }

    override fun onCleared() {
        super.onCleared()
        nodeAddressValidationJob?.cancel()
        descriptorScanErrorJob?.cancel()
    }

    companion object {
        private const val TAG = "SettingsViewModel"
        private const val VALIDATION_DEBOUNCE_MS = 500L
        private const val RESCAN_POLL_INTERVAL_MS = 3000L
        private const val SCAN_ERROR_COOLDOWN_MS = 10000L
        private const val MAX_PORT_DIGITS = 5
    }
}

private fun ElectrumPortInput.errorRes(): Int? = when (this) {
    ElectrumPortInput.OutOfRange -> R.string.electrum_port_error_range
    ElectrumPortInput.ConflictsWithRpc -> R.string.electrum_port_error_rpc
    ElectrumPortInput.Default, is ElectrumPortInput.Custom -> null
}

private fun descriptorRejection(input: String): String? = when {
    DescriptorUtils.isPrivateKey(input) ->
        "Private keys are not supported. Please use a public key (xpub, zpub, etc.) or a full descriptor."
    else -> DescriptorUtils.keyExpressionDescriptor(input)?.exceptionOrNull()?.message
        ?: DescriptorUtils.extendedKeyError(input)
}

// The node's own words for a wallet it has already, "already cached", mean nothing to a user.
private fun loadFailureText(error: Throwable): String =
    if (isAlreadyLoaded(error)) "This wallet is already loaded." else error.message.toString()

private fun isAlreadyLoaded(error: Throwable): Boolean {
    val message = error.message.orEmpty()
    return message.contains("already", ignoreCase = true) && message.contains("cache", ignoreCase = true)
}

private const val UNREADABLE_KEY =
    "This doesn't read as a public key or descriptor this app can use. Check that nothing is missing from it."
private const val OTHER_NETWORK_KEY =
    "This key is for another network than the one picked in Settings. Pick that network, or load this network's key."
private const val SETTING_NOT_KEPT = "Couldn't save this setting on this phone, so nothing changed. Free some space and try again."
private const val YEAR_NOT_KEPT = "Couldn't save the year on this phone, so the search still starts where it did. Try again."
private const val LOADED_NOT_KEPT =
    "The node has this wallet, but the phone couldn't keep its own copy for sending. Try again."

// Why [descriptor] isn't loaded on [network], or null. Main and test networks read keys
// differently: one that reads only on the other kind is a key of the other network.
private fun loadRefusal(descriptor: String, network: Network?): String? {
    val unreadable = listOf(Network.BITCOIN, Network.SIGNET)
        .filter { SpendableDescriptor.check(descriptor, it) == SpendableCheck.Unreadable }
    return when {
        network == null -> NETWORK_UNKNOWN
        unreadable.size == 2 -> UNREADABLE_KEY
        network != null && SpendableDescriptor.check(descriptor, network) == SpendableCheck.Unreadable -> OTHER_NETWORK_KEY
        else -> null
    }
}
private const val NETWORK_UNKNOWN =
    "Couldn't read which network is picked, so the wallet isn't loaded. Pick the network again and retry."
private const val WALLET_NOT_KEPT = "Couldn't keep this wallet on this phone. Try again."

private suspend fun PreferencesDataSource.pickedNetwork(): Network? = bdkNetworkNamed(
    runSuspendCatching { getString(PreferenceKeys.CURRENT_NETWORK, FlorestaNetwork.BITCOIN.name) }.getOrDefault(""),
)

// Kept as the send card writes it, so the same wallet is kept once, and put in use.
private suspend fun SavedWallets.keepInUse(descriptor: String, network: Network): Boolean {
    val text = (SpendableDescriptor.check(descriptor, network) as? SpendableCheck.Usable)?.descriptor?.text ?: descriptor
    return add(network, text)
}

private suspend fun SavedWallets.listFor(preferences: PreferencesDataSource): List<String> =
    preferences.pickedNetwork()?.let { list(it) }.orEmpty()
