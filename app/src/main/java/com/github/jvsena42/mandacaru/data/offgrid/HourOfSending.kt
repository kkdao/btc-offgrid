package com.github.jvsena42.mandacaru.data.offgrid

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil

/**
 * Counts how long this phone's radio sent in the last hour, for regions that limit it. The radio
 * counts too, but an ESP32 one forgets it on every connection, and past its limit each of them
 * still sends all that waited in it at once. So a packet over the limit never goes to the radio.
 * The count is kept on the phone, also for the next start of the app.
 */
class HourOfSending(private val kept: ReticulumState, private val nowMs: () -> Long) {
    private val lock = Mutex()

    /** The milliseconds sent in each minute, null until they were read. */
    private var sent: Map<Long, Long>? = null

    /**
     * Whether a packet of [bytes] may be sent now with [settings]. It is counted then, also when
     * the radio does not take it after all. Throws when the count can't be read or kept: what is
     * not known to be allowed is not sent.
     */
    suspend fun take(bytes: Int, settings: RNodeSettings): Boolean = lock.withLock {
        if (settings.hourPercent >= RNodeSettings.NO_LIMIT) return true
        val known = sent ?: kept.sentMinutes()
        val minute = nowMs() / MS_PER_MINUTE
        val recent = recent(known, minute)
        val cost = airtimeMs(bytes, settings)
        val isAllowed = recent.values.sum() + cost <= allowedMs(settings)
        val next = if (isAllowed) recent + (minute to (recent[minute] ?: 0) + cost) else recent
        if (next != known) kept.setSentMinutes(next)
        sent = next
        isAllowed
    }

    /** Whether [packets] of the largest ones would still be allowed. Counts nothing, and throws when the count can't be read. */
    suspend fun hasRoomFor(packets: Int, settings: RNodeSettings): Boolean = lock.withLock {
        if (settings.hourPercent >= RNodeSettings.NO_LIMIT) return true
        val recent = recent(sent ?: kept.sentMinutes(), nowMs() / MS_PER_MINUTE)
        recent.values.sum() + packets * airtimeMs(RNode.MAX_PACKET, settings) <= allowedMs(settings)
    }

    /** What still counts at [minute]. A clock that was set back does not make what was sent go away. */
    private fun recent(known: Map<Long, Long>, minute: Long): Map<Long, Long> =
        known.entries.groupBy({ minOf(it.key, minute) }, { it.value }).mapValues { it.value.sum() }
            .filterKeys { minute - it <= MINUTES }

    private fun allowedMs(settings: RNodeSettings): Long = settings.hourPercent * MS_PER_HOUR / PERCENT

    companion object {
        private const val MS_PER_MINUTE = 60_000L
        private const val MS_PER_HOUR = 3_600_000L
        private const val PERCENT = 100

        /** An hour, and five minutes for what waits in the radio until the channel is free. */
        private const val MINUTES = 65

        // How RNode sends a packet: one frame, or two past this size, each with a byte in front.
        private const val FRAME = 254
        private const val HEADER = 1

        // From the data sheet of the SX1262, with the preamble RNode uses at these settings.
        private const val PREAMBLE_SYMBOLS = 18
        private const val SYNC_SYMBOLS = 4.25
        private const val HEADER_SYMBOLS = 8
        private const val CRC_AND_HEADER_BITS = 44
        private const val BITS = 8
        private const val BITS_PER_SPREADING = 4
        private const val MS = 1_000.0

        /** How long the radio sends for a packet of [bytes], for spreading factors from 7 on with symbols under 16 ms. */
        fun airtimeMs(bytes: Int, settings: RNodeSettings): Long {
            val frames = if (bytes <= FRAME) listOf(bytes) else listOf(FRAME, bytes - FRAME)
            val spreading = settings.spreadingFactor
            val symbols = frames.sumOf { size ->
                val bits = maxOf(BITS * (size + HEADER) + CRC_AND_HEADER_BITS - BITS_PER_SPREADING * spreading, 0)
                PREAMBLE_SYMBOLS + SYNC_SYMBOLS + HEADER_SYMBOLS + ceil(bits.toDouble() / (BITS_PER_SPREADING * spreading)) * settings.codingRate
            }
            return ceil(symbols * (1 shl spreading) / settings.bandwidthHz * MS).toLong()
        }
    }
}
