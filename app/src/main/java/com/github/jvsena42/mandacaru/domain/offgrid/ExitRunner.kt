package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * Runs an exit: feeds every message the radio receives to [ExitRelay], one at a time, and
 * sends each answer back to the radio it came from. A message that was not encrypted to this
 * radio's own key is dropped: without that, the radio id it claims to come from proves nothing.
 *
 * Answers are sent on the side so a sender that never acknowledges cannot hold up the next
 * transaction, and only [MAX_ANSWERS_IN_FLIGHT] at once so strangers cannot queue up work.
 */
class ExitRunner(
    private val link: RadioLink,
    private val relay: ExitRelay,
    private val log: RadioLog,
) {
    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        val answers = Semaphore(MAX_ANSWERS_IN_FLIGHT)
        link.incoming.collect { message ->
            val from = radioIdText(message.from)
            if (!message.encrypted) {
                log.add("Exit: ignored a message under $from, it was not encrypted to this radio")
                return@collect
            }
            log.add(describe(message, from))
            val reply = relay.onMessage(message.from, message.bytes) ?: return@collect
            log.add("Exit: answer for $from: ${describe(reply)}")
            if (!answers.tryAcquire()) {
                log.add("Exit: too many answers waiting, this one was dropped")
                return@collect
            }
            launch {
                try {
                    when (val result = link.send(message.from, reply)) {
                        SendResult.Delivered -> log.add("Exit: answer reached $from")
                        is SendResult.Failed -> log.add("Exit: answer did not reach $from (${result.reason})")
                    }
                } finally {
                    answers.release()
                }
            }
        }
    }

    private fun describe(message: RadioMessage, from: String): String =
        when (val decoded = OffgridCodec.decode(message.bytes)) {
            is OffgridMessage.TxPart -> "Exit: part ${decoded.index + 1} of ${decoded.count} from $from"
            else -> "Exit: ignored ${message.bytes.size} bytes from $from"
        }

    @OptIn(ExperimentalStdlibApi::class)
    private fun describe(reply: ByteArray): String = when (val decoded = OffgridCodec.decode(reply)) {
        is OffgridMessage.Sent -> "sent, txid ${decoded.txid.toHexString()}"
        is OffgridMessage.Failed ->
            if (decoded.error == RelayError.OUTCOME_UNKNOWN) {
                "the node's answer was lost or unreadable, sent or not is not known"
            } else {
                "not sent, ${decoded.error} ${decoded.detail}"
            }
        else -> "unreadable"
    }

    companion object {
        const val MAX_ANSWERS_IN_FLIGHT = 4
    }
}
