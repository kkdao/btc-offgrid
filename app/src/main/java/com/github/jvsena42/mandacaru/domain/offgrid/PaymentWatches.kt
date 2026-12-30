package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * The addresses an exit watches for the receivers that asked. In memory only: a receiver asks
 * again within the hour, so one lost here comes back. A stranger can fill it, so it holds
 * [MAX_WATCHES], [MAX_PER_SENDER] of one radio. When full, one nobody asked about for
 * [QUIET_MS] makes room; if all are still asked about, a new one gets no answer.
 */
@OptIn(ExperimentalStdlibApi::class)
class PaymentWatches(private val nowMs: () -> Long) {

    class Watch(val sender: RadioId, val network: OffgridNetwork, val scriptHash: ByteArray) {
        /** The start of the hash: what the exit's messages name the address by. */
        val sessionId: Int = ByteBuffer.wrap(scriptHash).int

        @Volatile var attempt = 0
        @Volatile var askedMs = 0L

        /** When to ask the server about it next; 0 for at once. */
        @Volatile var dueMs = 0L

        /** No look before this, also when it is asked about again: its list is long or can't be read. */
        @Volatile var restMs = 0L

        /** How often in a row the server gave no list for it. */
        @Volatile var failures = 0

        /** How many messages in a row the receiver did not confirm. */
        @Volatile var misses = 0

        /** How often the server gave no proof for a payment, so that one never keeps the others waiting. */
        val withoutProof = ConcurrentHashMap<String, Int>()

        /** The payments whose proof the receiver has, or was sent: [startOf] each txid. */
        val proved: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        /** Those of [proved] the receiver itself named, the last [MAX_CONFIRMED]. Read and changed under the list's lock. */
        internal val confirmed = LinkedHashSet<Long>()

        /** The last look got no proof because the hour's data was used up. */
        @Volatile var isHeld = false

        /** The payments known to be too large for the radio: they are not fetched again to say so once more. */
        val tooLarge: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * The payments the receiver shows as not final yet, in hex: the whole txid of one this exit
         * listed, and only what [markOf] gives of one the receiver named. A sender can make two
         * transactions with the same mark, so the whole one is compared wherever it is known.
         */
        val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Whether the receiver shows [txid] as not final yet. Kept whole from then on. */
        fun shows(txid: String): Boolean {
            if (seen.remove(markOf(txid))) seen.add(txid)
            return txid in seen
        }

        /** Its answer is on its way to the receiver, and nothing else goes before that. */
        @Volatile internal var isAnswering = false

        /** Why this exit can't watch it, null when it can. */
        @Volatile var trouble: WatchNote? = null

        /** What the receiver was last told of that. */
        @Volatile var toldTrouble: WatchNote? = null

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
        if (network != null && !add(sender, network, ask, isAnswering = true)) return null
        val note = if (network == null) WatchNote.NO_SERVER else troubleOf(sender, network, ask) ?: WatchNote.WATCHING
        return OffgridMessage.WatchNews(ByteBuffer.wrap(ask.scriptHash).int, note, attempt = ask.attempt, network = ask.network)
    }

    /** The sending of the answer to [ask] ended, whether it arrived or not. Its address is looked up now, if no newer ask came. */
    fun answered(sender: RadioId, ask: OffgridMessage.WatchAsk) {
        synchronized(lock) {
            watches.filter { it.sender == sender && it.attempt == ask.attempt && it.scriptHash.contentEquals(ask.scriptHash) }
                .forEach { it.isAnswering = false }
        }
        asked.trySend(Unit)
    }

    /** Watches what [ask] from [sender] names, from now on. False when there is no room for it. */
    fun add(sender: RadioId, network: OffgridNetwork, ask: OffgridMessage.WatchAsk, isAnswering: Boolean = false): Boolean {
        synchronized(lock) {
            dropOld()
            val old = watches.firstOrNull { it.isFor(sender, network, ask.scriptHash) }
            if (old == null && !makeRoom(sender)) return false
            val watch = old ?: Watch(sender, network, ask.scriptHash)
            watches.remove(watch)
            // What it named, now or before, is what it has. The rest is sent again, also when the
            // radio confirmed it: the phone behind it may have lost it. With fewer than fit in an
            // ask it named all it has.
            if (ask.known.size < OffgridMessage.WatchAsk.MAX_KNOWN) watch.confirmed.clear()
            watch.confirmed.removeAll(ask.known.toSet())
            watch.confirmed.addAll(ask.known)
            while (watch.confirmed.size > MAX_CONFIRMED) watch.confirmed.remove(watch.confirmed.first())
            watch.proved.retainAll(watch.confirmed)
            watch.proved.addAll(watch.confirmed)
            // It names all it shows as not final: one this exit forgot, or never heard of, can be gone.
            val named = ask.waiting.map { it.toHexString() }.toSet()
            watch.seen.retainAll { markOf(it) in named }
            watch.seen.addAll(named - watch.seen.map(::markOf).toSet())
            watch.attempt = ask.attempt
            watch.isAnswering = isAnswering
            watch.askedMs = nowMs()
            synchronized(watch) { watch.dueMs = 0 }
            // The answer to this ask says it.
            watch.toldTrouble = watch.trouble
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
        val now = nowMs()
        watches.filter { maxOf(it.dueMs, it.restMs) <= now && (!it.isAnswering || now - it.askedMs >= ANSWER_MS) }
    }

    private fun troubleOf(sender: RadioId, network: OffgridNetwork, ask: OffgridMessage.WatchAsk): WatchNote? =
        synchronized(lock) { watches.firstOrNull { it.isFor(sender, network, ask.scriptHash) }?.toldTrouble }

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
        private const val MAX_CONFIRMED = 500

        /** Far longer than a receiver leaves between two asks. */
        const val KEEP_MS = 2 * 60 * 60 * 1000L

        /** The longest an answer is waited for before the address is looked up all the same. */
        private const val ANSWER_MS = 3 * 60 * 1000L

        /**
         * The first eight bytes of a txid in its usual hex form. Only who makes both of two
         * transactions can make them alike here, and then hides the second of its own two.
         */
        fun startOf(txid: String): Long = txid.take(Long.SIZE_BYTES * 2).hexToLong()

        /** The first four bytes of a txid, in hex: how the receiver names one that is not final yet. */
        fun markOf(txid: String): String = txid.take(Int.SIZE_BYTES * 2)
    }
}
