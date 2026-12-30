package com.github.jvsena42.mandacaru.domain.offgrid

import java.nio.ByteBuffer

/** The bodies of [OffgridMessage.WatchAsk] and [OffgridMessage.WatchNews], after the header [OffgridCodec] writes and reads. */
internal object WatchCodec {
    private const val FIRST = 7
    private const val HASH_OFFSET = 8
    private const val COUNT_OFFSET = 40
    private const val KNOWN_OFFSET = 41
    private const val NEWS_NETWORK_OFFSET = 8
    private const val TXID_OFFSET = 9
    private const val SATS_OFFSET = 41
    private const val HASH_BYTES = OffgridCodec.TXID_BYTES
    private const val BYTE_MASK = 0xFF
    private const val MAX_SATS = 21_000_000L * 100_000_000L
    const val NEWS_BYTES = 49

    fun askBytes(ask: OffgridMessage.WatchAsk): Int = KNOWN_OFFSET + ask.known.size * Long.SIZE_BYTES + ask.waiting.size * Int.SIZE_BYTES

    fun encode(ask: OffgridMessage.WatchAsk, out: ByteBuffer): ByteArray {
        require(ask.network in 0..BYTE_MASK) { "Invalid network" }
        require(ask.scriptHash.size == HASH_BYTES) { "A script hash is $HASH_BYTES bytes" }
        require(ask.known.size <= OffgridMessage.WatchAsk.MAX_KNOWN) { "Too many known payments" }
        require(ask.waiting.size <= OffgridMessage.WatchAsk.MAX_WAITING) { "Too many waiting payments" }
        out.put(ask.network.toByte()).put(ask.scriptHash).put(ask.known.size.toByte())
        ask.known.forEach { out.putLong(it) }
        ask.waiting.forEach { out.putInt(it) }
        return out.array()
    }

    fun decodeAsk(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.WatchAsk? {
        if (bytes.size < KNOWN_OFFSET || sessionId != 0) return null
        val known = bytes[COUNT_OFFSET].toInt() and BYTE_MASK
        val rest = bytes.size - KNOWN_OFFSET - known * Long.SIZE_BYTES
        val waiting = rest / Int.SIZE_BYTES
        if (rest % Int.SIZE_BYTES != 0 || known > OffgridMessage.WatchAsk.MAX_KNOWN || waiting !in 0..OffgridMessage.WatchAsk.MAX_WAITING) return null
        val read = ByteBuffer.wrap(bytes, KNOWN_OFFSET, bytes.size - KNOWN_OFFSET)
        return OffgridMessage.WatchAsk(
            attempt = attempt,
            network = bytes[FIRST].toInt() and BYTE_MASK,
            scriptHash = bytes.copyOfRange(HASH_OFFSET, COUNT_OFFSET),
            known = List(known) { read.long },
            waiting = List(waiting) { read.int },
        )
    }

    fun encode(news: OffgridMessage.WatchNews, out: ByteBuffer): ByteArray {
        require(news.txid.size == HASH_BYTES) { "A txid is $HASH_BYTES bytes" }
        require(isValid(news.note, news.sats)) { "Invalid amount" }
        require(news.network in 0..BYTE_MASK) { "Invalid network" }
        return out.put(news.note.code.toByte()).put(news.network.toByte()).put(news.txid).putLong(news.sats).array()
    }

    fun decodeNews(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.WatchNews? {
        if (bytes.size != NEWS_BYTES) return null
        val note = WatchNote.fromCode(bytes[FIRST].toInt() and BYTE_MASK) ?: return null
        val sats = ByteBuffer.wrap(bytes).getLong(SATS_OFFSET)
        if (!isValid(note, sats)) return null
        val network = bytes[NEWS_NETWORK_OFFSET].toInt() and BYTE_MASK
        return OffgridMessage.WatchNews(sessionId, note, bytes.copyOfRange(TXID_OFFSET, SATS_OFFSET), sats, attempt, network)
    }

    private fun isValid(note: WatchNote, sats: Long): Boolean =
        if (note.isOfPayment && note != WatchNote.GONE) sats in 1..MAX_SATS else sats == 0L
}
