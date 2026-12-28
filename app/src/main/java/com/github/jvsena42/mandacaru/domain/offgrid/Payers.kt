package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * The radios whose last send through this exit was a new payment, the longest ago first. In
 * memory only. While it is empty nothing is kept back from anybody, so an exit that uses no
 * bitcoin server, which can tell no new payment from an old one, gives every sender every place.
 * It keeps the last [max] of them, and none at all with zero.
 */
class Payers(private val max: Int) {
    private val radios = LinkedHashSet<Long>()

    operator fun contains(sender: Long): Boolean = sender in radios

    /** Whether some places are kept back from [sender] now: others paid, and it did not. */
    fun holdBack(sender: Long): Boolean = radios.isNotEmpty() && sender !in radios

    /** Notes how a send of [sender] ended: only a new payment keeps places for its next one. */
    fun note(sender: Long, isNewPayment: Boolean) {
        radios.remove(sender)
        if (!isNewPayment || max == 0) return
        if (radios.size >= max) radios.remove(radios.first())
        radios.add(sender)
    }
}

/** Answers all senders share: [max] in any [windowMs], of which [kept] are for [payers] while there are any. */
class SharedAnswers(private val payers: Payers, private val max: Int, private val kept: Int, private val windowMs: Long) {
    private class Given(val atMs: Long, val toPayer: Boolean)

    private val given = ArrayDeque<Given>()

    /** How many of them [sender] can still get at [now]. */
    fun room(sender: Long, now: Long): Int {
        while (given.isNotEmpty() && now - given.first().atMs >= windowMs) given.removeFirst()
        val room = max - given.size
        return if (payers.holdBack(sender)) minOf(room, max - kept - given.count { !it.toPayer }) else room
    }

    fun note(sender: Long, now: Long) {
        given.addLast(Given(now, sender in payers))
    }
}
