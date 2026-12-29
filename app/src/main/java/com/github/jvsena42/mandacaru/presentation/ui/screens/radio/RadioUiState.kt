package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.runtime.Stable
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState

@Stable
data class RadioUiState(
    val radioState: RadioState = RadioState.Disconnected,
    /** The kind of radio this run of the app uses. */
    val kind: RadioKind = RadioKind.MESHTASTIC,
    /** The kind the next start of the app uses. */
    val chosenKind: RadioKind = kind,
    /** Putting RNode on a radio, when this run of the app uses such radios. */
    val install: InstallState = InstallState.Off,
    val ownRadio: OwnRadio? = null,
    val isScanning: Boolean = false,
    val foundRadios: List<FoundRadio> = emptyList(),
    val scanMessage: String = "",
    /** Location is off on a phone that needs it on to find a radio. */
    val isLocationOff: Boolean = false,
    val nodes: List<RadioNode> = emptyList(),
    val exitId: RadioId? = null,
    /** The picked exit's key when it is not the one it had before: nothing is sent to it. */
    val changedExitKey: String? = null,
    val isExit: Boolean = false,
    val isSenderOnly: Boolean = false,
    val needsRestart: Boolean = false,
    /** The choices this phone could not save, gone at the next start of the app. */
    val notKept: Set<OffgridSettings.Choice> = emptySet(),
    /** A new pairing code shown for the user to write down before it is set, or null. */
    val pairingCodeOffer: Int? = null,
    val isSettingPairingCode: Boolean = false,
    val pairingMessage: String = "",
    /** The regions the user can pick for the connected radio. */
    val regions: List<String> = emptyList(),
    val isSettingRegion: Boolean = false,
    val regionMessage: String = "",
    /** A new name shown for the connected radio before it is written, or null. */
    val nameOffer: RadioNameOffer? = null,
    val isSettingName: Boolean = false,
    val nameMessage: String = "",
    val logLines: List<String> = emptyList(),
    /** Waiting for the picked exit to say which network its node runs. */
    val isCheckingExit: Boolean = false,
    /** What the picked exit said, or that it said nothing; empty before a check. */
    val exitCheckText: String = "",
    /** The check found something that stops a send, such as no node or another network. */
    val isExitCheckProblem: Boolean = false,
    /** Whether the exit asks mempool.space to test each send first and for fee rates; null before it is read. */
    val usesServer: Boolean? = null,
    /** The exit's own server address, "" for mempool.space. */
    val ownServer: String = "",
    val isSavingOwnServer: Boolean = false,
    /** What the last save of an own server came to. */
    val ownServerMessage: String = "",
    /** What this exit's node took from other phones since the app started, newest first. */
    val exitSends: List<ExitSends.Sent> = emptyList(),
) {
    /** One write to the radio at a time: no name, region or pairing code is offered or written while another is on its way. */
    val isWritingSetting: Boolean get() = isSettingName || isSettingRegion || isSettingPairingCode
}

/**
 * A name shown for the radio [radioId], not written yet: [to] in place of [from], the name the
 * radio gave. [address] is the Bluetooth address of the radio last tapped on the Radio tab when
 * it was shown, null when none was tapped since the tab's state was made, as for a radio the
 * app connected to by itself when it started.
 */
data class RadioNameOffer(val radioId: RadioId, val from: String, val to: String, val isTakeOff: Boolean, val address: String? = null)
