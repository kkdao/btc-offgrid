package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.domain.scan.DecodedOutput
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.tooLongToShow
import com.github.jvsena42.mandacaru.presentation.ui.components.StatusLed
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalButton
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalCard
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionConfirmSheet(
    decoded: DecodedTransaction,
    isBroadcasting: Boolean,
    canBroadcast: Boolean,
    radio: RadioSendUi,
    onSendByRadio: () -> Unit,
    onStopRadio: () -> Unit = {},
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    problem: String = "",
    recordNote: String = "",
    exitRates: ExitFeeRates.Heard? = null,
) {
    // A radio send takes a while: the sheet cannot be swiped away until the answer is in. Only
    // hiding is refused, so a sheet shown during a send still opens.
    val isSending by rememberUpdatedState(radio.isSending)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !isSending },
    )

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        TransactionConfirmContent(
            decoded = decoded,
            isBroadcasting = isBroadcasting,
            canBroadcast = canBroadcast,
            radio = radio,
            onSendByRadio = onSendByRadio,
            onStopRadio = onStopRadio,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            problem = problem,
            recordNote = recordNote,
            exitRates = exitRates,
        )
    }
}

@Composable
private fun TransactionConfirmContent(
    decoded: DecodedTransaction,
    isBroadcasting: Boolean,
    canBroadcast: Boolean,
    radio: RadioSendUi,
    onSendByRadio: () -> Unit,
    onStopRadio: () -> Unit = {},
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    problem: String = "",
    recordNote: String = "",
    exitRates: ExitFeeRates.Heard? = null,
) {
    val isBusy = isBroadcasting || radio.isSending
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = MAX_CONTENT_WIDTH)
                .fillMaxWidth()
                .padding(20.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.confirm_broadcast_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                stringResource(
                    R.string.confirm_decoded_from,
                    stringResource(sourceLabel(decoded.payloadType)),
                    stringResource(transportLabel(decoded.transport)),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SummaryCard(decoded, exitRates)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (radio.isSending && radio.canStop) {
                    // Until the exit answers, the send can be stopped; the sheet still can't close.
                    OutlinedButton(
                        onClick = onStopRadio,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("button_stop_radio_send"),
                    ) {
                        Text(stringResource(R.string.radio_stop_sending))
                    }
                } else {
                    OutlinedButton(
                        onClick = onDismiss,
                        // Closing is refused only during a radio send; a broadcast's answer comes as a snackbar.
                        enabled = !radio.isSending,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("button_confirm_cancel"),
                    ) {
                        // Closing while this phone's node sends doesn't stop that send: never "Cancel" then.
                        Text(stringResource(if (radio.result.isEmpty() && !isBroadcasting) R.string.cancel else R.string.close))
                    }
                }
                if (canBroadcast) {
                    Button(
                        onClick = onConfirm,
                        enabled = !isBusy && !radio.isResultGood,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("button_confirm_broadcast"),
                    ) {
                        Text(stringResource(R.string.broadcast))
                    }
                }
            }
            // A send of the transaction built here waits to be recorded: nothing goes until it is.
            if (recordNote.isNotEmpty()) {
                Text(
                    recordNote,
                    color = TerminalColors.Red,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("confirm_record_note"),
                )
            }
            // Why the last broadcast of this transaction didn't go, or may not have, under its button.
            if (problem.isNotEmpty()) {
                Text(
                    stringResource(R.string.confirm_broadcast_problem, problem),
                    color = TerminalColors.Red,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("confirm_send_problem"),
                )
            }
            TerminalButton(
                text = stringResource(R.string.send_by_radio),
                onClick = onSendByRadio,
                // The exit said it sent it: nothing more to send from this sheet.
                isEnabled = !isBusy && !radio.isResultGood,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("button_send_by_radio"),
            )
            RadioSendStatus(radio)
        }
    }
}

@Composable
private fun RadioSendStatus(radio: RadioSendUi) {
    if (radio.isSending) {
        val fraction = radio.fraction
        if (fraction == null) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = TerminalColors.Phosphor,
                trackColor = TerminalColors.Line,
            )
        } else {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
                color = TerminalColors.Phosphor,
                trackColor = TerminalColors.Line,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusLed(color = TerminalColors.Amber, isPulsing = true)
            Text(
                radio.progress,
                color = TerminalColors.Text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("radio_send_progress"),
            )
        }
    }
    if (radio.result.isNotEmpty()) {
        val color = if (radio.isResultGood) TerminalColors.Phosphor else TerminalColors.Red
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusLed(color = color)
            Text(
                radio.result,
                color = color,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("radio_send_result"),
            )
        }
    }
    if (radio.check.isNotEmpty()) {
        Text(
            radio.check,
            color = if (radio.isCheckWarning) TerminalColors.Amber else TerminalColors.TextDim,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("radio_send_check"),
        )
    }
}

