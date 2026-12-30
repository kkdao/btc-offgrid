package com.github.jvsena42.mandacaru.domain.offgrid

import java.nio.ByteBuffer

/**
 * Bytes on the air for an [OffgridMessage], sent on Meshtastic's private application port.
 *
 * Every message starts with one byte holding the format version (high half) and the message
 * type (low half), then the four byte session id and the two byte attempt.
 *
 * - Transaction part: part index, part count, network code, then the piece of the transaction.
 * - Ask: the network code.
 * - Status ask: nothing more. Status: the network code of the exit's running node, 0 for none.
 * - Fee rates: the network code, then the fast, half hour, hour and minimum rates in tenths of
 *   a sat/vB (four bytes each), then their age in seconds (two bytes). Builds before this one
 *   drop the type unread.
 * - Confirm ask: the network code and the 32 byte txid. Confirmation: a [TxState] code, the
 *   block height (four bytes, 0 unless confirmed), the 32 byte txid.
 * - Checked: one [CheckNote] code, beside the first Sent of a transaction. Builds before
 *   this one drop the type unread.
 * - Result: a status byte. 0 is followed by the 32 byte txid; any other value is a
 *   [RelayError] code followed by a short UTF-8 text.
 * - Open: the part count and the network code. It exists only stamped.
 * - Watch ask: the network code, the 32 byte hash of a script, then four bytes for each payment
 *   already known. It exists only stamped. Watch news: a [WatchNote] code, the 32 byte txid and
 *   the amount in sats (eight bytes). Proof part: laid out as a transaction part. Builds before
 *   these drop them unread.
 *
 * A stamped ask is an open, ask, status ask, confirm ask or watch ask with format version 3 in its first
 * byte and eight more bytes at its end: the sender's clock in seconds since 1970 (four bytes)
 * and the stamp's number (four bytes). See [Stamps]. A build that reads version 2 only drops it.
 *
 * Everything received over the radio is untrusted: [decode] returns null for anything that
 * is not exactly one well formed message, and never throws.
 */
object OffgridCodec {

    /** Largest payload one Meshtastic packet can carry. */
    const val MAX_MESSAGE_BYTES = 233

    /** Bytes in front of the transaction data in a [OffgridMessage.TxPart]. */
    const val TX_PART_HEADER_BYTES = 10

    const val MAX_PARTS = 32
    const val TXID_BYTES = 32
    const val MAX_DETAIL_BYTES = 120

    /** Attempts are 0 until this, exclusive. */
    const val ATTEMPTS = 0x10000

    /** 2 since the attempt and network were added: a build that reads version 1 drops these. */
    private const val VERSION = 2

    /** The same messages with a stamp at the end: a build that reads version 2 only drops these. */
    private const val STAMPED_VERSION = 3

    /** The clock and the number of a stamp. */
    const val STAMP_BYTES = 8
    private const val TYPE_OPEN = 10
    private const val OPEN_BYTES = 9
    private const val OPEN_COUNT_OFFSET = 7
    private const val OPEN_NETWORK_OFFSET = 8
    private const val UNSIGNED_INT_MASK = 0xFFFFFFFFL
    private const val TYPE_TX_PART = 1
    private const val TYPE_RESULT = 2
    private const val TYPE_ASK = 3
    private const val TYPE_STATUS_ASK = 4
    private const val TYPE_STATUS = 5
    private const val STATUS_BYTES = 8
    private const val TYPE_FEE_RATES = 6
    private const val FEE_RATES_BYTES = 26
    private const val FEE_RATES_FIRST_RATE_OFFSET = 8
    private const val FEE_RATES_AGE_OFFSET = 24
    private const val FEE_RATE_COUNT = 4
    private const val TYPE_CHECKED = 7
    private const val CHECKED_BYTES = 8
    private const val TYPE_CONFIRM_ASK = 8
    private const val CONFIRM_ASK_BYTES = 40
    private const val CONFIRM_ASK_TXID_OFFSET = 8
    private const val TYPE_CONFIRMATION = 9
    private const val CONFIRMATION_BYTES = 44
    private const val CONFIRMATION_HEIGHT_OFFSET = 8
    private const val CONFIRMATION_TXID_OFFSET = 12

