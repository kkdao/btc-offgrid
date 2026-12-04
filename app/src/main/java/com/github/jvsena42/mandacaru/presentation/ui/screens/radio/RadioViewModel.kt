package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.PairingCodeResult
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
    private val scanMs: Long = SCAN_MS,
    private val newPairingCode: () -> Int = { randomPairingCode() },
) : ViewModel() {

    /** A pairing code shown for the radio [radioId], not set yet. */
    private data class PairingOffer(val radioId: Long, val code: Int)

    /** What only this screen knows: the running scan and whether a restart is owed. */
    private data class Local(
        val isScanning: Boolean = false,
        val foundRadios: List<FoundRadio> = emptyList(),
        val scanMessage: String = "",
        val needsRestart: Boolean = false,
        val pairingOffer: PairingOffer? = null,
        val isSettingPairingCode: Boolean = false,
        val pairingMessage: String = "",
    )

    private val local = MutableStateFlow(Local())
    private var scanJob: Job? = null

    private val radio = combine(link.state, link.ownRadio, link.nodes) { state, own, nodes ->
        RadioUiState(radioState = state, ownRadio = own, nodes = nodes)
    }

    private val chosen = combine(settings.exitMode, settings.senderOnly, settings.exitId) { isExit, isSenderOnly, exitId ->
        RadioUiState(isExit = isExit, isSenderOnly = isSenderOnly, exitId = exitId)
    }

    val uiState: StateFlow<RadioUiState> = combine(radio, chosen, log.lines, local) { radio, chosen, lines, local ->
        radio.copy(
            isExit = chosen.isExit,
            isSenderOnly = chosen.isSenderOnly,
            exitId = chosen.exitId,
            logLines = lines,
            isScanning = local.isScanning,
            foundRadios = local.foundRadios,
            scanMessage = local.scanMessage,
            needsRestart = local.needsRestart,
            // An offer shows only beside the radio it was made for.
            pairingCodeOffer = local.pairingOffer?.takeIf { it.radioId == radio.ownRadio?.id }?.code,
            isSettingPairingCode = local.isSettingPairingCode,
            pairingMessage = local.pairingMessage,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RadioUiState())

    fun onAction(action: RadioAction) {
        when (action) {
            RadioAction.OnClickScan -> scan()
            RadioAction.OnBluetoothPermissionDenied ->
                local.update { it.copy(scanMessage = "Without the Bluetooth permission the app cannot find a radio.") }
            is RadioAction.OnClickFoundRadio -> connect(action.radio)
            RadioAction.OnClickDisconnect -> {
                local.update { it.copy(pairingOffer = null) }
                viewModelScope.launch { link.disconnect() }
            }
            is RadioAction.OnToggleExit -> {
                // Leaving "sender only" for exit: the node only starts with the app.
                val nodeIsOff = settings.senderOnly.value
                settings.setExitMode(action.isExit)
                if (action.isExit && nodeIsOff) local.update { it.copy(needsRestart = true) }
            }
            is RadioAction.OnToggleSenderOnly -> {
                settings.setSenderOnly(action.isSenderOnly)
                local.update { it.copy(needsRestart = true) }
            }
            is RadioAction.OnPickExit -> {
                settings.setExitId(action.radioId)
                log.add("Sender: exit set to ${link.nodes.value.firstOrNull { it.id == action.radioId }?.name.orEmpty()}")
            }
            RadioAction.OnClickNewPairingCode -> offerPairingCode()
            RadioAction.OnConfirmPairingCode -> setPairingCode()
            RadioAction.OnCancelPairingCode -> local.update { it.copy(pairingOffer = null) }
        }
    }

    /**
     * Sets the code the user was shown. The code never goes to the log, which users copy and
     * share; only the screen shows it.
     */
    private fun setPairingCode() {
        val offer = local.value.pairingOffer ?: return
        if (local.value.isSettingPairingCode) return
        local.update { it.copy(isSettingPairingCode = true) }
        viewModelScope.launch {
            val result = runSuspendCatching { link.setPairingCode(offer.radioId, offer.code) }
                .getOrDefault(PairingCodeResult.NOT_CONFIRMED)
            log.add("Radio: new pairing code for ${radioIdText(offer.radioId)} ${resultText(result)}")
            local.update {
                it.copy(
                    pairingOffer = null,
                    isSettingPairingCode = false,
                    pairingMessage = pairingMessage(result, offer.radioId, offer.code),
                )
            }
        }
    }

    /** Offers a code for the radio connected now; a connect, disconnect or cancel drops it. */
    private fun offerPairingCode() {
        val radioId = link.ownRadio.value?.id ?: return
        local.update { it.copy(pairingOffer = PairingOffer(radioId, newPairingCode()), pairingMessage = "") }
    }

    private fun resultText(result: PairingCodeResult): String = when (result) {
        PairingCodeResult.SENT -> "sent, not confirmed until the radio reports it"
        PairingCodeResult.NOT_SENT -> "not sent, that radio is not connected"
        PairingCodeResult.NOT_CONFIRMED -> "not confirmed by the radio"
    }

    private fun scan() {
        scanJob?.cancel()
        local.update { it.copy(isScanning = true, foundRadios = emptyList(), scanMessage = "") }
        scanJob = viewModelScope.launch {
            val result = runSuspendCatching {
                withTimeoutOrNull(scanMs) { link.scan().collect(::addFound) }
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
        local.update { state ->
            state.copy(foundRadios = state.foundRadios.filterNot { it.address == radio.address } + radio)
        }
    }

    private fun connect(radio: FoundRadio) {
        scanJob?.cancel()
        local.update { it.copy(isScanning = false, foundRadios = emptyList(), scanMessage = "", pairingOffer = null) }
        viewModelScope.launch { link.connect(radio) }
    }

    companion object {
        /** What the screen says after a pairing code was tried; the only place the code is shown again. */
        fun pairingMessage(result: PairingCodeResult, radioId: Long, code: Int): String {
            val radio = radioIdText(radioId)
            return when (result) {
                PairingCodeResult.SENT ->
                    "The new pairing code $code was sent to radio $radio, which may restart. Keep the code. " +
                        "Once it is connected again, this tab says \"own code\" if the radio took it."
                PairingCodeResult.NOT_SENT -> "Radio $radio is not connected, so nothing was changed."
                PairingCodeResult.NOT_CONFIRMED ->
                    "Radio $radio did not confirm the new pairing code $code. Keep the code: " +
                        "the radio may use it, or still the earlier setting."
            }
        }

        const val SCAN_MS = 20_000L
        private const val STOP_TIMEOUT_MS = 5_000L
        const val NOTHING_FOUND =
            "No radio found. Is the radio on, and Bluetooth on? On Android 10 and 11 location must be on too."
    }
}
