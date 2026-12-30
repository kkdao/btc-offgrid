package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The addresses an exit watches for the receivers that asked. In memory only: a receiver asks
 * again within the hour, so one lost here comes back. A stranger can fill it, so it holds
 * [MAX_WATCHES], [MAX_PER_SENDER] of one radio. When full, one nobody asked about for
 * [QUIET_MS] makes room; if all are still asked about, a new one gets no answer.
 */
class PaymentWatches(private val nowMs: () -> Long) {

    class Watch(val sender: RadioId, val network: OffgridNetwork, val scriptHash: ByteArray) {
        /** The start of the hash: what the exit's messages name the address by. */
        val sessionId: Int = ByteBuffer.wrap(scriptHash).int

        @Volatile var attempt = 0
        @Volatile var askedMs = 0L

        /** When to ask the server about it next; 0 for at once. */
        @Volatile var dueMs = 0L

        /** It is being looked up now. */
        val isLooking = AtomicBoolean(false)

        /** How many messages in a row the receiver did not confirm. */
        @Volatile var misses = 0

        /** How often the server gave no proof for a payment, so that one never keeps the others waiting. */
        val withoutProof = ConcurrentHashMap<String, Int>()

        /** The payments whose proof the receiver has, or was sent: the first bytes of each txid. */
        val proved: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** The payments the receiver was told are not final yet, with their amounts. */
        val seen = ConcurrentHashMap<String, Long>()

        /** The receiver was told since it last asked that no server is used. */
        @Volatile var isToldNoServer = false

        internal fun isFor(sender: RadioId, network: OffgridNetwork, scriptHash: ByteArray) =
            this.sender == sender && this.network == network && this.scriptHash.contentEquals(scriptHash)
    }

    private val lock = Any()
    private val watches = ArrayList<Watch>()

    /** Gets one whenever an address was asked about, so it is looked up at once. */
    val asked = Channel<Unit>(Channel.CONFLATED)

    /** Watches what [ask] from [sender] names from now on, or says that this exit can't. Null when the list is full. */
    fun answer(sender: RadioId, ask: OffgridMessage.WatchAsk, hasServer: Boolean): OffgridMessage.WatchNews? {
        val network = OffgridNetwork.fromCode(ask.network)?.takeIf { hasServer }
        if (network != null && !add(sender, network, ask)) return null
        val note = if (network == null) WatchNote.NO_SERVER else WatchNote.WATCHING
        return OffgridMessage.WatchNews(ByteBuffer.wrap(ask.scriptHash).int, note, attempt = ask.attempt)
    }

    /** Watches what [ask] from [sender] names, from now on. False when there is no room for it. */
    fun add(sender: RadioId, network: OffgridNetwork, ask: OffgridMessage.WatchAsk): Boolean {
        synchronized(lock) {
            dropOld()
            val old = watches.firstOrNull { it.isFor(sender, network, ask.scriptHash) }
            if (old == null && !makeRoom(sender)) return false
            val watch = old ?: Watch(sender, network, ask.scriptHash)
            watches.remove(watch)
            // What it names is what it has: a proof that got lost on its side is sent again. With
            // as many as fit in an ask it may have more, so then nothing is forgotten.
            if (ask.known.size < OffgridMessage.WatchAsk.MAX_KNOWN) watch.proved.retainAll(ask.known.toSet())
            watch.proved.addAll(ask.known)
            watch.attempt = ask.attempt
            watch.askedMs = nowMs()
            synchronized(watch) { watch.dueMs = 0 }
            watch.isToldNoServer = false
            watch.misses = 0
            // Last asked, last to go.
            watches.add(watch)
        }
        asked.trySend(Unit)
        return true
    }

    /** Lets one go for a new one of [sender]: its own oldest when it has its share, else the one quiet for longest. */
    private fun makeRoom(sender: RadioId): Boolean {
        val own = watches.filter { it.sender == sender }
        val leaves = when {
            own.size >= MAX_PER_SENDER -> own.first()
            watches.size < MAX_WATCHES -> return true
            else -> watches.first().takeIf { nowMs() - it.askedMs >= QUIET_MS } ?: return false
        }
        return watches.remove(leaves)
    }

    /** The ones to look up now. */
    fun due(): List<Watch> = synchronized(lock) {
        dropOld()
        watches.filter { it.dueMs <= nowMs() }
    }

    /** Whether [watch] is still one of them. */
    operator fun contains(watch: Watch): Boolean = synchronized(lock) { watch in watches }

    private fun dropOld() {
        watches.removeAll { nowMs() - it.askedMs >= KEEP_MS }
    }

    companion object {
        const val MAX_WATCHES = 32

        /** A receiver that still waits asks every half hour. Asleep, Android can hold that back for 23 minutes more. */
        const val QUIET_MS = 60 * 60 * 1000L
        const val MAX_PER_SENDER = 3

        /** Far longer than a receiver leaves between two asks. */
        const val KEEP_MS = 12 * 60 * 60 * 1000L

        /** The first four bytes of a txid in its usual hex form. */
        fun startOf(txid: String): Int = txid.take(Int.SIZE_BYTES * 2).toLong(radix = 16).toInt()
    }
}
