package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId

sealed interface RadioAction {
    data object OnClickScan : RadioAction

    /** Ask the picked exit which network its node runs. */
    data object OnClickCheckExit : RadioAction
    data object OnBluetoothPermissionDenied : RadioAction
    /** Scan was tapped on Android 10 or 11 with Location off, where a scan finds nothing. */
    data object OnLocationOff : RadioAction
    /** Location is on again, for example after the user came back from its settings. */
    data object OnLocationOn : RadioAction
    data class OnClickFoundRadio(val radio: FoundRadio) : RadioAction
    data object OnClickDisconnect : RadioAction
    data class OnToggleExit(val isExit: Boolean) : RadioAction
    data class OnToggleSenderOnly(val isSenderOnly: Boolean) : RadioAction
    data class OnToggleServer(val isOn: Boolean) : RadioAction

    /** Use the server at [address] instead of mempool.space; empty goes back to mempool.space. */
    data class OnSaveOwnServer(val address: String) : RadioAction
    data class OnPickExit(val radioId: RadioId) : RadioAction

    /** The user says [key], the one the warning was shown for, is the exit radio's own. */
    data class OnTrustExitKey(val radioId: RadioId, val key: String) : RadioAction
    data object OnClickNewPairingCode : RadioAction
    data class OnConfirmPairingCode(val radioId: RadioId, val code: Int) : RadioAction
    data object OnCancelPairingCode : RadioAction
    data class OnPickRegion(val radioId: RadioId, val region: String) : RadioAction

    /** What the user does about the connected radio's name. */
    sealed interface Name : RadioAction

    /** Show the name the connected radio would get as an exit. Nothing is written yet. */
    data object OnClickNameAsExit : Name

    /** Show the name the connected radio would get with the exit part taken off. Nothing is written yet. */
    data object OnClickTakeExitNameOff : Name

    /** Write [name], the one shown, to the radio [radioId] it was shown for. */
    data class OnConfirmName(val radioId: RadioId, val name: String) : Name
    data object OnCancelName : Name
}