    private const val TYPE_WATCH_ASK = 11
    private const val WATCH_ASK_HASH_OFFSET = 8
    private const val WATCH_ASK_KNOWN_OFFSET = 40
    private const val TYPE_WATCH_NEWS = 12
    private const val WATCH_NEWS_BYTES = 48
    private const val WATCH_NEWS_TXID_OFFSET = 8
    private const val WATCH_NEWS_SATS_OFFSET = 40
    private const val TYPE_PROOF_PART = 13
    private const val MAX_SATS = 21_000_000L * 100_000_000L

    private const val VERSION_SHIFT = 4
    private const val TYPE_MASK = 0x0F
    private const val BYTE_MASK = 0xFF
    private const val SESSION_ID_OFFSET = 1
    private const val ATTEMPT_OFFSET = 5
    private const val INDEX_OFFSET = 7
    private const val COUNT_OFFSET = 8
    private const val NETWORK_OFFSET = 9
    private const val STATUS_OFFSET = 7
    private const val HEADER_BYTES = 7
    private const val ASK_NETWORK_OFFSET = 7
    private const val ASK_BYTES = 8
    private const val RESULT_HEADER_BYTES = 8
    private const val SHORT_MASK = 0xFFFF
    private const val STATUS_SENT = 0

    /** The asks a stamp can be on. */
    private val STAMPED_TYPES = setOf(TYPE_OPEN, TYPE_ASK, TYPE_STATUS_ASK, TYPE_CONFIRM_ASK, TYPE_WATCH_ASK)

    /** Those that say nothing without one. */
    private val ONLY_STAMPED = setOf(TYPE_OPEN, TYPE_WATCH_ASK)

    fun encode(message: OffgridMessage): ByteArray = when (message) {
        is OffgridMessage.TxPart -> encodePart(TYPE_TX_PART, message)
        is OffgridMessage.ProofPart -> encodePart(TYPE_PROOF_PART, message.part)
        is OffgridMessage.WatchNews -> encodeWatchNews(message)
        is OffgridMessage.Sent -> encodeSent(message)
        is OffgridMessage.Failed -> encodeFailed(message)
        is OffgridMessage.Ask -> encodeAsk(message)
        is OffgridMessage.StatusAsk -> header(TYPE_STATUS_ASK, 0, message.attempt, HEADER_BYTES).array()
        is OffgridMessage.Status -> {
            require(message.network in 0..BYTE_MASK) { "Invalid network" }
            header(TYPE_STATUS, 0, message.attempt, STATUS_BYTES).put(message.network.toByte()).array()
        }
        is OffgridMessage.FeeRates -> encodeFeeRates(message)
        is OffgridMessage.Checked ->
            header(TYPE_CHECKED, message.sessionId, message.attempt, CHECKED_BYTES).put(message.note.code.toByte()).array()
        is OffgridMessage.ConfirmAsk -> {
            require(message.network in 0..BYTE_MASK) { "Invalid network" }
            require(message.txid.size == TXID_BYTES) { "A txid is $TXID_BYTES bytes" }
            header(TYPE_CONFIRM_ASK, 0, message.attempt, CONFIRM_ASK_BYTES).put(message.network.toByte()).put(message.txid).array()
        }
        is OffgridMessage.Confirmation -> encodeConfirmation(message)
        is OffgridMessage.Open, is OffgridMessage.WatchAsk -> throw IllegalArgumentException("It is only sent stamped")
        is OffgridMessage.Stamped ->
            stampedBody(message.ask, message.stamp.time) + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(message.stamp.nonce).array()
    }

