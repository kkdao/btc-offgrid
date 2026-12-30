package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * What the exit asks a bitcoin server before it hands a transaction to its own node. The server
 * only tests: the exit's node stays the only thing that broadcasts. Everything a server says is
 * untrusted, so the exit acts on two kinds of answer only and never shows the server's words.
 */
interface ExitWeb {
    /** False once the owner switched the server off: no transaction is tested then. */
    val isSwitchedOn: Boolean get() = true

    /**
     * Bitcoin Core's testmempoolaccept for [rawHex] on [network], or null when no server is
     * used (switched off, regtest) or it gave no readable answer.
     */
    suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer?

    /**
     * Whether the server knows transaction [txidHex] on [network], and in which block;
     * [TxLookup.NoServer] when no server is used for [network], null when it gave no readable
     * answer, which includes "not found".
     */
    suspend fun txState(network: OffgridNetwork, txidHex: String): TxLookup? = null

    /**
     * The payments the server knows to the script with [scriptHash] on [network];
     * [PaymentsLookup.NoServer] when no server is used for [network], null when it gave no
     * readable answer. What long answers bring is counted for [receiver], who asked.
     */
    suspend fun payments(network: OffgridNetwork, scriptHash: ByteArray, receiver: RadioId): PaymentsLookup? = null

    /** The proof that [payment] is in a block, with every block it needs; null when the server gave none. */
    suspend fun proof(network: OffgridNetwork, payment: FoundPayment, receiver: RadioId): ProofLookup? = null
}

/** A payment as the server tells it. [blocks] counts the one it is in and those after it, 0 while it waits. */
data class FoundPayment(val txid: String, val sats: Long, val blocks: Int = 0, val height: Int = 0) {
    val isFinal: Boolean get() = blocks >= blocksNeeded(sats)
}

sealed interface PaymentsLookup {
    /** [isWhole] is false when the server may know more payments than it listed. [bytes] is how long its answer was. */
    data class Found(val payments: List<FoundPayment>, val isWhole: Boolean = true, val bytes: Int = 0) : PaymentsLookup

    /** The answer was longer than what is read of one. */
    data object TooLong : PaymentsLookup

    data object NoServer : PaymentsLookup

    /** The server is there, but its list did not come or can't be read. */
    data object Unread : PaymentsLookup

    /** Not asked: this hour's long answers are used up, for this receiver or for all. */
    data object UsedUp : PaymentsLookup
}

sealed interface ProofLookup {
    class Ready(val bytes: ByteArray) : ProofLookup

    /** The transaction is larger than what this app reads or sends by radio. */
    data object TooLarge : ProofLookup

    /** Not asked: this hour's long answers are used up, for this receiver or for all. */
    data object UsedUp : ProofLookup
}

/** What a server said about a transaction: waiting for a block, or in block [height]. */
sealed interface TxLookup {
    data object Waiting : TxLookup

    data class Confirmed(val height: Int) : TxLookup

    /** No server is used for this network: switched off, regtest, or an own server for another. */
    data object NoServer : TxLookup
}

sealed interface TestAnswer {
    data object Allowed : TestAnswer

    /** [reason] is the server's reject reason as it came: read, never shown. */
    data class Refused(val reason: String) : TestAnswer
}

/** Fee rates the exit fetched for [network], in tenths of a sat/vB, at [fetchedAtMs]. */
data class FetchedFeeRates(
    val network: OffgridNetwork,
    val fastTenths: Int,
    val halfHourTenths: Int,
    val hourTenths: Int,
    val minimumTenths: Int,
    val fetchedAtMs: Long,
)

/** What one server answer means for the transaction. */
sealed interface CheckVerdict {
    /** Nothing goes to the node. [phrase] is the fixed text the sender gets. */
    data class Stop(val phrase: String) : CheckVerdict

    /** Handed to the node as today. [note] is the fixed text for the exit's sent list, "" for none. */
    data class GoOn(val note: String) : CheckVerdict
}

object ServerCheck {
    const val ABSURD_FEE = "Fee is absurdly high"
    const val BAD_SCRIPT = "A signature or script is wrong"
    const val NOT_CHECKED = "not checked"
    const val FEE_TOO_LOW = "fee too low"
    const val ALREADY_KNOWN = "already known"
    const val CONFLICT = "conflict"
    const val MISSING_COINS = "not checked, missing coins"
    const val NON_STANDARD = "non-standard"
    const val NOT_FINAL = "not final"
    const val OTHER = "refused for another reason"

    /** Bitcoin Core's fee rate cap the exit sends with every test: 0.10 BTC/kvB, 10,000 sat/vB. */
    const val MAX_FEE_RATE_BTC_PER_KVB = "0.10"

    /**
     * Only an absurd fee and a failed script stop a broadcast. Core up to 29 names a consensus
     * script failure, a bad signature among them, `mandatory-script-verify-flag-failed` and a
     * policy one `non-mandatory-...`. Core 30 tests with standard flags only, so in a test both
     * read `mempool-script-verify-flag-failed` and cannot be told apart: both stop.
     */
    fun verdict(answer: TestAnswer?): CheckVerdict {
        val reason = (answer as? TestAnswer.Refused)?.reason?.trim()?.lowercase()
        return when {
            answer == null -> CheckVerdict.GoOn(NOT_CHECKED)
            reason == null -> CheckVerdict.GoOn("")
            reason == "max-fee-exceeded" -> CheckVerdict.Stop(ABSURD_FEE)
            STOP_PREFIXES.any { reason.startsWith(it) } -> CheckVerdict.Stop(BAD_SCRIPT)
            else -> CheckVerdict.GoOn(noteFor(reason))
        }
    }

    private fun noteFor(reason: String): String = when {
        reason == "txn-already-known" || reason == "txn-already-in-mempool" -> ALREADY_KNOWN
        reason == "missing-inputs" || reason == "bad-txns-inputs-missingorspent" -> MISSING_COINS
        reason.startsWith("non-final") || reason.startsWith("non-bip68-final") -> NOT_FINAL
        FEE_TOO_LOW_REASONS.any { reason.startsWith(it) } -> FEE_TOO_LOW
        CONFLICT_REASONS.any { reason.startsWith(it) } -> CONFLICT
        NON_STANDARD_HINTS.any { reason.contains(it) } -> NON_STANDARD
        else -> OTHER
    }

    private val STOP_PREFIXES = listOf(
        "mandatory-script-verify-flag-failed",
        "block-script-verify-flag-failed",
        "mempool-script-verify-flag-failed",
    )
    private val FEE_TOO_LOW_REASONS = listOf("min relay fee not met", "mempool min fee not met", "min-fee-not-met")
    private val CONFLICT_REASONS = listOf(
        "txn-mempool-conflict",
        "bad-txns-spends-conflicting-tx",
        "bip125-replacement-disallowed",
        "insufficient fee",
        "txn-same-nonwitness-data-in-mempool",
    )
    private val NON_STANDARD_HINTS = listOf("non-mandatory-script-verify-flag", "nonstandard", "dust", "tx-size", "scriptpubkey", "sigops")
}
