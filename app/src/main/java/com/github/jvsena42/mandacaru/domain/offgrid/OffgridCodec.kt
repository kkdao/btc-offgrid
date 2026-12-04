package com.github.jvsena42.mandacaru.domain.offgrid

import java.nio.ByteBuffer

/**
 * Bytes on the air for an [OffgridMessage], sent on Meshtastic's private application port.
 *
 * Every message starts with one byte holding the format version (high half) and the message
 * type (low half), then the four byte session id.
 *
 * - Transaction part: part index, part count, then the piece of the transaction.
 * - Ask: nothing more.
 * - Result: a status byte. 0 is followed by the 32 byte txid; any other value is a
 *   [RelayError] code followed by a short UTF-8 text.
 *
 * Everything received over the radio is untrusted: [decode] returns null for anything that
 * is not exactly one well formed message, and never throws.
 */
object OffgridCodec {

    /** Largest payload one Meshtastic packet can carry. */
    const val MAX_MESSAGE_BYTES = 233

    /** Bytes in front of the transaction data in a [OffgridMessage.TxPart]. */
    const val TX_PART_HEADER_BYTES = 7

    const val MAX_PARTS = 32
    const val TXID_BYTES = 32
    const val MAX_DETAIL_BYTES = 120

    private const val VERSION = 1
    private const val TYPE_TX_PART = 1
    private const val TYPE_RESULT = 2
    private const val TYPE_ASK = 3

    private const val VERSION_SHIFT = 4
    private const val TYPE_MASK = 0x0F
    private const val BYTE_MASK = 0xFF
    private const val SESSION_ID_OFFSET = 1
    private const val INDEX_OFFSET = 5
    private const val COUNT_OFFSET = 6
    private const val STATUS_OFFSET = 5
    private const val HEADER_BYTES = 5
    private const val RESULT_HEADER_BYTES = 6
    private const val STATUS_SENT = 0

    fun encode(message: OffgridMessage): ByteArray = when (message) {
        is OffgridMessage.TxPart -> encodeTxPart(message)
        is OffgridMessage.Sent -> encodeSent(message)
        is OffgridMessage.Failed -> encodeFailed(message)
        is OffgridMessage.Ask -> header(TYPE_ASK, message.sessionId, HEADER_BYTES).array()
    }

    fun decode(bytes: ByteArray): OffgridMessage? {
        if (bytes.size !in HEADER_BYTES..MAX_MESSAGE_BYTES) return null
        val head = bytes[0].toInt() and BYTE_MASK
        if (head ushr VERSION_SHIFT != VERSION) return null
        val sessionId = ByteBuffer.wrap(bytes, SESSION_ID_OFFSET, Int.SIZE_BYTES).int
        return when (head and TYPE_MASK) {
            TYPE_TX_PART -> decodeTxPart(sessionId, bytes)
            TYPE_RESULT -> decodeResult(sessionId, bytes)
            TYPE_ASK -> OffgridMessage.Ask(sessionId).takeIf { bytes.size == HEADER_BYTES }
            else -> null
        }
    }

    private fun encodeTxPart(part: OffgridMessage.TxPart): ByteArray {
        require(part.count in 1..MAX_PARTS) { "Invalid part count" }
        require(part.index in 0 until part.count) { "Invalid part index" }
        require(part.data.isNotEmpty()) { "Empty part" }
        require(part.data.size <= MAX_MESSAGE_BYTES - TX_PART_HEADER_BYTES) { "Part too large" }
        return header(TYPE_TX_PART, part.sessionId, TX_PART_HEADER_BYTES + part.data.size)
            .put(part.index.toByte())
            .put(part.count.toByte())
            .put(part.data)
            .array()
    }

    private fun encodeSent(sent: OffgridMessage.Sent): ByteArray {
        require(sent.txid.size == TXID_BYTES) { "A txid is $TXID_BYTES bytes" }
        return header(TYPE_RESULT, sent.sessionId, RESULT_HEADER_BYTES + TXID_BYTES)
            .put(STATUS_SENT.toByte())
            .put(sent.txid)
            .array()
    }

    private fun encodeFailed(failed: OffgridMessage.Failed): ByteArray {
        val detail = cutToBytes(failed.detail, MAX_DETAIL_BYTES)
        return header(TYPE_RESULT, failed.sessionId, RESULT_HEADER_BYTES + detail.size)
            .put(failed.error.code.toByte())
            .put(detail)
            .array()
    }

    private fun header(type: Int, sessionId: Int, size: Int): ByteBuffer =
        ByteBuffer.allocate(size)
            .put(((VERSION shl VERSION_SHIFT) or type).toByte())
            .putInt(sessionId)

    /** UTF-8 bytes of the longest prefix of [text] that fits in [limit] bytes. */
    private fun cutToBytes(text: String, limit: Int): ByteArray {
        var end = text.length
        var bytes = text.toByteArray(Charsets.UTF_8)
        while (bytes.size > limit) {
            end = text.offsetByCodePoints(end, -1)
            bytes = text.substring(0, end).toByteArray(Charsets.UTF_8)
        }
        return bytes
    }

    private fun decodeTxPart(sessionId: Int, bytes: ByteArray): OffgridMessage.TxPart? {
        if (bytes.size <= TX_PART_HEADER_BYTES) return null
        val index = bytes[INDEX_OFFSET].toInt() and BYTE_MASK
        val count = bytes[COUNT_OFFSET].toInt() and BYTE_MASK
        if (count !in 1..MAX_PARTS || index >= count) return null
        return OffgridMessage.TxPart(
            sessionId = sessionId,
            index = index,
            count = count,
            data = bytes.copyOfRange(TX_PART_HEADER_BYTES, bytes.size),
        )
    }

    private fun decodeResult(sessionId: Int, bytes: ByteArray): OffgridMessage? {
        if (bytes.size < RESULT_HEADER_BYTES) return null
        val status = bytes[STATUS_OFFSET].toInt() and BYTE_MASK
        val rest = bytes.copyOfRange(RESULT_HEADER_BYTES, bytes.size)
        if (status == STATUS_SENT) {
            return if (rest.size == TXID_BYTES) OffgridMessage.Sent(sessionId, rest) else null
        }
        if (rest.size > MAX_DETAIL_BYTES) return null
        val detail = String(rest, Charsets.UTF_8).filterNot { it.isISOControl() }
        return OffgridMessage.Failed(sessionId, RelayError.fromCode(status), detail)
    }
}
