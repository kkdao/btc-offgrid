package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The exit's side of [PaymentWatches]: asks the bitcoin server about each watched address every
 * [EVERY_MS] and tells the receiver by itself, once when a payment shows up and once, with its
 * proof, when it is final. A message no radio confirmed is sent again on a later look.
 *
 * It runs beside the exit's sends and never holds them up. Anyone can have a busy address
 * watched, so what it sends is counted. Proofs have a count of their own, so that nothing else
 * takes their room: [MAX_PER_SENDER_AN_HOUR] messages to one radio and [MAX_AN_HOUR] in all, with a
 * whole proof counted before its first part goes out. A radio still hears its first
 * [KEPT_FOR_EACH] after that, and one that had few a whole proof, up to [MOST_AN_HOUR] in all. Words
 * are counted beside that: [WORDS_FOR_EACH] to one radio that a payment is on its way or gone,
 * [STATE_WORDS_FOR_EACH] about how the watching stands, and [MAX_WORDS_AN_HOUR] of both in all. A
 * radio still hears its first [WORDS_KEPT_FOR_EACH] of each kind after that. Only a message that is
 * sent again for want of a confirmation can go over all this. A few receivers are looked after side
 * by side, the addresses of one after the other, so that its proofs never mix. One whose receiver
 * confirms nothing, or whose list is long or can't be read, waits longer.
 */
