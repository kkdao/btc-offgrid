package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import android.Manifest
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.presentation.utils.VibrateOnNew
import android.content.Context
import androidx.lifecycle.compose.LifecycleResumeEffect
import android.os.PowerManager
import android.net.Uri
import android.content.Intent
import android.location.LocationManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.github.jvsena42.mandacaru.presentation.utils.rememberCopy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.location.LocationManagerCompat
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.ExitSends
import com.github.jvsena42.mandacaru.domain.offgrid.ExitName
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioRegions
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.domain.offgrid.recentFirst
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.RowScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.github.jvsena42.mandacaru.presentation.ui.components.aboveBar
import com.github.jvsena42.mandacaru.presentation.ui.components.AboveBar
import com.github.jvsena42.mandacaru.presentation.ui.components.SignalBars
import com.github.jvsena42.mandacaru.presentation.ui.components.StatusLed
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButton
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButtonKind
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalField
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalHint
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalLog
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalPanel
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalSwitchRow
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalTitle
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.utils.rememberAdaptiveLayout
import org.koin.androidx.compose.koinViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.Locale
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun ScreenRadio(
    restartApplication: () -> Unit,
    bottomContentPadding: Dp = 0.dp,
    isSentListAsked: Boolean = false,
    isOpenTab: Boolean = true,
    onSentListShown: () -> Unit = {},
    viewModel: RadioViewModel = koinViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    ScreenRadioContent(
        uiState = uiState,
        onAction = viewModel::onAction,
        restartApplication = restartApplication,
        bottomContentPadding = bottomContentPadding,
        isSentListAsked = isSentListAsked,
        isOpenTab = isOpenTab,
        onSentListShown = onSentListShown,
    )
}

@Composable
fun ScreenRadioContent(
    uiState: RadioUiState,
    onAction: (RadioAction) -> Unit,
    restartApplication: () -> Unit,
    modifier: Modifier = Modifier,
    bottomContentPadding: Dp = 0.dp,
    isSentListAsked: Boolean = false,
    isOpenTab: Boolean = true,
    onSentListShown: () -> Unit = {},
) {
    val layout = rememberAdaptiveLayout()
    // The exit's sent notice opens this tab for the list of what it sent, which sits below the
    // first screenful: scrolled to once, when the phone is an exit and so has the list.
    val sentList = remember { AboveBar() }
    val coveredPx by rememberUpdatedState(with(LocalDensity.current) { bottomContentPadding.toPx() })
    val currentOnSentListShown by rememberUpdatedState(onSentListShown)
    val isExit by rememberUpdatedState(uiState.isExit)
    val currentIsOpenTab by rememberUpdatedState(isOpenTab)
    LaunchedEffect(isSentListAsked) {
        if (!isSentListAsked) return@LaunchedEffect
        // Whether the phone is an exit is read from storage a moment after the tab opens. A phone
        // that is no exit by then has no list, and the ask is let go, not kept for later.
        try {
            val hasList = withTimeoutOrNull(SENT_LIST_WAIT_MS) { snapshotFlow { isExit }.first { it } } != null
            if (hasList) {
                // The list is drawn in the frame after the one that learned the phone is an exit.
                withFrameNanos { }
                // Another tab tapped during the wait stays open.
                if (currentIsOpenTab) sentList.bringIntoView(coveredPx)
            }
        } finally {
            // Also when a touch stops the scroll half way: the next notice asks anew.
            currentOnSentListShown()
        }
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TerminalColors.Screen),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = layout.maxContentWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = layout.horizontalPadding)
                .padding(top = 16.dp, bottom = bottomContentPadding + 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            TerminalTitle(stringResource(R.string.radio_title)) {
                StatusLed(color = ledColor(uiState.radioState), isPulsing = isBusy(uiState))
            }
            LinkPanel(uiState = uiState, onAction = onAction)
            RolePanel(uiState = uiState, onAction = onAction, restartApplication = restartApplication)
            KindPanel(uiState = uiState, onAction = onAction, restartApplication = restartApplication)
            ExitPanel(uiState = uiState, onAction = onAction)
            if (uiState.isExit) {
                Box(modifier = Modifier.aboveBar(sentList)) { ExitSendsPanel(sends = uiState.exitSends) }
            }
            LogPanel(lines = uiState.logLines)
        }
    }
}

