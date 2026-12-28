package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/**
 * The work a sender does for one ask, so an exit can ignore radios that did none. A radio id
 * costs nothing to make up; a stamp costs its sender about a million hashes on average, an
 * estimated second on a phone, and the exit two hashes to check.
 *
 * The first hash, the seed, is SHA-256 over a fixed tag, the exit's radio id, the sender's
 * radio id and every byte of the stamped ask up to and with its time. The second is SHA-256
 * over the seed and the stamp's number, and has to start with [BITS] zero bits. So a stamp is
 * good for one ask, from one radio, to one exit, near one time, and for nothing else.
 */
object Stamps {

    /**
     * How many zero bits a stamp's hash starts with: about a million tries. One more bit
     * doubles the work for every honest phone and for a flood alike.
     */
    const val BITS = 20

    /**
     * How far a stamp's time may be from the exit's clock, either way, in seconds. A day: a
     * sender phone with no internet sets its clock by hand, and may have the wrong time zone.
     */
    const val MAX_CLOCK_GAP_S = 24 * 60 * 60L

    const val HASH_BYTES = 32
    private const val TAG = "btc-offgrid stamp 1"
    private const val BITS_PER_BYTE = 8
    private const val BYTE_MASK = 0xFF
    private const val INT_LEADING_BITS = Int.SIZE_BITS - BITS_PER_BYTE

    fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    /** The seed for a stamp on [ask] made at [time], from radio [sender] to the exit radio [exit]. */
    fun seed(exit: Long, sender: Long, ask: OffgridMessage, time: Long, digest: MessageDigest = sha256()): ByteArray {
        digest.update(TAG.toByteArray(Charsets.UTF_8))
        digest.update(ByteBuffer.allocate(2 * Int.SIZE_BYTES).putInt(exit.toInt()).putInt(sender.toInt()).array())
        return digest.digest(OffgridCodec.stampedBody(ask, time))
    }

    /** The hash that has to start with zero bits, for the stamp on [message]. */
    fun work(exit: Long, sender: Long, message: OffgridMessage.Stamped): ByteArray {
        val digest = sha256()
        digest.update(seed(exit, sender, message.ask, message.stamp.time, digest))
        return digest.digest(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(message.stamp.nonce).array())
    }

    /** How many zero bits [hash] starts with. */
    fun zeroBits(hash: ByteArray): Int {
        var bits = 0
        for (byte in hash) {
            val value = byte.toInt() and BYTE_MASK
            if (value != 0) return bits + Integer.numberOfLeadingZeros(value) - INT_LEADING_BITS
            bits += BITS_PER_BYTE
        }
        return bits
    }
}

/**
 * Makes stamps on a sender phone. The tries run in [context], off the main thread, and stop
 * when the caller is cancelled.
 */
class Stamper(
    private val bits: Int = Stamps.BITS,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val context: CoroutineContext = Dispatchers.Default,
) {
    /** [ask] with a stamp for the exit radio [exit], made by the radio [sender] now. */
    suspend fun stamp(exit: Long, sender: Long, ask: OffgridMessage): OffgridMessage.Stamped =
        withContext(context) { search(exit, sender, ask) { ensureActive() } }

    /** Tries numbers until one fits. [stillWanted] throws once the caller has gone. */
    private fun search(exit: Long, sender: Long, ask: OffgridMessage, stillWanted: () -> Unit): OffgridMessage.Stamped {
        val digest = Stamps.sha256()
        val hash = ByteArray(Stamps.HASH_BYTES)
        var time = (nowMs() / MS_PER_SECOND).coerceIn(0, OffgridMessage.Stamp.MAX_TIME)
        while (true) {
            val tried = Stamps.seed(exit, sender, ask, time, digest).copyOf(Stamps.HASH_BYTES + Int.SIZE_BYTES)
            val number = ByteBuffer.wrap(tried)
            var nonce = 0
            do {
                if (nonce and CANCEL_CHECK_MASK == 0) stillWanted()
                number.putInt(Stamps.HASH_BYTES, nonce)
                digest.update(tried)
                digest.digest(hash, 0, hash.size)
                if (Stamps.zeroBits(hash) >= bits) return OffgridMessage.Stamped(ask, OffgridMessage.Stamp(time, nonce))
                nonce++
            } while (nonce != 0)
            // Every number tried with no luck, which takes ages: the next second gives another seed.
            time = minOf(time + 1, OffgridMessage.Stamp.MAX_TIME)
        }
    }

    private companion object {
        const val MS_PER_SECOND = 1000L

        /** The caller is looked at every 1024 tries. */
        const val CANCEL_CHECK_MASK = 0x3FF
    }
}

/**
 * Decides on an exit whether a stamped ask is looked at. A stamp counts when it is for this
 * exit's own radio and the radio the ask came from, its time is within [Stamps.MAX_CLOCK_GAP_S]
 * of this phone's clock, its hash starts with enough zero bits, and it is not among the
 * stamps this gate remembers taking. That list is in memory and holds [MAX_USED]: a stamp
 * still inside its time counts once more after the app restarts, or after that many others.
 * A stamp that fails changes nothing here; [log] gets a line saying why, for the exit's owner.
 *
 * Not thread safe: call it from one coroutine, as [ExitRelay] is.
 */
class StampGate(
    /** The exit's own radio id, or null while no radio is connected: nothing is taken then. */
    private val ownId: () -> Long?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val bits: Int = Stamps.BITS,
    private val maxUsed: Int = MAX_USED,
    private val log: RadioLog? = null,
) {
    /** Stamps taken, oldest first: eight bytes of each one's hash, with its time. */
    private val used = LinkedHashMap<Long, Long>()

    /** Whether the stamp on [message], which came from the radio [sender], counts. One that does is used up. */
    fun admits(sender: Long, message: OffgridMessage.Stamped): Boolean {
        val exit = ownId() ?: return refused(sender, NO_RADIO)
        // The work first: only then is the time in the stamp one its sender really wrote.
        val hash = Stamps.work(exit, sender, message)
        if (Stamps.zeroBits(hash) < bits) return refused(sender, NOT_VALID)
        val now = nowMs() / MS_PER_SECOND
        if (abs(message.stamp.time - now) > Stamps.MAX_CLOCK_GAP_S) return refused(sender, WRONG_TIME)
        // The end of the hash: its start is the zero bits every stamp has.
        val id = ByteBuffer.wrap(hash).getLong(hash.size - Long.SIZE_BYTES)
        // One whose time has passed is refused by its time from here on, so it need not be kept.
        used.values.removeAll { now - it > Stamps.MAX_CLOCK_GAP_S }
        if (id in used) return refused(sender, USED)
        if (used.size >= maxUsed) used.remove(used.keys.first())
        used[id] = message.stamp.time
        return true
    }

    private fun refused(sender: Long, why: String): Boolean {
        log?.add("Exit: ignored an ask from ${radioIdText(sender)}, $why")
        return false
    }

    companion object {
        /**
         * How many taken stamps are remembered. To use one twice, 8192 others have to be sent
         * while it still counts. The first round of those costs their work, and a later round
         * of the same ones costs nothing, so this slows a repeat down and does not end it.
         */
        const val MAX_USED = 8192
        private const val MS_PER_SECOND = 1000L
        const val NO_RADIO = "this radio's own number is not known yet"
        const val NOT_VALID = "its stamp is not valid"
        const val WRONG_TIME = "its stamp is more than a day from this phone's clock. Check the date and time on both phones"
        const val USED = "its stamp was used before"
    }
}
