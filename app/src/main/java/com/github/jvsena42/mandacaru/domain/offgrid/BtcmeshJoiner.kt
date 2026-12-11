package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * Joins a transaction sent by a btcmesh client: plain text direct messages of the form
 * `BTC_TX|<session>|<n>/<total>|<hex>`, n counting from 1. Each sender has one session at a
 * time. What is replied follows btcmesh's own words, so its client reads the answers:
 * `BTC_CHUNK_ACK` after each part, then `BTC_ACK` or `BTC_NACK`.
 */
class BtcmeshJoiner(private val nowMs: () -> Long) {

    sealed interface Outcome {
        /** Part [index] of [total] of [session] taken; not complete yet. */
        data class Part(val session: String, val index: Int, val total: Int) : Outcome

        data class Complete(val session: String, val index: Int, val rawTx: ByteArray) : Outcome

        /** Not a part this exit takes; [session] is "" when it couldn't be read. */
        data class Refused(val session: String, val why: String) : Outcome
    }

    private class Joining(val session: String, val total: Int, val startedMs: Long) {
        val parts = HashMap<Int, String>()
    }

    private val joining = LinkedHashMap<Long, Joining>()

    @OptIn(ExperimentalStdlibApi::class)
    fun accept(sender: Long, text: String): Outcome {
        val now = nowMs()
        joining.entries.removeAll { now - it.value.startedMs >= TextJoiner.KEEP_MS }
        val fields = text.trim().removePrefix(PREFIX).split('|')
        val session = fields.getOrNull(0).orEmpty()
        if (fields.size != FIELDS || !SESSION.matches(session)) return Outcome.Refused("", "Malformed BTC_TX message.")
        val numbers = fields[1].split('/').mapNotNull { it.toIntOrNull() }
        val index = numbers.getOrNull(0) ?: 0
        val total = numbers.getOrNull(1) ?: 0
        val hex = fields[2].lowercase()
        val isHex = hex.isNotEmpty() && hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' }
        val isNumbered = numbers.size == 2 && total in 1..MAX_PARTS && index in 1..total
        if (!isNumbered || !isHex) {
            return Outcome.Refused(session, "Invalid chunk.")
        }
        val entry = joining[sender]?.takeIf { it.session == session && it.total == total }
            ?: Joining(session, total, now).also { joining[sender] = it }
        entry.parts[index] = hex
        if (entry.parts.values.sumOf { it.length } > TextJoiner.MAX_HEX_CHARS) {
            joining.remove(sender)
            return Outcome.Refused(session, "Transaction too large.")
        }
        while (joining.size > TextJoiner.MAX_SENDERS) joining.remove(joining.keys.first())
        if (entry.parts.size < total) return Outcome.Part(session, index, total)
        joining.remove(sender)
        val joined = (1..total).joinToString("") { entry.parts.getValue(it) }
        return Outcome.Complete(session, index, joined.hexToByteArray())
    }

    companion object {
        const val PREFIX = "BTC_TX|"
        private const val FIELDS = 3
        private const val MAX_PARTS = 64
        private val SESSION = Regex("[A-Za-z0-9_-]{1,40}")

        fun chunkAck(session: String, index: Int, total: Int): String {
            val next = if (index < total) "REQUEST_CHUNK|${index + 1}" else "ALL_CHUNKS_RECEIVED"
            return "BTC_CHUNK_ACK|$session|$index|OK|$next"
        }

        fun ack(session: String, txid: String) = "BTC_ACK|$session|SUCCESS|TXID:$txid"

        fun nack(session: String, why: String) = "BTC_NACK|$session|ERROR|${why.replace('|', ' ')}"
    }
}
