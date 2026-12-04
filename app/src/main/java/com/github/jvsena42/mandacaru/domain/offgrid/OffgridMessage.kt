package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * What two btc-offgrid phones say to each other over the radio. Every message fits in one
 * radio packet; a transaction that does not fit is cut into several [TxPart]s.
 */
sealed interface OffgridMessage {

    /**
     * Names the transaction a message belongs to: the first four bytes of the SHA-256 of
     * the raw transaction (see [TxChunker.sessionIdOf]), so the joined parts can be checked
     * against it.
     */
    val sessionId: Int

    /**
     * Names one press of Send: the sender picks it at random and every part, ask and answer of
     * that press carries it. Parts of different presses are never joined, and an answer is
     * matched to the press it answers, not only to the transaction.
     */
    val attempt: Int

    /** One piece of a signed transaction, sender to exit. */
    class TxPart(
        override val sessionId: Int,
        val index: Int,
        val count: Int,
        val data: ByteArray,
        override val attempt: Int = 0,
    ) : OffgridMessage

    /**
     * Sender to exit, when no answer came: "what did you answer for this transaction?". Never
     * a new submission, so an exit that has forgotten its answer says nothing.
     */
    class Ask(override val sessionId: Int, override val attempt: Int = 0) : OffgridMessage

    /** The exit's answer: it handed the transaction to its node, which returned [txid]. */
    class Sent(override val sessionId: Int, val txid: ByteArray, override val attempt: Int = 0) : OffgridMessage

    /** The exit's answer: the transaction was not broadcast. */
    class Failed(
        override val sessionId: Int,
        val error: RelayError,
        val detail: String,
        override val attempt: Int = 0,
    ) : OffgridMessage
}

/** Why an exit did not broadcast a transaction. The code is what travels over the radio. */
enum class RelayError(val code: Int) {
    NOT_A_TRANSACTION(1),
    NOT_FULLY_SIGNED(2),
    REJECTED_BY_NODE(3),
    NODE_NOT_READY(4),
    TOO_MANY_REQUESTS(5),

    /** The exit asked its node and cannot tell whether the node took the transaction. */
    OUTCOME_UNKNOWN(6),
    UNKNOWN(255),
    ;

    companion object {
        fun fromCode(code: Int): RelayError = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}
