package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.MempoolCheck
import com.github.jvsena42.mandacaru.data.offgrid.ExitKeys
import com.github.jvsena42.mandacaru.data.offgrid.KeyCheck
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.KEY_CHANGED_TEXT
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.domain.offgrid.randomPairingCode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class RadioViewModel(
    private val link: RadioLink,
    private val settings: OffgridSettings,
    private val log: RadioLog,
    private val sends: ExitSends = ExitSends(),
    private val server: MempoolCheck? = null,
    private val newPairingCode: () -> Int = { randomPairingCode() },
    private val checker: ExitChecker = ExitChecker(link, settings, log),
    private val exitKeys: ExitKeys? = null,
) : ViewModel() {

    /** A pairing code shown for the radio [radioId], not set yet. */
    private data class PairingOffer(val radioId: Long, val code: Int, val address: String?)

    /** What the screen says about a code tried on the radio [radioId]; it names the code. */
    private data class PairingResult(val radioId: Long, val address: String?, val text: String)

    /** What only this screen knows: the running scan and whether a restart is owed. */
    private data class Local(
        val isScanning: Boolean = false,
        val foundRadios: List<FoundRadio> = emptyList(),
        val scanMessage: String = "",
        val isLocationOff: Boolean = false,
        val needsRestart: Boolean = false,
        val pairingOffer: PairingOffer? = null,
        val isSettingPairingCode: Boolean = false,
        val pairingResult: PairingResult? = null,
        /** The Bluetooth address last connected to from this screen. */
        val connectedAddress: String? = null,
        val isSettingRegion: Boolean = false,
        val regionMessage: String = "",
        val isCheckingExit: Boolean = false,
        val isSavingOwnServer: Boolean = false,
        val ownServerMessage: String = "",
        /** The last exit check, for the exit it names. */
        val exitCheck: ExitCheck? = null,
    )

    private val local = MutableStateFlow(Local())
    private var scanJob: Job? = null

    private val knownKeys = exitKeys?.known ?: MutableStateFlow(emptyMap())

    private val radio = combine(link.state, link.ownRadio, link.nodes, knownKeys, settings.exitId) { state, own, nodes, keys, exit ->
        val seen = nodes.firstOrNull { it.id == exit }?.key?.ifEmpty { null }
        RadioUiState(
            radioState = state,
            ownRadio = own,
            nodes = nodes,
            changedExitKey = seen?.takeIf { keys[exit] != null && keys[exit] != it },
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
        viewModelScope.launch { checker.last.collect { check -> local.update { it.copy(exitCheck = check) } } }
    }

    val uiState: StateFlow<RadioUiState> = combine(radio, chosen, log.lines, local, sends.list) { radio, chosen, lines, local, sent ->
        radio.copy(
            exitSends = sent,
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
            // An offer shows only beside the radio it was made for.
            pairingCodeOffer = local.pairingOffer?.takeIf { it.radioId == radio.ownRadio?.id }?.code,
            isSettingPairingCode = local.isSettingPairingCode,
            // Picking another radio drops a result, so it only ever shows beside its own radio.
            pairingMessage = local.pairingResult?.text.orEmpty(),
            regions = link.regions,
            isSettingRegion = local.isSettingRegion,
            regionMessage = local.regionMessage,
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
            RadioAction.OnLocationOff -> local.update { it.copy(isLocationOff = true, scanMessage = "") }
            RadioAction.OnLocationOn -> local.update { it.copy(isLocationOff = false) }
            is RadioAction.OnClickFoundRadio -> connect(action.radio)
            RadioAction.OnClickDisconnect -> {
                local.update { it.copy(pairingOffer = null) }
                settings.setRadioAddress(null)
                viewModelScope.launch { link.disconnect() }
            }
            is RadioAction.OnToggleExit -> toggleExit(action.isExit)
            is RadioAction.OnToggleSenderOnly -> {
                settings.setSenderOnly(action.isSenderOnly)
                local.update { it.copy(needsRestart = true) }
            }
            is RadioAction.OnToggleServer -> setUseServer(action.isOn)
            is RadioAction.OnSaveOwnServer -> saveOwnServer(action.address)
            is RadioAction.OnPickExit -> pickExit(action.radioId)
            is RadioAction.OnTrustExitKey -> trustExitKey(action.radioId, action.key)
            RadioAction.OnClickNewPairingCode -> offerPairingCode()
            is RadioAction.OnConfirmPairingCode -> setPairingCode(action.radioId, action.code)
            RadioAction.OnCancelPairingCode -> local.update { it.copy(pairingOffer = null) }
            is RadioAction.OnPickRegion -> setRegion(action.radioId, action.region)
        }
    }

    private fun toggleExit(isExit: Boolean) {
        // Leaving "sender only" for exit: the node only starts with the app.
        val nodeIsOff = settings.senderOnly.value
        settings.setExitMode(isExit)
        if (isExit && nodeIsOff) local.update { it.copy(needsRestart = true) }
    }

    private fun pickExit(radioId: Long) {
        val node = link.nodes.value.firstOrNull { it.id == radioId }
        viewModelScope.launch {
            // The key it has when picked is the one to hold it to; one kept earlier stays. Not
            // picked when that can't be saved: the next key seen would be taken for it.
            if (node?.hasKey == true && exitKeys?.check(node.id, node.key) == KeyCheck.UNREADABLE) {
                log.add("Sender: couldn't save the key of ${node.name}, so it wasn't picked. Try again.")
                return@launch
            }
            settings.setExitId(radioId)
            log.add("Sender: exit set to ${node?.name.orEmpty()}")
            // Asked at once: the user reads what this radio answers before signing anything.
            checker.check()
        }
    }

    private fun trustExitKey(radioId: Long, key: String) {
        val keys = exitKeys ?: return
        viewModelScope.launch {
            runSuspendCatching { keys.trust(radioId, key) }
                .onSuccess { log.add("Sender: new key accepted for ${radioIdText(radioId)}") }
                .onFailure { log.add("Sender: couldn't save the new key for ${radioIdText(radioId)}") }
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

    /** Sets the region the user picked; one write at a time. */
    private fun setRegion(radioId: Long, region: String) {
        if (local.value.isSettingRegion) return
        val address = local.value.connectedAddress
        local.update { it.copy(isSettingRegion = true, regionMessage = "") }
        viewModelScope.launch {
            val result = runSuspendCatching { link.setRegion(radioId, region) }
                .getOrDefault(RadioSettingResult.NOT_CONFIRMED)
            log.add("Radio: region $region for ${radioIdText(radioId)} ${resultText(result)}")
            // Shown only while the user stays with that radio, like a pairing result.
            val text = regionMessage(result, radioId, region).takeIf { address == local.value.connectedAddress }.orEmpty()
            local.update { it.copy(isSettingRegion = false, regionMessage = text) }
        }
    }

    /**
     * Sets the code the user was shown. The code never goes to the log, which users copy and
     * share; only the screen shows it.
     */
    private fun setPairingCode(shownRadioId: Long, shownCode: Int) {
        // Only the code on screen, for the radio on screen, when the user tapped is ever set.
        val offer = local.value.pairingOffer?.takeIf { it.radioId == shownRadioId && it.code == shownCode } ?: return
        if (local.value.isSettingPairingCode) return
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
        if (local.value.pairingOffer?.radioId == radioId || local.value.isSettingPairingCode) return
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
                regionMessage = "",
            )
        }
        settings.setRadioAddress(radio.address)
        viewModelScope.launch { link.connect(radio) }
    }

    companion object {
        /** What the screen says after a pairing code was tried; the only place the code is shown again. */
        fun pairingMessage(result: RadioSettingResult, radioId: Long, code: Int): String {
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
        fun regionMessage(result: RadioSettingResult, radioId: Long, region: String): String {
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

        const val SCAN_MS = 20_000L
        private const val STOP_TIMEOUT_MS = 5_000L
        const val NOTHING_FOUND =
            "No radio found. Is the radio on, and Bluetooth on? On Android 10 and 11 location must be on too."
    }
}

/** What a check of [exitId] found, said for the user. */
data class ExitCheck(val exitId: Long, val text: String, val isProblem: Boolean)

/** Added where the advice is something to do on the exit phone: a stranger's exit is not the user's to fix. */
private const val NOT_YOURS = "If this is someone else's exit, pick another."

/** The words for what [exitId] answered when asked which network its node runs. */
internal fun exitCheckOf(exitId: Long, status: OffgridSender.ExitStatus, mine: OffgridNetwork?): ExitCheck {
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
            else -> "The exit radio didn't confirm the question. Move the radios closer or check again." to true
        }
    }
    return ExitCheck(exitId, text, isProblem)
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
