package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The exit's side of [PaymentWatches]: asks the bitcoin server about each watched address every
 * [EVERY_MS] and tells the receiver by itself, once when a payment shows up and once, with its
 * proof, when it is final. A message no radio confirmed is sent again on a later look.
 *
 * It runs beside the exit's sends and never holds them up. Anyone can have a busy address
 * watched, so what it sends is counted: [MAX_PER_WATCH_AN_HOUR] messages for one address and
 * [MAX_AN_HOUR] in all.
 */
class PaymentWatcher(
    private val link: RadioLink,
    private val web: ExitWeb,
    private val watches: PaymentWatches,
    private val log: RadioLog,
    private val nowMs: () -> Long,
) {
    private class Sent(val atMs: Long, val watch: PaymentWatches.Watch)

    private val sent = ArrayDeque<Sent>()

    /** Runs until cancelled. */
    suspend fun run() {
        while (true) {
            for (watch in watches.due()) {
                watch.dueMs = nowMs() + EVERY_MS
                look(watch)
            }
            withTimeoutOrNull(TICK_MS) { watches.asked.receive() }
        }
    }

    private suspend fun look(watch: PaymentWatches.Watch) {
        when (val found = runSuspendCatching { web.payments(watch.network, watch.scriptHash) }.getOrNull()) {
            // Not known is not "not paid": nothing is said.
            null -> Unit
            PaymentsLookup.NoServer -> if (!watch.isToldNoServer) watch.isToldNoServer = tell(watch, WatchNote.NO_SERVER)
            is PaymentsLookup.Found -> tellAll(watch, found)
        }
    }

    private suspend fun tellAll(watch: PaymentWatches.Watch, found: PaymentsLookup.Found) {
        val open = found.payments.filter { PaymentWatches.startOf(it.txid) !in watch.proved }
        if (found.isWhole) {
            val there = found.payments.map { it.txid }.toSet()
            for ((txid, sats) in watch.seen.filterKeys { it !in there }) {
                if (tell(watch, WatchNote.GONE, txid, sats)) watch.seen.remove(txid)
            }
        }
        for (payment in open) {
            if (watch !in watches) return
            if (payment.isFinal) {
                prove(watch, payment)
            } else if (!watch.seen.containsKey(payment.txid) && tell(watch, WatchNote.SEEN, payment.txid, payment.sats)) {
                watch.seen[payment.txid] = payment.sats
            }
        }
    }

    private suspend fun prove(watch: PaymentWatches.Watch, payment: FoundPayment) {
        if (!hasRoom(watch)) return
        val isTold = when (val proof = runSuspendCatching { web.proof(watch.network, payment) }.getOrNull()) {
            null -> false
            ProofLookup.TooLarge -> tell(watch, WatchNote.TOO_LARGE, payment.txid, payment.sats)
            is ProofLookup.Ready -> sendProof(watch, payment, proof.bytes)
        }
        if (isTold) {
            watch.proved.add(PaymentWatches.startOf(payment.txid))
            watch.seen.remove(payment.txid)
        }
    }

    /** Sends [bytes] when they prove what they should. True once every part was confirmed. */
    private suspend fun sendProof(watch: PaymentWatches.Watch, payment: FoundPayment, bytes: ByteArray): Boolean {
        if (PaymentProof.check(bytes, watch.scriptHash, watch.network)?.txid != payment.txid) {
            log.add("Exit: the server's proof for ${radioIdText(watch.sender)} does not add up, nothing was sent")
            return false
        }
        if (bytes.size > TxChunker.MAX_TX_BYTES) return tell(watch, WatchNote.TOO_LARGE, payment.txid, payment.sats)
        val parts = TxChunker.split(bytes, TxChunker.MESH_MESSAGE_BYTES, watch.attempt, watch.network.code)
        val isWhole = parts.all { send(watch, OffgridMessage.ProofPart(it)) }
        log.add("Exit: proof of a payment for ${radioIdText(watch.sender)}, ${if (isWhole) "it arrived" else "not all of it arrived"}")
        return isWhole
    }

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun tell(watch: PaymentWatches.Watch, note: WatchNote, txid: String? = null, sats: Long = 0): Boolean {
        if (!hasRoom(watch)) return false
        val id = txid?.hexToByteArray() ?: ByteArray(OffgridCodec.TXID_BYTES)
        val isTold = send(watch, OffgridMessage.WatchNews(watch.sessionId, note, id, sats, watch.attempt))
        log.add("Exit: watched address of ${radioIdText(watch.sender)}, ${note.name.lowercase()}${if (isTold) "" else ", it did not arrive"}")
        return isTold
    }

    private suspend fun send(watch: PaymentWatches.Watch, message: OffgridMessage): Boolean {
        val bytes = OffgridCodec.encode(message)
        repeat(TRIES) {
            sent.addLast(Sent(nowMs(), watch))
            if (link.answer(watch.sender, bytes) == SendResult.Delivered) return true
        }
        return false
    }

    private fun hasRoom(watch: PaymentWatches.Watch): Boolean {
        val now = nowMs()
        while (sent.isNotEmpty() && now - sent.first().atMs >= HOUR_MS) sent.removeFirst()
        // Counted by radio and address, so asking again does not start the count again.
        val ofWatch = sent.count { it.watch.sender == watch.sender && it.watch.scriptHash.contentEquals(watch.scriptHash) }
        return sent.size < MAX_AN_HOUR && ofWatch < MAX_PER_WATCH_AN_HOUR
    }

    companion object {
        /** How often the server is asked about one address. */
        const val EVERY_MS = 2 * 60 * 1000L

        /** How often it is looked whether one is due. */
        const val TICK_MS = 30 * 1000L
        const val TRIES = 3
        const val MAX_PER_WATCH_AN_HOUR = 24
        const val MAX_AN_HOUR = 96
        private const val HOUR_MS = 60 * 60 * 1000L
    }
}
