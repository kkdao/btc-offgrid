package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import kotlin.time.Duration.Companion.seconds
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import java.time.Instant
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.feeRateText
import com.github.jvsena42.mandacaru.data.offgrid.exitRateOffer
import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import com.github.jvsena42.mandacaru.presentation.utils.VibrateOnNew
import androidx.compose.foundation.Image
import com.github.jvsena42.mandacaru.data.wallet.tenthsText
import com.github.jvsena42.mandacaru.data.wallet.TENTHS
import com.github.jvsena42.mandacaru.presentation.utils.rememberCopy
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Wallet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.ReceiveAddress
import com.github.jvsena42.mandacaru.data.wallet.HistoryLine
import com.github.jvsena42.mandacaru.data.wallet.ReadProgress
import android.text.format.DateUtils
import androidx.compose.material3.LinearProgressIndicator
import com.github.jvsena42.mandacaru.data.wallet.WalletChoice
import org.bitcoindevkit.Network
import androidx.compose.runtime.saveable.rememberSaveable
import com.github.jvsena42.mandacaru.domain.wallet.PsbtQr
import com.github.jvsena42.mandacaru.presentation.ui.components.AboveBar
import com.github.jvsena42.mandacaru.presentation.ui.components.QrCameraPreview
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalCard
import com.github.jvsena42.mandacaru.presentation.ui.components.aboveBar
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import com.github.jvsena42.mandacaru.presentation.utils.RequestCameraPermission
import com.github.jvsena42.mandacaru.presentation.utils.encodeQr
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/** Build a transaction from the saved coins, show it, then show it to the signer as a QR. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SendCard(
    uiState: SendUiState,
    onAction: (SendAction) -> Unit,
    onScanSigned: () -> Unit,
    onAddDescriptor: () -> Unit = {},
    /** What covers the end of the tab this card is on. */
    coveredHeight: Dp = 0.dp,
    /** The app also builds this card while the tab next to it is the open one. */
    isOpenTab: Boolean = true,
) {
    var isPayeeScannerVisible by remember { mutableStateOf(false) }
    var isStartOverAsked by rememberSaveable { mutableStateOf(false) }
    VibrateOnNew(uiState.built?.psbtBase64)
    // The address to pay read from a QR.
    var payeeScans by remember { mutableStateOf(0) }
    VibrateOnNew(payeeScans.takeIf { it > 0 })
    TerminalCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    Icons.Outlined.Wallet,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    stringResource(R.string.send_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            WalletPicker(uiState.wallets, onAction)
            WalletStatus(uiState, onRefresh = { onAction(SendAction.OnRefresh) })
            // The first thing a new phone needs: one tap to where the key is loaded.
            if (uiState.wallet == SendWallet.NoWallet) {
                Button(
                    onClick = onAddDescriptor,
                    modifier = Modifier.fillMaxWidth().testTag("button_send_add_key"),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.add_descriptor))
                }
            }
            if (uiState.wallet is SendWallet.Ready) {
                OutlinedButton(
                    onClick = { onAction(SendAction.OnShowReceive) },
                    modifier = Modifier.fillMaxWidth().testTag("button_send_receive"),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(stringResource(R.string.receive_button)) }
                if (uiState.isReceiveWaiting) {
                    Text(
                        stringResource(if (uiState.isSyncing) R.string.receive_waiting_read else R.string.receive_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("text_receive_waiting"),
                    )
                }
            }
            WatchHeld(uiState)
            WatchedPayments(uiState.watch.addresses, uiState.history)
            EarlierPayments(uiState)
            HistoryList(uiState, canBuild = uiState.built == null && !uiState.isBuilding, onAction = onAction)
            // One that may have gone out is started over only once the person knows what that does.
            val startOver = { if (uiState.isMaybeSent) isStartOverAsked = true else onAction(SendAction.OnStartOver) }
            // A built transaction keeps its buttons even when the wallet can't be read now.
            val built = uiState.built
            if (built == null) {
                if (uiState.wallet is SendWallet.Ready) {
                    SendForm(uiState, onAction, onScanPayee = { isPayeeScannerVisible = true })
                }
            } else {
                // Brought on screen once each time the app runs, and only with this tab open: the scroll moves
                // the tabs too, so it would open this one.
                val nextStep = remember { AboveBar() }
                val coveredPx by rememberUpdatedState(with(LocalDensity.current) { coveredHeight.toPx() })
                var broughtUp by rememberSaveable { mutableStateOf(0) }
                val current = built.psbtBase64.hashCode()
                LaunchedEffect(current, isOpenTab) {
                    if (!isOpenTab || broughtUp == current) return@LaunchedEffect
                    broughtUp = current
                    nextStep.bringIntoView(coveredPx)
                }
                Column(
                    modifier = Modifier.aboveBar(nextStep),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!uiState.isSentNotRecorded) {
                        Text(
                            stringResource(if (uiState.isMaybeSent) R.string.send_maybe_sent else R.string.send_not_sent_yet),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (uiState.isMaybeSent) TerminalColors.Amber else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("text_send_not_sent"),
                        )
                    }
                    BuiltSummary(built, uiState.isFeeRateHigh, uiState.feeSharePercent, uiState.exitRates)
                    if (uiState.isTooBigForRadio) {
                        Text(
                            stringResource(R.string.send_too_big_for_radio),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TerminalColors.Amber,
                            modifier = Modifier.testTag("text_send_too_big_for_radio"),
                        )
                    }
                }
                SendError(uiState.error)
                if (uiState.isSentNotRecorded) {
                    // Sent already: the only step left is recording it, not sending or dropping it.
                    Text(stringResource(R.string.send_sent_not_recorded), style = MaterialTheme.typography.bodyMedium)
                    Button(
                        onClick = { onAction(SendAction.OnRefresh) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("button_send_record_again"),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text(stringResource(R.string.send_wallet_refresh)) }
                    return@Column
                }
                val hold = uiState.hold
                if (hold != null) {
                    // Not shown to the signer while held: the card says why, and Start over clears it.
                    Text(stringResource(holdText(hold)), style = MaterialTheme.typography.bodyMedium)
                    if (hold == PendingSend.Hold.UNCHECKED) {
                        Button(
                            onClick = { onAction(SendAction.OnRefresh) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("button_send_check_again"),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text(stringResource(R.string.send_wallet_refresh)) }
                    }
                    TextButton(
                        onClick = startOver,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("button_send_start_over"),
                    ) { Text(stringResource(R.string.send_start_over)) }
                    return@Column
                }
                Button(
                    onClick = { onAction(SendAction.OnShowQr) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("button_send_show_qr"),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(stringResource(R.string.send_show_qr)) }
                OutlinedButton(
                    onClick = onScanSigned,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("button_send_scan_signed"),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(stringResource(R.string.send_scan_signed)) }
                TextButton(
                    onClick = startOver,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("button_send_start_over"),
                ) {
                    Text(stringResource(R.string.send_start_over))
                }
            }
        }
    }
    uiState.payAgain?.let { ask -> PayAgainDialog(ask) { yes -> onAction(SendAction.OnPayAgain(yes)) } }
    if (isStartOverAsked) {
        StartOverDialog(
            isSpeedUp = uiState.built?.replacesTxid != null,
            onConfirm = {
                isStartOverAsked = false
                onAction(SendAction.OnStartOver)
            },
            onDismiss = { isStartOverAsked = false },
        )
    }
    if (isPayeeScannerVisible) {
        PayeeScanSheet(
            onScanned = {
                isPayeeScannerVisible = false
                payeeScans++
                onAction(SendAction.OnPaymentScanned(it))
            },
            onDismiss = { isPayeeScannerVisible = false },
        )
    }
    uiState.receive?.let { receive ->
        ReceiveSheet(uiState, receive, onAction, onDismiss = { onAction(SendAction.OnDismissReceive) })
    }
    val built = uiState.built
    if (uiState.isQrVisible && built != null) {
        PsbtQrSheet(psbtBase64 = built.psbtBase64, onDismiss = { onAction(SendAction.OnDismissQr) })
    }
}