private fun isBusy(uiState: RadioUiState): Boolean =
    uiState.isScanning || uiState.radioState is RadioState.Connecting

private fun ledColor(state: RadioState): Color = when (state) {
    RadioState.Connected -> TerminalColors.Phosphor
    RadioState.Connecting -> TerminalColors.Amber
    RadioState.Disconnected -> TerminalColors.TextFaint
    is RadioState.Failed -> TerminalColors.Red
}

@Composable
private fun LinkPanel(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    val context = LocalContext.current
    val currentOnAction by rememberUpdatedState(onAction)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            currentOnAction(scanOrLocationOff(context))
        } else {
            currentOnAction(RadioAction.OnBluetoothPermissionDenied)
        }
    }
    val onScan = {
        if (hasBluetoothPermissions(context)) {
            onAction(scanOrLocationOff(context))
        } else {
            permissionLauncher.launch(bluetoothPermissions())
        }
    }
    val isConnected = uiState.radioState is RadioState.Connected
    val isLinked = isConnected || uiState.radioState is RadioState.Connecting
    // Connected, and the exit's answer to check this exit.
    VibrateOnNew(isConnected.takeIf { it })
    VibrateOnNew(uiState.exitCheckText.takeIf { it.isNotEmpty() })

    TerminalPanel(title = stringResource(R.string.radio_connection_title), isLit = isConnected) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusLed(color = ledColor(uiState.radioState), isPulsing = isBusy(uiState))
            Text(
                statusText(uiState.radioState),
                color = ledColor(uiState.radioState).takeIf { isLinked } ?: TerminalColors.Text,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("radio_status"),
            )
        }
        uiState.ownRadio?.let {
            OwnRadioDetails(it)
            RegionPicker(it, uiState, onAction)
        }
        if (uiState.regionMessage.isNotEmpty()) {
            TerminalHint(uiState.regionMessage, color = TerminalColors.Amber, modifier = Modifier.testTag("radio_region_message"))
        }
        if (uiState.ownRadio?.pairing?.isEasy == true) PairingCodePanel(uiState, onAction)
        if (uiState.pairingMessage.isNotEmpty()) {
            TerminalHint(uiState.pairingMessage, color = TerminalColors.Amber, modifier = Modifier.testTag("radio_pairing_message"))
        }
        if (isConnected) uiState.ownRadio?.let { ExitNamePanel(it, uiState, onAction) }
        if (uiState.nameMessage.isNotEmpty()) {
            TerminalHint(uiState.nameMessage, color = TerminalColors.Amber, modifier = Modifier.testTag("radio_name_message"))
        }
        if (isBusy(uiState)) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = TerminalColors.Phosphor,
                trackColor = TerminalColors.Line,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TerminalButton(
                text = stringResource(R.string.radio_scan),
                onClick = onScan,
                kind = if (isLinked) TerminalButtonKind.OUTLINE else TerminalButtonKind.SOLID,
                isEnabled = !uiState.isScanning,
                modifier = Modifier.testTag("radio_scan"),
            )
            // Also after a failed try, so a saved radio that is gone can be forgotten.
            if (uiState.radioState !is RadioState.Disconnected) {
                TerminalButton(
                    text = stringResource(R.string.radio_disconnect),
                    onClick = { onAction(RadioAction.OnClickDisconnect) },
                    kind = TerminalButtonKind.DANGER,
                    modifier = Modifier.testTag("radio_disconnect"),
                )
            }
        }
        if (uiState.scanMessage.isNotEmpty()) TerminalHint(uiState.scanMessage, color = TerminalColors.Amber)
        if (uiState.isLocationOff) LocationOffPrompt(onLocationOn = { onAction(RadioAction.OnLocationOn) })
        uiState.foundRadios.forEach { radio ->
            FoundRadioRow(radio = radio, onClick = { onAction(RadioAction.OnClickFoundRadio(radio)) })
        }
        // Android asks for a code only when pairing a radio picked from this list.
        if (uiState.foundRadios.isNotEmpty() && !isConnected) {
            val note = if (uiState.kind == RadioKind.RETICULUM) R.string.radio_pin_note_reticulum else R.string.radio_pin_note
            TerminalHint(stringResource(note), modifier = Modifier.testTag("radio_pin_note"))
        }
    }
}