    /**
     * A stamped [ask] up to and with its [time]: the bytes its stamp is worked out over. The
     * stamp's number follows them on the air.
     */
    fun stampedBody(ask: OffgridMessage, time: Long): ByteArray {
        require(time in 0..OffgridMessage.Stamp.MAX_TIME) { "Invalid time" }
        val plain = when (ask) {
            is OffgridMessage.Open -> encodeOpen(ask)
            is OffgridMessage.WatchAsk -> encodeWatchAsk(ask)
            is OffgridMessage.Ask, is OffgridMessage.StatusAsk, is OffgridMessage.ConfirmAsk -> encode(ask)
            else -> throw IllegalArgumentException("Only an ask carries a stamp")
        }
        plain[0] = ((STAMPED_VERSION shl VERSION_SHIFT) or (plain[0].toInt() and TYPE_MASK)).toByte()
        return plain + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(time.toInt()).array()
    }

    private fun encodeOpen(open: OffgridMessage.Open): ByteArray {
        require(open.count in 1..MAX_PARTS) { "Invalid part count" }
        require(open.network in 0..BYTE_MASK) { "Invalid network" }
        return header(TYPE_OPEN, open.sessionId, open.attempt, OPEN_BYTES).put(open.count.toByte()).put(open.network.toByte()).array()
    }

