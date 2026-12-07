package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.runtime.Stable
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState

@Stable
data class RadioUiState(
    val radioState: RadioState = RadioState.Disconnected,
    val ownRadio: OwnRadio? = null,
    val isScanning: Boolean = false,
    val foundRadios: List<FoundRadio> = emptyList(),
    val scanMessage: String = "",
    /** Location is off on a phone that needs it on to find a radio. */
    val isLocationOff: Boolean = false,
    val nodes: List<RadioNode> = emptyList(),
    val exitId: Long? = null,
    val isExit: Boolean = false,
    val isSenderOnly: Boolean = false,
    val needsRestart: Boolean = false,
    /** A new pairing code shown for the user to write down before it is set, or null. */
    val pairingCodeOffer: Int? = null,
    val isSettingPairingCode: Boolean = false,
    val pairingMessage: String = "",
    /** The regions the user can pick for the connected radio. */
    val regions: List<String> = emptyList(),
    val isSettingRegion: Boolean = false,
    val regionMessage: String = "",
    val logLines: List<String> = emptyList(),
    /** What this exit's node took from other phones since the app started, newest first. */
    val exitSends: List<ExitSends.Sent> = emptyList(),
)
