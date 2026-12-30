package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.UnsignedTransactionException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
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
 * A radio id costs nothing to make up, so with [stamps] set the exit does nothing for a
 * message on its own port from a radio that did no work for it: an ask counts only with a
 * stamp [StampGate] takes, and a transaction part only for a send such an ask opened.
 * Anything else there keeps no state and gets no answer, but for the last part of a send
 * nobody opened, which hears a few times a window that it was not sent. A text message
 * can carry no stamp, so texts still get an answer and a send, from small shares of their own.
 *
 * A stamp is little work for a computer, so one with a radio can still make many radio ids
 * and a stamp for each. What it cannot make for nothing is a new payment. So part of every
 * limit is kept for [payers]: radios whose last send here was a payment the bitcoin server
 * had not seen before and would take. Such a radio keeps its place only by another one, of
 * coins that earned no place here yet.
 *
 * Not thread safe: feed it from one coroutine, one message at a time.
 */
class ExitRelay(
    private val decoder: TransactionDecoder,
    private val rpc: FlorestaRpc,
    /** The exit's running node, or null while none runs. */
    private val runningNode: () -> RunningNode?,
    /** The bitcoin server that tests a transaction first, or null for none. */
    private val web: ExitWeb? = null,
    /** The last fee rates the exit fetched, or null for none. */
    private val feeRates: () -> FetchedFeeRates? = { null },
    /**
     * Checks the stamp on every ask. With null no stamp is asked for and plain asks are
     * answered, as an exit from before stamps did: the app always sets one.
     */
    private val stamps: StampGate? = null,
    /** The addresses this exit watches for receivers, or null to watch none. */
    private val watches: PaymentWatches? = null,
    private val nowMs: () -> Long,
) {
    /** Whether this exit ignores an ask with no stamp. */
    val asksForStamps: Boolean get() = stamps != null

    /**
     * How often a sender was answered without anything going to the node. Never what limits
     * it, so losing this record frees nobody.
     */
    private class SenderState(val sender: RadioId) {
        var toldBusy = false
        val repeatsMs = ArrayDeque<Long>()
    }

    private class Attempt(val atMs: Long, val sender: RadioId, val isText: Boolean, val isPayer: Boolean)

    /** The radios whose last send here was a new payment, noted only while stamps are asked for. */
    private val payers = Payers(if (stamps == null) 0 else MAX_PAYERS) { web?.isSwitchedOn == true }

    /** Whether the last send of [sender] here was a new payment, so that places are kept for it. */
    fun isPayer(sender: RadioId): Boolean = sender in payers

    /**
     * The answer to one press the exit took, kept apart from [senders] so no crowd pushes it
     * out. [attempt] names the press and [network] the network it was meant for.
     */
    private class Kept(
        val sender: RadioId,
        val sessionId: Int,
        val attempt: Int,
        val network: Int,
        var answer: OffgridMessage,
        val takenMs: Long,
    ) {
        /** What the server test said about a send, sent again beside a repeated "sent". */
        var note: CheckNote? = null
    }

    /** How long one server test took, so all tests together stay inside [MAX_TEST_MS_PER_WINDOW]. */
    private class TestTime(val atMs: Long, val tookMs: Long)

    private val testTimes = ArrayDeque<TestTime>()

    private val reassembler = TxReassembler(isKept = ::isPayer, nowMs = nowMs)

    private val textJoiner = TextJoiner(nowMs) { bytes ->
        isPsbt(bytes) || decoder.decode(bytes, ScanTransport.SINGLE).fold({ true }, { it is UnsignedTransactionException })
    }

    /** What to send back to a text message: [texts] in order, and what goes in the sent list. */
    class TextAnswer(val texts: List<String>, val isFirst: Boolean, val record: Record? = null) {
        constructor(text: String, isFirst: Boolean, record: Record? = null) : this(listOf(text), isFirst, record)

        val text: String get() = texts.joinToString(" / ")
    }

    /**
     * The answer to a direct text message from [sender]: a transaction typed or pasted in any
     * Meshtastic app. It goes through the same limits, checks and node as a radio send; only
     * the joining and the words differ. Null when there is nothing to say.
     */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun answerText(sender: RadioId, text: String): TextAnswer? {
        // Another exit's words: answering them would have two exits answer each other without end.
        if (EXIT_WORDS.any { text.startsWith(it) }) return null
        val joined = textJoiner.accept(sender, text)
        if (joined !is TextJoiner.Outcome.Complete) {
            val reply = when (joined) {
                is TextJoiner.Outcome.Started -> "$GOT_START ${joined.network.name.lowercase()} transaction. Send the rest of its hex."
                is TextJoiner.Outcome.Refused -> joined.why
                else -> return null
            }
            return if (withinRepeats(stateFor(sender), isText = true)) TextAnswer(reply, false) else null
        }
        val state = stateFor(sender)
        if (!withinLimits(sender, isText = true)) {
            return busyAnswer(state, 0, 0, isText = true)?.let { TextAnswer("$TOO_MANY Try again in a minute.", false) }
        }
        noteAttempt(sender, state, nowMs(), isText = true)
        val complete = TxReassembler.Outcome.Complete(TxChunker.sessionIdOf(joined.rawTx), joined.rawTx, 0, joined.network.code)
        // A text carries no stamp: while stamps are asked for, the server tests of texts get one
        // test's time of the window, and the rest of it stays for stamped senders.
        val outcome = broadcast(complete, keepTestMs = if (stamps != null) MAX_TEST_MS_PER_WINDOW - TEST_TIMEOUT_MS else 0)
        payers.note(sender, outcome.newlyPaid)
        return TextAnswer(textOf(outcome), true, outcome.record)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun textOf(outcome: Outcome): String = when (val message = outcome.message) {
        is OffgridMessage.Sent -> {
            val note = outcome.record?.note.orEmpty()
            val unsure = if (CheckNote.fromPhrase(note).isBeforeSignatures) ", and may not have checked the signatures" else ""
            val warned = if (note.isEmpty()) "" else " Its server warned: $note$unsure."
            "$SENT txid ${message.txid.toHexString()}.$warned"
        }
        is OffgridMessage.Failed -> if (message.error == RelayError.OUTCOME_UNKNOWN) {
            "$MAYBE_SENT the exit couldn't tell whether its node took it. Check the txid later."
        } else {
            "$NOT_SENT " + when (message.error) {
            RelayError.WRONG_NETWORK -> "this exit's node runs ${message.detail}."
            RelayError.NODE_NOT_READY -> "this exit's node isn't ready yet."
            else -> message.detail.ifEmpty { "refused." }
            }
        }
        else -> "Not sent."
    }

    /** Keyed by the sender's radio id, oldest first. */
    private val senders = LinkedHashMap<RadioId, SenderState>()

    /** Every transaction handed on inside the window, with who sent it: both limits count from here. */
    private val recentAttempts = ArrayDeque<Attempt>()

    /** The answers that handed nothing to the node, all senders together. */
    private val extraAnswers = SharedAnswers(payers, MAX_EXTRA_ANSWERS_PER_WINDOW, PAYER_PLACES_PER_WINDOW, WINDOW_MS)

    /** Those of [extraAnswers] that answered a text, counted only while stamps are asked for. */
    private val textAnswersMs = ArrayDeque<Long>()

    /**
     * The repeats of an answer for a transaction its node took or may have taken,
     * all senders together. Counted apart from [extraAnswers], so the status asks, texts and
     * refused sends of other radios cannot use up the repeats of a sender whose "sent" was lost.
     */
    private val nodeRepeats = SharedAnswers(payers, MAX_NODE_REPEATS_PER_WINDOW, PAYER_NODE_REPEATS_PER_WINDOW, WINDOW_MS)

    /**
     * At most one per transaction taken and one per "not sent" to a send nobody opened, so bounded
     * by [MAX_ATTEMPTS_PER_WINDOW], [MAX_TEXT_ANSWERS_PER_WINDOW] and [KEEP_ANSWER_MS].
     */
    private val kept = ArrayDeque<Kept>()

    /** Outlives [kept]: a last part that comes again hours later is not told its send failed. */
    private val maybeSent = MaybeSent()

    /** One press of a sender: its session id, attempt and network. */
    private data class Press(val sender: RadioId, val sessionId: Int, val attempt: Int, val network: Int)

    /**
     * The presses handed on, told "too many requests" or told that nobody opened them. None is
     * opened again, so what its sender heard about it stays true, long after the answer in
     * [kept] and the used stamp were let go.
     */
    private val ended = LastAdded<Press>(MAX_ENDED)

    /**
     * What to send back. [isFirst] marks the first answer to a transaction handed to the node;
     * every other answer ("too many requests", a repeat) only costs airtime. [extra] is sent
     * next to [bytes] in the same place: the fee rates after a status. [record] is what goes in
     * the exit's sent list, for a first answer that was sent or stopped.
     */
    class Answer(
        val bytes: ByteArray,
        val isFirst: Boolean,
        val extra: ByteArray? = null,
        val record: Record? = null,
        /** No stamp paid for it, so it waits where the answers to texts do. */
        val isUnpaid: Boolean = false,
    )

    /**
     * A transaction this exit sent or stopped. [txid] in the usual hex form, [note] a fixed
     * phrase from [ServerCheck], "" when the server allowed it.
     */
    class Record(val txid: String, val stopped: Boolean, val note: String)

    /**
     * @param sender the radio id the message came from.
     * @return the bytes to send back to [sender], or null when there is nothing to say.
     */
    suspend fun onMessage(sender: RadioId, bytes: ByteArray): ByteArray? = answer(sender, bytes)?.bytes

    /** As [onMessage], and says which kind of answer it is. */
    suspend fun answer(sender: RadioId, bytes: ByteArray): Answer? {
        val decoded = OffgridCodec.decode(bytes)
        val gate = stamps
        // With stamps asked for, two things get past here and nothing else: an ask whose stamp
        // counts, and a transaction part, which is then taken only into a send such an ask opened.
        val message = when {
            gate == null || decoded is OffgridMessage.TxPart -> decoded
            decoded is OffgridMessage.Stamped -> decoded.ask.takeIf { gate.admits(sender, decoded) }
            else -> null
        }
        return when (message) {
            is OffgridMessage.StatusAsk -> statusAnswer(sender, message.attempt)
            is OffgridMessage.ConfirmAsk -> confirmAnswer(sender, message)
            is OffgridMessage.WatchAsk -> watchAnswer(sender, message)
            is OffgridMessage.Ask, is OffgridMessage.TxPart, is OffgridMessage.Open -> txAnswer(sender, message)
            else -> null
        }
    }

    /** The answer to an ask for a transaction's answer, to the opening of a send, or to one of its parts. */
    private suspend fun txAnswer(sender: RadioId, message: OffgridMessage): Answer? {
        val network = networkOf(message)
        val press = Press(sender, message.sessionId, message.attempt, network)
        val answered = keptAnswer(sender, message.sessionId, message.attempt, network)
        if (message is OffgridMessage.Ask) return answered?.let { repeated(it, message.attempt) }
        if (message is OffgridMessage.Open) {
            // A press already answered, or a transaction already sent, hears that answer while
            // repeats are left, and opens nothing: its parts are then dropped, so it is not
            // joined again while the answer is kept.
            if (answered != null) return repeated(answered, message.attempt)
            if (press !in ended) reassembler.open(sender, message)
            return null
        }
        val part = message as OffgridMessage.TxPart
        // A part of a press already answered, or of a transaction already sent, never goes near
        // the joining: a retry or late copy must not start it again or end another one. With
        // stamps asked for it hears nothing either: a part carries no stamp, and the sender asks.
        if (answered != null) return if (stamps == null && part.index == part.count - 1) repeated(answered, part.attempt) else null
        val joined = reassembler.accept(sender, part, onlyOpened = stamps != null)
        val complete = joined as? TxReassembler.Outcome.Complete ?: return notOpenedAnswer(sender, part, joined)
        val state = stateFor(sender)
        if (!withinLimits(sender)) {
            return busyAnswer(state, complete.sessionId, complete.attempt)?.let { Answer(it, false) }?.also { ended.add(press) }
        }
        ended.add(press)
        val takenMs = nowMs()
        noteAttempt(sender, state, takenMs)
        // "Not known" until the node answers, so a call cut short never leaves an older answer
        // standing for this press.
        val entry = Kept(sender, complete.sessionId, complete.attempt, complete.network, outcomeUnknown(complete.sessionId), takenMs)
        kept.addLast(entry)
        // While places are kept for others, one whole server test of the window is kept too.
        val outcome = broadcast(complete, keepTestMs = if (payers.holdBack(sender)) TEST_TIMEOUT_MS else 0)
        payers.note(sender, outcome.newlyPaid)
        entry.answer = outcome.message
        // A send tells its sender what the server test said, beside the answer.
        entry.note = outcome.record?.takeIf { !it.stopped && outcome.message is OffgridMessage.Sent }?.let { CheckNote.fromPhrase(it.note) }
        val checked = entry.note?.let { OffgridCodec.encode(OffgridMessage.Checked(complete.sessionId, it, complete.attempt)) }
        return Answer(OffgridCodec.encode(entry.answer.forAttempt(complete.attempt)), true, extra = checked, record = outcome.record)
    }

    /**
     * The answer when [joined] is not whole: only the last part of a send no stamp opened gets
     * one. An app from before stamps sends that way, has every part confirmed by the radio, and
     * would otherwise be left to think it may have been sent. So would one whose stamp did not
     * count. Nothing paid for it, so it takes one of the few answers kept for texts, and is left
     * out when those are gone. A press that was told so stays not sent: the answer is kept, and
     * an opening that comes after it opens nothing, however late it comes. A press that [ended]
     * had its answer and hears nothing more. A transaction the node may have taken, from
     * whichever press or radio, gets no such answer.
     */
    private fun notOpenedAnswer(sender: RadioId, part: OffgridMessage.TxPart, joined: TxReassembler.Outcome): Answer? {
        if (joined != TxReassembler.Outcome.Dropped(TxReassembler.DropReason.NOT_OPENED)) return null
        val press = Press(sender, part.sessionId, part.attempt, part.network)
        if (part.index != part.count - 1 || press in ended || maybeSent.has(part.sessionId, part.network)) return null
        if (!withinExtraAnswers(sender, isText = true)) return null
        val answer = OffgridMessage.Failed(part.sessionId, RelayError.NOT_A_TRANSACTION, NOT_OPENED, part.attempt)
        kept.addLast(Kept(sender, part.sessionId, part.attempt, part.network, answer, nowMs()))
        ended.add(press)
        return Answer(OffgridCodec.encode(answer), false, isUnpaid = true)
    }

    /**
     * The newest answer kept for [sender]'s press [attempt] of transaction [sessionId], or else
     * "sent" from any of its presses: that one is true for every press meant for the same
     * [network], and for no other.
     */
    private fun keptAnswer(sender: RadioId, sessionId: Int, attempt: Int, network: Int): Kept? {
        val now = nowMs()
        kept.removeAll { now - it.takenMs >= KEEP_ANSWER_MS }
        val ofTransaction = kept.filter { it.sender == sender && it.sessionId == sessionId && it.network == network }
        return ofTransaction.lastOrNull { it.attempt == attempt }
            ?: ofTransaction.lastOrNull { it.answer is OffgridMessage.Sent }
    }

    /**
     * Which network the node on this phone runs, or that none runs: what a transaction sent
     * now would meet. It hands nothing to the node, so it is paid from [extraAnswers].
     */
    private fun statusAnswer(sender: RadioId, attempt: Int): Answer? {
        val nodeNetwork = runningNode()?.let { OffgridNetwork.fromName(it.network) }
        val status = OffgridMessage.Status(attempt, nodeNetwork?.code ?: OffgridMessage.Status.NO_NODE)
        val state = stateFor(sender)
        val now = nowMs()
        pruneRepeats(state, now)
        val sharedRoom = extraAnswers.room(sender, now)
        if (state.repeatsMs.size >= MAX_REPEATED_ANSWERS_PER_WINDOW || sharedRoom < 1) return null
        // The rates ride with the status: one of the sender's repeats, two of the shared ones,
        // so what a stranger can make the exit send stays as it was. With one shared left, the
        // status goes alone.
        val rates = nodeNetwork?.let { freshRates(it, attempt, now) }?.takeIf { sharedRoom >= 2 }
        state.repeatsMs.addLast(now)
        extraAnswers.note(sender, now)
        if (rates != null) extraAnswers.note(sender, now)
        return Answer(OffgridCodec.encode(status), false, extra = rates?.let { OffgridCodec.encode(it) })
    }

    /**
     * What this exit's server says about the asked transaction. Costs what a status does: one
     * of the sender's repeats and one shared answer, both checked before the server is asked,
     * and the lookup shares the server tests' time budget, so asks can't hold up sends.
     */
    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun confirmAnswer(sender: RadioId, ask: OffgridMessage.ConfirmAsk): Answer? {
        val state = stateFor(sender)
        val now = nowMs()
        pruneRepeats(state, now)
        if (state.repeatsMs.size >= MAX_REPEATED_ANSWERS_PER_WINDOW || extraAnswers.room(sender, now) < 1) return null
        state.repeatsMs.addLast(now)
        extraAnswers.note(sender, now)
        val network = OffgridNetwork.fromCode(ask.network)
        val server = web
        val (txState, height) = when {
            network == null || server == null -> TxState.NO_SERVER to 0
            // A lookup always leaves one whole test's time in the minute for a real send.
            else -> when (val found = timedWeb(keepMs = TEST_TIMEOUT_MS) { server.txState(network, ask.txid.toHexString()) }) {
                is TxLookup.Confirmed -> TxState.CONFIRMED to found.height
                TxLookup.Waiting -> TxState.WAITING to 0
                TxLookup.NoServer -> TxState.NO_SERVER to 0
                null -> TxState.UNKNOWN to 0
            }
        }
        val answer = OffgridMessage.Confirmation(ask.attempt, ask.txid, txState, height)
        return Answer(OffgridCodec.encode(answer), false)
    }

    /**
     * Watches the asked address from now on, or says that this exit can't. Costs what a status
     * does. What becomes of the address is told later, by [PaymentWatcher].
     */
    private fun watchAnswer(sender: RadioId, ask: OffgridMessage.WatchAsk): Answer? {
        val kept = watches ?: return null
        if (!withinRepeats(stateFor(sender))) return null
        val network = OffgridNetwork.fromCode(ask.network)?.takeIf { web?.isSwitchedOn == true }
        if (network != null) kept.add(sender, network, ask)
        val note = if (network == null) WatchNote.NO_SERVER else WatchNote.WATCHING
        val address = java.nio.ByteBuffer.wrap(ask.scriptHash).int
        return Answer(OffgridCodec.encode(OffgridMessage.WatchNews(address, note, attempt = ask.attempt)), false)
    }

    /** The rates fetched for [network] in the last [MAX_RATES_AGE_MS], as a message, or null. */
    private fun freshRates(network: OffgridNetwork, attempt: Int, now: Long): OffgridMessage.FeeRates? {
        val rates = feeRates()?.takeIf { it.network == network } ?: return null
        val ageMs = now - rates.fetchedAtMs
        if (ageMs !in 0 until MAX_RATES_AGE_MS) return null
        val all = listOf(rates.fastTenths, rates.halfHourTenths, rates.hourTenths, rates.minimumTenths)
        if (all.any { it !in 1..OffgridMessage.FeeRates.MAX_RATE_TENTHS }) return null
        return OffgridMessage.FeeRates(
            attempt = attempt,
            network = network.code,
            fastTenths = rates.fastTenths,
            halfHourTenths = rates.halfHourTenths,
            hourTenths = rates.hourTenths,
            minimumTenths = rates.minimumTenths,
            ageSeconds = (ageMs / MS_PER_SECOND).toInt(),
        )
    }

    /**
     * An answer lost on the way back is asked for, or an already sent transaction arrives
     * again: the kept answer is repeated and nothing is broadcast twice. Beside a "sent" the
     * server test's note goes again, since the first one may have been lost with it. "Sent",
     * "could not tell" and the note, which costs one more, are paid from [nodeRepeats], and
     * the note is left out when none is left there. A repeated refusal is paid from
     * [extraAnswers].
     */
    private fun repeated(kept: Kept, attempt: Int): Answer? {
        val answer = kept.answer
        // The node took the transaction, or the exit cannot tell whether it did.
        val ofNode = answer is OffgridMessage.Sent || (answer is OffgridMessage.Failed && answer.error == RelayError.OUTCOME_UNKNOWN)
        // Only a few times a window, so the exit cannot be made to transmit without end.
        if (!withinRepeats(stateFor(kept.sender), ofNode)) return null
        val bytes = OffgridCodec.encode(answer.forAttempt(attempt))
        val note = kept.note?.takeIf { answer is OffgridMessage.Sent && withinNodeRepeats(kept.sender) }
        return Answer(bytes, false, extra = note?.let { OffgridCodec.encode(OffgridMessage.Checked(kept.sessionId, it, attempt)) })
    }

    private fun OffgridMessage.forAttempt(attempt: Int): OffgridMessage = when (this) {
        is OffgridMessage.Sent -> OffgridMessage.Sent(sessionId, txid, attempt)
        is OffgridMessage.Failed -> OffgridMessage.Failed(sessionId, error, detail, attempt)
        else -> this
    }

    /**
     * Takes one of the sender's own few answers and one shared one, or neither when either is
     * spent. The shared one comes from [nodeRepeats] when [ofNode], else from [extraAnswers].
     */
    private fun withinRepeats(state: SenderState, ofNode: Boolean = false, isText: Boolean = false): Boolean {
        val now = nowMs()
        pruneRepeats(state, now)
        if (state.repeatsMs.size >= MAX_REPEATED_ANSWERS_PER_WINDOW) return false
        if (!(if (ofNode) withinNodeRepeats(state.sender) else withinExtraAnswers(state.sender, isText))) return false
        state.repeatsMs.addLast(now)
        return true
    }

    private fun pruneRepeats(state: SenderState, now: Long) {
        while (state.repeatsMs.isNotEmpty() && now - state.repeatsMs.first() >= WINDOW_MS) state.repeatsMs.removeFirst()
    }

    private fun stateFor(sender: RadioId): SenderState =
        senders[sender] ?: SenderState(sender).also {
            if (senders.size >= MAX_TRACKED_SENDERS) senders.remove(senders.keys.first())
            senders[sender] = it
        }

    /**
     * A send typed as text carries no stamp. So while stamps are asked for, texts get only
     * [MAX_TEXT_ATTEMPTS_PER_WINDOW] of the window's places, and the rest stay for stamped senders.
     * Of all places [PAYER_PLACES_PER_WINDOW] are kept for [payers] while there are any.
     */
    private fun withinLimits(sender: RadioId, isText: Boolean = false): Boolean {
        val now = nowMs()
        while (recentAttempts.isNotEmpty() && now - recentAttempts.first().atMs >= WINDOW_MS) {
            recentAttempts.removeFirst()
        }
        val senderIsFree = recentAttempts.none { it.sender == sender }
        val textsAreFull = isText && stamps != null && recentAttempts.count { it.isText } >= MAX_TEXT_ATTEMPTS_PER_WINDOW
        val othersAreFull = payers.holdBack(sender) &&
            recentAttempts.count { !it.isPayer } >= MAX_ATTEMPTS_PER_WINDOW - PAYER_PLACES_PER_WINDOW
        return senderIsFree && !textsAreFull && !othersAreFull && recentAttempts.size < MAX_ATTEMPTS_PER_WINDOW
    }

    private fun noteAttempt(sender: RadioId, state: SenderState, takenMs: Long, isText: Boolean = false) {
        state.toldBusy = false
        recentAttempts.addLast(Attempt(takenMs, sender, isText, sender in payers))
    }

    /**
     * "Too many requests" and repeated answers cost airtime and hand nothing to the node. A new
     * radio id gets a fresh sender record, so they are also limited for all senders together.
     */
    private fun withinExtraAnswers(sender: RadioId, isText: Boolean = false): Boolean {
        val now = nowMs()
        if (extraAnswers.room(sender, now) < 1) return false
        // An answer to a text was paid for by no stamp: while stamps are asked for, texts get
        // only a few of these, and the rest stay for stamped senders.
        if (isText && stamps != null) {
            while (textAnswersMs.isNotEmpty() && now - textAnswersMs.first() >= WINDOW_MS) textAnswersMs.removeFirst()
            if (textAnswersMs.size >= MAX_TEXT_ANSWERS_PER_WINDOW) return false
            textAnswersMs.addLast(now)
        }
        extraAnswers.note(sender, now)
        return true
    }

    /** Takes one of the repeats kept for transactions the node took or may have taken, when one is left. */
    private fun withinNodeRepeats(sender: RadioId): Boolean {
        val now = nowMs()
        if (nodeRepeats.room(sender, now) < 1) return false
        nodeRepeats.note(sender, now)
        return true
    }

    /** One "too many requests" per sender and window, so the exit cannot be made to chatter. */
    private fun busyAnswer(state: SenderState, sessionId: Int, attempt: Int, isText: Boolean = false): ByteArray? {
        if (state.toldBusy || !withinExtraAnswers(state.sender, isText)) return null
        state.toldBusy = true
        return OffgridCodec.encode(
            OffgridMessage.Failed(sessionId, RelayError.TOO_MANY_REQUESTS, "Try again in a minute.", attempt),
        )
    }

    /**
     * Refused when no node runs or it runs another network than the sender meant: a node with
     * no UTXO set would return a txid for it all the same. Otherwise handed to that same node.
     */
    private class Outcome(val message: OffgridMessage, val record: Record? = null, private val coins: List<String> = emptyList()) {
        /** The coins it spends when the server tested it, did not know it yet and would take it, and the node took it. */
        val newlyPaid: List<String>? get() = coins.takeIf { message is OffgridMessage.Sent && record?.note?.isEmpty() == true }
    }

    private suspend fun broadcast(complete: TxReassembler.Outcome.Complete, keepTestMs: Long = 0): Outcome {
        val node = runningNode() ?: return Outcome(OffgridMessage.Failed(complete.sessionId, RelayError.NODE_NOT_READY, ""))
        val network = OffgridNetwork.fromName(node.network)
        if (network == null || complete.network != network.code) {
            return Outcome(OffgridMessage.Failed(complete.sessionId, RelayError.WRONG_NETWORK, node.network.lowercase()))
        }
        return handOn(complete, node, network, keepTestMs)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun handOn(complete: TxReassembler.Outcome.Complete, node: RunningNode, network: OffgridNetwork, keepTestMs: Long): Outcome {
        val sessionId = complete.sessionId
        val rawHex = complete.rawTx.toHexString()
        if (isPsbt(complete.rawTx)) {
            return Outcome(OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, "Send the final transaction."))
        }
        val decoded = decoder.decode(complete.rawTx, ScanTransport.SINGLE).getOrElse {
            if (it is UnsignedTransactionException) {
                return Outcome(OffgridMessage.Failed(sessionId, RelayError.NOT_FULLY_SIGNED, "Sign it on your signing device first."))
            }
            return Outcome(OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, it.message.orEmpty()))
        }
        if (!decoded.rawHex.equals(rawHex, ignoreCase = true)) {
            return Outcome(OffgridMessage.Failed(sessionId, RelayError.NOT_A_TRANSACTION, "Not in standard form."))
        }
        val txid = txidBytes(decoded.txid)
            ?: return Outcome(OffgridMessage.Failed(sessionId, RelayError.UNKNOWN, "No txid."))
        val verdict = ServerCheck.verdict(serverTest(network, rawHex, keepTestMs))
        if (verdict is CheckVerdict.Stop) {
            return Outcome(
                OffgridMessage.Failed(sessionId, RelayError.REJECTED_BY_NODE, verdict.phrase),
                Record(decoded.txid.lowercase(), stopped = true, note = verdict.phrase),
            )
        }
        val note = (verdict as CheckVerdict.GoOn).note
        val message = maybeSent.during(sessionId, complete.network) { nodeAnswer(node, rawHex, sessionId, decoded.txid, txid) }
        val record = if (message is OffgridMessage.Sent) Record(decoded.txid.lowercase(), false, note) else null
        return Outcome(message, record, decoded.coins)
    }

    /**
     * The server's test, or null: none set, no answer within [TEST_TIMEOUT_MS], or the tests of
     * the last window already took [MAX_TEST_MS_PER_WINDOW], so a slow server cannot hold up the
     * exit's one message at a time.
     */
    private suspend fun serverTest(network: OffgridNetwork, rawHex: String, keepMs: Long): TestAnswer? {
        val server = web ?: return null
        return timedWeb(keepMs) { server.test(network, rawHex) }
    }

    /**
     * Runs one server call within what is left of the minute's budget, less [keepMs] held back,
     * and charges its time.
     */
    private suspend fun <T> timedWeb(keepMs: Long = 0, call: suspend () -> T?): T? {
        val start = nowMs()
        val windowStart = start - WINDOW_MS
        // A test counts for the part of it inside the last minute, and is dropped once it ended before.
        while (testTimes.isNotEmpty() && testTimes.first().let { it.atMs + it.tookMs } <= windowStart) testTimes.removeFirst()
        val used = testTimes.sumOf { (it.atMs + it.tookMs - maxOf(it.atMs, windowStart)).coerceAtLeast(0) }
        // Never more than what is left of the minute's budget, so the total stays within it.
        val limit = minOf(TEST_TIMEOUT_MS, MAX_TEST_MS_PER_WINDOW - used - keepMs)
        if (limit <= 0) return null
        // Charged in finally, so a test cut short by exit mode going off still counts its time.
        try {
            return runSuspendCatching { withTimeoutOrNull(limit) { call() } }.getOrNull()
        } finally {
            // The real time taken, even past the limit (the phone may have slept meanwhile).
            testTimes.addLast(TestTime(start, (nowMs() - start).coerceAtLeast(0)))
        }
    }

    private suspend fun nodeAnswer(node: RunningNode, rawHex: String, sessionId: Int, txidHex: String, txid: ByteArray): OffgridMessage {
        val response = runSuspendCatching { rpc.sendRawTransactionTo(node, rawHex).firstOrNull() }.getOrElse { Result.failure(it) }
            ?: return outcomeUnknown(sessionId)
        return response.fold(
            onSuccess = {
                if (it.result.equals(txidHex, ignoreCase = true)) OffgridMessage.Sent(sessionId, txid) else outcomeUnknown(sessionId)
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

        // How each text answer starts, so an exit knows another exit's answer when it gets one.
        private const val GOT_START = "Got the start of a"
        private const val TOO_MANY = "Too many sends right now."
        private const val SENT = "Sent to the network."
        private const val MAYBE_SENT = "Maybe sent:"
        private const val NOT_SENT = "Not sent:"
        private val EXIT_WORDS =
            listOf(GOT_START, TOO_MANY, SENT, MAYBE_SENT, NOT_SENT, TextJoiner.START_WITH_NETWORK, TextJoiner.ONLY_HEX, TextJoiner.TOO_LONG)

        /** All senders together get this many per window. */
        const val MAX_ATTEMPTS_PER_WINDOW = 10

        /** Of those, how many may be sends typed as text, while stamps are asked for. */
        const val MAX_TEXT_ATTEMPTS_PER_WINDOW = 3

        /** Of the sends, and of the shared answers, how many are kept for [payers] while there are any. */
        const val PAYER_PLACES_PER_WINDOW = 5

        /** Of the repeats of [MAX_NODE_REPEATS_PER_WINDOW], how many are kept for [payers] while there are any. */
        const val PAYER_NODE_REPEATS_PER_WINDOW = 3

        /** How many radios places are kept for. One more takes the place of the one that paid longest ago. */
        const val MAX_PAYERS = 64

        /** An older app shows this after "it could not read the transaction". */
        const val NOT_OPENED = "Send it again. If that fails, update the app and check the date on the sending phone."
        const val MAX_TRACKED_SENDERS = 64

        /**
         * How long an answer is kept for an ask, and "sent" against a second broadcast. Far past
         * the sender's ask; an ask that comes later still never reaches the node.
         */
        const val KEEP_ANSWER_MS = 60 * 60 * 1000L

        /** How often a window a kept answer is repeated to its sender. */
        const val MAX_REPEATED_ANSWERS_PER_WINDOW = 3

        /**
         * For all senders together, per window: status, fee rates, block answers, text hints,
         * "too many requests" and a refusal repeated. With [MAX_NODE_REPEATS_PER_WINDOW] beside
         * it, the exit sends at most sixteen answers a window beyond the first answer to each
         * send and the note beside it, which have a count of their own.
         */
        const val MAX_EXTRA_ANSWERS_PER_WINDOW = 10

        /** Of those, how many may answer a text, while stamps are asked for. */
        const val MAX_TEXT_ANSWERS_PER_WINDOW = 3

        /**
         * How many ended presses are remembered. A stamp counts from a day before its time to a
         * day after it, so one that counts now stops within two days, and a press can end only
         * by one of the sends or of the shared answers of a window: this many take over two days.
         */
        const val MAX_ENDED =
            (MAX_ATTEMPTS_PER_WINDOW + MAX_EXTRA_ANSWERS_PER_WINDOW) * (2 * Stamps.MAX_CLOCK_GAP_S * 1000 / WINDOW_MS + 1).toInt()

        /**
         * Repeats of "sent" and "could not tell", and the server note beside a repeated "sent",
         * for all senders together, per window. Six is one sender's three asks, each with its note.
         */
        const val MAX_NODE_REPEATS_PER_WINDOW = 6

        /** Fee rates older than this are never sent: an exit that lost its internet hands out none. */
        const val MAX_RATES_AGE_MS = 30 * 60 * 1000L

        /** One server test waits at most this long. */
        const val TEST_TIMEOUT_MS = 15 * 1000L

        /** All server tests of a window together; past it, transactions go on unchecked at once. */
        const val MAX_TEST_MS_PER_WINDOW = 45 * 1000L

        private const val MS_PER_SECOND = 1000L

        private val PSBT_MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xFF.toByte())
    }
}

/** The network an ask for an answer, an opening or a part names. */
private fun networkOf(message: OffgridMessage): Int = when (message) {
    is OffgridMessage.Ask -> message.network
    is OffgridMessage.Open -> message.network
    else -> (message as OffgridMessage.TxPart).network
}