@Composable
internal fun StartOverDialog(isSpeedUp: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.send_start_over_title)) },
        text = { Text(stringResource(if (isSpeedUp) R.string.send_start_over_speed_up else R.string.send_start_over_text)) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("button_start_over_confirm")) {
                Text(stringResource(R.string.send_start_over))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("button_start_over_keep")) {
                Text(stringResource(R.string.send_start_over_keep))
            }
        },
    )
}

private fun holdText(hold: PendingSend.Hold): Int = when (hold) {
    PendingSend.Hold.MISMATCH -> R.string.send_hold_mismatch
    PendingSend.Hold.UNCHECKED -> R.string.send_hold_unchecked
    PendingSend.Hold.RECEIPT_UNREADABLE -> R.string.send_hold_receipt
}

/**
 * The wallet's transactions as last read, folded away by default: the amount in or out, the
 * block or "waiting for a block", and the id to copy.
 */
@Composable
private fun HistoryList(uiState: SendUiState, canBuild: Boolean, onAction: (SendAction) -> Unit) {
    val history = uiState.history
    if (history.isEmpty()) return
    var isOpen by rememberSaveable { mutableStateOf(false) }
    val copy = rememberCopy()
    val context = androidx.compose.ui.platform.LocalContext.current
    TextButton(onClick = { isOpen = !isOpen }, modifier = Modifier.testTag("button_send_history")) {
        Text(
            if (isOpen) {
                stringResource(R.string.send_history_close)
            } else {
                pluralStringResource(R.plurals.send_history_open, history.size, history.size)
            },
        )
    }
    if (!isOpen) return
    history.take(HISTORY_SHOWN).forEach { line ->
        Column(modifier = Modifier.fillMaxWidth().testTag("item_send_history")) {
            val net = line.netSats
            Text(
                stringResource(if (net >= 0) R.string.send_history_in else R.string.send_history_out, sats(kotlin.math.abs(net))),
                style = MaterialTheme.typography.bodyMedium,
                color = if (net >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            val where = line.height?.let { h ->
                val date = line.time?.let { t ->
                    DateUtils.formatDateTime(context, t * MILLIS, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                }
                if (date != null) stringResource(R.string.send_history_block_at, h, date) else stringResource(R.string.send_history_block, h)
            } ?: stringResource(R.string.send_history_waiting)
            val fee = line.feeSats?.takeIf { net < 0 }?.let { " " + stringResource(R.string.send_history_fee, sats(it)) }.orEmpty()
            Text(where + fee, style = MaterialTheme.typography.bodySmall)
            if (line.canSpeedUp && canBuild) {
                SpeedUp(line, error = uiState.bumpError.takeIf { uiState.bumpTxid == line.txid }.orEmpty(), onAction = onAction)
            }
            if (line.height == null) AskConfirmed(line.txid, uiState, onAction)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    line.txid.take(TXID_EDGE) + "…" + line.txid.takeLast(TXID_EDGE),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { copy(line.txid) }) {
                    Text(stringResource(R.string.send_history_copy))
                }
            }
        }
    }
}

/** For a line still waiting for a block: ask the exit by radio whether it is in one now. */
@Composable
private fun AskConfirmed(txid: String, uiState: SendUiState, onAction: (SendAction) -> Unit) {
    if (uiState.canAskExit) {
        val asking = uiState.askingConfirmTxid
        TextButton(
            onClick = { onAction(SendAction.OnAskConfirmed(txid)) },
            enabled = asking == null,
            modifier = Modifier.testTag("button_send_ask_confirmed"),
        ) {
            Text(stringResource(if (asking == txid) R.string.send_asking_exit else R.string.send_ask_confirmed))
        }
    }
    uiState.confirmTexts[txid]?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("text_send_confirmed")) }
}

