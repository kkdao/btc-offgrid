package com.github.jvsena42.mandacaru.domain.offgrid

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Cuts a signed transaction into radio sized [OffgridMessage.TxPart]s. */
object TxChunker {

    /** Largest transaction the radio link carries. */
    const val MAX_TX_BYTES = 4096

    /**
     * Room for one btc-offgrid message in a Meshtastic private direct message, which other
     * people's radios can relay. To be confirmed on a real radio.
     */
    const val MESH_MESSAGE_BYTES = 219

    /** Room for one message on a private channel between two radios. To be confirmed too. */
    const val DIRECT_MESSAGE_BYTES = 231

    /** First four bytes of the SHA-256 of [rawTx]. */
    fun sessionIdOf(rawTx: ByteArray): Int =
        ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(rawTx)).int

    /**
     * @param maxMessageBytes room for one whole message, header included.
     * @param network the [OffgridNetwork] code every part carries.
     * @throws IllegalArgumentException when the transaction is empty, larger than
     * [MAX_TX_BYTES] or would need more than [OffgridCodec.MAX_PARTS] parts.
     */
    fun split(
        rawTx: ByteArray,
        maxMessageBytes: Int,
        attempt: Int = 0,
        network: Int = OffgridNetwork.BITCOIN.code,
    ): List<OffgridMessage.TxPart> {
        require(rawTx.isNotEmpty()) { "Empty transaction" }
        require(rawTx.size <= MAX_TX_BYTES) { "Transaction larger than $MAX_TX_BYTES bytes" }
        require(maxMessageBytes in (OffgridCodec.TX_PART_HEADER_BYTES + 1)..OffgridCodec.MAX_MESSAGE_BYTES) {
            "Invalid message size"
        }
        val partBytes = maxMessageBytes - OffgridCodec.TX_PART_HEADER_BYTES
        val count = (rawTx.size + partBytes - 1) / partBytes
        require(count <= OffgridCodec.MAX_PARTS) { "Transaction needs too many parts" }
        val sessionId = sessionIdOf(rawTx)
        return List(count) { index ->
            val start = index * partBytes
            OffgridMessage.TxPart(
                sessionId = sessionId,
                index = index,
                count = count,
                data = rawTx.copyOfRange(start, minOf(start + partBytes, rawTx.size)),
                attempt = attempt,
                network = network,
            )
        }
    }
}
