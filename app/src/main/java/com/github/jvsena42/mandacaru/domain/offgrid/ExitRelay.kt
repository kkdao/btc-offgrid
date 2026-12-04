package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.UnsignedTransactionException
import kotlinx.coroutines.flow.firstOrNull
import java.net.ConnectException

/**
 * The exit side of the radio link: takes the messages a radio received, joins transaction
 * parts, hands a complete transaction to the node and returns the answer to radio back.
 *
 * Every message comes from a stranger's radio. Nothing reaches the node unless the joined
 * bytes hash to their session id, read as a fully signed raw transaction, and the sender and
 * the exit as a whole are inside their limits. An exit cannot change a transaction: the
 * exact bytes that were received are the ones broadcast.
 *
 * Not thread safe: feed it from one coroutine, one message at a time.
 */
class ExitRelay(
    private val decoder: TransactionDecoder,
    private val rpc: FlorestaRpc,
    private val nowMs: () -> Long,
) {
    /**
     * How often a sender was answered without anything going to the node. Never what limits
     * it, so losing this record frees nobody.
     */
    private class SenderState {
        var toldBusy = false
        val repeatsMs = ArrayDeque<Long>()
    }

    private class Attempt(val atMs: Long, val sender: Long)

    /** The answer to a transaction the exit took, kept apart from [senders] so no crowd pushes it out. */
    private class Kept(val sender: Long, val sessionId: Int, var bytes: ByteArray, val takenMs: Long) {
        val isSent: Boolean get() = OffgridCodec.decode(bytes) is OffgridMessage.Sent
    }

    private val reassembler = TxReassembler(nowMs)

    /** Keyed by the sender's radio id, oldest first. */
    private val senders = LinkedHashMap<Long, SenderState>()

    /** Every transaction handed on inside the window, with who sent it: both limits count from here. */
    private val recentAttempts = ArrayDeque<Attempt>()

    /** When the exit last answered without handing anything to the node, all senders together. */
    private val extraAnswersMs = ArrayDeque<Long>()

    /** At most one per transaction taken, so bounded by [MAX_ATTEMPTS_PER_WINDOW] and [KEEP_ANSWER_MS]. */
    private val kept = ArrayDeque<Kept>()

    /**
     * What to send back. [isFirst] marks the first answer to a transaction handed to the node;
     * every other answer ("too many requests", a repeat) only costs airtime.
     */
    class Answer(val bytes: ByteArray, val isFirst: Boolean)

    /**
     * @param sender the radio id the message came from.
     * @return the bytes to send back to [sender], or null when there is nothing to say.
     */
    suspend fun onMessage(sender: Long, bytes: ByteArray): ByteArray? = answer(sender, bytes)?.bytes

    /** As [onMessage], and says which kind of answer it is. */
    suspend fun answer(sender: Long, bytes: ByteArray): Answer? {
        val part = when (val message = OffgridCodec.decode(bytes)) {
            is OffgridMessage.Ask -> return keptAnswer(sender, message.sessionId)?.let(::repeated)
            is OffgridMessage.TxPart -> message
            else -> return null
        }
        val complete = reassembler.accept(sender, part) as? TxReassembler.Outcome.Complete ?: return null
        // Already sent: say so again rather than hand it to the node twice.
        keptAnswer(sender, complete.sessionId)?.takeIf { it.isSent }?.let { return repeated(it) }
        val state = stateFor(sender)
        if (!withinLimits(sender)) return busyAnswer(state, complete.sessionId)?.let { Answer(it, false) }
        val takenMs = nowMs()
        noteAttempt(sender, state, takenMs)
        // "Not known" until the node answers, so a call cut short never leaves an older answer
        // standing for this transaction.
        val entry = keep(sender, complete.sessionId, OffgridCodec.encode(outcomeUnknown(complete.sessionId)), takenMs)
        entry.bytes = OffgridCodec.encode(broadcast(complete))
        return Answer(entry.bytes, true)
    }

    /** The newest answer kept for [sender]'s transaction [sessionId], if any. */
    private fun keptAnswer(sender: Long, sessionId: Int): Kept? {
        val now = nowMs()
        kept.removeAll { now - it.takenMs >= KEEP_ANSWER_MS }
        return kept.lastOrNull { it.sender == sender && it.sessionId == sessionId }
    }

    /**
     * Kept from the moment the transaction was taken, the same moment the sender's limit counts
     * from. Only an ask or the same transaction once "sent" hears it again; any other answer
     * never stops the transaction from going to the node again after the sender's window.
     */
    private fun keep(sender: Long, sessionId: Int, answer: ByteArray, takenMs: Long): Kept =
        Kept(sender, sessionId, answer, takenMs).also { kept.addLast(it) }

    private fun repeated(answer: Kept): Answer? = repeatedAnswer(stateFor(answer.sender), answer)?.let { Answer(it, false) }

    /**
     * An answer lost on the way back is asked for, or an already sent transaction arrives
     * again: repeat the answer, do not broadcast twice. Only a few times a window, so the exit
     * cannot be made to transmit without end.
     */
    private fun repeatedAnswer(state: SenderState, answer: Kept): ByteArray? {
        val now = nowMs()
        while (state.repeatsMs.isNotEmpty() && now - state.repeatsMs.first() >= WINDOW_MS) state.repeatsMs.removeFirst()
        if (state.repeatsMs.size >= MAX_REPEATED_ANSWERS_PER_WINDOW || !withinExtraAnswers()) return null
        state.repeatsMs.addLast(now)
        return answer.bytes
    }

    private fun stateFor(sender: Long): SenderState =
        senders[sender] ?: SenderState().also {
            if (senders.size >= MAX_TRACKED_SENDERS) senders.remove(senders.keys.first())
            senders[sender] = it
        }

    private fun withinLimits(sender: Long): Boolean {
        val now = nowMs()
        while (recentAttempts.isNotEmpty() && now - recentAttempts.first().atMs >= WINDOW_MS) {
            recentAttempts.removeFirst()
        }
        val senderIsFree = recentAttempts.none { it.sender == sender }
        return senderIsFree && recentAttempts.size < MAX_ATTEMPTS_PER_WINDOW
    }

    private fun noteAttempt(sender: Long, state: SenderState, takenMs: Long) {
        state.toldBusy = false
        recentAttempts.addLast(Attempt(takenMs, sender))
    }

    /**
     * "Too many requests" and repeated answers cost airtime and hand nothing to the node. A new
     * radio id gets a fresh sender record, so they are also limited for all senders together.
     */
    private fun withinExtraAnswers(): Boolean {
        val now = nowMs()
        while (extraAnswersMs.isNotEmpty() && now - extraAnswersMs.first() >= WINDOW_MS) extraAnswersMs.removeFirst()
        if (extraAnswersMs.size >= MAX_EXTRA_ANSWERS_PER_WINDOW) return false
        extraAnswersMs.addLast(now)
        return true
    }

    /** One "too many requests" per sender and window, so the exit cannot be made to chatter. */
    private fun busyAnswer(state: SenderState, sessionId: Int): ByteArray? {
        if (state.toldBusy || !withinExtraAnswers()) return null
        state.toldBusy = true
        return OffgridCodec.encode(
            OffgridMessage.Failed(sessionId, RelayError.TOO_MANY_REQUESTS, "Try again in a minute."),
        )
    }

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun broadcast(complete: TxReassembler.Outcome.Complete): OffgridMessage {
        val sessionId = complete.sessionId
        val rawHex = complete.rawTx.toHexString()
        if (isPsbt(complete.rawTx)) {
            return OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, "Send the final transaction.")
        }
        val decoded = decoder.decode(complete.rawTx, ScanTransport.SINGLE).getOrElse {
            if (it is UnsignedTransactionException) {
                return OffgridMessage.Failed(sessionId, RelayError.NOT_FULLY_SIGNED, "Sign it on your signing device first.")
            }
            return OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, it.message.orEmpty())
        }
        if (!decoded.rawHex.equals(rawHex, ignoreCase = true)) {
            return OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, "Not in standard form.")
        }
        val txid = txidBytes(decoded.txid)
            ?: return OffgridMessage.Failed(sessionId, RelayError.UNKNOWN, "No txid.")
        val response = runSuspendCatching { rpc.sendRawTransaction(rawHex).firstOrNull() }.getOrElse { Result.failure(it) }
            ?: return outcomeUnknown(sessionId)
        return response.fold(
            onSuccess = {
                if (it.result.equals(decoded.txid, ignoreCase = true)) OffgridMessage.Sent(sessionId, txid) else outcomeUnknown(sessionId)
            },
            onFailure = {
                when (it) {
                    // The node got the request and said no; its reason is for the sender.
                    is NodeRejectedException -> OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, it.message.orEmpty())
                    // The request never got to the node, or the node turned it away unread.
                    is ConnectException, is NodeNotReadyException -> OffgridMessage.Failed(sessionId, RelayError.NODE_NOT_READY, "")
                    else -> outcomeUnknown(sessionId)
                }
            },
        )
    }

    /**
     * The request may have reached the node (its answer was lost, unreadable, or about another
     * transaction), so "not sent" would be a guess. What went wrong stays on this phone.
     */
    private fun outcomeUnknown(sessionId: Int): OffgridMessage =
        OffgridMessage.Failed(sessionId, RelayError.OUTCOME_UNKNOWN, "")

    @OptIn(ExperimentalStdlibApi::class)
    private fun txidBytes(txid: String): ByteArray? =
        runCatching { txid.hexToByteArray() }.getOrNull()?.takeIf { it.size == OffgridCodec.TXID_BYTES }

    private fun isPsbt(bytes: ByteArray): Boolean =
        bytes.size >= PSBT_MAGIC.size && PSBT_MAGIC.indices.all { bytes[it] == PSBT_MAGIC[it] }

    companion object {
        /** A sender gets one transaction per window. */
        const val WINDOW_MS = 60 * 1000L

        /** All senders together get this many per window. */
        const val MAX_ATTEMPTS_PER_WINDOW = 10
        const val MAX_TRACKED_SENDERS = 64

        /**
         * How long an answer is kept for an ask, and "sent" against a second broadcast. Far past
         * the sender's ask; an ask that comes later still never reaches the node.
         */
        const val KEEP_ANSWER_MS = 60 * 60 * 1000L

        /** How often a window a kept answer is repeated to its sender. */
        const val MAX_REPEATED_ANSWERS_PER_WINDOW = 3

        /** "Too many requests" and repeated answers together, for all senders, per window. */
        const val MAX_EXTRA_ANSWERS_PER_WINDOW = 10

        private val PSBT_MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xFF.toByte())
    }
}
