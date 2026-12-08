package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Transaction

/**
 * Where a signed transaction differs from the one this phone built, in words; empty when it
 * is the same transaction with signatures added. Everything but the signatures must be equal:
 * the coins spent and their order, each output's script and amount and their order, the
 * version, the lock time and each input's sequence.
 */
object BuiltMatch {

    @OptIn(ExperimentalStdlibApi::class)
    fun differences(signedRawHex: String, built: BuiltSend): List<String> {
        val signed = runCatching { Transaction(signedRawHex.hexToByteArray()) }
            .getOrElse { return listOf(UNREADABLE) }
        val unsigned = Psbt(built.psbtBase64).use { it.extractTxUncheckedFeeRate() }
        return signed.use { s ->
            unsigned.use { u ->
                buildList {
                    if (outputs(s) != outputs(u)) add(OUTPUTS)
                    if (coins(s) != coins(u)) add(COINS)
                    if (s.version() != u.version() || s.lockTime() != u.lockTime() || sequences(s) != sequences(u)) {
                        add(TERMS)
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun outputs(tx: Transaction): List<Pair<String, ULong>> =
        tx.output().map { it.scriptPubkey.toBytes().toHexString() to it.value.toSat() }

    private fun coins(tx: Transaction): List<String> =
        tx.input().map { "${it.previousOutput.txid}:${it.previousOutput.vout}" }

    private fun sequences(tx: Transaction): List<UInt> = tx.input().map { it.sequence }

    private const val UNREADABLE = "It can't be read as a transaction."
    private const val OUTPUTS = "It pays other addresses or amounts."
    private const val COINS = "It spends other coins."
    private const val TERMS = "Its version, lock time or input sequence differs."
}
