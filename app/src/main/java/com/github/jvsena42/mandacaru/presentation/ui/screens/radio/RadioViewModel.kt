package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.data.offgrid.RadioChoice
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.data.offgrid.install.RadioInstaller
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.MempoolCheck
import com.github.jvsena42.mandacaru.data.offgrid.ExitKeys
import com.github.jvsena42.mandacaru.data.offgrid.KeyCheck
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.RadioNames
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.KEY_CHANGED_TEXT
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.KEY_UNREADABLE_TEXT
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNameResult
import com.github.jvsena42.mandacaru.domain.offgrid.ExitName
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.domain.offgrid.randomPairingCode
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Suppress("LongParameterList")
class RadioViewModel(
    private val link: RadioLink,
    private val settings: OffgridSettings,
    private val log: RadioLog,
    private val sends: ExitSends = ExitSends(),
    private val server: MempoolCheck? = null,
    private val newPairingCode: () -> Int = { randomPairingCode() },
    private val checker: ExitChecker = ExitChecker(link, settings, log),
    private val exitKeys: ExitKeys? = null,
    private val names: RadioNames? = null,
    private val choice: RadioChoice? = null,
    private val installer: RadioInstaller? = null,
) : ViewModel() {

    /** A pairing code shown for the radio [radioId], not set yet. */
    private data class PairingOffer(val radioId: RadioId, val code: Int, val address: String?)

    /** What the screen says about a code tried on the radio [radioId]; it names the code. */
    private data class PairingResult(val radioId: RadioId, val address: String?, val text: String)

    /** What only this screen knows: the running scan and whether a restart is owed. */
    private data class Local(
        val isScanning: Boolean = false,
        val foundRadios: List<FoundRadio> = emptyList(),
        val scanMessage: String = "",
        val isLocationOff: Boolean = false,
        val needsRestart: Boolean = false,
        val notKept: Set<OffgridSettings.Choice> = emptySet(),
        val pairingOffer: PairingOffer? = null,
        val isSettingPairingCode: Boolean = false,
        val pairingResult: PairingResult? = null,
        /** The Bluetooth address last connected to from this screen. */
        val connectedAddress: String? = null,
        /** Counts the radios tapped on this screen, the same one tapped again too. */
        val radioPicks: Int = 0,
        /**
         * Counts the taps on the exit switch of this screen, the only switch that turns the role
         * on. "Sender only" turns it off without a count, and the role itself is asked as well.
         */
        val roleSwitches: Int = 0,
        val isSettingRegion: Boolean = false,
        val regionMessage: String = "",
        val nameOffer: RadioNameOffer? = null,
        val isSettingName: Boolean = false,
        val nameMessage: String = "",
        val isCheckingExit: Boolean = false,
        val isSavingOwnServer: Boolean = false,
        val ownServerMessage: String = "",
        /** The last exit check, for the exit it names. */
        val exitCheck: ExitCheck? = null,
        val chosenKind: RadioKind = RadioKind.MESHTASTIC,
        val install: InstallState = InstallState.Off,
    )

    private val local = MutableStateFlow(Local())

    /** Counts the taps on an exit, so that a pick that waited is not taken for the newest. */
    private var picks = 0
    private var scanJob: Job? = null

    private val knownKeys = exitKeys?.known ?: MutableStateFlow(emptyMap())

    private val radio = combine(link.state, link.ownRadio, link.nodes, knownKeys, settings.exitId) { state, own, nodes, keys, exit ->
        RadioUiState(
            radioState = state,
            ownRadio = own,
            nodes = nodes,
            changedExitKey = changedExitKey(nodes, keys, exit),
        )
    }

    private val usesServer = server?.isOn ?: MutableStateFlow<Boolean?>(null)

    private val ownServer = server?.own ?: MutableStateFlow(null)

    private val chosen = combine(
        settings.exitMode,
        settings.senderOnly,
        settings.exitId,
        usesServer,
        ownServer,
    ) { isExit, isSenderOnly, exitId, uses, own ->
        RadioUiState(isExit = isExit, isSenderOnly = isSenderOnly, exitId = exitId, usesServer = uses, ownServer = own?.base.orEmpty())
    }

    init {
        server?.let {
            viewModelScope.launch {
                runSuspendCatching { it.useServer() }
                runSuspendCatching { it.loadOwn() }
            }
        }
        exitKeys?.let { viewModelScope.launch { runSuspendCatching { it.load() } } }
        // The send form can ask the exit too: both show the one ask and its result.
        viewModelScope.launch { checker.isChecking.collect { on -> local.update { it.copy(isCheckingExit = on) } } }
        installer?.let { viewModelScope.launch { it.state.collect { state -> local.update { it.copy(install = state) } } } }
        choice?.let { viewModelScope.launch { it.chosen.collect { kind -> local.update { it.copy(chosenKind = kind) } } } }
        viewModelScope.launch {
            var before = settings.notKept.value
            settings.notKept.collect { choices ->
                (choices - before).forEach { log.add("Couldn't save ${it.inWords} on this phone, so a restart undoes it") }
                before = choices
                local.update { it.copy(notKept = choices) }
            }
        }
        viewModelScope.launch { checker.last.collect { check -> local.update { it.copy(exitCheck = check) } } }
    }

    val uiState: StateFlow<RadioUiState> = combine(radio, chosen, log.lines, local, sends.list) { radio, chosen, lines, local, sent ->
        radio.copy(
            exitSends = sent,
            kind = choice?.inUse ?: RadioKind.MESHTASTIC,
            chosenKind = local.chosenKind,
            install = local.install,
            isExit = chosen.isExit,
            isSenderOnly = chosen.isSenderOnly,
            exitId = chosen.exitId,
            usesServer = chosen.usesServer,
            ownServer = chosen.ownServer,
            logLines = lines,
            isScanning = local.isScanning,
            foundRadios = local.foundRadios,
            scanMessage = local.scanMessage,
            isLocationOff = local.isLocationOff,
            needsRestart = local.needsRestart,
            notKept = local.notKept,
            // An offer shows only beside the radio it was made for.
            pairingCodeOffer = local.pairingOffer?.takeIf { it.radioId == radio.ownRadio?.id }?.code,
            isSettingPairingCode = local.isSettingPairingCode,
            // Picking another radio drops a result, so it only ever shows beside its own radio.
            pairingMessage = local.pairingResult?.text.orEmpty(),
            regions = link.regions,
            isSettingRegion = local.isSettingRegion,
            regionMessage = local.regionMessage,
            nameOffer = shownOffer(local.nameOffer, radio.ownRadio, chosen.isExit),
            isSettingName = local.isSettingName,
            nameMessage = local.nameMessage,
            isCheckingExit = local.isCheckingExit,
            isSavingOwnServer = local.isSavingOwnServer,
            ownServerMessage = local.ownServerMessage,
            // A check shows only while the exit it was about is the one picked.
            exitCheckText = local.exitCheck?.takeIf { it.exitId == chosen.exitId }?.text.orEmpty(),
            isExitCheckProblem = local.exitCheck?.takeIf { it.exitId == chosen.exitId }?.isProblem == true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RadioUiState())

    /**
     * Asks the picked exit which network its node runs, so a user learns before signing
     * whether it can broadcast for this phone. What it says is the exit's claim; the send's
     * own answer still decides.
     */
    private fun checkExit() {
        viewModelScope.launch { checker.check() }
    }

    fun onAction(action: RadioAction) {
        when (action) {
            RadioAction.OnClickScan -> scan()
            RadioAction.OnClickCheckExit -> checkExit()
            RadioAction.OnBluetoothPermissionDenied ->
                local.update {
                    it.copy(scanMessage = "Without the Bluetooth permission the app cannot find a radio.", isLocationOff = false)
                }
            is RadioAction.Location -> onLocationAction(action)
            is RadioAction.OnClickFoundRadio -> connect(action.radio)
            RadioAction.OnClickDisconnect -> {
                local.update { it.copy(pairingOffer = null, nameOffer = null) }
                settings.setRadioAddress(null)
                viewModelScope.launch { checker.radioChanged() }
                viewModelScope.launch { link.disconnect() }
            }
            is RadioAction.OnToggleExit -> toggleExit(action.isExit)
            is RadioAction.OnToggleSenderOnly -> {
                settings.setSenderOnly(action.isSenderOnly)
                local.update { it.copy(needsRestart = true) }
            }
            is RadioAction.OnPickKind -> pickKind(action.kind)
            is RadioAction.Install -> onInstallAction(action)
            is RadioAction.OnToggleServer -> setUseServer(action.isOn)
            is RadioAction.OnSaveOwnServer -> saveOwnServer(action.address)
            is RadioAction.OnPickExit -> pickExit(action.radioId)
            is RadioAction.OnTrustExitKey -> trustExitKey(action.radioId, action.key)
            is RadioAction.PairingCode -> onPairingAction(action)
            is RadioAction.OnPickRegion -> setRegion(action.radioId, action.region)
            is RadioAction.Name -> onNameAction(action)
        }
    }

    private fun onPairingAction(action: RadioAction.PairingCode) {
        when (action) {
            RadioAction.OnClickNewPairingCode -> offerPairingCode()
            is RadioAction.OnConfirmPairingCode -> setPairingCode(action.radioId, action.code)
            RadioAction.OnCancelPairingCode -> local.update { it.copy(pairingOffer = null) }
        }
    }

    private fun onLocationAction(action: RadioAction.Location) {
        when (action) {
            RadioAction.OnLocationOff -> local.update { it.copy(isLocationOff = true, scanMessage = "") }
            RadioAction.OnLocationOn -> local.update { it.copy(isLocationOff = false) }
        }
    }

    private fun onInstallAction(action: RadioAction.Install) {
        val install = installer ?: return
        when (action) {
            RadioAction.OnClickInstall -> install.open()
            RadioAction.OnInstallByBluetooth -> {
                // Android runs one search well, not two.
                scanJob?.cancel()
                local.update { it.copy(isScanning = false, foundRadios = emptyList()) }
                install.lookByBluetooth()
            }
            is RadioAction.OnInstallBluetoothRefused -> install.bluetoothRefused(action.note)
            RadioAction.OnInstallByCable -> install.lookOnCable()
            is RadioAction.OnPickInstallRadio -> install.pick(action.radio)
            RadioAction.OnConfirmInstall -> install.confirm()
            RadioAction.OnRetryInstall -> install.retry()
            RadioAction.OnLeaveInstall -> install.leave()
        }
    }

    private fun pickKind(kind: RadioKind) {
        if (choice?.choose(kind) == false) log.add("Radio: the choice of radio could not be kept. Try again.")
    }

    private fun toggleExit(isExit: Boolean) {
        // Leaving "sender only" for exit: the node only starts with the app.
        val nodeIsOff = settings.senderOnly.value
        // Counted before the role changes: a name yes given before this switch no longer holds.
        local.update { it.copy(roleSwitches = it.roleSwitches + 1) }
        settings.setExitMode(isExit)
        if (isExit && nodeIsOff) local.update { it.copy(needsRestart = true) }
    }

    private fun pickExit(radioId: RadioId) {
        val node = link.nodes.value.firstOrNull { it.id == radioId }
        // On Reticulum who wrote to this phone as an exit can still be on the screen for a moment
        // after it became a sender, and is no exit.
        if (!radioId.isMeshtastic && node?.isNamedExit != true) {
            log.add("Sender: that is not an exit this phone knows, so it wasn't picked")
            return
        }
        val pick = ++picks
        viewModelScope.launch {
            // The key it has when picked is the one to hold it to; one kept earlier stays. Not
            // picked when that can't be saved: the next key seen would be taken for it.
            if (node?.hasKey == true && exitKeys?.check(node.id, node.key) == KeyCheck.UNREADABLE) {
                log.add("Sender: couldn't save the key of ${node.name}, so it wasn't picked. Try again.")
                return@launch
            }
            // Saving the key took time: an exit picked since then is the user's last word.
            if (pick != picks) return@launch
            settings.setExitId(radioId)
            log.add("Sender: exit set to ${node?.name.orEmpty()}")
            // Asked at once: the user reads what this radio answers before signing anything.
            checker.check()
        }
    }

    private fun trustExitKey(radioId: RadioId, key: String) {
        val keys = exitKeys ?: return
        viewModelScope.launch {
            // One step, not stopped half way when this screen goes away: a key saved with what the
            // exit said under the earlier one left beside it would be the worst of both. A check of
            // the exit that still runs is stopped, and its last check and fee rates are dropped.
            val isTrusted = withContext(NonCancellable) {
                val isSaved = runSuspendCatching { keys.trust(radioId, key) }.isSuccess ||
                    // A save can report an error after it took effect: what is kept now decides.
                    (runSuspendCatching { keys.load() }.isSuccess && keys.known.value[radioId] == key)
                val radio = radioIdText(radioId)
                log.add(if (isSaved) "Sender: new key accepted for $radio" else "Sender: couldn't save the new key for $radio")
                if (isSaved) checker.keyAccepted(radioId)
                isSaved
            }
            // The picked exit is asked again, now with the new key.
            if (isTrusted && settings.exitId.value == radioId) checker.check()
        }
    }

    private fun saveOwnServer(address: String) {
        val server = server ?: return
        if (local.value.isSavingOwnServer) return
        local.update { it.copy(isSavingOwnServer = true, ownServerMessage = "") }
        viewModelScope.launch {
            val result = runSuspendCatching { server.setOwnServer(address) }.getOrNull()
            val text = ownServerText(result)
            log.add("Exit: $text")
            local.update { it.copy(isSavingOwnServer = false, ownServerMessage = text) }
        }
    }

    private fun setUseServer(on: Boolean) {
        val server = server ?: return
        viewModelScope.launch {
            runSuspendCatching { server.setUseServer(on) }
                .onSuccess { log.add(if (on) "Exit: bitcoin server on" else "Exit: bitcoin server off, sends go out unchecked") }
                .onFailure { log.add("Exit: couldn't save the bitcoin server switch") }
        }
    }

    /** Sets the region the user picked; one write to the radio at a time, whatever the setting. */
    private fun setRegion(radioId: RadioId, region: String) {
        if (isWritingSetting(local.value)) return
        val address = local.value.connectedAddress
        local.update { it.copy(isSettingRegion = true, regionMessage = "") }
        viewModelScope.launch {
            val result = runSuspendCatching { link.setRegion(radioId, region) }
                .getOrDefault(RadioSettingResult.NOT_CONFIRMED)
            log.add("Radio: region $region for ${radioIdText(radioId)} ${resultText(result)}")
            // Shown only while the user stays with that radio, like a pairing result.
            val text = regionMessage(result, radioId, region, choice?.inUse ?: RadioKind.MESHTASTIC)
                .takeIf { address == local.value.connectedAddress }.orEmpty()
            local.update { it.copy(isSettingRegion = false, regionMessage = text) }
        }
    }

    private fun onNameAction(action: RadioAction.Name) {
        when (action) {
            RadioAction.OnClickNameAsExit -> offerName(isTakeOff = false)
            RadioAction.OnClickTakeExitNameOff -> offerName(isTakeOff = true)
            is RadioAction.OnConfirmName -> setName(action.radioId, action.name)
            RadioAction.OnCancelName -> local.update { it.copy(nameOffer = null) }
        }
    }

    private fun isWritingSetting(now: Local) = now.isSettingName || now.isSettingRegion || now.isSettingPairingCode

    /**
     * Shows the name the connected radio would get, worked out from the name it gave on this
     * connection. Nothing is written: a name change restarts the radio, so it waits for a yes.
     */
    private fun offerName(isTakeOff: Boolean) {
        val own = link.ownRadio.value ?: return
        val from = own.nameRead ?: return
        if (!isTakeOff && !settings.exitMode.value) return
        // An offer that is kept but not on the tab, left from an earlier name or role, does not stand in the way.
        if (isWritingSetting(local.value) || shownOffer(local.value.nameOffer, own, settings.exitMode.value) != null) return
        val address = local.value.connectedAddress
        viewModelScope.launch {
            val offer = runSuspendCatching { nameOfferOf(own.id, from, isTakeOff, address) }
            // Shown only while the user stays with that radio, like a pairing result.
            if (link.ownRadio.value?.id != own.id || address != local.value.connectedAddress) return@launch
            val found = offer.getOrNull()
            // A tap is answered with a word also while another setting is on its way. Only a name
            // to confirm is held back then.
            val message = when {
                // The name to put back could not be read: said, and no name is offered.
                offer.isFailure -> KEPT_NAME_UNREADABLE
                found != null -> if (isWritingSetting(local.value)) return@launch else ""
                // The exit name is there, and nothing that draws is in front of it.
                isTakeOff && ExitName.isTagged(from) -> NOTHING_LEFT_OF_NAME
                else -> return@launch
            }
            local.update { it.copy(nameOffer = found, nameMessage = message) }
        }
    }

    /**
     * The offer for a radio that gave [from] as its name; null when there is nothing to write
     * for it. Throws when the name kept for it cannot be read.
     */
    private suspend fun nameOfferOf(radioId: RadioId, from: String, isTakeOff: Boolean, address: String?): RadioNameOffer? {
        // Nothing to take off: the kept name is not read for it.
        if (isTakeOff && !ExitName.isTagged(from)) return null
        val to = if (isTakeOff) ExitName.untagged(from, names?.saved(radioId)) else ExitName.tagged(from)
        return to?.let { RadioNameOffer(radioId, from, it, isTakeOff, address) }
    }

    /**
     * Writes the name the user was shown, for the radio it was shown for. Before a radio is named
     * as an exit its old name is kept on this phone; when that fails nothing is written. The
     * radio is asked for its name again right before the write: when it gives another one than
     * the offer was worked out from, nothing is written and the new offer is shown.
     */
    private fun setName(shownRadioId: RadioId, shownName: String) {
        // Only an offer that is on the tab can be confirmed.
        val offer = shownOffer(local.value.nameOffer, link.ownRadio.value, settings.exitMode.value)
            ?.takeIf { it.radioId == shownRadioId && it.to == shownName } ?: return
        if (isWritingSetting(local.value)) return
        // The yes holds until a radio is tapped on this tab, the same one too, and for naming until
        // the exit role is switched, back and forth too. Both are counted, so a tap or a switch
        // that was undone since the yes still ends it. The link itself writes only to the client
        // it read the name from.
        val given = local.value
        val isStillWanted = {
            val now = local.value
            offer.address == now.connectedAddress && given.radioPicks == now.radioPicks &&
                (offer.isTakeOff || (given.roleSwitches == now.roleSwitches && settings.exitMode.value))
        }
        local.update { it.copy(isSettingName = true) }
        viewModelScope.launch {
            val isKept = offer.isTakeOff || runSuspendCatching { names?.save(offer.radioId, offer.from) }.getOrNull() == true
            val result = when {
                !isKept -> null
                // Keeping the old name took time. The link asks once more, right before its write.
                !isStillWanted() -> RadioNameResult.Dropped
                else -> runSuspendCatching { link.rename(offer.radioId, offer.from, offer.to, isStillWanted) }
                    .getOrDefault(RadioNameResult.NotConfirmed)
            }
            // The radio has another name than the one shown: the user is shown what that one would become.
            var isKeptUnreadable = false
            val again = (result as? RadioNameResult.Differs)?.let {
                runSuspendCatching { nameOfferOf(offer.radioId, it.name, offer.isTakeOff, offer.address) }.getOrElse {
                    isKeptUnreadable = true
                    null
                }
            }
            val keptText = if (isKeptUnreadable) ", and the name kept for it could not be read" else ""
            log.add("Radio: name ${offer.to} for ${radioIdText(offer.radioId)} ${nameResultText(result)}$keptText")
            // No new offer because the kept name could not be read: said, not left as "no offer".
            val text = nameMessage(result, offer) + if (isKeptUnreadable) " $KEPT_NAME_UNREADABLE" else ""
            local.update { now ->
                // Shown only while the user stays with that radio, like a pairing result: no radio tapped since.
                val isSameRadio = offer.address == now.connectedAddress && given.radioPicks == now.radioPicks
                now.copy(isSettingName = false, nameOffer = again.takeIf { isSameRadio }, nameMessage = text.takeIf { isSameRadio }.orEmpty())
            }
        }
    }

    private fun nameResultText(result: RadioNameResult?): String = when (result) {
        RadioNameResult.Sent -> "sent"
        RadioNameResult.NotSent -> "not sent, the radio was not connected or did not give its name"
        RadioNameResult.Dropped -> "not sent, a radio was picked on the Radio tab meanwhile or the exit role was switched"
        RadioNameResult.NotConfirmed -> "not confirmed by the radio"
        is RadioNameResult.Differs ->
            if (result.name.isEmpty()) "not sent, the radio now gives no name" else "not sent, the radio's name is now ${result.name}"
        null -> "not sent, its old name could not be kept on this phone"
    }

    /**
     * Sets the code the user was shown. The code never goes to the log, which users copy and
     * share; only the screen shows it.
     */
    private fun setPairingCode(shownRadioId: RadioId, shownCode: Int) {
        // Only the code on screen, for the radio on screen, when the user tapped is ever set.
        val offer = local.value.pairingOffer?.takeIf { it.radioId == shownRadioId && it.code == shownCode } ?: return
        if (isWritingSetting(local.value)) return
        local.update { it.copy(isSettingPairingCode = true) }
        viewModelScope.launch {
            val result = runSuspendCatching { link.setPairingCode(offer.radioId, offer.code) }
                .getOrDefault(RadioSettingResult.NOT_CONFIRMED)
            log.add("Radio: new pairing code for ${radioIdText(offer.radioId)} ${resultText(result)}")
            val text = pairingMessage(result, offer.radioId, offer.code)
            local.update { now ->
                now.copy(
                    // No other offer can be open: none is made while a code is being set.
                    pairingOffer = null,
                    isSettingPairingCode = false,
                    // Kept only while the user stays with that radio: after picking another it is dropped.
                    pairingResult = PairingResult(offer.radioId, offer.address, text).takeIf { offer.address == now.connectedAddress },
                )
            }
        }
    }

    /**
     * Offers a code for the radio connected now; a connect, disconnect or cancel drops it. An
     * offer shown beside that radio, or a code being set, is never replaced; an offer left from
     * another radio is.
     */
    private fun offerPairingCode() {
        val radioId = link.ownRadio.value?.id ?: return
        if (local.value.pairingOffer?.radioId == radioId || isWritingSetting(local.value)) return
        local.update { it.copy(pairingOffer = PairingOffer(radioId, newPairingCode(), it.connectedAddress), pairingResult = null) }
    }

    private fun resultText(result: RadioSettingResult): String = when (result) {
        RadioSettingResult.SENT -> "sent"
        RadioSettingResult.NOT_SENT -> "not sent, the radio was not connected or its settings could not be read"
        RadioSettingResult.NOT_CONFIRMED -> "not confirmed by the radio"
    }

    private fun scan() {
        scanJob?.cancel()
        local.update { it.copy(isScanning = true, foundRadios = emptyList(), scanMessage = "", isLocationOff = false) }
        scanJob = viewModelScope.launch {
            val result = runSuspendCatching {
                withTimeoutOrNull(SCAN_MS) { link.scan().collect(::addFound) }
            }
            val message = when {
                result.isFailure -> "The scan failed: ${result.exceptionOrNull()?.message.orEmpty()}"
                local.value.foundRadios.isEmpty() -> NOTHING_FOUND
                else -> ""
            }
            local.update { it.copy(isScanning = false, scanMessage = message) }
        }
    }

    private fun addFound(radio: FoundRadio) {
        // A radio seen again keeps its row, so the list does not move under the owner's finger.
        local.update { state ->
            val list = state.foundRadios
            val row = list.indexOfFirst { it.address == radio.address }
            state.copy(foundRadios = if (row < 0) list + radio else list.toMutableList().also { it[row] = radio })
        }
    }

    private fun connect(radio: FoundRadio) {
        scanJob?.cancel()
        local.update {
            it.copy(
                isScanning = false,
                foundRadios = emptyList(),
                scanMessage = "",
                pairingOffer = null,
                // A result names its code: picking another radio drops it, reconnecting the same keeps it.
                pairingResult = it.pairingResult?.takeIf { result -> result.address == radio.address },
                connectedAddress = radio.address,
                radioPicks = it.radioPicks + 1,
                regionMessage = "",
                nameOffer = null,
                nameMessage = "",
            )
        }
        settings.setRadioAddress(radio.address)
        // A check that still runs left through the radio before: stopped, so the exit can be checked again.
        viewModelScope.launch { checker.radioChanged() }
        viewModelScope.launch {
            installer?.connecting()
            link.connect(radio)
        }
    }

    companion object {
        /** What the screen says after a pairing code was tried; the only place the code is shown again. */
        fun pairingMessage(result: RadioSettingResult, radioId: RadioId, code: Int): String {
            val radio = radioIdText(radioId)
            return when (result) {
                RadioSettingResult.SENT ->
                    "The new pairing code $code was sent to radio $radio, which may restart. Keep the code. " +
                        "Once it is connected again, this tab reads the radio's settings: \"custom fixed code\" " +
                        "and no red warning mean it no longer pairs with 123456."
                RadioSettingResult.NOT_SENT ->
                    "No change was sent to radio $radio: it is not the radio connected now, " +
                        "or its Bluetooth settings could not be read."
                RadioSettingResult.NOT_CONFIRMED ->
                    "Radio $radio did not confirm the new pairing code $code. Keep the code: " +
                        "the radio may use it, or still the earlier setting."
            }
        }

        /** What the screen says after a region was tried. */
        fun regionMessage(result: RadioSettingResult, radioId: RadioId, region: String, kind: RadioKind): String {
            if (kind == RadioKind.RETICULUM) return reticulumRegionMessage(result, region)
            val radio = radioIdText(radioId)
            return when (result) {
                RadioSettingResult.SENT ->
                    "Region $region was sent to radio $radio, which may restart. " +
                        "Once it has reconnected, the region line shows the radio's own setting."
                RadioSettingResult.NOT_SENT ->
                    "No change was sent to radio $radio: it is not the radio connected now, " +
                        "or its radio settings could not be read."
                RadioSettingResult.NOT_CONFIRMED ->
                    "Radio $radio did not confirm region $region: it may use it, or still the earlier region."
            }
        }

        /** The app sets such a radio up itself, and sends nothing through one that did not take it. */
        private fun reticulumRegionMessage(result: RadioSettingResult, region: String): String = when (result) {
            RadioSettingResult.SENT -> "The radio is on, set for $region."
            RadioSettingResult.NOT_SENT -> "Nothing changed: the radio is not connected now."
            RadioSettingResult.NOT_CONFIRMED ->
                "The radio is not set for $region, and this app sends nothing through it now. Pick a region again. " +
                    "After a new connection the region line shows which one is used."
        }

        /**
         * What the screen says after a name was tried. [result] is null when the radio's old name
         * could not be kept, so nothing was sent. The words point at no offer: one made for the
         * radio's new name can be cancelled or leave the tab while they stay.
         */
        fun nameMessage(result: RadioNameResult?, offer: RadioNameOffer): String {
            val radio = radioIdText(offer.radioId)
            return when (result) {
                RadioNameResult.Sent ->
                    "The name \"${offer.to}\" was sent to radio $radio, which restarts now. " +
                        "Once it is connected again, the name line shows the name the radio has."
                RadioNameResult.NotSent ->
                    "No change was sent to radio $radio: it is not the radio connected now, or it did not give its name."
                // Shown only while no radio was tapped on this tab since the yes, so what changed is the
                // role: it was switched off, whatever it is by now.
                RadioNameResult.Dropped ->
                    "No name was sent to radio $radio: this phone was switched off as an exit before the name was written."
                RadioNameResult.NotConfirmed ->
                    "Radio $radio did not confirm the name \"${offer.to}\": it may have it, or still the earlier name. " +
                        "Connect again to read it."
                is RadioNameResult.Differs -> {
                    val isTagged = ExitName.isTagged(result.name)
                    val gives = if (result.name.isEmpty()) {
                        "Radio $radio now gives no name, so nothing was sent."
                    } else {
                        "Radio $radio now gives the name \"${result.name}\", so nothing was sent."
                    }
                    when {
                        offer.isTakeOff && !isTagged -> "The exit name is already off radio $radio. Nothing was sent."
                        !offer.isTakeOff && isTagged -> "Radio $radio is already named as an exit. Nothing was sent."
                        else -> gives
                    }
                }
                null -> "The radio's old name could not be kept on this phone, so nothing was sent to radio $radio. Try again."
            }
        }

        const val NOTHING_LEFT_OF_NAME =
            "Nothing would be left of this radio's name without the exit part. Give it a name in the Meshtastic app first."

        const val KEPT_NAME_UNREADABLE =
            "The name kept for this radio could not be read on this phone, so no name is offered. Try again."

        const val SCAN_MS = 20_000L
        private const val STOP_TIMEOUT_MS = 5_000L
        const val NOTHING_FOUND =
            "No radio found. Is the radio on, and Bluetooth on? On Android 10 and 11 location must be on too."
    }
}

/**
 * What a check of [exitId] found, said for the user. [isAnswered] when the exit itself answered,
 * and [canSendForThisPhone] when it said its node runs, on this phone's network. [atMs] is the
 * time of day the check ended, and [radioChanges] is [ExitChecker.radioChanges] when it began.
 */
data class ExitCheck(
    val exitId: RadioId,
    val text: String,
    val isProblem: Boolean,
    val isAnswered: Boolean = false,
    val canSendForThisPhone: Boolean = false,
    val atMs: Long = 0,
    val radioChanges: Int = 0,
)

/** Added where the advice is something to do on the exit phone: a stranger's exit is not the user's to fix. */
private const val NOT_YOURS = "If this is someone else's exit, pick another."

/**
 * A name offer as the tab shows it: beside the radio it was made for, only while that radio's
 * own answer on this connection is still the name it was worked out from, and, for naming,
 * only on an exit. Taking the name off is anyone's. An offer the tab does not show cannot be
 * confirmed.
 */
internal fun shownOffer(offer: RadioNameOffer?, own: OwnRadio?, isExit: Boolean): RadioNameOffer? =
    offer?.takeIf { own != null && it.radioId == own.id && it.from == own.nameRead && (it.isTakeOff || isExit) }

/** Whether the exit said its node runs, on [mine], this phone's network. */
private fun OffgridSender.ExitStatus.canSendFor(mine: OffgridNetwork?): Boolean =
    this is OffgridSender.ExitStatus.Answered && hasNode && mine != null && network == mine

/** The words for what [exitId] answered when asked which network its node runs. */
internal fun exitCheckOf(exitId: RadioId, status: OffgridSender.ExitStatus, mine: OffgridNetwork?): ExitCheck {
    fun name(n: OffgridNetwork) = if (n == OffgridNetwork.BITCOIN) "bitcoin (mainnet)" else n.name.lowercase()
    val (text, isProblem) = when (status) {
        is OffgridSender.ExitStatus.Answered -> when {
            !status.hasNode -> "The exit answered, but no node runs on it now. On the exit phone, open the Node tab. $NOT_YOURS" to true
            status.network == null ->
                "The exit answered with a network this app doesn't know. Put the same app version on both phones. $NOT_YOURS" to true
            mine == null -> "The exit's node runs on ${name(status.network)}." to false
            status.network != mine ->
                "The exit's node runs on ${name(status.network)}, and this phone is set to ${name(mine)}. " +
                    "It will refuse your sends until both phones use the same network. $NOT_YOURS" to true
            else -> {
                val rates = status.feeRates?.let { "It sent fee rates." } ?: "This exit sent no fee rates."
                "The exit says its node runs on ${name(status.network)}, like this phone. $rates" to false
            }
        }
        OffgridSender.ExitStatus.NoAnswer ->
            "No answer from this radio. It may be busy, out of reach, or not an exit. Check again in a minute, " +
                "or pick another. On your own exit phone, open the app and turn on This phone is an exit." to true
        is OffgridSender.ExitStatus.NotDelivered -> when (status.failure.reason) {
            SendFailureReason.NOT_CONNECTED -> "This phone's radio is not connected." to true
            SendFailureReason.KEY_UNKNOWN ->
                "This radio doesn't know the exit radio's key yet. Wait until the exit shows key known, then check again." to true
            SendFailureReason.KEY_CHANGED -> KEY_CHANGED_TEXT to true
            SendFailureReason.KEY_UNREADABLE -> KEY_UNREADABLE_TEXT to true
            else -> "The exit radio didn't confirm the question. Move the radios closer or check again." to true
        }
    }
    val isAnswered = status is OffgridSender.ExitStatus.Answered
    return ExitCheck(exitId, text, isProblem, isAnswered, canSendForThisPhone = status.canSendFor(mine))
}

/** The words for what saving an own server address came to. */
internal fun ownServerText(result: MempoolCheck.SaveResult?): String = when (result) {
    is MempoolCheck.SaveResult.Saved -> result.server?.let {
        val name = if (it.network == OffgridNetwork.BITCOIN) "bitcoin (mainnet)" else it.network.name.lowercase()
        "Using your server. Its block 0 is $name, so it checks only $name sends."
    } ?: "Using mempool.space again."
    MempoolCheck.SaveResult.BadAddress ->
        "This app calls only https addresses, or http to a .onion address. Home names like umbrel.local are refused."
    MempoolCheck.SaveResult.NoAnswer ->
        "Your server didn't answer. Check the address ends in /api, and for a .onion address turn Tor on in Settings. Nothing was changed."
    MempoolCheck.SaveResult.TorUnknown ->
        "Couldn't read whether Tor is on, so your server wasn't asked. Nothing was changed. Try again."
    null -> "Couldn't save the address. Nothing was changed."
}
