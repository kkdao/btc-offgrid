package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Address
import org.bitcoindevkit.Amount
import org.bitcoindevkit.CreateTxException
import org.bitcoindevkit.FeeRate
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Network
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.TxBuilder
import org.bitcoindevkit.Wallet

/** What to send: [amountSats] null sends every coin, less the fee. */
data class SendRequest(val address: String, val amountSats: Long?, val feeRateSatPerVb: Long)

/** A transaction built for the signer, and what it does, for the screen to show before signing. */
data class BuiltSend(
    val psbtBase64: String,
    val inputs: List<BuiltInput>,
    val outputs: List<BuiltOutput>,
    val feeSats: Long,
    val feeRateSatPerVb: Long,
)

data class BuiltInput(val outpoint: String, val sats: Long)

data class BuiltOutput(val address: String, val sats: Long, val kind: OutputKind)

enum class OutputKind {
    /** Paid to someone else. */
    RECIPIENT,

    /** Back to this wallet's change path. */
    CHANGE,

    /** To one of this wallet's own receive addresses. */
    OWN_RECEIVE,
}

/** Why no transaction was built; each says what to change. */
sealed class SendRefusal(message: String) : Exception(message) {
    class AddressUnreadable : SendRefusal("This isn't a bitcoin address.")
    class AddressOtherNetwork : SendRefusal("This address is for another network than the one picked in Settings.")
    class FeeRateOutOfRange : SendRefusal("The fee rate must be at least 1 sat/vB.")
    class AmountTooSmall : SendRefusal("The amount is too small to send: the network won't relay an output this small.")
    class NotEnough(val availableSats: Long) :
        SendRefusal("Not enough coins: the wallet has $availableSats sats, less than this amount and its fee.")
    class NoCoins : SendRefusal("The wallet has no coins to send yet.")
    class Other(detail: String) : SendRefusal("Couldn't build the transaction: $detail")
}

/** Builds and describes transactions for one open wallet. Every failure is a [SendRefusal]. */
object OfflineSend {

    fun build(wallet: Wallet, network: Network, request: SendRequest): BuiltSend {
        checkNumbers(request)
        val script = parseAddress(request.address.trim(), network).use { it.scriptPubkey() }
        val availableSats = wallet.listUnspent().sumOf { it.txout.value.toSat() }.toLong()
        if (availableSats == 0L) throw SendRefusal.NoCoins()
        val feeRate = FeeRate.fromSatPerVb(request.feeRateSatPerVb.toULong())
        val base = TxBuilder().feeRate(feeRate)
        val builder = when (val amount = request.amountSats) {
            null -> base.drainWallet().drainTo(script)
            else -> base.addRecipient(script, Amount.fromSat(amount.toULong()))
        }
        val psbt = runCatching { builder.finish(wallet) }.getOrElse { e ->
            throw if (e is CreateTxException) e.toRefusal(availableSats) else e
        }
        return psbt.use { describe(it, wallet, network, request.feeRateSatPerVb) }
    }

    private fun checkNumbers(request: SendRequest) {
        if (request.feeRateSatPerVb < 1) throw SendRefusal.FeeRateOutOfRange()
        if (request.amountSats != null && request.amountSats <= 0) throw SendRefusal.AmountTooSmall()
    }

    fun describe(psbt: Psbt, wallet: Wallet, network: Network, feeRateSatPerVb: Long): BuiltSend {
        val tx = psbt.extractTxUncheckedFeeRate()
        return tx.use {
            val psbtInputs = psbt.input()
            val inputs = tx.input().mapIndexed { i, txIn ->
                val outpoint = txIn.previousOutput
                val sats = psbtInputs.getOrNull(i)?.let { input ->
                    input.witnessUtxo?.value?.toSat()
                        ?: input.nonWitnessUtxo?.output()?.getOrNull(outpoint.vout.toInt())?.value?.toSat()
                }?.toLong() ?: throw SendRefusal.Other("an input has no amount")
                BuiltInput("${outpoint.txid}:${outpoint.vout}", sats)
            }
            val outputs = tx.output().map { out ->
                val address = Address.fromScript(out.scriptPubkey, network).use { it.toString() }
                val kind = when (wallet.derivationOfSpk(out.scriptPubkey)?.keychain) {
                    KeychainKind.INTERNAL -> OutputKind.CHANGE
                    KeychainKind.EXTERNAL -> OutputKind.OWN_RECEIVE
                    null -> OutputKind.RECIPIENT
                }
                BuiltOutput(address, out.value.toSat().toLong(), kind)
            }
            BuiltSend(
                psbtBase64 = psbt.serialize(),
                inputs = inputs,
                outputs = outputs,
                feeSats = inputs.sumOf { it.sats } - outputs.sumOf { it.sats },
                feeRateSatPerVb = feeRateSatPerVb,
            )
        }
    }

    private fun parseAddress(text: String, network: Network): Address {
        val other = Network.entries.filter { it != network }
        return runCatching { Address(text, network) }.getOrElse {
            val forOther = other.any { n -> runCatching { Address(text, n).close() }.isSuccess }
            throw if (forOther) SendRefusal.AddressOtherNetwork() else SendRefusal.AddressUnreadable()
        }
    }

    // BDK reports too little as InsufficientFunds or as a coin selection error, depending on the path.
    private fun CreateTxException.toRefusal(availableSats: Long): SendRefusal = when (this) {
        is CreateTxException.InsufficientFunds, is CreateTxException.CoinSelection -> SendRefusal.NotEnough(availableSats)
        is CreateTxException.NoUtxosSelected -> SendRefusal.NoCoins()
        is CreateTxException.OutputBelowDustLimit -> SendRefusal.AmountTooSmall()
        else -> SendRefusal.Other(message ?: javaClass.simpleName)
    }
}
