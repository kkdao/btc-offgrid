package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * The addresses an exit watches for the receivers that asked. In memory only: a receiver asks
 * again within the hour, so one lost here comes back. A stranger can fill it, so it holds
 * [MAX_WATCHES], [MAX_PER_SENDER] of one radio, and the one asked about longest ago goes first.
 */
class PaymentWatches(private val nowMs: () -> Long) {

    class Watch(val sender: RadioId, val network: OffgridNetwork, val scriptHash: ByteArray) {
        /** The start of the hash: what the exit's messages name the address by. */
        val sessionId: Int = ByteBuffer.wrap(scriptHash).int

        @Volatile var attempt = 0
        @Volatile var askedMs = 0L

        /** When to ask the server about it next. */
        @Volatile var dueMs = 0L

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

    /** Watches what [ask] from [sender] names from now on, or says that this exit can't. */
    fun answer(sender: RadioId, ask: OffgridMessage.WatchAsk, hasServer: Boolean): OffgridMessage.WatchNews {
        val network = OffgridNetwork.fromCode(ask.network)?.takeIf { hasServer }
        if (network != null) add(sender, network, ask)
        val note = if (network == null) WatchNote.NO_SERVER else WatchNote.WATCHING
        return OffgridMessage.WatchNews(ByteBuffer.wrap(ask.scriptHash).int, note, attempt = ask.attempt)
    }

    /** Watches what [ask] from [sender] names, from now on. */
    fun add(sender: RadioId, network: OffgridNetwork, ask: OffgridMessage.WatchAsk) {
        synchronized(lock) {
            dropOld()
            val watch = watches.firstOrNull { it.isFor(sender, network, ask.scriptHash) } ?: Watch(sender, network, ask.scriptHash)
            watches.remove(watch)
            if (watches.count { it.sender == sender } >= MAX_PER_SENDER) watches.remove(watches.first { it.sender == sender })
            if (watches.size >= MAX_WATCHES) watches.removeAt(0)
            // What it names is what it has: a proof that got lost on its side is sent again.
            watch.proved.retainAll(ask.known.toSet())
            watch.proved.addAll(ask.known)
            watch.attempt = ask.attempt
            watch.askedMs = nowMs()
            watch.dueMs = 0
            watch.isToldNoServer = false
            // Last asked, last to go.
            watches.add(watch)
        }
        asked.trySend(Unit)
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
        const val MAX_WATCHES = 16
        const val MAX_PER_SENDER = 3

        /** Far longer than a receiver leaves between two asks. */
        const val KEEP_MS = 12 * 60 * 60 * 1000L

        /** The first four bytes of a txid in its usual hex form. */
        fun startOf(txid: String): Int = txid.take(Int.SIZE_BYTES * 2).toLong(radix = 16).toInt()
    }
}
