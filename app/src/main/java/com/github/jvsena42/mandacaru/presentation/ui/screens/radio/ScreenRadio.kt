package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.radioIdText
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.utils.rememberAdaptiveLayout
import org.koin.androidx.compose.koinViewModel

@Composable
fun ScreenRadio(
    restartApplication: () -> Unit,
    bottomContentPadding: Dp = 0.dp,
    viewModel: RadioViewModel = koinViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    ScreenRadioContent(
        uiState = uiState,
        onAction = viewModel::onAction,
        restartApplication = restartApplication,
        bottomContentPadding = bottomContentPadding,
    )
}

@Composable
fun ScreenRadioContent(
    uiState: RadioUiState,
    onAction: (RadioAction) -> Unit,
    restartApplication: () -> Unit,
    modifier: Modifier = Modifier,
    bottomContentPadding: Dp = 0.dp,
) {
    val layout = rememberAdaptiveLayout()
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = layout.maxContentWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(horizontal = layout.horizontalPadding)
                .padding(top = 16.dp, bottom = bottomContentPadding + 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.radio_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            ConnectionCard(uiState = uiState, onAction = onAction)
            RoleCard(uiState = uiState, onAction = onAction, restartApplication = restartApplication)
            if (!uiState.isExit) ExitPickerCard(uiState = uiState, onAction = onAction)
            LogCard(lines = uiState.logLines)
        }
    }
}

@Composable
private fun RadioCard(title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ConnectionCard(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    val context = LocalContext.current
    val currentOnAction by rememberUpdatedState(onAction)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            currentOnAction(RadioAction.OnClickScan)
        } else {
            currentOnAction(RadioAction.OnBluetoothPermissionDenied)
        }
    }
    val onScan = {
        if (hasBluetoothPermissions(context)) {
            onAction(RadioAction.OnClickScan)
        } else {
            permissionLauncher.launch(bluetoothPermissions())
        }
    }
    val isConnected = uiState.radioState is RadioState.Connected

    RadioCard(title = stringResource(R.string.radio_connection_title)) {
        Text(
            statusText(uiState.radioState),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("radio_status"),
        )
        uiState.ownRadio?.let { OwnRadioDetails(it) }
        if (uiState.isScanning || uiState.radioState is RadioState.Connecting) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onScan,
                enabled = !uiState.isScanning,
                modifier = Modifier.testTag("radio_scan"),
            ) {
                Text(stringResource(R.string.radio_scan))
            }
            if (isConnected || uiState.radioState is RadioState.Connecting) {
                OutlinedButton(
                    onClick = { onAction(RadioAction.OnClickDisconnect) },
                    modifier = Modifier.testTag("radio_disconnect"),
                ) {
                    Text(stringResource(R.string.radio_disconnect))
                }
            }
        }
        if (uiState.scanMessage.isNotEmpty()) Hint(uiState.scanMessage)
        uiState.foundRadios.forEach { radio ->
            FoundRadioRow(radio = radio, onClick = { onAction(RadioAction.OnClickFoundRadio(radio)) })
        }
        Hint(stringResource(R.string.radio_pin_note))
    }
}

@Composable
private fun OwnRadioDetails(own: OwnRadio) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(R.string.radio_own_name, own.name, radioIdText(own.id)),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("radio_own_name"),
        )
        if (own.region != null) {
            Text(
                stringResource(R.string.radio_own_region, own.region),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_own_region"),
            )
        } else {
            Text(
                stringResource(R.string.radio_region_unset),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("radio_own_region"),
            )
        }
    }
}

