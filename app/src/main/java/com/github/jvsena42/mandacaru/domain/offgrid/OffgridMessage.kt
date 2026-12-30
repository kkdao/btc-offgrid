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

    /**
     * One piece of a signed transaction, sender to exit. [network] is the [OffgridNetwork] code
     * of the network the sender means it for: a raw transaction does not say.
     */
    class TxPart(
        override val sessionId: Int,
        val index: Int,
        val count: Int,
        val data: ByteArray,
        override val attempt: Int = 0,
        val network: Int = OffgridNetwork.BITCOIN.code,
    ) : OffgridMessage

    /**
     * Sender to exit, when no answer came: "what did you answer for this transaction?". Never
     * a new submission, so an exit that has forgotten its answer says nothing. [network] is the
     * [OffgridNetwork] code the press named: an answer for another network is not its answer.
     */
    class Ask(
        override val sessionId: Int,
        override val attempt: Int = 0,
        val network: Int = OffgridNetwork.BITCOIN.code,
    ) : OffgridMessage

    /**
     * Sender to exit, before anything is signed: "which network does your node run?". Names
     * no transaction, so its [sessionId] is 0.
     */
    class StatusAsk(override val attempt: Int) : OffgridMessage {
        override val sessionId: Int get() = 0
    }

    /**
     * The exit's answer to [StatusAsk]: [network] is the [OffgridNetwork] code of the node
     * running on the exit phone, or [NO_NODE] when none runs.
     */
    class Status(override val attempt: Int, val network: Int) : OffgridMessage {
        override val sessionId: Int get() = 0

        companion object {
            const val NO_NODE = 0
        }
    }

    /**
     * Sent by the exit next to a [Status], when it has fee rates fetched in the last half hour:
     * the rates a bitcoin server gave for the exit's [network], in tenths of a sat/vB, and how
     * many seconds old they were when sent. Untrusted: the exit or its server can lie, so the
     * sender only ever offers them and caps what it offers.
     */
    class FeeRates(
        override val attempt: Int,
        val network: Int,
        val fastTenths: Int,
        val halfHourTenths: Int,
        val hourTenths: Int,
        val minimumTenths: Int,
        val ageSeconds: Int,
    ) : OffgridMessage {
        override val sessionId: Int get() = 0

        companion object {
            /** 10,000 sat/vB: Bitcoin Core's own default cap on a fee rate. */
            const val MAX_RATE_TENTHS = 100_000
            const val MAX_AGE_SECONDS = 0xFFFF
        }
    }

    /** A sender asks the exit whether transaction [txid] of [network] is in a block yet. */
    class ConfirmAsk(override val attempt: Int, val network: Int, val txid: ByteArray) : OffgridMessage {
        override val sessionId: Int get() = 0
    }

    /**
     * The exit's answer to a [ConfirmAsk]: what its server says about [txid]. [height] is the
     * block for [TxState.CONFIRMED], 0 otherwise. Builds before this one drop both types unread.
     */
    class Confirmation(override val attempt: Int, val txid: ByteArray, val state: TxState, val height: Int = 0) : OffgridMessage {
        override val sessionId: Int get() = 0

        companion object {
            /** Far above any real block height, so a reading past it is dropped as damaged. */
            const val MAX_HEIGHT = 100_000_000
        }
    }

    /**
     * Sender to exit, before the first part of a press: "[count] parts of this transaction
     * follow, meant for [network]". It travels inside a [Stamped], and an exit that asks for
     * stamps joins only the parts of a press opened this way. Builds before this one drop the
     * type unread and take the parts as they always did.
     */
    class Open(
        override val sessionId: Int,
        val count: Int,
        override val attempt: Int,
        val network: Int,
    ) : OffgridMessage

    /**
     * The work done for one ask, see [Stamps]: [time] is the sender's clock when it was made,
     * in seconds since 1970, and [nonce] the number that makes its hash start with zero bits.
     */
    class Stamp(val time: Long, val nonce: Int) {
        companion object {
            /** The time travels in four bytes. */
            const val MAX_TIME = 0xFFFFFFFFL
        }
    }

    /**
     * An ask with the [stamp] its sender made for it: an [Open], [Ask], [StatusAsk] or
     * [ConfirmAsk] or [WatchAsk], and nothing else. Builds before this one drop it unread.
     */
    class Stamped(val ask: OffgridMessage, val stamp: Stamp) : OffgridMessage {
        init {
            require(ask is Open || ask is Ask || ask is StatusAsk || ask is ConfirmAsk || ask is WatchAsk) { "Only an ask carries a stamp" }
        }

        override val sessionId: Int get() = ask.sessionId
        override val attempt: Int get() = ask.attempt
    }

    /**
     * A receiver asks the exit to watch one address of [network], named by the hash of its script
     * ([scriptHashOf]), and to say by itself when a payment to it shows up and when it is final.
     * [known] holds the first eight bytes of each payment whose proof this phone has, so an exit
     * that forgot them does not send those again. [waiting] holds the first four of each payment this
     * phone shows as not final yet, so any exit can say when one is gone.
     */
    class WatchAsk(
        override val attempt: Int,
        val network: Int,
        val scriptHash: ByteArray,
        val known: List<Long> = emptyList(),
        val waiting: List<Int> = emptyList(),
    ) : OffgridMessage {
        override val sessionId: Int get() = 0

        companion object {
            const val MAX_KNOWN = 8

            /** As many as a phone shows of one address, so that it names each of them. */
            const val MAX_WAITING = 16
        }
    }

    /**
     * What the exit says about an address watched on [network], whose hash starts with [sessionId]. It is the
     * exit's word and its server's: only a proof counts as paid. [txid] and [sats] are zero for a
     * [note] about no payment. For one that is gone [txid] can hold only its
     * first four bytes, when the exit knows no more of it.
     */
    class WatchNews(
        override val sessionId: Int,
        val note: WatchNote,
        val txid: ByteArray = ByteArray(OffgridCodec.TXID_BYTES),
        val sats: Long = 0,
        override val attempt: Int = 0,
        val network: Int = 0,
    ) : OffgridMessage

    /** One piece of a [PaymentProof] for a watched address, exit to receiver, cut like a [TxPart]. */
    class ProofPart(val part: TxPart) : OffgridMessage {
        override val sessionId: Int get() = part.sessionId
        override val attempt: Int get() = part.attempt
    }

    /** The exit's answer: it handed the transaction to its node, which returned [txid]. */
    class Sent(override val sessionId: Int, val txid: ByteArray, override val attempt: Int = 0) : OffgridMessage

    /**
     * Sent by the exit beside the first [Sent] of a transaction: what its server test said
     * about it. Builds before this one drop the type unread.
     */
    class Checked(override val sessionId: Int, val note: CheckNote, override val attempt: Int = 0) : OffgridMessage

    /** The exit's answer: the transaction was not broadcast. */
    class Failed(
        override val sessionId: Int,
        val error: RelayError,
        val detail: String,
        override val attempt: Int = 0,
    ) : OffgridMessage
}