class PaymentWatcher(
    private val link: RadioLink,
    private val web: ExitWeb,
    private val watches: PaymentWatches,
    private val log: RadioLog,
    private val nowMs: () -> Long,
) {
    /** What a message is counted as. */
    private enum class Kind { PROOF, WORD, STATE_WORD }

    private class Sent(val atMs: Long, val to: RadioId, val kind: Kind)

    /** What went out in the last hour. Read and changed only with itself as the lock. */
    private val sent = ArrayDeque<Sent>()
    private val atOnce = Semaphore(MAX_AT_ONCE)

    @Volatile private var heldLoggedMs: Long? = null

    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        // The receivers whose addresses are looked up now.
        val busy: MutableSet<RadioId> = ConcurrentHashMap.newKeySet()
        while (true) {
            for ((receiver, due) in watches.due().groupBy { it.sender }) {
                if (!busy.add(receiver)) continue
                launch {
                    try {
                        for (watch in due) {
                            atOnce.withPermit { if (watch in watches) runSuspendCatching { look(watch) } }
                        }
                    } finally {
                        busy.remove(receiver)
                        // Another address of it may have been asked about meanwhile.
                        watches.asked.trySend(Unit)
                    }
                }
            }
            withTimeoutOrNull(TICK_MS) { watches.asked.receive() }
        }
    }

    private suspend fun look(watch: PaymentWatches.Watch) {
        watch.dueMs = nowMs() + EVERY_MS
        watch.isHeld = false
        when (val found = runSuspendCatching { web.payments(watch.network, watch.scriptHash, watch.sender) }.getOrNull()) {
            // Not known is not "not paid": only that is said. A server that is away costs little to ask.
            null -> fail(watch)
            PaymentsLookup.Unread -> {
                rest(watch, EVERY_MS shl minOf(watch.failures, MAX_DOUBLINGS))
                fail(watch)
            }
            PaymentsLookup.UsedUp -> {
                log.add("Exit: this hour's data for watched addresses is used up, the next look waits")
                rest(watch, LONGEST_MS)
                sayTrouble(watch, WatchNote.SERVER_AWAY)
            }
            PaymentsLookup.TooLong -> {
                log.add("Exit: the payments to an address of ${radioIdText(watch.sender)} are too many to read")
                rest(watch, LONGEST_MS)
                sayTrouble(watch, WatchNote.UNABLE)
            }
            PaymentsLookup.NoServer -> sayTrouble(watch, WatchNote.NO_SERVER)
            is PaymentsLookup.Found -> {
                watch.failures = 0
                // A long list is read less often, about BYTES_AN_HOUR for each address.
                rest(watch, found.bytes * HOUR_MS / BYTES_AN_HOUR)
                tellAll(watch, found)
                val isUnproved = found.payments.any { (watch.withoutProof[it.txid] ?: 0) >= TRIES_FOR_PROOF }
                sayTrouble(watch, if (watch.isHeld) WatchNote.SERVER_AWAY else WatchNote.UNABLE.takeIf { isUnproved })
            }
        }
        if (watch.misses > 0) later(watch, EVERY_MS shl minOf(watch.misses, MAX_DOUBLINGS))
    }

    /** One look brought no answer. After a few in a row the receiver must not go on reading that it is watched. */
    private suspend fun fail(watch: PaymentWatches.Watch) {
        if (++watch.failures >= TRIES_FOR_ANSWER) sayTrouble(watch, WatchNote.SERVER_AWAY)
    }

    /**
     * Tells the receiver once why this exit can't watch its address, null for that it can, and once
     * when that ends. What is not told for want of room, the answer to the next ask says.
     */
    private suspend fun sayTrouble(watch: PaymentWatches.Watch, trouble: WatchNote?) {
        watch.trouble = trouble
        if (watch.toldTrouble != trouble && tell(watch, trouble ?: WatchNote.WATCHING)) watch.toldTrouble = trouble
    }

    /** Looks at [watch] again no sooner than in [ms], also when it is asked about meanwhile. */
    private fun rest(watch: PaymentWatches.Watch, ms: Long) {
        watch.restMs = nowMs() + minOf(ms, LONGEST_MS)
    }

    /** Looks at [watch] again no sooner than in [ms], unless it was asked about meanwhile. */
    private fun later(watch: PaymentWatches.Watch, ms: Long) = synchronized(watch) {
        if (watch.dueMs != 0L) watch.dueMs = maxOf(watch.dueMs, nowMs() + minOf(ms, LONGEST_MS))
    }

    private suspend fun tellAll(watch: PaymentWatches.Watch, found: PaymentsLookup.Found) {
        if (found.isWhole) {
            val there = found.payments.map { it.txid }.filter(watch::shows).toSet()
            for (gone in watch.seen.filter { it !in there }) {
                if (!tell(watch, WatchNote.GONE, gone)) break
                watch.seen.remove(gone)
            }
        }
        val open = found.payments.filter { PaymentWatches.startOf(it.txid) !in watch.proved }
        // The final ones first, and the largest of them: a stranger can always send many small ones.
        // Only one whose proof failed a few times goes behind those.
        val order = compareBy<FoundPayment>({ !it.isFinal }, { (watch.withoutProof[it.txid] ?: 0) / TRIES_FOR_PROOF }, { -it.sats })
        for (payment in open.sortedWith(order)) {
            if (watch !in watches) return
            if (payment.isFinal) {
                // One proof that fails is enough for one look. A long one that waits for room holds back the
                // others of its address, else those would take that room again and again.
                if (!prove(watch, payment)) return
            } else if (!watch.shows(payment.txid)) {
                // More than the receiver can show, and name in its next ask, would be told again and again.
                if (watch.seen.size + watch.proved.size >= OffgridMessage.WatchAsk.MAX_WAITING) return
                if (tell(watch, WatchNote.SEEN, payment.txid, payment.sats)) watch.seen.add(payment.txid)
            }
        }
    }

    /** Tells that [payment] is final. False when that has to wait. */
    private suspend fun prove(watch: PaymentWatches.Watch, payment: FoundPayment): Boolean {
        if (!hasRoom(watch, 1)) return false
        val isKnownLarge = payment.txid in watch.tooLarge
        val proof = if (isKnownLarge) ProofLookup.TooLarge else runSuspendCatching { web.proof(watch.network, payment, watch.sender) }.getOrNull()
        val isTold = when {
            proof is ProofLookup.TooLarge -> {
                watch.tooLarge.add(payment.txid)
                tell(watch, WatchNote.TOO_LARGE, payment.txid, payment.sats)
            }
            proof is ProofLookup.UsedUp -> {
                watch.isHeld = true
                rest(watch, LONGEST_MS)
                false
            }
            proof is ProofLookup.Ready && isRight(proof.bytes, watch, payment) -> sendProof(watch, payment, proof.bytes)
            else -> {
                log.add("Exit: the server gave no proof that holds for a payment to ${radioIdText(watch.sender)}, asking again later")
                watch.withoutProof.merge(payment.txid, 1, Int::plus)
                rest(watch, NO_PROOF_MS)
                false
            }
        }
        if (isTold) {
            watch.proved.add(PaymentWatches.startOf(payment.txid))
            if (watch.shows(payment.txid)) watch.seen.remove(payment.txid)
            watch.withoutProof.remove(payment.txid)
        }
        return isTold
    }

    private fun isRight(bytes: ByteArray, watch: PaymentWatches.Watch, payment: FoundPayment): Boolean =
        PaymentProof.check(bytes, watch.scriptHash, watch.network)?.txid == payment.txid

    /** Sends the proof in [bytes]. True once every part was confirmed. */
    private suspend fun sendProof(watch: PaymentWatches.Watch, payment: FoundPayment, bytes: ByteArray): Boolean {
        if (bytes.size > TxChunker.MAX_TX_BYTES) {
            watch.tooLarge.add(payment.txid)
            return tell(watch, WatchNote.TOO_LARGE, payment.txid, payment.sats)
        }
        val parts = TxChunker.split(bytes, TxChunker.MESH_MESSAGE_BYTES, watch.attempt, watch.network.code)
        if (!takeRoom(watch, parts.size)) {
            // Fetched again once there may be room.
            rest(watch, NO_PROOF_MS)
            return false
        }
        var started = 0
        val isWhole = try {
            // Counted before: one cut off on its way may have gone out.
            parts.all { part ->
                started++
                send(watch, OffgridMessage.ProofPart(part))
            }
        } finally {
            // Also when the exit is switched off meanwhile.
            giveBack(watch, parts.size - started)
        }
        log.add("Exit: proof of a payment for ${radioIdText(watch.sender)}, ${if (isWhole) "it arrived" else "not all of it arrived"}")
        return isWhole
    }

    /** [txid] can be only its mark, for a payment that is gone. */
    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun tell(watch: PaymentWatches.Watch, note: WatchNote, txid: String = "", sats: Long = 0): Boolean {
        // That a payment is final and too large stands for its proof.
        val kind = when {
            note == WatchNote.TOO_LARGE -> Kind.PROOF
            note.isOfPayment -> Kind.WORD
            else -> Kind.STATE_WORD
        }
        if (!(if (kind == Kind.PROOF) takeRoom(watch, 1) else takeWord(watch, kind))) return false
        val id = txid.hexToByteArray().copyOf(OffgridCodec.TXID_BYTES)
        val news = OffgridMessage.WatchNews(watch.sessionId, note, id, sats, watch.attempt, watch.network.code)
        val isTold = send(watch, news, kind)
        log.add("Exit: watched address of ${radioIdText(watch.sender)}, ${note.name.lowercase()}${if (isTold) "" else ", it did not arrive"}")
        return isTold
    }

    /** Sends [message], for which room was taken. */
    private suspend fun send(watch: PaymentWatches.Watch, message: OffgridMessage, kind: Kind = Kind.PROOF): Boolean {
        val bytes = OffgridCodec.encode(message)
        repeat(if (watch.misses > 0) 1 else TRIES) { again ->
            if (again > 0) synchronized(sent) { sent.addLast(Sent(nowMs(), watch.sender, kind)) }
            val result = link.answer(watch.sender, bytes)
            // One that never left took no time on the air.
            if (result is SendResult.Failed && !result.mayHaveLeft) {
                giveBack(watch, 1, kind)
                return false
            }
            if (result == SendResult.Delivered) {
                watch.misses = 0
                return true
            }
        }
        watch.misses++
        return false
    }

    private fun hasRoom(watch: PaymentWatches.Watch, count: Int): Boolean = room(watch, count, isTaken = false)

    /** Counts [count] messages to the receiver as sent, all or none, so that looks side by side never count on the same room. */
    private fun takeRoom(watch: PaymentWatches.Watch, count: Int): Boolean = room(watch, count, isTaken = true)

    private fun giveBack(watch: PaymentWatches.Watch, count: Int, kind: Kind = Kind.PROOF) = synchronized(sent) {
        repeat(count) { sent.indexOfLast { it.to == watch.sender && it.kind == kind }.takeIf { it >= 0 }?.let(sent::removeAt) }
    }

    /** Counts one word. Nothing is logged when it has to wait: no final payment does. */
    private fun takeWord(watch: PaymentWatches.Watch, kind: Kind): Boolean = synchronized(sent) {
        dropOld()
        val before = sent.count { it.to == watch.sender && it.kind == kind }
        val most = if (kind == Kind.STATE_WORD) STATE_WORDS_FOR_EACH else WORDS_FOR_EACH
        val fits = before < WORDS_KEPT_FOR_EACH || (before < most && sent.count { it.kind != Kind.PROOF } < MAX_WORDS_AN_HOUR)
        if (fits) sent.addLast(Sent(nowMs(), watch.sender, kind))
        fits
    }

    /** Forgets what is older than an hour. Called with [sent] as the lock. */
    private fun dropOld() {
        while (sent.isNotEmpty() && nowMs() - sent.first().atMs >= HOUR_MS) sent.removeFirst()
    }

    private fun room(watch: PaymentWatches.Watch, count: Int, isTaken: Boolean): Boolean {
        val now = nowMs()
        val hasRoom = synchronized(sent) {
            dropOld()
            val proofs = sent.filter { it.kind == Kind.PROOF }
            val before = proofs.count { it.to == watch.sender }
            val most = if (before <= FEW) MOST_AN_HOUR else MAX_AN_HOUR
            val fits = before + count <= KEPT_FOR_EACH || (before + count <= MAX_PER_SENDER_AN_HOUR && proofs.size + count <= most)
            if (fits && isTaken) repeat(count) { sent.addLast(Sent(now, watch.sender, Kind.PROOF)) }
            fits
        }
        if (!hasRoom && heldLoggedMs.let { it == null || now - it >= HOUR_MS / 2 }) {
            heldLoggedMs = now
            log.add("Exit: a proof for ${radioIdText(watch.sender)} waits, this hour's messages are used up")
        }
        return hasRoom
    }

    companion object {
        /** How often the server is asked about one address. */
        const val EVERY_MS = 2 * 60 * 1000L

        /** How often it is looked whether one is due. */
        const val TICK_MS = 30 * 1000L
        const val TRIES = 2
        const val MAX_AT_ONCE = 6
        const val MAX_PER_SENDER_AN_HOUR = 24
        const val MAX_AN_HOUR = 64

        /** The same for a radio that had no more than [FEW]: a proof can take as many as [MAX_PER_SENDER_AN_HOUR]. */
        const val MOST_AN_HOUR = 128
        private const val FEW = 5

        /** A usual proof, with one of its parts sent twice. */
        const val KEPT_FOR_EACH = 6

        /** Three addresses paid at once, with the fee raised twice on each: on its way three times, gone twice. */
        const val WORDS_FOR_EACH = 15

        /** Away and back again for three addresses. */
        const val STATE_WORDS_FOR_EACH = 6
        const val WORDS_KEPT_FOR_EACH = 2
        const val MAX_WORDS_AN_HOUR = 48
        private const val TRIES_FOR_PROOF = 3
        private const val TRIES_FOR_ANSWER = 3
        const val BYTES_AN_HOUR = 1024 * 1024L
        const val LONGEST_MS = 32 * 60 * 1000L
        private const val HOUR_MS = 60 * 60 * 1000L
        private const val NO_PROOF_MS = 10 * 60 * 1000L
        private const val MAX_DOUBLINGS = 4
    }
}
