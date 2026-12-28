package com.github.jvsena42.mandacaru.domain.offgrid

/** The last [max] things added, in memory only. One added again counts as the newest. */
class LastAdded<T>(private val max: Int) {
    private val items = LinkedHashSet<T>()

    operator fun contains(item: T): Boolean = item in items

    fun add(item: T) {
        items.remove(item)
        items.add(item)
        if (items.size > max) items.remove(items.first())
    }
}

/**
 * The last [max] transactions this exit's node took or may have taken, by session id and
 * network. The last part of a send nobody opened is not answered "not sent" for one of them.
 * At ten sends a minute that is over six hours.
 */
class MaybeSent(max: Int = MAX) {
    private val sent = LastAdded<Pair<Int, Int>>(max)

    fun has(sessionId: Int, network: Int): Boolean = Pair(sessionId, network) in sent

    /**
     * Runs [handOn], which hands the transaction to the node and gives its answer. The
     * transaction is noted unless the node surely did not take it, so also when the call is cut
     * short. A sure refusal changes nothing: an earlier send of it may still have been taken.
     */
    suspend fun during(sessionId: Int, network: Int, handOn: suspend () -> OffgridMessage): OffgridMessage {
        var isRefused = false
        try {
            return handOn().also { isRefused = it is OffgridMessage.Failed && it.error != RelayError.OUTCOME_UNKNOWN }
        } finally {
            if (!isRefused) sent.add(Pair(sessionId, network))
        }
    }

    private companion object {
        const val MAX = 4096
    }
}
