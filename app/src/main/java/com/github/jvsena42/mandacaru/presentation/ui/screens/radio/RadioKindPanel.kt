package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.install.InstallState
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButton
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButtonKind
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalHint
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalPanel
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors

/** Which kind of radio this phone uses. Another one applies after a restart, offered here. */
@Composable
internal fun KindPanel(uiState: RadioUiState, onAction: (RadioAction) -> Unit, restartApplication: () -> Unit) {
    TerminalPanel(title = stringResource(R.string.radio_kind_title)) {
        TerminalHint(stringResource(R.string.radio_kind_hint))
        KindRow(uiState, RadioKind.MESHTASTIC, R.string.radio_kind_meshtastic, R.string.radio_kind_meshtastic_hint, onAction)
        KindRow(uiState, RadioKind.RETICULUM, R.string.radio_kind_reticulum, R.string.radio_kind_reticulum_hint, onAction)
        if (uiState.chosenKind != uiState.kind) {
            TerminalHint(stringResource(R.string.radio_kind_restart), color = TerminalColors.Amber)
            if (uiState.chosenKind == RadioKind.RETICULUM) TerminalHint(stringResource(R.string.radio_kind_restart_install))
            TerminalButton(
                text = stringResource(R.string.radio_restart),
                onClick = restartApplication,
                kind = TerminalButtonKind.SOLID,
                modifier = Modifier.fillMaxWidth().testTag("radio_kind_restart"),
            )
        }
        // An install that runs, or was cut off, stays in view whatever is picked next.
        val isAskedFor = uiState.kind == RadioKind.RETICULUM && uiState.chosenKind == RadioKind.RETICULUM
        if (isAskedFor || uiState.install != InstallState.Off) InstallSteps(uiState.install, onAction)
    }
}

@Composable
private fun KindRow(uiState: RadioUiState, kind: RadioKind, name: Int, hint: Int, onAction: (RadioAction) -> Unit) {
    val isChosen = uiState.chosenKind == kind
    PanelRow(onClick = { onAction(RadioAction.OnPickKind(kind)) }, tag = "radio_kind_${kind.name.lowercase()}", isLit = isChosen) {
        Text(
            if (isChosen) "(*)" else "( )",
            color = if (isChosen) TerminalColors.Phosphor else TerminalColors.TextFaint,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics { selected = isChosen },
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(name), color = TerminalColors.TextBright, style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(hint), color = TerminalColors.TextDim, style = MaterialTheme.typography.bodySmall)
        }
    }
}
