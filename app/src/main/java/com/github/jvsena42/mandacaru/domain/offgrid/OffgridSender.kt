package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.selects.select
import kotlin.random.Random

/**
 * The sender side of the radio link: cuts a signed transaction into parts, sends them to one
 * exit one at a time, and waits for that exit's answer.
 *
 * The answer comes over the radio, so it is untrusted. "The exit says it sent it" is reported
 * only when the answer was encrypted to this radio's own key, comes from the exit the
 * transaction went to, names this transaction's session id, and carries the transaction id
 * this phone computed itself. A radio id alone proves nothing: anyone can write one.
 *
 * With a [stamper], an ask goes first with a stamp (see [Stamps]) and a send starts with a
 * stamped [OffgridMessage.Open], since an exit that asks for stamps ignores anything else. An
 * exit from before stamps drops both unread, takes the parts as it always did and answers
 * only a plain ask, so that one follows when a stamped ask stays unanswered. A stamp is made
 * for the connected radio's id: while that is not known nothing is sent, and the send or ask
 * ends as not connected.
 */
class OffgridSender(
    private val link: RadioLink,
    /** The network the transactions are meant for; the exit refuses them on another one. */
    private val network: OffgridNetwork,
    private val maxMessageBytes: Int = TxChunker.MESH_MESSAGE_BYTES,
    private val resultTimeoutMs: Long = RESULT_TIMEOUT_MS,
    private val newAttempt: () -> Int = { Random.nextInt(OffgridCodec.ATTEMPTS) },
    /** Makes the stamps. With null none is sent, as before stamps: the app's own link always gives one. */
    private val stamper: Stamper? = link.stamper,
) {
    sealed interface Step {
        data class SendingPart(val index: Int, val count: Int, val attempt: Int) : Step

        /** The stamped opening of a send was not acknowledged and goes out again, as try [attempt]. */
        data class OpeningAgain(val attempt: Int) : Step
        data class PartDelivered(val index: Int, val count: Int) : Step
        data class PartFailed(val index: Int, val count: Int, val failure: SendResult.Failed) : Step
        data object WaitingForExit : Step
        data object AskingAgain : Step

        /** A message under the exit's radio id was dropped: it was not encrypted to this radio's key. */
        data object IgnoredUnencrypted : Step

        /**
         * The exit's answer passed every check and is what [send] returns: from this exit,
         * encrypted to this radio, for this press, and for "sent" this phone's own txid. Reported
         * once, the moment it is heard, before [send] returns and even while a part still waits
         * for its acknowledgement, so a caller can keep it whatever happens next.
         */
        data class ExitAnswered(val report: Report) : Step
    }

    sealed interface Report {
        /** The exit answered that its node took the transaction. An exit can lie; it cannot change it. */
        data object ExitSaysSent : Report

        /** The exit answered that it did not broadcast the transaction. */
        data class ExitRefused(val error: RelayError, val detail: String) : Report

        /** The exit answered "sent" for another transaction id than this phone computed. */
        data object WrongAnswer : Report

        /**
         * A part never got the exit radio's acknowledgement and no answer came. A try of it
         * [mayHaveArrived] when it left the phone and only its acknowledgement is missing. From
         * this try alone the exit can only have broadcast when that part was the last one.
         */
        data class PartNotDelivered(
            val index: Int,
            val count: Int,
            val failure: SendResult.Failed,
            val mayHaveArrived: Boolean = false,
        ) : Report {
            val isUncertain: Boolean get() = mayHaveArrived && index == count - 1

            /** True when no part of this try can have got to the exit radio. */
            val reachedNothing: Boolean get() = index == 0 && !mayHaveArrived
        }

        /** Every part was acknowledged but no answer came back in time. It may or may not have been sent. */
        data object NoAnswer : Report

        /** The transaction is empty or larger than the radio link carries. */
        data object TooLarge : Report
    }

    /**
     * @param exit the radio id of the exit.
     * @param txid the 32 byte transaction id this phone computed from [rawTx].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun send(exit: RadioId, rawTx: ByteArray, txid: ByteArray, onStep: (Step) -> Unit = {}): Report {
        val attempt = newAttempt()
        val parts = runCatching { TxChunker.split(rawTx, maxMessageBytes, attempt, network.code) }.getOrElse { return Report.TooLarge }
        val sessionId = parts.first().sessionId
        val ask = OffgridMessage.Ask(sessionId, attempt, network.code)
        return coroutineScope {
            // Listening starts before the first part leaves, so a fast answer is never missed.
            var toldIgnored = false
            // Completed the moment a checked answer is heard, before it is reported: from then on
            // it is what this send returns, whichever way the rest ends, and no wait for a part's
            // acknowledgement holds it back from the caller, who keeps it at once.
            val heard = CompletableDeferred<Report>()
            val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                val report = link.incomingFromExit.mapNotNull { message ->
                    if (message.from == exit && !message.encrypted && !toldIgnored) {
                        toldIgnored = true
                        onStep(Step.IgnoredUnencrypted)
                    }
                    answerIn(message, exit, sessionId, attempt)
                }.first().toReport(txid)
                heard.complete(report)
                onStep(Step.ExitAnswered(report))
            }
            val delivery = async { deliverAll(exit, parts, onStep) }
            val failure = select {
                heard.onAwait { null }
                delivery.onAwait { it }
            }
            // An answer ends the delivery: a part still waiting for its acknowledgement no longer matters.
            delivery.cancel()
            val reply = when {
                heard.isCompleted -> null
                failure == null -> awaitAnswer(exit, ask, onStep) { heard.await() }
                // The exit may have got the last part even though its acknowledgement was lost.
                failure.isUncertain -> awaitAnswer(exit, ask, onStep) { heard.await() }
                // Parts left over from an earlier try can let the exit finish the transaction
                // on a part of this one, so an answer that is already in counts.
                else -> {
                    yield()
                    null
                }
            }
            // Waits for a listener that is reporting an answer right now to finish, so an answer
            // it reports is always the one returned.
            listener.cancelAndJoin()
            if (heard.isCompleted) heard.getCompleted() else reply ?: failure ?: Report.NoAnswer
        }
    }

    private fun OffgridMessage.toReport(txid: ByteArray): Report = when (this) {
        is OffgridMessage.Sent -> if (this.txid.contentEquals(txid)) Report.ExitSaysSent else Report.WrongAnswer
        is OffgridMessage.Failed -> Report.ExitRefused(error, detail)
        else -> Report.NoAnswer
    }

    /** What an exit said when asked which network its node runs. */
    sealed interface ExitStatus {
        /**
         * [network] is null when no node runs on the exit phone, or it runs one this link doesn't
         * know. [feeRates] are the rates the exit sent with it for this phone's network, or null.
         */
        data class Answered(
            val network: OffgridNetwork?,
            val hasNode: Boolean,
            val feeRates: OffgridMessage.FeeRates? = null,
        ) : ExitStatus

        data class NotDelivered(val failure: SendResult.Failed) : ExitStatus

        /** The ask reached the exit radio but no answer came: the exit app may be closed or too old. */
        data object NoAnswer : ExitStatus
    }

    /**
     * Asks [exit] which network its node runs. The answer counts only when it is encrypted to
     * this radio's key, comes from [exit] and names this ask. It says what the exit claims; an
     * exit can lie, and the send's own answer is still what tells whether a transaction went.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun askStatus(exit: RadioId): ExitStatus {
        val attempt = newAttempt()
        return coroutineScope {
            // The exit sends its fee rates beside the status, and the radio keeps no order, so
            // both are listened for from before the ask leaves, and either may come first.
            val status = CompletableDeferred<OffgridMessage.Status>()
            val rates = CompletableDeferred<OffgridMessage.FeeRates>()
            // Closed a while after the status is heard, or when rates come: counted from the
            // status itself, not from the ask's acknowledgement.
            val ratesClosed = CompletableDeferred<Unit>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                link.incomingFromExit.collect { message ->
                    when (val heard = infoIn(message, exit, attempt)) {
                        is OffgridMessage.Status -> if (status.complete(heard)) {
                            launch {
                                // Rates for another network than this phone's would not count: no long wait.
                                delay(if (heard.network == network.code) link.feeRatesWaitMs else FEE_RATES_WAIT_MS)
                                ratesClosed.complete(Unit)
                            }
                        }
                        is OffgridMessage.FeeRates ->
                            if (heard.network == network.code && !ratesClosed.isCompleted && rates.complete(heard)) {
                                ratesClosed.complete(Unit)
                            }
                        else -> Unit
                    }
                }
            }
            val ask = OffgridMessage.StatusAsk(attempt)
            val first = firstAsk(exit, ask)
            val (sent, early) = if (first == null) NO_RADIO to null else sendOrHear(exit, first.bytes, status)
            // A status already heard counts even when the ask's acknowledgement was lost.
            if (sent is SendResult.Failed) yield()
            val heard = early ?: if (sent is SendResult.Failed && !status.isCompleted) {
                null
            } else {
                awaitOrAskPlain(exit, ask.takeIf { first?.isStamped == true }, status)
            }
            val result = when {
                heard != null -> {
                    ratesClosed.await()
                    val exitNetwork = OffgridNetwork.fromCode(heard.network)
                    // Rates only from an exit whose node runs this phone's network, as it said.
                    val feeRates = if (rates.isCompleted && exitNetwork == network) rates.getCompleted() else null
                    ExitStatus.Answered(exitNetwork, heard.network != OffgridMessage.Status.NO_NODE, feeRates)
                }
                sent is SendResult.Failed -> ExitStatus.NotDelivered(sent)
                else -> ExitStatus.NoAnswer
            }
            coroutineContext.cancelChildren()
            result
        }
    }

    /**
     * Sends [bytes] to [exit] and waits for its delivery, unless [answer] is heard first: then
     * the answer is used at once, with no wait for an acknowledgement that may have been lost.
     * When delivery ends first, the caller still gives the answer its whole wait.
     */
    private suspend fun <T> CoroutineScope.sendOrHear(exit: RadioId, bytes: ByteArray, answer: CompletableDeferred<T>): Pair<SendResult?, T?> {
        val sending = async { link.send(exit, bytes) }
        val early = select<T?> {
            answer.onAwait { it }
            sending.onAwait { null }
        }
        if (early != null) {
            sending.cancel()
            return null to early
        }
        return sending.await() to null
    }

    /** What goes out first for an ask. */
    private class FirstAsk(val bytes: ByteArray, val isStamped: Boolean)

    /**
     * The first message for [ask]: with a stamp when stamps are made, plain when not. Null when
     * a stamp is called for and this radio's id is not known to make it for. The plain ask
     * alone would leave an exit that asks for stamps silent, and the user waiting on it.
     */
    private suspend fun firstAsk(exit: RadioId, ask: OffgridMessage): FirstAsk? {
        if (stamper == null) return FirstAsk(OffgridCodec.encode(ask), false)
        return stamped(exit, ask)?.let { FirstAsk(it.bytes, true) }
    }

    /** A stamped ask as the bytes to send. Its stamp counts only when the radio [from] sends it. */
    private class StampedAsk(val bytes: ByteArray, val from: RadioId)

    /**
     * [ask] with a stamp for [exit]. Null when no stamps are made, or this radio's id is not
     * known to make one for.
     */
    private suspend fun stamped(exit: RadioId, ask: OffgridMessage): StampedAsk? {
        val maker = stamper ?: return null
        while (true) {
            val own = link.ownRadio.value?.id ?: return null
            val message = maker.stamp(exit, own, ask)
            // The work took a while, and the stamp counts for one radio id only: it is used
            // when that radio is still the one connected, and made again when it is not.
            if (link.ownRadio.value?.id == own) return StampedAsk(OffgridCodec.encode(message), own)
        }
    }

    /**
     * Waits for [answer] once an ask was sent. When that ask was stamped, [plain] is the same
     * ask without a stamp: an exit from before stamps answers only that one, so it follows when
     * nothing was heard for [PLAIN_ASK_AFTER_MS], unless the link has no such exits
     * ([RadioLink.mayHaveOldExits]). An exit that asks for stamps ignores it. The
     * wait ends when it did before stamps, so an exit from before them has that much less of
     * it to answer in.
     */
    private suspend fun <T : Any> awaitOrAskPlain(exit: RadioId, plain: OffgridMessage?, answer: Deferred<T>): T? {
        if (plain == null || !link.mayHaveOldExits) return withTimeoutOrNull(resultTimeoutMs) { answer.await() }
        return coroutineScope {
            val asking = launch {
                delay(PLAIN_ASK_AFTER_MS)
                link.send(exit, OffgridCodec.encode(plain))
            }
            withTimeoutOrNull(resultTimeoutMs) { answer.await() }.also { asking.cancel() }
        }
    }

    /** What the exit said about a transaction asked with [askConfirmation]. */
    sealed interface ConfirmStatus {
        data class Answered(val state: TxState, val height: Int) : ConfirmStatus

        data class NotDelivered(val failure: SendResult.Failed) : ConfirmStatus

        data object NoAnswer : ConfirmStatus
    }

    /**
     * Asks [exit] whether transaction [txid] is in a block, by its server. Only an answer from
     * [exit], encrypted to this radio, naming this ask and this txid counts. It is the exit's
     * claim and its server's, nothing this phone checked.
     */
    suspend fun askConfirmation(exit: RadioId, txid: ByteArray): ConfirmStatus {
        val attempt = newAttempt()
        return coroutineScope {
            val reply = CompletableDeferred<OffgridMessage.Confirmation>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                link.incomingFromExit.collect { message ->
                    if (message.from != exit || !message.encrypted) return@collect
                    val heard = OffgridCodec.decode(message.bytes) as? OffgridMessage.Confirmation ?: return@collect
                    if (heard.attempt == attempt && heard.txid.contentEquals(txid)) reply.complete(heard)
                }
            }
            val ask = OffgridMessage.ConfirmAsk(attempt, network.code, txid)
            val first = firstAsk(exit, ask)
            val (sent, early) = if (first == null) NO_RADIO to null else sendOrHear(exit, first.bytes, reply)
            // An answer already heard counts even when the ask's acknowledgement was lost.
            if (sent is SendResult.Failed) yield()
            val heard = early ?: if (sent is SendResult.Failed && !reply.isCompleted) {
                null
            } else {
                awaitOrAskPlain(exit, ask.takeIf { first?.isStamped == true }, reply)
            }
            val result = when {
                heard != null -> ConfirmStatus.Answered(heard.state, heard.height)
                sent is SendResult.Failed -> ConfirmStatus.NotDelivered(sent)
                else -> ConfirmStatus.NoAnswer
            }
            coroutineContext.cancelChildren()
            result
        }
    }

    /** What came of asking with [askWatch]. */
    sealed interface WatchStatus {
        /** [note] is about no payment: that the exit watches, or why it can't. */
        data class Answered(val note: WatchNote) : WatchStatus

        data class NotDelivered(val failure: SendResult.Failed) : WatchStatus

        /** Nothing came back: also from an exit that is too old to know the question. */
        data object NoAnswer : WatchStatus
    }

    /**
     * Asks [exit] to watch the address with [scriptHash] and to tell this radio of its payments,
     * but for those that start with [known], and to say when one that starts with [waiting] is gone. It exists only stamped, so no plain ask follows.
     */
    suspend fun askWatch(exit: RadioId, scriptHash: ByteArray, known: List<Long>, waiting: List<Int>): WatchStatus {
        val attempt = newAttempt()
        val address = java.nio.ByteBuffer.wrap(scriptHash).int
        return coroutineScope {
            val reply = CompletableDeferred<WatchNote>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                link.incomingFromExit.collect { message ->
                    if (message.from != exit || !message.encrypted) return@collect
                    val heard = OffgridCodec.decode(message.bytes) as? OffgridMessage.WatchNews ?: return@collect
                    val isAnswer = heard.attempt == attempt && heard.sessionId == address && !heard.note.isOfPayment
                    if (isAnswer) reply.complete(heard.note)
                }
            }
            val ask = stamped(exit, OffgridMessage.WatchAsk(attempt, network.code, scriptHash, known, waiting))
            val (sent, early) = if (ask == null) NO_RADIO to null else sendOrHear(exit, ask.bytes, reply)
            if (sent is SendResult.Failed) yield()
            val note = early ?: if (sent is SendResult.Failed && !reply.isCompleted) null else withTimeoutOrNull(resultTimeoutMs) { reply.await() }
            coroutineContext.cancelChildren()
            when {
                note != null -> WatchStatus.Answered(note)
                sent is SendResult.Failed -> WatchStatus.NotDelivered(sent)
                else -> WatchStatus.NoAnswer
            }
        }
    }

    /** A status or fee rates from [exit], encrypted to this radio, for this ask; null for anything else. */
    private fun infoIn(message: RadioMessage, exit: RadioId, attempt: Int): OffgridMessage? {
        if (message.from != exit || !message.encrypted) return null
        val decoded = OffgridCodec.decode(message.bytes) ?: return null
        val isInfo = decoded is OffgridMessage.Status || decoded is OffgridMessage.FeeRates
        return decoded.takeIf { isInfo && it.attempt == attempt }
    }

    /**
     * The exit's answer to this press, or null for anything else heard on the radio: a late
     * answer to an earlier press of the same transaction is not this press's answer.
     */
    private fun answerIn(message: RadioMessage, exit: RadioId, sessionId: Int, attempt: Int): OffgridMessage? {
        if (message.from != exit || !message.encrypted) return null
        val decoded = OffgridCodec.decode(message.bytes) ?: return null
        val isAnswer = decoded is OffgridMessage.Sent || decoded is OffgridMessage.Failed
        return decoded.takeIf { isAnswer && it.sessionId == sessionId && it.attempt == attempt }
    }

    /** Returns the failure report, or null when every part was acknowledged. */
    private suspend fun deliverAll(
        exit: RadioId,
        parts: List<OffgridMessage.TxPart>,
        onStep: (Step) -> Unit,
    ): Report.PartNotDelivered? {
        val first = parts.first()
        if (stamper != null) {
            // An exit that asks for stamps joins only a send opened with one. No part has left
            // the phone when the opening cannot be made or fails, and the report says so: the
            // send is one that left nothing, whatever became of the opening.
            val opening = OffgridMessage.Open(first.sessionId, first.count, first.attempt, first.network)
            sendOpening(exit, opening, onStep)?.let { return Report.PartNotDelivered(0, first.count, it, mayHaveArrived = false) }
        }
        for (part in parts) {
            val undelivered = deliver(exit, part, onStep) ?: continue
            return Report.PartNotDelivered(part.index, part.count, undelivered.failure, undelivered.mayHaveArrived)
        }
        return null
    }

    private class Undelivered(val failure: SendResult.Failed, val mayHaveArrived: Boolean)

    /**
     * Sends [opening] with a stamp, tried again like a part. Returns the last failure, or null
     * once it was acknowledged. The stamp and the parts after it count for one radio only, so
     * when another one was connected meanwhile, that one opens the send with a stamp of its own.
     */
    private suspend fun sendOpening(exit: RadioId, opening: OffgridMessage.Open, onStep: (Step) -> Unit): SendResult.Failed? {
        var failure = SendResult.Failed(SendFailureReason.OTHER)
        var ask: StampedAsk? = null
        repeat(MAX_TRIES_PER_PART) { tried ->
            // The first try shows nothing new. A later one comes after a wait the user has seen.
            if (tried > 0) onStep(Step.OpeningAgain(tried + 1))
            val own = ask?.takeIf { it.from == link.ownRadio.value?.id } ?: stamped(exit, opening) ?: return NO_RADIO
            ask = own
            when (val result = link.send(exit, own.bytes)) {
                SendResult.Delivered -> if (own.from == link.ownRadio.value?.id) return null
                is SendResult.Failed -> {
                    failure = result
                    // A radio that went away while another one is connected already: that one opens the send.
                    val next = link.ownRadio.value?.id
                    val hasOther = result.reason == SendFailureReason.NOT_CONNECTED && next != null && next != own.from
                    if (result.reason in NO_RETRY && !hasOther) return result
                }
            }
        }
        return failure
    }

    /**
     * Returns null when the part was acknowledged, else the last failure and whether any try
     * left the phone: such a try may have reached the exit radio with only its acknowledgement
     * lost. An earlier part is tried again freely, since the exit only stores it.
     */
    private suspend fun deliver(exit: RadioId, part: OffgridMessage.TxPart, onStep: (Step) -> Unit): Undelivered? {
        val bytes = OffgridCodec.encode(part)
        var failure = SendResult.Failed(SendFailureReason.OTHER)
        var mayHaveArrived = false
        for (attempt in 1..MAX_TRIES_PER_PART) {
            onStep(Step.SendingPart(part.index, part.count, attempt))
            when (val result = link.send(exit, bytes)) {
                SendResult.Delivered -> {
                    onStep(Step.PartDelivered(part.index, part.count))
                    return null
                }
                is SendResult.Failed -> {
                    onStep(Step.PartFailed(part.index, part.count, result))
                    failure = result
                    if (result.mayHaveLeft) mayHaveArrived = true
                    if (result.reason in NO_RETRY) return Undelivered(result, mayHaveArrived)
                    // A last part that may have arrived is not sent again: a copy that lands
                    // after the exit's minute would be a second submission. The exit is asked.
                    if (result.mayHaveLeft && part.index == part.count - 1) return Undelivered(result, true)
                }
            }
        }
        return Undelivered(failure, mayHaveArrived)
    }

    /**
     * Waits for the exit's answer. When none comes, the exit is asked for it once: an ask
     * only repeats an answer the exit still has, it never hands the transaction on again.
     */
    private suspend fun awaitAnswer(
        exit: RadioId,
        ask: OffgridMessage.Ask,
        onStep: (Step) -> Unit,
        answer: suspend () -> Report,
    ): Report? {
        onStep(Step.WaitingForExit)
        withTimeoutOrNull(resultTimeoutMs) { answer() }?.let { return it }
        onStep(Step.AskingAgain)
        // Every part was confirmed by now. With no radio id to make a stamp for, the plain ask
        // is all there is: the link refuses it when no radio is connected, as before stamps.
        val stamped = stamped(exit, ask)
        // An answer heard while the ask waits for its acknowledgement ends the wait at once;
        // otherwise the full wait for the answer starts once the ask is acknowledged, as before.
        return coroutineScope {
            val reply = async { answer() }
            val asking = launch { link.send(exit, stamped?.bytes ?: OffgridCodec.encode(ask)) }
            val early = select {
                reply.onAwait { it }
                asking.onJoin { null }
            }
            asking.cancel()
            (early ?: awaitOrAskPlain(exit, ask.takeIf { stamped != null }, reply)).also { reply.cancel() }
        }
    }

    companion object {
        const val MAX_TRIES_PER_PART = 3
        const val RESULT_TIMEOUT_MS = 120 * 1000L

        /** How long fee rates are waited for once the status is in, on a link where they leave side by side. */
        const val FEE_RATES_WAIT_MS = 5 * 1000L

        /**
         * How long a stamped ask may stay unanswered before the plain one follows it. An exit
         * that knows stamps has usually answered by then on a direct link, and ignores the
         * plain one when it has not. One from before stamps answers only the plain one.
         */
        const val PLAIN_ASK_AFTER_MS = 15 * 1000L

        /** What an ask or a send ends with when no stamp could be made, with nothing sent. */
        private val NO_RADIO = SendResult.Failed(SendFailureReason.NOT_CONNECTED)

        /** Trying again cannot help these. */
        private val NO_RETRY = setOf(
            SendFailureReason.NOT_CONNECTED,
            SendFailureReason.KEY_UNKNOWN,
            SendFailureReason.KEY_CHANGED,
            SendFailureReason.TOO_LARGE,
        )
    }
}