@Composable
private fun SummaryCard(decoded: DecodedTransaction, exitRates: ExitFeeRates.Heard?) {
    TerminalCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // What it pays comes first: the one thing to compare with the signer before sending.
            OutputRows(decoded.outputs)
            if (!decoded.isBuiltHere) {
                Text(
                    stringResource(R.string.confirm_not_built_here),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TerminalColors.Amber,
                    modifier = Modifier.padding(top = 8.dp).testTag("confirm_not_built_here"),
                )
            }
            if (decoded.isOpenToChange) {
                Text(
                    stringResource(R.string.confirm_open_to_change),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TerminalColors.Amber,
                    modifier = Modifier.padding(top = 8.dp).testTag("confirm_open_to_change"),
                )
            }
            Divider()
            DetailRow(
                label = stringResource(R.string.confirm_tx_id),
                value = decoded.txid,
                isMonospace = true,
            )
            Divider()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                DetailRow(
                    label = stringResource(R.string.confirm_inputs),
                    value = decoded.inputCount.toString(),
                    modifier = Modifier.weight(1f),
                )
                DetailRow(
                    label = stringResource(R.string.confirm_outputs),
                    value = decoded.outputCount.toString(),
                    modifier = Modifier.weight(1f),
                )
            }
            Divider()
            DetailRow(
                label = stringResource(R.string.confirm_total_out),
                value = stringResource(R.string.value_sats, groupSats(decoded.totalOutSats)),
            )
            Divider()
            FeeRow(decoded)
            decoded.feeRateSatVb?.let { rate ->
                Divider()
                DetailRow(
                    label = stringResource(R.string.confirm_fee_rate),
                    value = stringResource(R.string.value_sat_vb, formatFeeRate(rate)),
                )
                ExitRateCompare(rate, exitRates, isRateChecked = decoded.isBuiltHere)
            }
            Divider()
            DetailRow(
                label = stringResource(R.string.confirm_virtual_size),
                value = stringResource(R.string.value_vbytes, groupSats(decoded.vsize)),
            )
        }
    }
}

/** Each address with its amount, every one: the scanner refuses more than fit ([tooLongToShow]). */
@Composable
private fun OutputRows(outputs: List<DecodedOutput>) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        outputs.forEach { out ->
            DetailRow(
                label = stringResource(
                    if (out.isOwn) R.string.confirm_output_own else R.string.confirm_output_pays,
                    groupSats(out.sats),
                ),
                value = out.address,
                isMonospace = true,
                modifier = Modifier.testTag("confirm_output"),
            )
        }
    }
}

@Composable
private fun FeeRow(decoded: DecodedTransaction) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (decoded.feeSats != null) {
            DetailRow(
                // A fee worked out from amounts in the file itself is only what the file says.
                label = stringResource(if (decoded.isBuiltHere) R.string.confirm_fee else R.string.confirm_fee_unchecked),
                value = stringResource(R.string.value_sats, groupSats(decoded.feeSats)),
            )
        } else {
            DetailRow(
                label = stringResource(R.string.confirm_fee),
                value = stringResource(R.string.confirm_fee_unavailable),
            )
            Text(
                stringResource(R.string.confirm_fee_unavailable_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    isMonospace: Boolean = false,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = LABEL_ALPHA),
            fontWeight = FontWeight.Medium,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = VALUE_BG_ALPHA))
                .padding(8.dp),
        )
    }
}

@Composable
private fun Divider() {
    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
}

private fun sourceLabel(type: PayloadType): Int = when (type) {
    PayloadType.PSBT -> R.string.confirm_source_psbt
    PayloadType.TRANSACTION -> R.string.confirm_source_transaction
}

private fun transportLabel(transport: ScanTransport): Int = when (transport) {
    ScanTransport.SINGLE -> R.string.confirm_transport_single
    ScanTransport.UR -> R.string.confirm_transport_ur
    ScanTransport.BBQR -> R.string.confirm_transport_bbqr
}

internal fun groupSats(value: Long): String = String.format(Locale.getDefault(), "%,d", value)

private fun formatFeeRate(rate: Double): String = String.format(Locale.getDefault(), "%.1f", rate)

private const val LABEL_ALPHA = 0.7f
private const val VALUE_BG_ALPHA = 0.3f
private val MAX_CONTENT_WIDTH = 560.dp

@PreviewLightDark
@Composable
private fun TransactionConfirmContentPreview() {
    MandacaruTheme {
        Surface {
            TransactionConfirmContent(
                decoded = DecodedTransaction(
                    rawHex = "0200000001abcdef…",
                    txid = "abc123def456abc123def456abc123def456abc123def456abc123def456abc1",
                    inputCount = 1,
                    outputCount = 2,
                    totalOutSats = 1_234_567,
                    feeSats = 2_500,
                    feeRateSatVb = 12.3,
                    vsize = 141,
                    weight = 562,
                    payloadType = PayloadType.PSBT,
                    transport = ScanTransport.UR,
                ),
                isBroadcasting = false,
                canBroadcast = true,
                radio = RadioSendUi(),
                onSendByRadio = {},
                onConfirm = {},
                onDismiss = {},
            )
        }
    }
}

@PreviewLightDark
@Composable
private fun TransactionConfirmContentRawTxPreview() {
    MandacaruTheme {
        Surface {
            TransactionConfirmContent(
                decoded = DecodedTransaction(
                    rawHex = "0200000001abcdef…",
                    txid = "abc123def456abc123def456abc123def456abc123def456abc123def456abc1",
                    inputCount = 2,
                    outputCount = 1,
                    totalOutSats = 980_000,
                    feeSats = null,
                    feeRateSatVb = null,
                    vsize = 222,
                    weight = 888,
                    payloadType = PayloadType.TRANSACTION,
                    transport = ScanTransport.BBQR,
                ),
                isBroadcasting = false,
                canBroadcast = true,
                radio = RadioSendUi(),
                onSendByRadio = {},
                onConfirm = {},
                onDismiss = {},
            )
        }
    }
}