/**
 * What the exit's server test said about a transaction it went on to send. The code is what
 * travels over the radio; [phrase] is the fixed text both phones show, never the server's.
 */
enum class CheckNote(val code: Int, val phrase: String) {
    CHECKED(0, ""),
    NOT_CHECKED(1, ServerCheck.NOT_CHECKED),
    ALREADY_KNOWN(2, ServerCheck.ALREADY_KNOWN),
    FEE_TOO_LOW(3, ServerCheck.FEE_TOO_LOW),
    CONFLICT(4, ServerCheck.CONFLICT),
    MISSING_COINS(5, ServerCheck.MISSING_COINS),
    NON_STANDARD(6, ServerCheck.NON_STANDARD),
    NOT_FINAL(7, ServerCheck.NOT_FINAL),
    OTHER(8, ServerCheck.OTHER),
    ;

    /** A server looks at the signatures last, so one that stopped at any of these may not have got there. */
    val isBeforeSignatures: Boolean
        get() = this == MISSING_COINS || this == FEE_TOO_LOW || this == CONFLICT || this == NON_STANDARD || this == NOT_FINAL || this == OTHER

    companion object {
        fun fromCode(code: Int): CheckNote? = entries.firstOrNull { it.code == code }

        /** The note for a phrase from [ServerCheck]; "" is checked, anything unknown is other. */
        fun fromPhrase(phrase: String): CheckNote = entries.firstOrNull { it.phrase == phrase } ?: OTHER
    }
}

/** What an exit's server says about a transaction. The code is what travels over the radio. */
enum class TxState(val code: Int) {
    /** Its server doesn't know it, or could not be asked. */
    UNKNOWN(0),
    WAITING(1),
    CONFIRMED(2),

    /** The exit uses no server: switched off, or regtest. */
    NO_SERVER(3),
    ;

    companion object {
        fun fromCode(code: Int): TxState? = entries.firstOrNull { it.code == code }
    }
}

/** What an exit says about an address it watches. The code is what travels over the radio. */
enum class WatchNote(val code: Int) {
    /** The answer to an ask: it is watched from now on. */
    WATCHING(0),

    /** A payment to it is known, and not final yet. */
    SEEN(1),

    /** A payment that was seen is not there any more: its sender may have replaced it. */
    GONE(2),

    /** The exit uses no server for this network, so it can't watch. */
    NO_SERVER(3),

    /** A payment is final, and its transaction is too large to prove by radio. */
    TOO_LARGE(4),

    /** The server lists too many payments to it to read, or gives no proof that holds. */
    UNABLE(5),

    /** The server gives no answer now, or the hour's data is used up: the exit goes on trying. */
    SERVER_AWAY(6),
    ;

    /** Whether it is about one payment. */
    val isOfPayment: Boolean get() = this == SEEN || this == GONE || this == TOO_LARGE

    companion object {
        fun fromCode(code: Int): WatchNote? = entries.firstOrNull { it.code == code }
    }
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

    /** The exit's node runs another bitcoin network than the sender meant; the detail names it. */
    WRONG_NETWORK(7),
    UNKNOWN(255),
    ;

    companion object {
        fun fromCode(code: Int): RelayError = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * A bitcoin network, by the name the app's network setting uses. The code is what travels over
 * the radio. A node with no UTXO set returns a txid even for a transaction of another network,
 * so the exit compares the network before handing anything on.
 */
enum class OffgridNetwork(val code: Int) {
    BITCOIN(1),
    SIGNET(2),
    TESTNET(3),
    REGTEST(4),
    TESTNET4(5),
    ;

    companion object {
        /** The network of a setting or running node name, or null for one this link does not know. */
        fun fromName(name: String?): OffgridNetwork? = entries.firstOrNull { it.name == name }

        /** The network of a code from the radio, or null for one this link does not know. */
        fun fromCode(code: Int): OffgridNetwork? = entries.firstOrNull { it.code == code }
    }
}
