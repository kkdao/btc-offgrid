package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorType
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.TxIn

/**
 * Where a signed transaction differs from the one this phone built, in words; empty when it
 * is the same transaction with signatures added. Everything but the signatures must be equal:
 * the coins spent and their order, each output's script and amount and their order, the
 * version, the lock time and each input's sequence. Each input must also carry a signature for
 * [wallet]'s kind of script that is valid for the coin it spends ([SignatureCheck]): the node
 * that gets it may not check, and a send recorded here must be one the network takes.
 */
object BuiltMatch {

    @OptIn(ExperimentalStdlibApi::class)
    fun differences(signedRawHex: String, built: BuiltSend, wallet: SpendableDescriptor): List<String> {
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
                    val type = runCatching { Descriptor(wallet.text, wallet.network.kind()).use { it.descType() } }.getOrNull()
                    when {
                        !s.input().all { looksSigned(it, type) } -> add(UNSIGNED)
                        !s.input().all { signsAll(it, type) } -> add(NOT_ALL)
                        isEmpty() && !SignatureCheck.isValid(s, built.psbtBase64, type) -> add(NOT_VALID)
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

    // The unlocking data a single key input of [type] has once signed: its shape, not its maths.
    private fun looksSigned(input: TxIn, type: DescriptorType?): Boolean {
        val scriptSig = input.scriptSig.toBytes()
        val witness = input.witness
        return when (type) {
            DescriptorType.WPKH -> scriptSig.isEmpty() && isSegwitKeySpend(witness)
            DescriptorType.SH_WPKH -> isNestedRedeemScript(scriptSig) && isSegwitKeySpend(witness)
            DescriptorType.PKH -> witness.isEmpty() && isLegacyKeySpend(scriptSig)
            DescriptorType.TR -> scriptSig.isEmpty() && witness.size == 1 && witness[0].size in SCHNORR_SIG_SIZES
            else -> false
        }
    }

    /**
     * Whether the input's signature signs the whole transaction (SIGHASH_ALL, or Taproot's
     * default): any other kind leaves part of it open to change by whoever relays it.
     */
    internal fun signsAll(input: TxIn, type: DescriptorType?): Boolean {
        val sig = when (type) {
            DescriptorType.PKH -> input.scriptSig.toBytes().let { it.copyOfRange(1, 1 + (it[0].toInt() and BYTE_MASK)) }
            else -> input.witness.firstOrNull() ?: return false
        }
        return when {
            type == DescriptorType.TR && sig.size == SCHNORR_DEFAULT_SIZE -> true
            else -> sig.last().toInt() == SIGHASH_ALL
        }
    }

    private fun isSegwitKeySpend(witness: List<ByteArray>): Boolean =
        witness.size == 2 && witness[0].size in ECDSA_SIG_SIZES && witness[1].size == PUBKEY_SIZE

    // One push of 0 <20 byte key hash>.
    private fun isNestedRedeemScript(scriptSig: ByteArray): Boolean =
        scriptSig.size == NESTED_SCRIPT_SIG_SIZE && scriptSig[0].toInt() == NESTED_PUSH &&
            scriptSig[1].toInt() == 0 && scriptSig[2].toInt() == KEY_HASH_SIZE

    // <signature> <33 byte public key>, each a direct push.
    private fun isLegacyKeySpend(scriptSig: ByteArray): Boolean {
        if (scriptSig.isEmpty()) return false
        val sigSize = scriptSig[0].toInt() and BYTE_MASK
        return sigSize in ECDSA_SIG_SIZES && scriptSig.size == 1 + sigSize + 1 + PUBKEY_SIZE &&
            scriptSig[1 + sigSize].toInt() == PUBKEY_SIZE
    }

    private val ECDSA_SIG_SIZES = 9..73
    private val SCHNORR_SIG_SIZES = 64..65
    private const val PUBKEY_SIZE = 33
    private const val KEY_HASH_SIZE = 20
    private const val NESTED_PUSH = 22
    private const val NESTED_SCRIPT_SIG_SIZE = 23
    private const val BYTE_MASK = 0xff
    private const val SIGHASH_ALL = 0x01
    private const val SCHNORR_DEFAULT_SIZE = 64

    private const val UNREADABLE = "It can't be read as a transaction."
    private const val OUTPUTS = "It pays other addresses or amounts."
    private const val COINS = "It spends other coins."
    private const val TERMS = "Its version, lock time or input sequence differs."
    private const val UNSIGNED = "Not every coin it spends is signed."
    private const val NOT_ALL = "A signature in it doesn't sign the whole transaction."
    private const val NOT_VALID = "A signature in it isn't valid for the coin it spends."
}