    private fun decodeOpen(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.Open? {
        if (bytes.size != OPEN_BYTES) return null
        val count = bytes[OPEN_COUNT_OFFSET].toInt() and BYTE_MASK
        if (count !in 1..MAX_PARTS) return null
        return OffgridMessage.Open(sessionId, count, attempt, bytes[OPEN_NETWORK_OFFSET].toInt() and BYTE_MASK)
    }

    /** The ask in [bytes] and its stamp. Whether the stamp counts is for [StampGate] to say. */
    private fun decodeStamped(type: Int, bytes: ByteArray): OffgridMessage.Stamped? {
        if (type !in STAMPED_TYPES || bytes.size < HEADER_BYTES + STAMP_BYTES) return null
        val ask = decodePlain(type, bytes.copyOf(bytes.size - STAMP_BYTES)) ?: return null
        val stamp = ByteBuffer.wrap(bytes, bytes.size - STAMP_BYTES, STAMP_BYTES)
        return OffgridMessage.Stamped(ask, OffgridMessage.Stamp(stamp.int.toLong() and UNSIGNED_INT_MASK, stamp.int))
    }

    private fun encodeWatchAsk(ask: OffgridMessage.WatchAsk): ByteArray {
        require(ask.network in 0..BYTE_MASK) { "Invalid network" }
        require(ask.scriptHash.size == TXID_BYTES) { "A script hash is $TXID_BYTES bytes" }
        require(ask.known.size <= OffgridMessage.WatchAsk.MAX_KNOWN) { "Too many known payments" }
        val out = header(TYPE_WATCH_ASK, 0, ask.attempt, WATCH_ASK_KNOWN_OFFSET + ask.known.size * Int.SIZE_BYTES)
            .put(ask.network.toByte())
            .put(ask.scriptHash)
        ask.known.forEach { out.putInt(it) }
        return out.array()
    }

    private fun decodeWatchAsk(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.WatchAsk? {
        val knownBytes = bytes.size - WATCH_ASK_KNOWN_OFFSET
        val fits = knownBytes in 0..OffgridMessage.WatchAsk.MAX_KNOWN * Int.SIZE_BYTES && knownBytes % Int.SIZE_BYTES == 0
        if (!fits || sessionId != 0) return null
        val read = ByteBuffer.wrap(bytes, WATCH_ASK_KNOWN_OFFSET, knownBytes)
        return OffgridMessage.WatchAsk(
            attempt = attempt,
            network = bytes[ASK_NETWORK_OFFSET].toInt() and BYTE_MASK,
            scriptHash = bytes.copyOfRange(WATCH_ASK_HASH_OFFSET, WATCH_ASK_KNOWN_OFFSET),
            known = List(knownBytes / Int.SIZE_BYTES) { read.int },
        )
    }

    private fun encodeWatchNews(news: OffgridMessage.WatchNews): ByteArray {
        require(news.txid.size == TXID_BYTES) { "A txid is $TXID_BYTES bytes" }
        require(validNews(news.note, news.sats)) { "Invalid amount" }
        return header(TYPE_WATCH_NEWS, news.sessionId, news.attempt, WATCH_NEWS_BYTES)
            .put(news.note.code.toByte())
            .put(news.txid)
            .putLong(news.sats)
            .array()
    }

    private fun validNews(note: WatchNote, sats: Long): Boolean = if (note.isOfPayment) sats in 1..MAX_SATS else sats == 0L

    private fun decodeWatchNews(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.WatchNews? {
        if (bytes.size != WATCH_NEWS_BYTES) return null
        val note = WatchNote.fromCode(bytes[STATUS_OFFSET].toInt() and BYTE_MASK) ?: return null
        val sats = ByteBuffer.wrap(bytes).getLong(WATCH_NEWS_SATS_OFFSET)
        if (!validNews(note, sats)) return null
        return OffgridMessage.WatchNews(sessionId, note, bytes.copyOfRange(WATCH_NEWS_TXID_OFFSET, WATCH_NEWS_SATS_OFFSET), sats, attempt)
    }

    private fun encodeConfirmation(message: OffgridMessage.Confirmation): ByteArray {
        require(message.txid.size == TXID_BYTES) { "A txid is $TXID_BYTES bytes" }
        require(validHeight(message.state, message.height)) { "Invalid height" }
        return header(TYPE_CONFIRMATION, 0, message.attempt, CONFIRMATION_BYTES)
            .put(message.state.code.toByte())
            .putInt(message.height)
            .put(message.txid)
            .array()
    }

    private fun decodeConfirmAsk(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.ConfirmAsk? {
        if (bytes.size != CONFIRM_ASK_BYTES || sessionId != 0) return null
        val network = bytes[ASK_NETWORK_OFFSET].toInt() and BYTE_MASK
        return OffgridMessage.ConfirmAsk(attempt, network, bytes.copyOfRange(CONFIRM_ASK_TXID_OFFSET, bytes.size))
    }

    private fun decodeChecked(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.Checked? {
        if (bytes.size != CHECKED_BYTES) return null
        return CheckNote.fromCode(bytes[STATUS_OFFSET].toInt() and BYTE_MASK)?.let { OffgridMessage.Checked(sessionId, it, attempt) }
    }

    private fun validHeight(state: TxState, height: Int): Boolean =
        if (state == TxState.CONFIRMED) height in 0..OffgridMessage.Confirmation.MAX_HEIGHT else height == 0

    private fun decodeConfirmation(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.Confirmation? {
        if (bytes.size != CONFIRMATION_BYTES || sessionId != 0) return null
        val state = TxState.fromCode(bytes[STATUS_OFFSET].toInt() and BYTE_MASK) ?: return null
        val height = ByteBuffer.wrap(bytes).getInt(CONFIRMATION_HEIGHT_OFFSET)
        if (!validHeight(state, height)) return null
        return OffgridMessage.Confirmation(attempt, bytes.copyOfRange(CONFIRMATION_TXID_OFFSET, bytes.size), state, height)
    }

    fun decode(bytes: ByteArray): OffgridMessage? {
        if (bytes.size !in HEADER_BYTES..MAX_MESSAGE_BYTES) return null
        val head = bytes[0].toInt() and BYTE_MASK
        val type = head and TYPE_MASK
        return when (head ushr VERSION_SHIFT) {
            // These say nothing without a stamp: they are read only inside one.
            VERSION -> if (type in ONLY_STAMPED) null else decodePlain(type, bytes)
            STAMPED_VERSION -> decodeStamped(type, bytes)
            else -> null
        }
    }

    /** The message of [type] in [bytes], whatever version their first byte names. */
    private fun decodePlain(type: Int, bytes: ByteArray): OffgridMessage? {
        val sessionId = ByteBuffer.wrap(bytes, SESSION_ID_OFFSET, Int.SIZE_BYTES).int
        val attempt = ByteBuffer.wrap(bytes, ATTEMPT_OFFSET, Short.SIZE_BYTES).short.toInt() and SHORT_MASK
        return when (type) {
            TYPE_TX_PART -> decodeTxPart(sessionId, attempt, bytes)
            TYPE_RESULT -> decodeResult(sessionId, attempt, bytes)
            TYPE_ASK -> if (bytes.size == ASK_BYTES) {
                OffgridMessage.Ask(sessionId, attempt, bytes[ASK_NETWORK_OFFSET].toInt() and BYTE_MASK)
            } else {
                null
            }
            TYPE_STATUS_ASK -> OffgridMessage.StatusAsk(attempt).takeIf { bytes.size == HEADER_BYTES && sessionId == 0 }
            TYPE_STATUS -> if (bytes.size == STATUS_BYTES && sessionId == 0) {
                OffgridMessage.Status(attempt, bytes[ASK_NETWORK_OFFSET].toInt() and BYTE_MASK)
            } else {
                null
            }
            TYPE_FEE_RATES -> decodeFeeRates(sessionId, attempt, bytes)
            TYPE_CONFIRM_ASK -> decodeConfirmAsk(sessionId, attempt, bytes)
            TYPE_CONFIRMATION -> decodeConfirmation(sessionId, attempt, bytes)
            TYPE_CHECKED -> decodeChecked(sessionId, attempt, bytes)
            TYPE_OPEN -> decodeOpen(sessionId, attempt, bytes)
            TYPE_WATCH_ASK -> decodeWatchAsk(sessionId, attempt, bytes)
            TYPE_WATCH_NEWS -> decodeWatchNews(sessionId, attempt, bytes)
            TYPE_PROOF_PART -> decodeTxPart(sessionId, attempt, bytes)?.let { OffgridMessage.ProofPart(it) }
            else -> null
        }
    }

    private fun encodePart(type: Int, part: OffgridMessage.TxPart): ByteArray {
        require(part.count in 1..MAX_PARTS) { "Invalid part count" }
        require(part.index in 0 until part.count) { "Invalid part index" }
        require(part.data.isNotEmpty()) { "Empty part" }
        require(part.network in 0..BYTE_MASK) { "Invalid network" }
        require(part.data.size <= MAX_MESSAGE_BYTES - TX_PART_HEADER_BYTES) { "Part too large" }
        return header(type, part.sessionId, part.attempt, TX_PART_HEADER_BYTES + part.data.size)
            .put(part.index.toByte())
            .put(part.count.toByte())
            .put(part.network.toByte())
            .put(part.data)
            .array()
    }

    private fun encodeFeeRates(rates: OffgridMessage.FeeRates): ByteArray {
        require(rates.network in 0..BYTE_MASK) { "Invalid network" }
        val all = listOf(rates.fastTenths, rates.halfHourTenths, rates.hourTenths, rates.minimumTenths)
        require(all.all { it in 1..OffgridMessage.FeeRates.MAX_RATE_TENTHS }) { "Invalid fee rate" }
        require(rates.ageSeconds in 0..OffgridMessage.FeeRates.MAX_AGE_SECONDS) { "Invalid age" }
        val buffer = header(TYPE_FEE_RATES, 0, rates.attempt, FEE_RATES_BYTES).put(rates.network.toByte())
        all.forEach { buffer.putInt(it) }
        return buffer.putShort(rates.ageSeconds.toShort()).array()
    }

    private fun decodeFeeRates(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.FeeRates? {
        if (bytes.size != FEE_RATES_BYTES || sessionId != 0) return null
        val buffer = ByteBuffer.wrap(bytes)
        val rates = List(FEE_RATE_COUNT) { buffer.getInt(FEE_RATES_FIRST_RATE_OFFSET + it * Int.SIZE_BYTES) }
        if (rates.any { it !in 1..OffgridMessage.FeeRates.MAX_RATE_TENTHS }) return null
        return OffgridMessage.FeeRates(
            attempt = attempt,
            network = bytes[ASK_NETWORK_OFFSET].toInt() and BYTE_MASK,
            fastTenths = rates[0],
            halfHourTenths = rates[1],
            hourTenths = rates[2],
            minimumTenths = rates[3],
            ageSeconds = buffer.getShort(FEE_RATES_AGE_OFFSET).toInt() and SHORT_MASK,
        )
    }

    private fun encodeAsk(ask: OffgridMessage.Ask): ByteArray {
        require(ask.network in 0..BYTE_MASK) { "Invalid network" }
        return header(TYPE_ASK, ask.sessionId, ask.attempt, ASK_BYTES).put(ask.network.toByte()).array()
    }

    private fun encodeSent(sent: OffgridMessage.Sent): ByteArray {
        require(sent.txid.size == TXID_BYTES) { "A txid is $TXID_BYTES bytes" }
        return header(TYPE_RESULT, sent.sessionId, sent.attempt, RESULT_HEADER_BYTES + TXID_BYTES)
            .put(STATUS_SENT.toByte())
            .put(sent.txid)
            .array()
    }

    private fun encodeFailed(failed: OffgridMessage.Failed): ByteArray {
        val detail = cutToBytes(failed.detail, MAX_DETAIL_BYTES)
        return header(TYPE_RESULT, failed.sessionId, failed.attempt, RESULT_HEADER_BYTES + detail.size)
            .put(failed.error.code.toByte())
            .put(detail)
            .array()
    }

    private fun header(type: Int, sessionId: Int, attempt: Int, size: Int): ByteBuffer {
        require(attempt in 0 until ATTEMPTS) { "Invalid attempt" }
        return ByteBuffer.allocate(size)
            .put(((VERSION shl VERSION_SHIFT) or type).toByte())
            .putInt(sessionId)
            .putShort(attempt.toShort())
    }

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

    private fun decodeTxPart(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage.TxPart? {
        if (bytes.size <= TX_PART_HEADER_BYTES) return null
        val index = bytes[INDEX_OFFSET].toInt() and BYTE_MASK
        val count = bytes[COUNT_OFFSET].toInt() and BYTE_MASK
        if (count !in 1..MAX_PARTS || index >= count) return null
        return OffgridMessage.TxPart(
            sessionId = sessionId,
            index = index,
            count = count,
            data = bytes.copyOfRange(TX_PART_HEADER_BYTES, bytes.size),
            attempt = attempt,
            network = bytes[NETWORK_OFFSET].toInt() and BYTE_MASK,
        )
    }

    private fun decodeResult(sessionId: Int, attempt: Int, bytes: ByteArray): OffgridMessage? {
        if (bytes.size < RESULT_HEADER_BYTES) return null
        val status = bytes[STATUS_OFFSET].toInt() and BYTE_MASK
        val rest = bytes.copyOfRange(RESULT_HEADER_BYTES, bytes.size)
        if (status == STATUS_SENT) {
            return if (rest.size == TXID_BYTES) OffgridMessage.Sent(sessionId, rest, attempt) else null
        }
        if (rest.size > MAX_DETAIL_BYTES) return null
        val detail = String(rest, Charsets.UTF_8).filterNot { it.isISOControl() }
        return OffgridMessage.Failed(sessionId, RelayError.fromCode(status), detail, attempt)
    }
}
