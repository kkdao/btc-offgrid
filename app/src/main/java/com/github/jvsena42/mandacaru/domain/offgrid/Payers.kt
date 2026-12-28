package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * The radios whose last send through this exit was a new payment, the longest ago first. In
 * memory only. While it is empty nothing is kept back from anybody, so an exit that uses no
 * bitcoin server, which can tell no new payment from an old one, gives every sender every place.
 * It keeps the last [max] of them, and none at all with zero.
 *
 * A coin counts once: the same payment from another radio, or another payment of the same coin
 * at a higher fee, earns no place. The last [maxCoins] coins that earned one are remembered.
 *
 * While [canPay] says no, because the owner switched the bitcoin server off, nobody can earn a
 * place, so none is kept for those who did before.
 */
class Payers(private val max: Int, private val maxCoins: Int = MAX_COINS, private val canPay: () -> Boolean = { true }) {
    private val radios = LinkedHashSet<RadioId>()
    private val coins = LinkedHashSet<String>()

    operator fun contains(sender: RadioId): Boolean = sender in radios && canPay()

    /** Whether some places are kept back from [sender] now: others paid, and it did not. */
    fun holdBack(sender: RadioId): Boolean = radios.isNotEmpty() && sender !in radios && canPay()

    /**
     * Notes how a send of [sender] ended: only a new payment, of coins that earned no place
     * yet, keeps places for its next one. [paid] is the coins of a new payment, else null.
     */
    fun note(sender: RadioId, paid: List<String>?) {
        radios.remove(sender)
        if (paid == null || max == 0 || paid.any { it in coins }) return
        coins.addAll(paid)
        while (coins.size > maxCoins) coins.remove(coins.first())
        if (radios.size >= max) radios.remove(radios.first())
        radios.add(sender)
    }

    private companion object {
        const val MAX_COINS = 1024
    }
}

/** Answers all senders share: [max] in any [windowMs], of which [kept] are for [payers] while there are any. */
class SharedAnswers(private val payers: Payers, private val max: Int, private val kept: Int, private val windowMs: Long) {
    private class Given(val atMs: Long, val toPayer: Boolean)

    private val given = ArrayDeque<Given>()

    /** How many of them [sender] can still get at [now]. */
    fun room(sender: RadioId, now: Long): Int {
        while (given.isNotEmpty() && now - given.first().atMs >= windowMs) given.removeFirst()
        val room = max - given.size
        return if (payers.holdBack(sender)) minOf(room, max - kept - given.count { !it.toPayer }) else room
    }

    fun note(sender: RadioId, now: Long) {
        given.addLast(Given(now, sender in payers))
    }
}