@Composable
private fun OwnRadioDetails(own: OwnRadio) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TerminalField(
            label = stringResource(R.string.radio_field_name),
            // The radio's own answer when it gave one: the library's copy can run ahead of the radio.
            value = "${own.nameRead ?: own.name} ${radioIdText(own.id)}",
            modifier = Modifier.testTag("radio_own_name"),
        )
        own.model?.let {
            TerminalField(stringResource(R.string.radio_field_model), it, Modifier.testTag("radio_own_model"))
        }
        own.firmware?.let {
            TerminalField(stringResource(R.string.radio_field_firmware), it, Modifier.testTag("radio_own_firmware"))
        }
        if (own.region == REGION_UNSET) {
            TerminalHint(
                stringResource(R.string.radio_region_unset),
                color = TerminalColors.Red,
                modifier = Modifier.testTag("radio_own_region"),
            )
        } else {
            TerminalField(
                label = stringResource(R.string.radio_field_region),
                value = own.region?.let { RadioRegions.describe(it) } ?: stringResource(R.string.radio_region_not_read),
                modifier = Modifier.testTag("radio_own_region"),
            )
        }
        own.frequencyHz?.let {
            val mhz = String.format(Locale.ROOT, "%.1f MHz", it / HZ_PER_MHZ)
            TerminalField(stringResource(R.string.radio_field_frequency), mhz, Modifier.testTag("radio_own_frequency"))
        }
        pairingText(own.pairing)?.let {
            TerminalField(
                label = stringResource(R.string.radio_field_pairing),
                value = stringResource(it),
                modifier = Modifier.testTag("radio_own_pairing"),
            )
        }
        own.battery?.let {
            TerminalField(
                label = stringResource(R.string.radio_field_battery),
                value = it.text(),
                modifier = Modifier.testTag("radio_own_battery"),
            )
            if (it.isLow) {
                TerminalHint(
                    stringResource(R.string.radio_battery_low),
                    color = TerminalColors.Red,
                    modifier = Modifier.testTag("radio_battery_low"),
                )
            }
        }
    }
}

/**
 * A button that opens a search by country; each match shows the region and its band, and
 * picking one sets that region on the connected radio.
 */
