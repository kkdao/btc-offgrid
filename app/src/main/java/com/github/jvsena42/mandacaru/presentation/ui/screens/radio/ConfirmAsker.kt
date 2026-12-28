package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.KEY_CHANGED_TEXT
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.KEY_UNREADABLE_TEXT
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.TxState

/**
 * Asks the picked exit by radio whether a transaction is in a block yet, for a phone with no
 * node of its own to ask. What comes back is the exit's word and its server's.
 */
class ConfirmAsker(
    private val link: RadioLink,
    private val settings: OffgridSettings,
    private val log: RadioLog,
) {
    /**
     * The line to show for [txidHex] from [exit], or null when the txid is unreadable or the
     * question is no longer wanted. [isWanted] is asked right before the question is sent and
     * again before its answer is logged: the radio, the exit or its key may have changed meanwhile.
     */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun ask(txidHex: String, exit: RadioId, isWanted: () -> Boolean = { true }): String? {
        val txid = runCatching { txidHex.hexToByteArray() }.getOrNull()?.takeIf { it.size == TXID_BYTES } ?: return null
        // Asked for the wrong network, the exit's "doesn't know it" would say nothing true.
        val network = runSuspendCatching { settings.network() }.getOrNull() ?: return NETWORK_UNKNOWN
        if (!isWanted()) return null
        // Bitcoin shows a txid in reverse byte order; the radio carries it as shown.
        val status = OffgridSender(link, network).askConfirmation(exit, txid)
        if (!isWanted()) return null
        val text = confirmText(status)
        // The block beside a piece of the txid would name the transaction to whoever gets the log.
        val isInBlock = (status as? OffgridSender.ConfirmStatus.Answered)?.state == TxState.CONFIRMED
        log.add("Sender: asked the exit about ${txidHex.take(TXID_EDGE)}…, ${if (isInBlock) "it is in a block" else text}")
        return text
    }

    companion object {
        const val NETWORK_UNKNOWN = "Couldn't read this phone's bitcoin network setting, so the exit wasn't asked."
        private const val TXID_BYTES = 32
        private const val TXID_EDGE = 4
    }
}

/** The words for what the exit said about a transaction. */
fun confirmText(status: OffgridSender.ConfirmStatus): String = when (status) {
    is OffgridSender.ConfirmStatus.Answered -> when (status.state) {
        TxState.CONFIRMED -> "The exit's server says it is in block ${status.height}."
        TxState.WAITING -> "The exit's server says it is still waiting for a block."
        TxState.UNKNOWN -> "The exit's server doesn't know it, or could not be reached."
        TxState.NO_SERVER -> "The exit has no bitcoin server it can use for this network, so it can't tell."
    }
    OffgridSender.ConfirmStatus.NoAnswer -> "No answer from the exit. Try again later."
    is OffgridSender.ConfirmStatus.NotDelivered -> when (status.failure.reason) {
        SendFailureReason.NOT_CONNECTED -> "This phone's radio is not connected."
        SendFailureReason.KEY_UNKNOWN -> "This radio doesn't know the exit radio's key yet."
        SendFailureReason.KEY_CHANGED -> KEY_CHANGED_TEXT
        SendFailureReason.KEY_UNREADABLE -> KEY_UNREADABLE_TEXT
        else -> "The exit radio didn't confirm the question. Move the radios closer or ask again."
    }
}
