package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.install.Harm
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallWay
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButton
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButtonKind
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalHint
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors

/** Puts RNode on a radio: one button, then the way, the radio, a yes, and how it went. */
@Composable
internal fun InstallSteps(state: InstallState, onAction: (RadioAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            InstallState.Off -> {
                TerminalHint(stringResource(R.string.radio_install_hint))
                Tap(R.string.radio_install, "radio_install") { onAction(RadioAction.OnClickInstall) }
            }
            is InstallState.Choosing -> {
                if (state.note.isNotEmpty()) Note(state.note)
                Ways(onAction)
                Leave(onAction)
            }
            is InstallState.Picking -> Radios(state, onAction)
            is InstallState.Reading -> {
                val name = state.name
                TerminalHint(
                    if (name == null) stringResource(R.string.radio_install_reading_cable) else stringResource(R.string.radio_install_reading, name),
                )
                Moving()
                Leave(onAction)
            }
            is InstallState.Ready -> {
                val ready = if (state.way == InstallWay.CABLE) R.string.radio_install_ready_cable else R.string.radio_install_ready
                TerminalHint(stringResource(ready, state.name))
                state.battery?.let { TerminalHint(stringResource(R.string.radio_install_battery, it)) }
                Note(stringResource(R.string.radio_install_replaces))
                val halfDone = state.halfDone
                if (halfDone != null) Note(stringResource(R.string.radio_install_is_it, halfDone))
                val yes = if (halfDone == null) R.string.radio_install_confirm else R.string.radio_install_confirm_it
                Tap(yes, "radio_install_confirm", TerminalButtonKind.SOLID) { onAction(RadioAction.OnConfirmInstall) }
                Leave(onAction)
            }
            is InstallState.Installing -> {
                Note(state.percent?.let { stringResource(R.string.radio_install_percent, it) } ?: stringResource(R.string.radio_install_starting))
                Moving(state.percent)
                TerminalHint(stringResource(if (state.way == InstallWay.CABLE) R.string.radio_install_stay_cable else R.string.radio_install_stay))
            }
            is InstallState.Done -> Finished(state, onAction)
            is InstallState.Failed -> NotInstalled(state, onAction)
            is InstallState.CutOff -> {
                Note(state.note.ifEmpty { stringResource(R.string.radio_install_cut_off, state.name) })
                if (state.note.isEmpty()) {
                    Tap(R.string.radio_install_go_on, "radio_install_retry", TerminalButtonKind.SOLID) { onAction(RadioAction.OnRetryInstall) }
                }
                Tap(R.string.radio_install_cable, "radio_install_cable") { onAction(RadioAction.OnInstallByCable) }
                Tap(R.string.radio_install_is_fine, "radio_install_leave") { onAction(RadioAction.OnLeaveInstall) }
            }
        }
    }
}

@Composable
private fun Radios(state: InstallState.Picking, onAction: (RadioAction) -> Unit) {
    TerminalHint(stringResource(if (state.isScanning) R.string.radio_install_looking else R.string.radio_install_pick))
    if (state.isScanning) Moving()
    state.radios.forEach { radio ->
        FoundRadioRow(radio, tag = "radio_install_item", does = R.string.radio_install_use) { onAction(RadioAction.OnPickInstallRadio(radio)) }
    }
    if (state.radios.isNotEmpty()) TerminalHint(stringResource(R.string.radio_install_code))
    if (state.note.isNotEmpty()) Note(state.note)
    if (!state.isScanning) BluetoothTap(R.string.radio_install_look_again, onAction)
    Leave(onAction)
}

@Composable
private fun Finished(state: InstallState.Done, onAction: (RadioAction) -> Unit) {
    val radio = state.radio
    TerminalHint(
        stringResource(if (radio == null) R.string.radio_install_done_cable else R.string.radio_install_done),
        color = TerminalColors.Phosphor,
        modifier = Modifier.testTag("radio_install_done"),
    )
    TerminalHint(stringResource(R.string.radio_install_done_no_ask))
    if (state.note.isNotEmpty()) Note(state.note)
    if (radio == null) {
        Tap(R.string.radio_install_close, "radio_install_leave") { onAction(RadioAction.OnLeaveInstall) }
    } else {
        Tap(R.string.radio_install_connect, "radio_install_connect", TerminalButtonKind.SOLID) {
            onAction(RadioAction.OnClickFoundRadio(radio))
        }
    }
}

@Composable
private fun NotInstalled(state: InstallState.Failed, onAction: (RadioAction) -> Unit) {
    Note(stringResource(R.string.radio_install_failed, state.reason))
    TerminalHint(
        stringResource(
            when (state.harm) {
                Harm.NONE -> R.string.radio_install_harm_none
                Harm.RESTARTED -> R.string.radio_install_harm_restarted
                Harm.ERASED -> R.string.radio_install_harm_erased
            },
        ),
    )
    if (state.note.isNotEmpty()) Note(state.note)
    if (state.canRetry) {
        Tap(R.string.radio_install_retry, "radio_install_retry", TerminalButtonKind.SOLID) { onAction(RadioAction.OnRetryInstall) }
    }
    Ways(onAction, hasBluetooth = !state.canRetry)
    Leave(onAction)
}

@Composable
private fun Ways(onAction: (RadioAction) -> Unit, hasBluetooth: Boolean = true) {
    if (hasBluetooth) BluetoothTap(R.string.radio_install_bluetooth, onAction)
    Tap(R.string.radio_install_cable, "radio_install_cable") { onAction(RadioAction.OnInstallByCable) }
}

/** Asks for the Bluetooth permission first, when the phone has not given it yet. */
@Composable
private fun BluetoothTap(text: Int, onAction: (RadioAction) -> Unit) {
    val context = LocalContext.current
    val currentOnAction by rememberUpdatedState(onAction)
    val noPermission = stringResource(R.string.radio_install_no_permission)
    val locationOff = stringResource(R.string.radio_location_off)
    val look = {
        currentOnAction(if (needsLocation(context)) RadioAction.OnInstallBluetoothRefused(locationOff) else RadioAction.OnInstallByBluetooth)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) look() else currentOnAction(RadioAction.OnInstallBluetoothRefused(noPermission))
    }
    Tap(text, "radio_install_bluetooth") {
        if (hasBluetoothPermissions(context)) look() else launcher.launch(bluetoothPermissions())
    }
}

@Composable
private fun Leave(onAction: (RadioAction) -> Unit) =
    Tap(R.string.radio_install_leave, "radio_install_leave", TerminalButtonKind.DANGER) { onAction(RadioAction.OnLeaveInstall) }

@Composable
private fun Tap(text: Int, tag: String, kind: TerminalButtonKind = TerminalButtonKind.OUTLINE, onClick: () -> Unit) =
    TerminalButton(text = stringResource(text), onClick = onClick, kind = kind, modifier = Modifier.fillMaxWidth().testTag(tag))

@Composable
private fun Note(text: String) = TerminalHint(text, color = TerminalColors.Amber, modifier = Modifier.testTag("radio_install_note"))

@Composable
private fun Moving(percent: Int? = null) {
    if (percent == null) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = TerminalColors.Phosphor, trackColor = TerminalColors.Line)
    } else {
        LinearProgressIndicator(
            progress = { percent / WHOLE },
            modifier = Modifier.fillMaxWidth(),
            color = TerminalColors.Phosphor,
            trackColor = TerminalColors.Line,
        )
    }
}

private const val WHOLE = 100f