/**
 * For a send still waiting for a block: a new fee rate, and a button that builds the same
 * send again at that rate for the signer.
 */
@Composable
private fun SpeedUp(line: HistoryLine, error: String, onAction: (SendAction) -> Unit) {
    var isOpen by rememberSaveable(line.txid) { mutableStateOf(false) }
    // Starts at the lowest rate that can replace it, so there is nothing to guess.
    var rate by rememberSaveable(line.txid) { mutableStateOf(line.lowestBumpTenths?.let { tenthsText(it) }.orEmpty()) }
    if (!isOpen) {
        TextButton(onClick = { isOpen = true }, modifier = Modifier.testTag("button_send_speed_up")) {
            Text(stringResource(R.string.send_speed_up))
        }
        return
    }
    val paid = line.feeRateSatPerVb
    val lowest = line.lowestBumpTenths
    Text(
        if (paid != null && lowest != null) {
            stringResource(R.string.send_speed_up_hint, String.format(Locale.US, "%.2f", paid), tenthsText(lowest))
        } else {
            stringResource(R.string.send_speed_up_hint_no_rate)
        },
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(
        value = rate,
        onValueChange = { rate = it },
        label = { Text(stringResource(R.string.send_speed_up_rate)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth().testTag("input_send_speed_up_rate"),
    )
    Button(
        onClick = { onAction(SendAction.OnBump(line.txid, rate)) },
        modifier = Modifier.fillMaxWidth().testTag("button_send_speed_up_build"),
        shape = RoundedCornerShape(12.dp),
    ) { Text(stringResource(R.string.send_speed_up_build)) }
    SendError(error)
}

/** How far a read from the network's nodes is, as the library reports it. */
@Composable
private fun ReadProgressLine(progress: ReadProgress?) {
    if (progress == null) {
        Text(stringResource(R.string.send_wallet_read_starting), style = MaterialTheme.typography.bodySmall)
        return
    }
    LinearProgressIndicator(
        progress = { progress.percent / PERCENT_F },
        modifier = Modifier.fillMaxWidth().testTag("progress_send_read"),
    )
    Text(
        stringResource(R.string.send_wallet_read_progress, progress.percent),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("text_send_read_progress"),
    )
}

/**
 * The wallet in use, named by its key's fingerprint, kind and network, with a warning for the
 * public test seed; and the wallets kept on this phone, to use another or remove one.
 */
@Composable
private fun WalletPicker(wallets: List<WalletChoice>, onAction: (SendAction) -> Unit) {
    val inUse = wallets.firstOrNull { it.isInUse } ?: return
    var isOpen by rememberSaveable { mutableStateOf(false) }
    Text(
        walletName(inUse),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag("text_send_wallet_name"),
    )
    if (inUse.isPublicTestSeed) {
        Text(
            stringResource(R.string.send_wallet_public_seed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("text_send_wallet_public_seed"),
        )
    }
    TextButton(onClick = { isOpen = !isOpen }, modifier = Modifier.testTag("button_send_wallets")) {
        Text(
            if (isOpen) {
                stringResource(R.string.send_wallets_close)
            } else {
                pluralStringResource(R.plurals.send_wallets_open, wallets.size, wallets.size)
            },
        )
    }
    if (!isOpen) return
    wallets.forEach { wallet ->
        Column(modifier = Modifier.fillMaxWidth().testTag("item_send_wallet")) {
            Text(walletName(wallet), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (wallet.isInUse) {
                    Text(
                        stringResource(R.string.send_wallet_in_use),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    TextButton(onClick = { onAction(SendAction.OnUseWallet(wallet.descriptor)) }) {
                        Text(stringResource(R.string.send_wallet_use))
                    }
                }
                TextButton(onClick = { onAction(SendAction.OnRemoveWallet(wallet.descriptor)) }) {
                    Text(stringResource(R.string.send_wallet_remove), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    Text(
        stringResource(R.string.send_wallets_add_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun walletName(wallet: WalletChoice): String {
    val type = stringResource(
        when (wallet.type) {
            WalletChoice.Type.NATIVE_SEGWIT -> R.string.send_wallet_type_native
            WalletChoice.Type.NESTED_SEGWIT -> R.string.send_wallet_type_nested
            WalletChoice.Type.TAPROOT -> R.string.send_wallet_type_taproot
            WalletChoice.Type.LEGACY -> R.string.send_wallet_type_legacy
            WalletChoice.Type.MULTISIG -> R.string.send_wallet_type_multisig
            WalletChoice.Type.OTHER -> R.string.send_wallet_type_other
        },
    )
    val baseNetwork = when (wallet.network) {
        Network.BITCOIN -> "mainnet"
        null -> "?"
        else -> wallet.network.name.lowercase()
    }
    // Two accounts of one signer share its fingerprint: the account tells them apart.
    val network = wallet.account?.let { baseNetwork + ", " + stringResource(R.string.send_wallet_account, it) } ?: baseNetwork
    return wallet.fingerprint?.let { stringResource(R.string.send_wallet_name, it, type, network) }
        ?: stringResource(R.string.send_wallet_name_no_key, type, network)
}

@Composable
private fun WalletStatus(uiState: SendUiState, onRefresh: () -> Unit) {
    val text = when (val wallet = uiState.wallet) {
        SendWallet.Loading -> stringResource(R.string.send_wallet_loading)
        SendWallet.NoWallet -> stringResource(R.string.send_wallet_none)
        SendWallet.NoneSaved -> stringResource(R.string.send_wallet_none_saved)
        SendWallet.SavedUnreadable -> stringResource(R.string.send_wallet_saved_unreadable)
        is SendWallet.Unusable -> when (wallet.reason) {
            SendWallet.Reason.NOT_SINGLE_KEY -> stringResource(R.string.send_wallet_not_single_key)
            SendWallet.Reason.NO_CHANGE_PATH -> stringResource(R.string.send_wallet_no_change_path)
            SendWallet.Reason.OTHER_NETWORK -> stringResource(R.string.send_wallet_other_network)
            SendWallet.Reason.NODE_OTHER_NETWORK -> stringResource(R.string.send_wallet_node_other_network)
        }
        is SendWallet.Ready -> wallet.summary?.let { s ->
            if (s.tipHeight == 0L) {
                // While a read runs, it is not the moment to ask for one.
                return@let stringResource(if (uiState.isSyncing) R.string.send_wallet_none_yet else R.string.send_wallet_never_read)
            }
            val ready = pluralStringResource(
                R.plurals.send_wallet_ready,
                s.coinCount,
                sats(s.confirmedSats + s.pendingSats),
                s.coinCount,
                s.tipHeight,
            )
            val awaiting = if (s.awaitingSats > 0) " " + stringResource(R.string.send_wallet_awaiting, sats(s.awaitingSats)) else ""
            val young = if (s.youngSats > 0) " " + stringResource(R.string.send_wallet_young, sats(s.youngSats)) else ""
            val readAt = wallet.readAt?.let { " " + readAtText(it) }.orEmpty()
            ready + awaiting + young + readAt
        } ?: stringResource(R.string.send_wallet_unreadable)
        is SendWallet.Picked -> stringResource(R.string.send_wallet_loading)
    }
    Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("text_send_wallet"))
    val wallet = uiState.wallet
    if (wallet is SendWallet.Ready && !wallet.hasKeyOrigin) {
        Text(
            stringResource(R.string.send_wallet_no_origin),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (uiState.isSyncing) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.send_wallet_syncing), style = MaterialTheme.typography.bodySmall)
        }
        ReadProgressLine(uiState.readProgress)
    } else if (wallet is SendWallet.Ready || wallet == SendWallet.SavedUnreadable) {
        if (uiState.syncNote.isNotEmpty()) {
            Text(
                uiState.syncNote,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onRefresh) { Text(stringResource(R.string.send_wallet_refresh)) }
    }
}

@Composable
private fun SendForm(uiState: SendUiState, onAction: (SendAction) -> Unit, onScanPayee: () -> Unit) {
    val nowMs = rememberRatesClock(uiState.exitRates)
    ReadinessList(uiState, nowMs)
    if (uiState.isReplacingTried) {
        Text(
            stringResource(R.string.send_replaces_tried),
            style = MaterialTheme.typography.bodyMedium,
            color = TerminalColors.Amber,
            modifier = Modifier.testTag("text_send_replaces_tried"),
        )
    }
    OutlinedTextField(
        value = uiState.address,
        onValueChange = { onAction(SendAction.OnAddressChanged(it)) },
        label = { Text(stringResource(R.string.send_address)) },
        trailingIcon = {
            IconButton(onClick = onScanPayee) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = stringResource(R.string.send_scan_address))
            }
        },
        maxLines = 3,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("input_send_address"),
    )
    OutlinedTextField(
        value = if (uiState.isSendAll) "" else uiState.amount,
        onValueChange = { onAction(SendAction.OnAmountChanged(it)) },
        enabled = !uiState.isSendAll,
        label = { Text(stringResource(R.string.send_amount)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("input_send_amount"),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = uiState.isSendAll, onCheckedChange = { onAction(SendAction.OnSendAllChanged(it)) })
        Text(stringResource(R.string.send_all), style = MaterialTheme.typography.bodyMedium)
    }
    OutlinedTextField(
        value = uiState.feeRate,
        onValueChange = { onAction(SendAction.OnFeeRateChanged(it)) },
        label = { Text(stringResource(R.string.send_fee_rate)) },
        supportingText = {
            val estimate = feeEstimateSats(uiState)
            Text(
                if (estimate != null) {
                    stringResource(R.string.send_fee_estimate, sats(estimate))
                } else {
                    stringResource(R.string.send_fee_rate_hint)
                },
            )
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("input_send_fee_rate"),
    )
    ExitRateLine(uiState, nowMs, onAction)
    SendError(uiState.error)
    Button(
        onClick = { onAction(SendAction.OnBuild) },
        enabled = !uiState.isBuilding,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("button_send_build"),
        shape = RoundedCornerShape(12.dp),
    ) { Text(stringResource(R.string.send_build)) }
}

@Composable
private fun SendError(error: String) {
    if (error.isNotEmpty()) {
        Text(
            error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("text_send_error"),
        )
    }
}

@Composable
private fun BuiltSummary(built: BuiltSend, isFeeRateHigh: Boolean, feeSharePercent: Long?, exitRates: ExitFeeRates.Heard?) {
    built.replacesTxid?.let { old ->
        Text(
            stringResource(R.string.send_replaces, old.take(TXID_EDGE) + "…" + old.takeLast(TXID_EDGE)),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag("text_send_replaces"),
        )
    }
    Text(stringResource(R.string.send_built_check), style = MaterialTheme.typography.bodyMedium)
    built.outputs.forEach { out ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val label = when (out.kind) {
                OutputKind.RECIPIENT -> stringResource(R.string.send_out_recipient, sats(out.sats))
                OutputKind.CHANGE -> stringResource(R.string.send_out_change, sats(out.sats))
                OutputKind.OWN_RECEIVE -> stringResource(R.string.send_out_own, sats(out.sats))
            }
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            // In the accent color, so each address stands out from the words around it.
            Text(
                out.address,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
    HorizontalDivider()
    Text(
        stringResource(R.string.send_fee, sats(built.feeSats), "%.1f".format(built.feeRateSatPerVb)),
        style = MaterialTheme.typography.bodyMedium,
    )
    // Before the signer signs it, while another rate costs only a start over.
    ExitRateCompare(built.feeRateSatPerVb, exitRates)
    Text(
        pluralStringResource(R.plurals.send_spent, built.inputs.size, sats(built.inputs.sumOf { it.sats }), built.inputs.size),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (isFeeRateHigh) {
        Text(
            stringResource(R.string.send_fee_high),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    } else if (feeSharePercent != null) {
        Text(
            stringResource(R.string.send_fee_share, feeSharePercent),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        stringResource(R.string.send_signer_check),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun readAtText(readAtSeconds: Long): String {
    val now = System.currentTimeMillis()
    // Under a minute reads as "0 minutes ago" otherwise.
    val ago = if (now - readAtSeconds * MILLIS < DateUtils.MINUTE_IN_MILLIS) {
        stringResource(R.string.send_wallet_read_just_now)
    } else {
        DateUtils.getRelativeTimeSpanString(readAtSeconds * MILLIS, now, DateUtils.MINUTE_IN_MILLIS)
    }
    return stringResource(R.string.send_wallet_read_at, ago)
}

/**
 * The next unpaid receive address as a QR and as text, with the key and address number it
 * comes from, and how to check on the signer that the address is its own before using it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiveSheet(uiState: SendUiState, receive: ReceiveAddress, onAction: (SendAction) -> Unit, onDismiss: () -> Unit) {
    val wallet = uiState.receiveWallet
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val image = remember(receive.address) { encodeQr(receive.address, size = QR_SIZE_PX) }
    val copy = rememberCopy()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.receive_title), style = MaterialTheme.typography.titleLarge)
            if (image != null) {
                Box(
                    modifier = Modifier
                        .size(QR_DISPLAY_DP.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(bitmap = image, contentDescription = null, modifier = Modifier.size((QR_DISPLAY_DP - 16).dp))
                }
            }
            Text(
                receive.address,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("text_receive_address"),
            )
            TextButton(onClick = { copy(receive.address) }) {
                Text(stringResource(R.string.receive_copy))
            }
            Text(
                wallet?.fingerprint?.let { stringResource(R.string.receive_from_key, receive.index, it) }
                    ?: stringResource(R.string.receive_from_no_key, receive.index),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                stringResource(R.string.receive_check),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
            ReceiveWatch(uiState, onAction)
            OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PsbtQrSheet(psbtBase64: String, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val qr = remember(psbtBase64) { PsbtQr(psbtBase64) }
    var part by remember(psbtBase64) { mutableStateOf(qr.nextPart()) }
    LaunchedEffect(qr) {
        while (!qr.isSinglePart) {
            delay(FRAME_TIME)
            part = qr.nextPart()
        }
    }
    val image = remember(part) { encodeQr(part, size = QR_SIZE_PX) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.send_qr_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.send_qr_hint),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            if (image != null) {
                Box(
                    modifier = Modifier
                        .size(QR_DISPLAY_DP.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(bitmap = image, contentDescription = null, modifier = Modifier.size((QR_DISPLAY_DP - 16).dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PayeeScanSheet(onScanned: (String) -> Unit, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var hasCamera by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    val currentOnScanned by rememberUpdatedState(onScanned)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.send_scan_address), style = MaterialTheme.typography.titleLarge)
            RequestCameraPermission(onPermissionChange = { hasCamera = it })
            if (hasCamera) {
                Box(modifier = Modifier.size(QR_DISPLAY_DP.dp)) {
                    QrCameraPreview(
                        enabled = !done,
                        onPayloadScanned = {
                            if (!done) {
                                done = true
                                currentOnScanned(it)
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(16.dp)),
                    )
                }
            }
            OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

private fun sats(value: Long): String = String.format(Locale.US, "%,d", value)

/**
 * The exit's half hour rate with a use it button, and a warning when the typed rate is below the
 * exit's minimum or half hour rate. Hidden once the rates are too old at [nowMs].
 */
@Composable
private fun ExitRateLine(uiState: SendUiState, nowMs: Long, onAction: (SendAction) -> Unit) {
    val heard = uiState.exitRates
    // Given the same clock, so what the ask said shows again the moment old rates hide.
    AskExitLine(uiState, nowMs, onAction)
    val offer = exitRateOffer(heard, nowMs) ?: return
    offer.halfHourTenths?.let { tenths ->
        val at = EXIT_RATE_TIME.format(Instant.ofEpochMilli(offer.fetchedAtWallMs).atZone(ZoneId.systemDefault()))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.send_exit_rate, feeRateText(tenths), at),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .weight(1f)
                    .testTag("send_exit_rate"),
            )
            TextButton(
                onClick = {
                    // Checked again at the tap: a rate that just got too old is not used.
                    val still = exitRateOffer(heard, SystemClock.elapsedRealtime())?.halfHourTenths
                    if (still == tenths) onAction(SendAction.OnFeeRateChanged(feeRateText(tenths)))
                },
                modifier = Modifier.testTag("send_exit_rate_use"),
            ) { Text(stringResource(R.string.send_exit_rate_use)) }
        }
    }
    if (offer.isHigh) {
        Text(
            stringResource(R.string.send_exit_rate_high),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_exit_rate_high"),
        )
    }
    val typed = feeRateTenths(uiState.feeRate)
    val minimum = offer.minimumTenths
    if (typed != null && minimum != null && typed < minimum) {
        Text(
            stringResource(R.string.send_exit_rate_below_minimum, feeRateText(minimum)),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_exit_rate_below_minimum"),
        )
        if (offer.isMinimumHigh) {
            Text(
                stringResource(R.string.send_exit_minimum_high),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("send_exit_minimum_high"),
            )
        }
    } else if (rateAgainstExit(typed, offer) == RateAgainstExit.BELOW) {
        Text(
            stringResource(R.string.send_exit_rate_slow),
            color = TerminalColors.Amber,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_exit_rate_slow"),
        )
    }
}

/** A button to ask the exit for fee rates by radio, and what it said when it brought none. */
@Composable
private fun AskExitLine(uiState: SendUiState, nowMs: Long, onAction: (SendAction) -> Unit) {
    if (!uiState.canAskExit) {
        if (isPickExitHintShown(uiState, nowMs)) {
            Text(
                stringResource(R.string.send_pick_exit_for_rates),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("send_pick_exit_for_rates"),
            )
        }
        return
    }
    TextButton(
        onClick = { onAction(SendAction.OnAskExitRates) },
        enabled = !uiState.isAskingExit,
        modifier = Modifier.testTag("send_ask_exit"),
    ) {
        Text(stringResource(if (uiState.isAskingExit) R.string.send_asking_exit else R.string.send_ask_exit))
    }
    if (isAskExitTextShown(uiState, nowMs)) {
        Text(
            uiState.exitAskText,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_ask_exit_text"),
        )
    }
}

/**
 * What the last ask said shows whenever no half hour rate is offered: none heard, too old, or
 * over the cap with only a minimum left. An ask that brought none never leaves the form silent.
 */
internal fun isAskExitTextShown(uiState: SendUiState, nowMs: Long): Boolean =
    uiState.exitAskText.isNotEmpty() && !uiState.isAskingExit &&
        exitRateOffer(uiState.exitRates, nowMs)?.halfHourTenths == null

/**
 * With no exit to ask and none of its rates on screen, the form says how to ask one, so nobody
 * types a rate blind without knowing an exit could be asked. Not on a phone that is itself an
 * exit: the Radio tab lets it pick none.
 */
internal fun isPickExitHintShown(uiState: SendUiState, nowMs: Long): Boolean =
    !uiState.isExit && !uiState.canAskExit && exitRateOffer(uiState.exitRates, nowMs)?.halfHourTenths == null

private val EXIT_RATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * About what a send of one coin with change back costs at the rate typed, for the wallet's
 * kind of address, so the fee shows in sats before building. Null when the rate isn't read.
 */
private fun feeEstimateSats(uiState: SendUiState): Long? {
    val tenths = feeRateTenths(uiState.feeRate) ?: return null
    val vsize = when (uiState.wallets.firstOrNull { it.isInUse }?.type) {
        WalletChoice.Type.NATIVE_SEGWIT -> VSIZE_WPKH
        WalletChoice.Type.TAPROOT -> VSIZE_TR
        WalletChoice.Type.NESTED_SEGWIT -> VSIZE_SH_WPKH
        WalletChoice.Type.LEGACY -> VSIZE_PKH
        else -> return null
    }
    return (tenths * vsize + TENTHS - 1) / TENTHS
}

// One input and two outputs, signed, in vB: what a usual send with change weighs.
private const val VSIZE_WPKH = 141L
private const val VSIZE_TR = 154L
private const val VSIZE_SH_WPKH = 166L
private const val VSIZE_PKH = 226L

private val FRAME_TIME = 250.milliseconds
private const val QR_SIZE_PX = 768
private const val QR_DISPLAY_DP = 280

private const val MILLIS = 1000L
private const val PERCENT_F = 100f
private const val HISTORY_SHOWN = 20
private const val TXID_EDGE = 8
