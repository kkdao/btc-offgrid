package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * Joins a transaction sent as plain direct text messages from any Meshtastic app, for people
 * with no btc-offgrid on their phone. The first message starts with the network's name, then
 * the transaction's hex; later messages carry more hex. Each sender has one transaction being
 * joined at a time, and it is complete once [isWhole] reads it as one transaction (or a PSBT,
 * so the exit can say to finish it first).
 *
 * The network word is what tells the exit which network the sender meant: the hex alone does
 * not prove it, so a message without one is never taken.
 */
class TextJoiner(
    private val nowMs: () -> Long,
    private val isWhole: (ByteArray) -> Boolean,
) {
    sealed interface Outcome {
        /** The first part of a transaction for [network]; more may follow. */
        data class Started(val network: OffgridNetwork) : Outcome

        /** A later part; still not a whole transaction. */
        data object Waiting : Outcome

        data class Complete(val network: OffgridNetwork, val rawTx: ByteArray) : Outcome

        /** Nothing was taken; [why] is what the sender is told. */
        data class Refused(val why: String) : Outcome
    }

    private class Joining(val network: OffgridNetwork, val startedMs: Long) {
        val hex = StringBuilder()
    }

    /** Keyed by the sender's radio id, oldest first. */
    private val joining = LinkedHashMap<RadioId, Joining>()

    @OptIn(ExperimentalStdlibApi::class)
    fun accept(sender: RadioId, text: String): Outcome {
        val now = nowMs()
        joining.entries.removeAll { now - it.value.startedMs >= KEEP_MS }
        val words = text.trim().lowercase().split(Regex("\\s+"), limit = 2)
        val named = NETWORK_WORDS[words.first()]
        val started = named != null
        val hexText = (if (started) words.getOrElse(1) { "" } else text).filterNot { it.isWhitespace() }.lowercase()
        if (hexText.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            if (started) joining.remove(sender)
            return Outcome.Refused(if (started) ONLY_HEX else START_WITH_NETWORK)
        }
        val entry = if (started) {
            joining.remove(sender)
            Joining(named!!, now).also { joining[sender] = it }
        } else {
            joining[sender] ?: return Outcome.Refused(START_WITH_NETWORK)
        }
        entry.hex.append(hexText)
        if (entry.hex.length > MAX_HEX_CHARS) {
            joining.remove(sender)
            return Outcome.Refused(TOO_LONG)
        }
        while (joining.size > MAX_SENDERS) joining.remove(joining.keys.first())
        val bytes = entry.hex.takeIf { it.length % 2 == 0 && it.isNotEmpty() }?.toString()?.hexToByteArray()
        if (bytes != null && isWhole(bytes)) {
            joining.remove(sender)
            return Outcome.Complete(entry.network, bytes)
        }
        return if (started) Outcome.Started(entry.network) else Outcome.Waiting
    }

    companion object {
        /** A transaction being joined is dropped after this, counted from its first message. */
        const val KEEP_MS = 10 * 60 * 1000L
        const val MAX_HEX_CHARS = TxChunker.MAX_TX_BYTES * 2
        const val MAX_SENDERS = 8

        const val START_WITH_NETWORK = "Start with the network and a space, then the transaction's hex, like: signet 0200…"
        const val ONLY_HEX = "After the network, send only the signed transaction's hex."
        const val TOO_LONG = "That is longer than a transaction this exit takes. Start again."

        private val NETWORK_WORDS = mapOf(
            "bitcoin" to OffgridNetwork.BITCOIN,
            "mainnet" to OffgridNetwork.BITCOIN,
            "testnet" to OffgridNetwork.TESTNET,
            "testnet3" to OffgridNetwork.TESTNET,
            "testnet4" to OffgridNetwork.TESTNET4,
            "signet" to OffgridNetwork.SIGNET,
            "regtest" to OffgridNetwork.REGTEST,
        )
    }
}
