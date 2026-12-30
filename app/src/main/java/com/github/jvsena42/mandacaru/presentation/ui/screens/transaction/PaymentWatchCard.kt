package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.PaymentStage
import com.github.jvsena42.mandacaru.data.offgrid.WatchContact
import com.github.jvsena42.mandacaru.data.offgrid.WatchedAddress
import com.github.jvsena42.mandacaru.data.offgrid.WatchedPayment
import com.github.jvsena42.mandacaru.data.wallet.HistoryLine
import com.github.jvsena42.mandacaru.presentation.service.PaymentNotifier
import com.github.jvsena42.mandacaru.presentation.ui.screens.radio.KeepRunning

private const val MILLIS = 1000L
private const val EARLIER_SHOWN = 5

/**
 * On the Receive sheet of a phone that uses a radio: asks once whether the exit should tell when
 * this address is paid, then says how that stands.
 */
@Composable
internal fun ReceiveWatch(uiState: SendUiState, onAction: (SendAction) -> Unit) {
    val watch = uiState.watch
    val usesRadio = uiState.isRadioConnected || uiState.isExitPicked
    // One that is on can always be turned off here.
    if (watch.isWanted != true && (uiState.isExit || !usesRadio)) return
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (watch.isWanted) {
            null -> Question(onAction)
            false -> TextButton(
                onClick = { onAction(SendAction.OnWatchWanted(true)) },
                modifier = Modifier.testTag("button_watch_start"),
            ) { Text(stringResource(R.string.watch_start)) }
            true -> {
                val shown = watch.addresses.filter { it.address == uiState.receive?.address }
                val contact = watch.contactFor(shown.firstOrNull())
                Text(
                    stringResource(contactText(contact)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("text_watch_contact"),
                )
                if (contact == WatchContact.NEW_EXIT) Answers(onAction)
                if (watch.isFull) Text(stringResource(R.string.watch_full), style = MaterialTheme.typography.bodySmall)
                WatchedPayments(shown, uiState.history)
                if (!PaymentNotifier.isOn(LocalContext.current)) {
                    Text(stringResource(R.string.watch_notifications_off), style = MaterialTheme.typography.bodySmall)
                }
                KeepRunning(
                    hint = stringResource(R.string.watch_keep_running_hint),
                    done = stringResource(R.string.watch_keep_running_done),
                )
                TextButton(
                    onClick = { onAction(SendAction.OnWatchWanted(false)) },
                    modifier = Modifier.testTag("button_watch_stop"),
                ) { Text(stringResource(R.string.watch_stop)) }
            }
        }
    }
}

@Composable
private fun Question(onAction: (SendAction) -> Unit) {
    Text(stringResource(R.string.watch_question), style = MaterialTheme.typography.bodyMedium)
    Answers(onAction)
}

@Composable
private fun Answers(onAction: (SendAction) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { onAction(SendAction.OnWatchWanted(true)) },
            modifier = Modifier.weight(1f).testTag("button_watch_yes"),
        ) { Text(stringResource(R.string.watch_yes)) }
        OutlinedButton(
            onClick = { onAction(SendAction.OnWatchWanted(false)) },
            modifier = Modifier.weight(1f).testTag("button_watch_no"),
        ) { Text(stringResource(R.string.watch_no)) }
    }
}

private fun contactText(contact: WatchContact): Int = when (contact) {
    WatchContact.ASKING -> R.string.watch_asking
    WatchContact.NO_RADIO -> R.string.watch_no_radio
    WatchContact.NO_EXIT -> R.string.watch_no_exit
    WatchContact.WATCHING -> R.string.watch_on
    WatchContact.NO_ANSWER -> R.string.watch_no_answer
    WatchContact.NO_SERVER -> R.string.watch_no_server
    WatchContact.UNABLE -> R.string.watch_unable
    WatchContact.NEW_EXIT -> R.string.watch_new_exit
    WatchContact.OTHER_NETWORK -> R.string.watch_other_network
    WatchContact.SERVER_AWAY -> R.string.watch_server_away
    WatchContact.NO_KEY -> R.string.watch_no_key
    WatchContact.NOT_WATCHED -> R.string.watch_not_watched
}

/** On the Wallet tab: that the waiting stands still until the user answers, which else shows only on Receive. */
@Composable
internal fun WatchHeld(uiState: SendUiState) {
    if (uiState.watch.contact != WatchContact.NEW_EXIT || uiState.watch.addresses.isEmpty()) return
    Text(
        stringResource(R.string.watch_new_exit_wallet),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("text_watch_held"),
    )
}

/** The payments to [addresses] the radio brought news of, the newest first, but for those [history] has in a block. */
@Composable
internal fun WatchedPayments(addresses: List<WatchedAddress>, history: List<HistoryLine>) {
    addresses.flatMap { it.payments }.filterNot { history.hasInBlock(it) }.asReversed().forEach { WatchedLine(it) }
}

/** Whether the wallet itself read [payment] in a block: it then shows under the recent transactions, which know more of it. */
private fun List<HistoryLine>.hasInBlock(payment: WatchedPayment) = any { it.txid == payment.txid && it.height != null }

/**
 * The payments of this wallet whose address is not waited for any more. One that the wallet itself
 * read in a block shows under its recent transactions instead.
 */
@Composable
internal fun EarlierPayments(uiState: SendUiState) {
    val earlier = uiState.watch.earlier.filterNot { uiState.history.hasInBlock(it) }
    earlier.take(EARLIER_SHOWN).forEach { WatchedLine(it) }
    val more = earlier.size - EARLIER_SHOWN
    if (more > 0) {
        Text(
            pluralStringResource(R.plurals.watch_earlier, more, more),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("text_watch_earlier"),
        )
    }
}

@Composable
private fun WatchedLine(payment: WatchedPayment) {
    val context = LocalContext.current
    val sats = groupSats(payment.sats)
    val (title, note) = when (payment.stage) {
        PaymentStage.SEEN -> stringResource(R.string.watch_seen, sats) to stringResource(R.string.watch_seen_note)
        PaymentStage.GONE -> stringResource(R.string.watch_gone, sats) to stringResource(R.string.watch_gone_note)
        PaymentStage.TOO_LARGE -> stringResource(R.string.watch_too_large, sats) to stringResource(R.string.watch_too_large_note)
        PaymentStage.PROVED -> {
            val time = DateUtils.formatDateTime(
                context,
                payment.blockSeconds * MILLIS,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
            )
            stringResource(R.string.watch_received, sats) to stringResource(R.string.watch_received_note, time)
        }
    }
    val color = when (payment.stage) {
        PaymentStage.PROVED -> MaterialTheme.colorScheme.primary
        PaymentStage.GONE -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(modifier = Modifier.fillMaxWidth().testTag("item_watched_payment")) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = color)
        Text(note, style = MaterialTheme.typography.bodySmall)
    }
}