@Composable
private fun FoundRadioRow(radio: FoundRadio, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
            .testTag("radio_found_item"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(radio.name ?: stringResource(R.string.radio_unnamed), style = MaterialTheme.typography.bodyLarge)
            Hint(radio.rssi?.let { stringResource(R.string.radio_found_signal, radio.address, it) } ?: radio.address)
        }
        Text(
            stringResource(R.string.radio_connect),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun RoleCard(uiState: RadioUiState, onAction: (RadioAction) -> Unit, restartApplication: () -> Unit) {
    RadioCard(title = stringResource(R.string.radio_role_title)) {
        SwitchRow(
            title = stringResource(R.string.radio_exit_switch),
            hint = stringResource(R.string.radio_exit_hint),
            isChecked = uiState.isExit,
            tag = "toggle_exit",
            onChange = { onAction(RadioAction.OnToggleExit(it)) },
        )
        HorizontalDivider()
        SwitchRow(
            title = stringResource(R.string.radio_sender_only_switch),
            hint = stringResource(R.string.radio_sender_only_hint),
            isChecked = uiState.isSenderOnly,
            tag = "toggle_sender_only",
            onChange = { onAction(RadioAction.OnToggleSenderOnly(it)) },
        )
        if (uiState.needsRestart) {
            Button(onClick = restartApplication, modifier = Modifier.testTag("radio_restart")) {
                Text(stringResource(R.string.radio_restart))
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, hint: String, isChecked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Hint(hint)
        }
        Switch(
            checked = isChecked,
            onCheckedChange = onChange,
            modifier = Modifier
                .padding(start = 12.dp)
                .testTag(tag),
        )
    }
}

@Composable
private fun ExitPickerCard(uiState: RadioUiState, onAction: (RadioAction) -> Unit) {
    RadioCard(title = stringResource(R.string.radio_exit_picker_title)) {
        Hint(stringResource(R.string.radio_exit_picker_hint))
        if (uiState.nodes.isEmpty()) {
            Text(
                stringResource(R.string.radio_no_nodes),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_no_nodes"),
            )
        }
        uiState.nodes.forEach { node ->
            ExitRow(
                node = node,
                isSelected = node.id == uiState.exitId,
                onClick = { onAction(RadioAction.OnPickExit(node.id)) },
            )
        }
    }
}

@Composable
private fun ExitRow(node: RadioNode, isSelected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("radio_exit_item"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isSelected, onClick = onClick)
        Column(modifier = Modifier.weight(1f)) {
            Text(node.name, style = MaterialTheme.typography.bodyLarge)
            val key = stringResource(if (node.hasKey) R.string.radio_key_known else R.string.radio_key_unknown)
            Hint("${radioIdText(node.id)}  $key")
        }
    }
}

@Composable
private fun LogCard(lines: List<String>) {
    val clipboard = LocalClipboardManager.current
    RadioCard(title = stringResource(R.string.radio_log_title)) {
        TextButton(
            onClick = { clipboard.setText(AnnotatedString(lines.joinToString("\n"))) },
            enabled = lines.isNotEmpty(),
            modifier = Modifier.testTag("radio_log_copy"),
        ) {
            Text(stringResource(R.string.radio_log_copy))
        }
        Spacer(modifier = Modifier.height(4.dp))
        SelectionContainer {
            Text(
                text = if (lines.isEmpty()) stringResource(R.string.radio_log_empty) else lines.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.testTag("radio_log"),
            )
        }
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

private fun hasBluetoothPermissions(context: Context): Boolean =
    bluetoothPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

@PreviewLightDark
@Composable
private fun ScreenRadioPreview() {
    MandacaruTheme {
        Surface {
            ScreenRadioContent(
                uiState = RadioUiState(
                    radioState = RadioState.Connected,
                    ownRadio = OwnRadio(id = 0xA1B2C3D4L, name = "T-Echo c3d4", region = "JP"),
                    nodes = listOf(
                        RadioNode(id = 0x0BADF00DL, name = "Exit at home", hasKey = true),
                        RadioNode(id = 0x12345678L, name = "Someone", hasKey = false),
                    ),
                    exitId = 0x0BADF00DL,
                    logLines = listOf("12:00:01 Radio: connected", "12:00:09 Sender: part 1 of 2 delivered"),
                ),
                onAction = {},
                restartApplication = {},
            )
        }
    }
}