@Composable
private fun RegionPicker(own: OwnRadio, uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TerminalButton(
            text = stringResource(if (isOpen) R.string.radio_region_close else R.string.radio_region_change),
            onClick = { isOpen = !isOpen },
            isEnabled = !uiState.isWritingSetting,
            modifier = Modifier.testTag("radio_region_change"),
        )
        if (!isOpen) return@Column
        TerminalHint(stringResource(R.string.radio_region_hint))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.radio_region_search)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("radio_region_search"),
        )
        if (query.isBlank()) return@Column
        val choices = RadioRegions.choices(query, uiState.regions)
        if (choices.isEmpty()) {
            TerminalHint(stringResource(R.string.radio_region_no_match), modifier = Modifier.testTag("radio_region_no_match"))
        }
        choices.forEach { choice ->
            val onPick = {
                isOpen = false
                query = ""
                onAction(RadioAction.OnPickRegion(own.id, choice.region))
            }
            // Not tappable while another setting is on its way: the tap would close the list and write nothing.
            val onTap = onPick.takeIf { !uiState.isWritingSetting }
            PanelRow(onClick = onTap, tag = "radio_region_item", isLit = choice.region == own.region) {
                Column {
                    Text(choice.country, color = TerminalColors.TextBright, style = MaterialTheme.typography.bodyLarge)
                    Text(RadioRegions.describe(choice.region), color = TerminalColors.Text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** The pairing line for a radio that is not easy to pair with; the easy ones get the warning instead. */
private fun pairingText(pairing: Pairing): Int? = when (pairing) {
    Pairing.OWN_CODE -> R.string.radio_pairing_own
    Pairing.RANDOM_CODE -> R.string.radio_pairing_random
    Pairing.NOT_REPORTED -> R.string.radio_pairing_not_reported
    Pairing.NO_CODE, Pairing.DEFAULT_CODE -> null
}

/** The warning for a radio anyone near can pair with, and the steps to give it its own code. */
/**
 * Names the connected radio as an exit, or takes that name off again. A name change restarts the
 * radio, so each one is shown first and written only on a tap. Naming is offered on an exit
 * phone; taking the name off on any phone, since the name stays on the radio.
 */
@Composable
private fun ExitNamePanel(own: OwnRadio, uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    val name = own.nameRead
    val offer = uiState.nameOffer
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            offer != null -> {
                Text(
                    stringResource(if (offer.isTakeOff) R.string.radio_name_take_off_offer else R.string.radio_name_offer, offer.to),
                    color = TerminalColors.TextBright,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("radio_name_offer"),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TerminalButton(
                        text = stringResource(R.string.radio_name_confirm),
                        onClick = { onAction(RadioAction.OnConfirmName(offer.radioId, offer.to)) },
                        isEnabled = !uiState.isWritingSetting,
                        modifier = Modifier.testTag("radio_name_confirm"),
                    )
                    TerminalButton(
                        text = stringResource(R.string.radio_name_cancel),
                        onClick = { onAction(RadioAction.OnCancelName) },
                        kind = TerminalButtonKind.OUTLINE,
                        isEnabled = !uiState.isSettingName,
                        modifier = Modifier.testTag("radio_name_cancel"),
                    )
                }
            }
            // Asked, and the radio gave no name: said where a name button would be, on an exit and
            // on any phone whose radio looks named as an exit. Nothing is said while the answer is
            // out or after a write, when the name is simply not known yet.
            name == null -> if (own.isNameAnswered && (uiState.isExit || ExitName.isTagged(own.name))) {
                TerminalHint(stringResource(R.string.radio_name_not_read), modifier = Modifier.testTag("radio_name_not_read"))
            }
            ExitName.isTagged(name) -> {
                TerminalHint(stringResource(R.string.radio_named_exit), modifier = Modifier.testTag("radio_named_exit"))
                TerminalButton(
                    text = stringResource(R.string.radio_name_take_off),
                    onClick = { onAction(RadioAction.OnClickTakeExitNameOff) },
                    kind = TerminalButtonKind.OUTLINE,
                    isEnabled = !uiState.isWritingSetting,
                    modifier = Modifier.testTag("radio_name_take_off"),
                )
            }
            uiState.isExit && ExitName.tagged(name) != null -> {
                TerminalHint(stringResource(R.string.radio_name_as_exit_hint), modifier = Modifier.testTag("radio_name_as_exit_hint"))
                TerminalButton(
                    text = stringResource(R.string.radio_name_as_exit),
                    onClick = { onAction(RadioAction.OnClickNameAsExit) },
                    kind = TerminalButtonKind.OUTLINE,
                    isEnabled = !uiState.isWritingSetting,
                    modifier = Modifier.testTag("radio_name_as_exit"),
                )
            }
        }
    }
}

@Composable
private fun PairingCodePanel(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TerminalHint(stringResource(R.string.radio_pairing_easy), color = TerminalColors.Red, modifier = Modifier.testTag("radio_pairing_easy"))
        val offer = uiState.pairingCodeOffer
        val radioId = uiState.ownRadio?.id
        if (offer == null || radioId == null) {
            TerminalButton(
                text = stringResource(R.string.radio_pairing_new),
                onClick = { onAction(RadioAction.OnClickNewPairingCode) },
                isEnabled = !uiState.isWritingSetting,
                modifier = Modifier.testTag("radio_pairing_new"),
            )
            return@Column
        }
        Text(
            stringResource(R.string.radio_pairing_offer, offer.toString()),
            color = TerminalColors.TextBright,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("radio_pairing_offer"),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TerminalButton(
                text = stringResource(R.string.radio_pairing_confirm),
                onClick = { onAction(RadioAction.OnConfirmPairingCode(radioId, offer)) },
                kind = TerminalButtonKind.SOLID,
                isEnabled = !uiState.isWritingSetting,
                modifier = Modifier.testTag("radio_pairing_confirm"),
            )
            TerminalButton(
                text = stringResource(R.string.radio_pairing_cancel),
                onClick = { onAction(RadioAction.OnCancelPairingCode) },
                isEnabled = !uiState.isSettingPairingCode,
                modifier = Modifier.testTag("radio_pairing_cancel"),
            )
        }
    }
}

/** A tappable line inside a panel: a darker box with a thin border. */
@Composable
internal fun PanelRow(onClick: (() -> Unit)?, tag: String, isLit: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val shape = MaterialTheme.shapes.small
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isLit) TerminalColors.PhosphorDeep else TerminalColors.PanelHigh)
            .border(1.dp, if (isLit) TerminalColors.Phosphor else TerminalColors.Line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun FoundRadioRow(radio: FoundRadio, onClick: () -> Unit) {
    PanelRow(onClick = onClick, tag = "radio_found_item") {
        SignalBars(rssi = radio.rssi)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                radio.name ?: stringResource(R.string.radio_unnamed),
                color = TerminalColors.TextBright,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                radio.rssi?.let { stringResource(R.string.radio_found_signal, radio.address, it) } ?: radio.address,
                color = TerminalColors.TextDim,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            stringResource(R.string.radio_connect),
            color = TerminalColors.Phosphor,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun RolePanel(uiState: RadioUiState, onAction: (RadioAction) -> Unit, restartApplication: () -> Unit) {
    TerminalPanel(title = stringResource(R.string.radio_role_title), isLit = uiState.isExit) {
        TerminalSwitchRow(
            title = stringResource(R.string.radio_exit_switch),
            hint = stringResource(R.string.radio_exit_hint),
            isChecked = uiState.isExit,
            switchTag = "toggle_exit",
            onChange = { onAction(RadioAction.OnToggleExit(it)) },
        )
        HorizontalDivider(color = TerminalColors.Line)
        TerminalSwitchRow(
            title = stringResource(R.string.radio_sender_only_switch),
            hint = stringResource(R.string.radio_sender_only_hint),
            isChecked = uiState.isSenderOnly,
            switchTag = "toggle_sender_only",
            onChange = { onAction(RadioAction.OnToggleSenderOnly(it)) },
        )
        if (uiState.isExit) {
            HorizontalDivider(color = TerminalColors.Line)
            TerminalSwitchRow(
                title = stringResource(R.string.radio_server_switch),
                hint = stringResource(R.string.radio_server_hint),
                isChecked = uiState.usesServer == true,
                switchTag = "toggle_server",
                onChange = { onAction(RadioAction.OnToggleServer(it)) },
            )
            if (uiState.usesServer == true) OwnServerRow(uiState, onAction)
            KeepRunning()
        }
        NotKeptNote(isShown = OffgridSettings.Choice.ROLE in uiState.notKept, tag = "radio_role_not_kept")
        if (uiState.needsRestart) {
            TerminalButton(
                text = stringResource(R.string.radio_restart),
                onClick = restartApplication,
                kind = TerminalButtonKind.SOLID,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("radio_restart"),
            )
        }
    }
}

/** Says that a choice just made could not be saved, so that nobody counts on it after a restart. */
@Composable
private fun NotKeptNote(isShown: Boolean, tag: String) {
    if (isShown) TerminalHint(stringResource(R.string.radio_not_kept), color = TerminalColors.Amber, modifier = Modifier.testTag(tag))
}

/** The exit's own server address, in place of mempool.space, checked by its block 0 on save. */
@Composable
private fun OwnServerRow(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    var text by rememberSaveable(uiState.ownServer) { mutableStateOf(uiState.ownServer) }
    TerminalHint(stringResource(R.string.radio_own_server_hint))
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(stringResource(R.string.radio_own_server)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("input_own_server"),
    )
    TerminalButton(
        text = stringResource(if (uiState.isSavingOwnServer) R.string.radio_own_server_checking else R.string.radio_own_server_save),
        onClick = { onAction(RadioAction.OnSaveOwnServer(text)) },
        isEnabled = !uiState.isSavingOwnServer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("button_own_server"),
    )
    if (uiState.ownServerMessage.isNotEmpty()) TerminalHint(uiState.ownServerMessage)
}

@Composable
private fun ExitPanel(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    // An exit picks no exit: it only shows whom its radio has heard.
    val title = if (uiState.isExit) R.string.radio_heard_title else R.string.radio_exit_picker_title
    val isReticulum = uiState.kind == RadioKind.RETICULUM
    val hint = when {
        !uiState.isExit -> R.string.radio_exit_picker_hint
        isReticulum -> R.string.radio_heard_hint_reticulum
        else -> R.string.radio_heard_hint
    }
    TerminalPanel(title = stringResource(title)) {
        TerminalHint(stringResource(hint))
        val nowSeconds by produceState(System.currentTimeMillis() / MILLIS_PER_SECOND) {
            while (true) {
                delay(MILLIS_PER_MINUTE)
                value = System.currentTimeMillis() / MILLIS_PER_SECOND
            }
        }
        val keepId = uiState.exitId.takeUnless { uiState.isExit }
        val nodes = uiState.nodes.recentFirst(nowSeconds, keepId)
        NotKeptNote(isShown = !uiState.isExit && OffgridSettings.Choice.EXIT in uiState.notKept, tag = "radio_exit_not_kept")
        if (nodes.isEmpty()) {
            // A radio that is not connected has no list to show yet.
            val empty = when {
                uiState.radioState !is RadioState.Connected -> R.string.radio_no_nodes_unlinked
                isReticulum && uiState.isExit -> R.string.radio_no_nodes_reticulum_exit
                isReticulum -> R.string.radio_no_nodes_reticulum
                uiState.nodes.isNotEmpty() -> R.string.radio_no_nodes_recent
                else -> R.string.radio_no_nodes
            }
            Text(
                stringResource(empty),
                color = TerminalColors.Amber,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_no_nodes"),
            )
        }
        // A sender sees the radios named as exits first. An exit only sees whom its radio heard.
        val (named, others) = if (uiState.isExit) emptyList<RadioNode>() to nodes else nodes.partition { it.isNamedExit }
        if (!uiState.isExit && nodes.isNotEmpty()) {
            PickerHeading(
                text = stringResource(if (named.isEmpty()) R.string.radio_no_named_exits else R.string.radio_named_exits_title),
                tag = "radio_named_exits",
            )
        }
        if (named.isNotEmpty()) TerminalHint(stringResource(R.string.radio_named_exits_hint))
        // Their names are the first letters of the id, and keys can be made until those are the same.
        if (named.any { !it.id.isMeshtastic }) TerminalHint(stringResource(R.string.radio_compare_id_hint))
        (named + others).forEachIndexed { index, node ->
            if (named.isNotEmpty() && index == named.size) {
                PickerHeading(text = stringResource(R.string.radio_other_radios_title), tag = "radio_other_radios")
            }
            ExitRow(
                node = node,
                nowSeconds = nowSeconds,
                isSelected = !uiState.isExit && node.id == uiState.exitId,
                onClick = { onAction(RadioAction.OnPickExit(node.id)) }.takeUnless { uiState.isExit },
            )
        }
        val changedKey = uiState.changedExitKey
        if (!uiState.isExit && uiState.exitId != null && changedKey != null) {
            Text(
                stringResource(R.string.radio_exit_key_changed),
                color = TerminalColors.Red,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_exit_key_changed"),
            )
            TerminalButton(
                text = stringResource(R.string.radio_exit_key_trust),
                onClick = { onAction(RadioAction.OnTrustExitKey(uiState.exitId, changedKey)) },
                modifier = Modifier.fillMaxWidth().testTag("button_radio_exit_key_trust"),
            )
        }
        if (!uiState.isExit && uiState.exitId != null) {
            TerminalButton(
                text = stringResource(if (uiState.isCheckingExit) R.string.radio_exit_checking else R.string.radio_exit_check),
                onClick = { onAction(RadioAction.OnClickCheckExit) },
                isEnabled = !uiState.isCheckingExit && uiState.radioState is RadioState.Connected,
                modifier = Modifier.fillMaxWidth().testTag("radio_exit_check"),
            )
            if (uiState.exitCheckText.isNotEmpty()) {
                Text(
                    uiState.exitCheckText,
                    color = if (uiState.isExitCheckProblem) TerminalColors.Amber else TerminalColors.Phosphor,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("radio_exit_check_text"),
                )
            }
        }
    }
}

private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_MINUTE = 60_000L

/** How long the tab waits to learn that the phone is an exit before it lets a scroll ask go. */
private const val SENT_LIST_WAIT_MS = 5_000L

/** A line that names the group of radios under it in the exit picker. */
@Composable
private fun PickerHeading(text: String, tag: String) {
    Text(
        text,
        color = TerminalColors.TextSoft,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.testTag(tag),
    )
}

@Composable
private fun ExitRow(node: RadioNode, nowSeconds: Long, isSelected: Boolean, onClick: (() -> Unit)?) {
    PanelRow(onClick = onClick, tag = "radio_exit_item", isLit = isSelected) {
        if (onClick != null) {
            Text(
                if (isSelected) "(*)" else "( )",
                color = if (isSelected) TerminalColors.Phosphor else TerminalColors.TextFaint,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.semantics { selected = isSelected },
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                node.name,
                color = TerminalColors.TextBright,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val heard = node.heardText(nowSeconds)
            // What its name says, never what it is: any radio can take the name.
            val claim = stringResource(R.string.radio_says_exit).takeIf { node.isNamedExit }
            Text(
                listOfNotNull(radioIdText(node.id), heard, claim).joinToString("  "),
                color = TerminalColors.TextDim,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            stringResource(if (node.hasKey) R.string.radio_key_known else R.string.radio_key_unknown),
            color = if (node.hasKey) TerminalColors.TextSoft else TerminalColors.Amber,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/** What this exit sent for other phones, each with its full transaction id to copy. */
@Composable
private fun ExitSendsPanel(sends: List<ExitSends.Sent>) {
    val copy = rememberCopy()
    TerminalPanel(title = stringResource(R.string.radio_exit_sends_title)) {
        TerminalHint(stringResource(R.string.radio_exit_sends_hint))
        if (sends.isEmpty()) {
            Text(
                stringResource(R.string.radio_exit_sends_empty),
                color = TerminalColors.TextDim,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_exit_sends_empty"),
            )
        }
        sends.forEach { sent ->
            PanelRow(onClick = null, tag = "radio_exit_send_item") {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${SEND_TIME.format(Instant.ofEpochMilli(sent.atMs).atZone(ZoneId.systemDefault()))}  ${radioIdText(sent.from)}",
                        color = TerminalColors.TextDim,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(sent.txid, color = TerminalColors.TextBright, style = MaterialTheme.typography.bodySmall)
                    when {
                        sent.stopped -> Text(
                            stringResource(R.string.radio_exit_sends_stopped, sent.note),
                            color = TerminalColors.Amber,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("radio_exit_send_stopped"),
                        )
                        sent.note.isNotEmpty() -> Text(
                            stringResource(
                                if (CheckNote.fromPhrase(sent.note).isBeforeSignatures) {
                                    R.string.radio_exit_sends_note_unsure
                                } else {
                                    R.string.radio_exit_sends_note
                                },
                                sent.note,
                            ),
                            color = TerminalColors.TextDim,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("radio_exit_send_note"),
                        )
                    }
                }
                TerminalButton(
                    text = stringResource(R.string.radio_exit_sends_copy),
                    onClick = { copy(sent.txid) },
                    kind = TerminalButtonKind.OUTLINE,
                    modifier = Modifier.testTag("radio_exit_send_copy"),
                )
            }
        }
    }
}

private const val HZ_PER_MHZ = 1_000_000.0
private val SEND_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun LogPanel(lines: List<String>) {
    val copy = rememberCopy()
    TerminalPanel(
        title = stringResource(R.string.radio_log_title),
        trailing = {
            TerminalButton(
                text = stringResource(R.string.radio_log_copy),
                onClick = { copy(lines.joinToString("\n")) },
                isEnabled = lines.isNotEmpty(),
                modifier = Modifier.testTag("radio_log_copy"),
            )
        },
    ) {
        TerminalLog(
            lines = lines,
            emptyText = stringResource(R.string.radio_log_empty),
            modifier = Modifier.testTag("radio_log"),
        )
    }
}

@Composable
private fun statusText(state: RadioState): String = when (state) {
    RadioState.Disconnected -> stringResource(R.string.radio_state_disconnected)
    RadioState.Connecting -> stringResource(R.string.radio_state_connecting)
    RadioState.Connected -> stringResource(R.string.radio_state_connected)
    is RadioState.Failed -> stringResource(R.string.radio_state_failed, state.reason)
}

private fun bluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

/**
 * Android 10 and 11 find no radio while Location is off, and an app cannot switch it on,
 * so the scan waits for the user to turn it on in Settings.
 */
private fun scanOrLocationOff(context: Context): RadioAction =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationOn(context)) {
        RadioAction.OnLocationOff
    } else {
        RadioAction.OnClickScan
    }

private fun isLocationOn(context: Context): Boolean {
    val manager = context.getSystemService(LocationManager::class.java) ?: return true
    return LocationManagerCompat.isLocationEnabled(manager)
}

@Composable
private fun LocationOffPrompt(onLocationOn: () -> Unit) {
    val context = LocalContext.current
    // Coming back from the Location settings: drop the prompt once Location is on.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnLocationOn by rememberUpdatedState(onLocationOn)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && isLocationOn(context)) currentOnLocationOn()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    TerminalHint(
        stringResource(R.string.radio_location_off),
        color = TerminalColors.Amber,
        modifier = Modifier.testTag("radio_location_off"),
    )
    TerminalButton(
        text = stringResource(R.string.radio_location_turn_on),
        onClick = {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        },
        modifier = Modifier.testTag("radio_location_turn_on"),
    )
}

private fun hasBluetoothPermissions(context: Context): Boolean =
    bluetoothPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

@Preview
@Composable
private fun ScreenRadioPreview() {
    MandacaruTheme {
        Surface {
            ScreenRadioContent(
                uiState = RadioUiState(
                    radioState = RadioState.Connected,
                    ownRadio = OwnRadio(id = RadioId.meshtastic(0xA1B2C3D4L), name = "T-Echo c3d4", region = "JP"),
                    nodes = listOf(
                        RadioNode(id = RadioId.meshtastic(0x0BADF00DL), name = "Exit at home", hasKey = true),
                        RadioNode(id = RadioId.meshtastic(0x12345678L), name = "Someone", hasKey = false),
                    ),
                    exitId = RadioId.meshtastic(0x0BADF00DL),
                    logLines = listOf("12:00:01 Radio: connected", "12:00:09 Sender: part 1 of 2 delivered"),
                ),
                onAction = {},
                restartApplication = {},
            )
        }
    }
}

/**
 * An exit is left on all night: Android's battery saving, and on Huawei phones their own App
 * launch setting, stop it in the background. Asks Android to let it run and says where the
 * Huawei setting is. Read again each time the app comes back, so the button goes once allowed.
 */
@Composable
private fun KeepRunning() {
    val context = LocalContext.current
    var isAllowed by remember { mutableStateOf(isBatteryFree(context)) }
    LifecycleResumeEffect(Unit) {
        isAllowed = isBatteryFree(context)
        onPauseOrDispose { }
    }
    val isHuawei = Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true) ||
        Build.MANUFACTURER.equals("HONOR", ignoreCase = true)
    if (isAllowed && !isHuawei) return
    HorizontalDivider(color = TerminalColors.Line)
    if (!isAllowed) {
        TerminalHint(stringResource(R.string.radio_keep_running_hint))
        TerminalButton(
            text = stringResource(R.string.radio_keep_running),
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
                    )
                }.onFailure {
                    runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            },
            kind = TerminalButtonKind.SOLID,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("radio_keep_running"),
        )
    } else {
        TerminalHint(stringResource(R.string.radio_keep_running_done))
    }
    if (isHuawei) TerminalHint(stringResource(R.string.radio_keep_running_huawei))
}

private fun isBatteryFree(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
