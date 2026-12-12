package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.scriptHexOf
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import org.bitcoindevkit.Network

/**
 * A payment that may be made twice, asked about first: the send [earlierTxid] ("" when its id
 * isn't known) pays the same address and may still go through. [rawHex] is the signed
 * transaction it is asked for and [way] how it was about to go; null for a build.
 */
data class PayAgain(val earlierTxid: String, val rawHex: String? = null, val way: SendWay? = null, val isPasted: Boolean = false)

/**
 * What to ask before [decoded], scanned or pasted with no build waiting, goes by [way]: an
 * earlier send to one of its payees may still go through beside it. Null for nothing to ask, as
 * for a build, asked about when it was made, and [allowed], what the person already said to send.
 */
internal fun PendingSend.askBefore(
    decoded: DecodedTransaction,
    draft: PendingSend.Draft?,
    allowed: String?,
    way: SendWay,
    isPasted: Boolean = false,
): PayAgain? {
    if (draft != null || decoded.rawHex == allowed) return null
    val earlier = tried.payingBeside(decoded.outputs.map { it.scriptHex }, decoded.coins) ?: return null
    return PayAgain(earlier.txids.lastOrNull().orEmpty(), decoded.rawHex, way, isPasted)
}

/** The form with its payee and amount taken off when one of [scripts], as hex, pays that address. */
internal fun SendUiState.withoutPayee(scripts: List<String>, network: Network?): SendUiState =
    if (network != null && scriptHexOf(address, network) in scripts) copy(address = "", amount = "", isSendAll = false) else this

@Composable
internal fun PayAgainDialog(ask: PayAgain, onAnswer: (yes: Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text(stringResource(R.string.pay_again_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.pay_again_text))
                if (ask.earlierTxid.isNotEmpty()) Text(stringResource(R.string.pay_again_txid, ask.earlierTxid))
            }
        },
        confirmButton = {
            TextButton(onClick = { onAnswer(true) }, modifier = Modifier.testTag("button_pay_again")) {
                Text(stringResource(R.string.pay_again_yes))
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(false) }, modifier = Modifier.testTag("button_pay_again_no")) {
                Text(stringResource(R.string.pay_again_no))
            }
        },
    )
}
