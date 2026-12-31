package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs an exit: feeds every message the radio receives to [ExitRelay], one at a time, and
 * sends each answer back to the radio it came from. A message that was not encrypted to this
 * radio's own key is dropped: without that, the radio id it claims to come from proves nothing.
 *
 * Answers are sent on the side so a sender that never acknowledges cannot hold up the next
 * transaction. Answers that only cost airtime ("too many requests", repeats) get at most
 * [MAX_ANSWERS_IN_FLIGHT] places, so strangers cannot queue up work; the first answer to a
 * transaction handed to the node needs none. On an exit that asks for stamps, an answer
 * to a text or to parts nobody opened was paid for by no stamp, so those wait in [MAX_TEXT_ANSWERS_IN_FLIGHT] place of
 * their own and leave the others to stamped asks. A radio the relay keeps places for has
 * [MAX_PAYER_ANSWERS_IN_FLIGHT] more to itself, so answers waiting on others don't cost it its own.
 *
 * On Reticulum the answers to one phone go out one after another, so they wait longer. There one
 * phone holds at most [MAX_SHARED_PLACES_EACH] of the shared places.
 */
class ExitRunner(
    private val link: RadioLink,
    private val relay: ExitRelay,
    private val log: RadioLog,
    private val sends: ExitSends = ExitSends(),
) {
    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        val extraAnswers = SharedPlaces()
        val payerAnswers = Semaphore(MAX_PAYER_ANSWERS_IN_FLIGHT)
        val textAnswers = if (relay.asksForStamps) Semaphore(MAX_TEXT_ANSWERS_IN_FLIGHT) else extraAnswers.places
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
                if (!answer.isFirst && !textAnswers.tryAcquire()) {
                    log.add("Exit: too many answers waiting, this one was dropped")
                    return@collect
                }
                launch {
                    try {
                        for (text in answer.texts) logResult(link.sendText(message.from, text.take(MAX_TEXT_CHARS)), from)
                    } finally {
                        if (!answer.isFirst) textAnswers.release()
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
            // A first answer is never dropped here: the relay already limits how many transactions
            // reach the node. Only the other answers share the few places.
            val place = placeFor(answer, message.from, textAnswers, payerAnswers, extraAnswers)
            if (!answer.isFirst && place == null) {
                answer.onEnd()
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
                    place?.invoke()
                    answer.onEnd()
                }
            }
        }
    }

    /**
     * Takes a place where [answer] to [sender] can wait, and returns what gives it back. Null for a
     * first answer, which needs none, and when all are taken.
     */
    private fun placeFor(answer: ExitRelay.Answer, sender: RadioId, texts: Semaphore, payers: Semaphore, shared: SharedPlaces): (() -> Unit)? =
        when {
            answer.isFirst -> null
            answer.isUnpaid -> take(texts)
            relay.isPayer(sender) -> take(payers) ?: shared.take(sender)
            else -> shared.take(sender)
        }

    private fun take(places: Semaphore): (() -> Unit)? = if (places.tryAcquire()) places::release else null

    /** The places all senders share. One phone on Reticulum holds at most [MAX_SHARED_PLACES_EACH] of them. */
    private class SharedPlaces {
        val places = Semaphore(MAX_ANSWERS_IN_FLIGHT)
        private val held = ConcurrentHashMap<RadioId, Int>()

        fun take(sender: RadioId): (() -> Unit)? {
            val isLimited = !sender.isMeshtastic
            if (isLimited && held.getOrDefault(sender, 0) >= MAX_SHARED_PLACES_EACH) return null
            if (!places.tryAcquire()) return null
            if (isLimited) held.merge(sender, 1, Int::plus)
            return {
                if (isLimited) held.computeIfPresent(sender) { _, count -> (count - 1).takeIf { it > 0 } }
                places.release()
            }
        }
    }

    private suspend fun sendAndLog(to: RadioId, bytes: ByteArray, from: String) = logResult(link.answer(to, bytes), from)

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

    private fun describe(message: RadioMessage, from: String): String {
        val decoded = OffgridCodec.decode(message.bytes)
        val isPlainAsk = decoded is OffgridMessage.Ask || decoded is OffgridMessage.StatusAsk || decoded is OffgridMessage.ConfirmAsk
        // The relay says nothing to it, and the exit's owner should be able to tell why. It is
        // an app from before stamps, or this app asking once more the way such an exit reads.
        if (isPlainAsk && relay.asksForStamps) return "Exit: ignored an ask from $from with no stamp"
        // What the relay reads: the ask inside a stamp, when it asks for stamps at all.
        val read = if (relay.asksForStamps) (decoded as? OffgridMessage.Stamped)?.ask ?: decoded else decoded
        return when (val ask = read) {
            is OffgridMessage.TxPart -> "Exit: part ${ask.index + 1} of ${ask.count} from $from"
            is OffgridMessage.Open -> "Exit: $from starts a send of ${ask.count} parts"
            is OffgridMessage.Ask -> "Exit: $from asks for its answer"
            is OffgridMessage.StatusAsk -> "Exit: $from asks which network this node runs"
            is OffgridMessage.ConfirmAsk -> "Exit: $from asks whether a transaction is in a block"
            is OffgridMessage.WatchAsk -> "Exit: $from asks to be told when an address is paid"
            else -> "Exit: ignored ${message.bytes.size} bytes from $from"
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun describe(reply: ByteArray): String = when (val decoded = OffgridCodec.decode(reply)) {
        is OffgridMessage.Sent -> "sent, txid ${decoded.txid.toHexString()}"
        is OffgridMessage.Status -> "node network ${OffgridNetwork.fromCode(decoded.network) ?: "none"}"
        is OffgridMessage.Confirmation -> when (decoded.state) {
            TxState.CONFIRMED -> "in a block"
            TxState.WAITING -> "waiting for a block"
            TxState.UNKNOWN -> "its server doesn't know it"
            TxState.NO_SERVER -> "no server to ask"
        }
        is OffgridMessage.WatchNews ->
            if (decoded.note == WatchNote.WATCHING) "watching the address" else "asked to watch, ${decoded.note.name.lowercase()}"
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

        /** Of those, how many one phone on Reticulum holds at once. */
        const val MAX_SHARED_PLACES_EACH = 2

        /** Beside those, how many wait at once for radios the relay keeps places for. */
        const val MAX_PAYER_ANSWERS_IN_FLIGHT = 2

        /** On an exit that asks for stamps: how many answers to texts wait at once. */
        const val MAX_TEXT_ANSWERS_IN_FLIGHT = 1

        /** Meshtastic apps show text up to about 200 characters in one message. */
        const val MAX_TEXT_CHARS = 200
        private const val TENTHS = 10
    }
}
