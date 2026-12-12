package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * Runs an exit: feeds every message the radio receives to [ExitRelay], one at a time, and
 * sends each answer back to the radio it came from. A message that was not encrypted to this
 * radio's own key is dropped: without that, the radio id it claims to come from proves nothing.
 *
 * Answers are sent on the side so a sender that never acknowledges cannot hold up the next
 * transaction. Answers that only cost airtime ("too many requests", repeats) get at most
 * [MAX_ANSWERS_IN_FLIGHT] places, so strangers cannot queue up work; the first answer to a
 * transaction handed to the node always goes out.
 */
class ExitRunner(
    private val link: RadioLink,
    private val relay: ExitRelay,
    private val log: RadioLog,
    private val sends: ExitSends = ExitSends(),
) {
    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        val extraAnswers = Semaphore(MAX_ANSWERS_IN_FLIGHT)
        // Text from any Meshtastic app goes through the same loop, so the relay sees one message at a time.
        merge(link.incoming.map { it to false }, link.incomingText.map { it to true }).collect { (message, isText) ->
            val from = radioIdText(message.from)
            if (!message.encrypted) {
                log.add("Exit: ignored a message under $from, it was not encrypted to this radio")
                return@collect
            }
            if (isText) {
                log.add("Exit: a text message from $from")
                val answer = relay.answerText(message.from, String(message.bytes, Charsets.UTF_8)) ?: return@collect
                log.add("Exit: text answer for $from: ${answer.text}")
                if (answer.isFirst) answer.record?.let { sends.add(it.txid, message.from, it.stopped, it.note) }
                if (!answer.isFirst && !extraAnswers.tryAcquire()) {
                    log.add("Exit: too many answers waiting, this one was dropped")
                    return@collect
                }
                launch {
                    try {
                        for (text in answer.texts) logResult(link.sendText(message.from, text.take(MAX_TEXT_CHARS)), from)
                    } finally {
                        if (!answer.isFirst) extraAnswers.release()
                    }
                }
                return@collect
            }
            log.add(describe(message, from))
            val answer = relay.answer(message.from, message.bytes) ?: return@collect
            val reply = answer.bytes
            log.add("Exit: answer for $from: ${describe(reply)}")
            answer.extra?.let { log.add("Exit: answer for $from: ${describe(it)}") }
            // Only the first answer: a sender asking again gets the same answer, not a new send.
            if (answer.isFirst) answer.record?.let { sends.add(it.txid, message.from, it.stopped, it.note) }
            // A first answer is never dropped: the relay already limits how many transactions
            // reach the node. Only the other answers share the few places.
            val hasPlace = answer.isFirst || extraAnswers.tryAcquire()
            if (!hasPlace) {
                log.add("Exit: too many answers waiting, this one was dropped")
                return@collect
            }
            launch {
                try {
                    // The fee rates go side by side with their status, and the server test with
                    // a first sent answer, in the same place.
                    val extra = answer.extra?.let { launch { sendAndLog(message.from, it, from) } }
                    sendAndLog(message.from, reply, from)
                    extra?.join()
                } finally {
                    if (!answer.isFirst) extraAnswers.release()
                }
            }
        }
    }

    private suspend fun sendAndLog(to: Long, bytes: ByteArray, from: String) = logResult(link.answer(to, bytes), from)

    private fun logResult(result: SendResult, from: String) {
        when (result) {
            SendResult.Delivered -> log.add("Exit: answer reached $from")
            is SendResult.Failed ->
                if (result.mayHaveLeft) {
                    log.add("Exit: answer to $from was not confirmed (${result.reason})")
                } else {
                    log.add("Exit: answer did not reach $from (${result.reason})")
                }
        }
    }

    private fun describe(message: RadioMessage, from: String): String =
        when (val decoded = OffgridCodec.decode(message.bytes)) {
            is OffgridMessage.TxPart -> "Exit: part ${decoded.index + 1} of ${decoded.count} from $from"
            is OffgridMessage.Ask -> "Exit: $from asks for its answer"
            is OffgridMessage.StatusAsk -> "Exit: $from asks which network this node runs"
            is OffgridMessage.ConfirmAsk -> "Exit: $from asks whether a transaction is in a block"
            else -> "Exit: ignored ${message.bytes.size} bytes from $from"
        }

    @OptIn(ExperimentalStdlibApi::class)
    private fun describe(reply: ByteArray): String = when (val decoded = OffgridCodec.decode(reply)) {
        is OffgridMessage.Sent -> "sent, txid ${decoded.txid.toHexString()}"
        is OffgridMessage.Status -> "node network ${OffgridNetwork.fromCode(decoded.network) ?: "none"}"
        is OffgridMessage.Confirmation -> when (decoded.state) {
            TxState.CONFIRMED -> "in block ${decoded.height}"
            TxState.WAITING -> "waiting for a block"
            TxState.UNKNOWN -> "its server doesn't know it"
            TxState.NO_SERVER -> "no server to ask"
        }
        is OffgridMessage.Checked -> "server test: ${decoded.note.phrase.ifEmpty { "checked" }}"
        is OffgridMessage.FeeRates -> "fee rates, half hour ${decoded.halfHourTenths / TENTHS}.${decoded.halfHourTenths % TENTHS} sat/vB"
        is OffgridMessage.Failed ->
            when (decoded.error) {
                RelayError.OUTCOME_UNKNOWN -> "could not confirm whether the node took the transaction"
                RelayError.TOO_MANY_REQUESTS -> "request turned down, too many requests"
                else -> "not sent, ${decoded.error} ${decoded.detail}"
            }
        else -> "unreadable"
    }

    companion object {
        const val MAX_ANSWERS_IN_FLIGHT = 4

        /** Meshtastic apps show text up to about 200 characters in one message. */
        const val MAX_TEXT_CHARS = 200
        private const val TENTHS = 10
    }
}
