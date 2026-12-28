package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * The transactions this exit's node took or may have taken, by session id and network, so that
 * nobody who sends parts of one is told it was not sent. The last [max] are remembered, in
 * memory only: at ten sends a minute that is over six hours.
 */
class MaybeSent(private val max: Int = MAX) {
    private val seen = LinkedHashSet<Pair<Int, Int>>()

    fun has(sessionId: Int, network: Int): Boolean = Pair(sessionId, network) in seen

    /**
     * Runs [handOn], which hands the transaction to the node and gives its answer. It counts as
     * maybe sent from before the call, so one cut short leaves it so, and stops counting only
     * when the node surely did not take it and no earlier send of it may have been taken.
     */
    suspend fun during(sessionId: Int, network: Int, handOn: suspend () -> OffgridMessage): OffgridMessage {
        val key = Pair(sessionId, network)
        val isNew = !seen.remove(key)
        seen.add(key)
        if (seen.size > max) seen.remove(seen.first())
        val answer = handOn()
        if (isNew && answer is OffgridMessage.Failed && answer.error != RelayError.OUTCOME_UNKNOWN) seen.remove(key)
        return answer
    }

    private companion object {
        const val MAX = 4096
    }
}
