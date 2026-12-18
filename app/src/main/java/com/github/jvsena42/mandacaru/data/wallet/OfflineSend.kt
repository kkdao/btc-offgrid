package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.BumpFeeTxBuilder
import org.bitcoindevkit.Txid
import org.bitcoindevkit.Address
import org.bitcoindevkit.ChainPosition
import org.bitcoindevkit.Amount
import org.bitcoindevkit.CreateTxException
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorType
import org.bitcoindevkit.FeeRate
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.LocalOutput
import org.bitcoindevkit.Network
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.TxBuilder
import org.bitcoindevkit.Wallet

/**
 * What to send: [amountSats] null sends every coin, less the fee. [feeRateTenths] is the fee
 * rate in tenths of a sat/vB, so 1 is 0.1 sat/vB, the lowest rate the network relays.
 * [payAgain]: the person was told an earlier send to [address] may still go through, and goes on.
 */
data class SendRequest(val address: String, val amountSats: Long?, val feeRateTenths: Long, val payAgain: Boolean = false)

/**
 * A transaction built for the signer, and what it does, for the screen to show before signing.
 * [feeRateSatPerVb] is [feeSats] over the size it will have once signed, at most.
 */
data class BuiltSend(
    val psbtBase64: String,
    val inputs: List<BuiltInput>,
    val outputs: List<BuiltOutput>,
    val feeSats: Long,
    val feeRateSatPerVb: Double,
    /** The txid of this wallet's waiting send this one replaces at a higher fee; null for a new send. */
    val replacesTxid: String? = null,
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
    class FeeRateOutOfRange : SendRefusal("The fee rate must be from 0.1 to 1,000,000 sat/vB.")
    class AmountTooSmall : SendRefusal("The amount is too small to send: the network won't relay an output this small.")
    class NotEnough(val availableSats: Long, withheldSats: Long = 0) :
        SendRefusal("Not enough coins: the wallet has $availableSats sats, less than this amount and its fee." + withheld(withheldSats))
    class NoCoins(withheldSats: Long = 0) : SendRefusal("The wallet has no coins to send yet." + withheld(withheldSats))

    private companion object {
        fun withheld(sats: Long): String =
            if (sats > 0) " $sats sats from unconfirmed spends of this wallet count once a block has those spends." else ""
    }
    class Other(detail: String) : SendRefusal("Couldn't build the transaction: $detail")
    class NotReplaceable : SendRefusal(
        "Only a send of this wallet that is still waiting for a block, and allows a higher fee, can be sped up.",
    )
    class BumpTooLow(lowestTenths: Long?) : SendRefusal(
        "This rate is too low to replace the waiting send: the network asks for about 1 sat/vB more than it paid." +
            (lowestTenths?.let { " Type ${tenthsText(it)} or more." } ?: ""),
    )
    class ChangeUnclear : SendRefusal(
        "This send pays more than one of the wallet's own change addresses, so speed it up can't tell its change apart.",
    )
    class LastMayStillGo : SendRefusal(
        "Your last send may still go through, and its coins can't be spent now, so a new one could pay twice." +
            " Read the coins again while online first.",
    )

    /** The earlier send [earlierTxid] to the same address, "" when its id isn't known, may still go through beside this one. */
    class MayPayTwice(val earlierTxid: String) : SendRefusal(
        "An earlier send to the same address may still go through, and this one would pay it again.",
    )
    class LastWent : SendRefusal(
        "An earlier send went out after all: it is in the recent transactions now. Look there before you pay the same person again.",
    )
    class OtherWalletNetwork : SendRefusal("This wallet is for another network than the one asked for.")
    class NothingToBump : SendRefusal(
        "The wallet can't pay this higher fee: the send has no change, or too little for it, and no other coin can be spent now.",
    )
}

/** Builds and describes transactions for one open wallet. Every failure is a [SendRefusal]. */
object OfflineSend {

    /**
     * Builds [request]. [tried] are the coins of each earlier send that may have gone out: the
     * new one spends at least one coin of each, so the network can take only one of them.
     */
    fun build(wallet: Wallet, network: Network, request: SendRequest, tried: List<List<String>> = emptyList()): BuiltSend {
        checkNetwork(wallet, network)
        checkNumbers(request)
        val script = parseAddress(request.address.trim(), network).use { it.scriptPubkey() }
        val (withheld, coins) = wallet.listUnspent().partition { awaitsBlock(wallet, it) }
        // Mined coins too young to spend are left out of the amount here as when picking coins.
        val (young, spendable) = coins.partition { isImmature(wallet, it) }
        val availableSats = spendable.sumOf { it.txout.value.toSat() }.toLong()
        val withheldSats = withheld.sumOf { it.txout.value.toSat() }.toLong()
        if (availableSats == 0L) throw SendRefusal.NoCoins(withheldSats)
        val feeRate = feeRateOf(request.feeRateTenths)
        val base = TxBuilder().feeRate(feeRate).unspendable((withheld + young).map { it.outpoint })
            .addUtxos(sharedCoins(stillOpen(wallet, tried), spendable))
        val builder = when (val amount = request.amountSats) {
            null -> base.drainWallet().drainTo(script)
            else -> base.addRecipient(script, Amount.fromSat(amount.toULong()))
        }
        val psbt = runCatching { builder.finish(wallet) }.getOrElse { e ->
            throw if (e is CreateTxException) e.toRefusal(availableSats, withheldSats) else e
        }
        return psbt.use { describe(it, wallet, network) }
    }

    /**
     * The send [txid] of this wallet again, at [feeRateTenths] tenths of a sat/vB: same coins and payments, the
     * higher fee taken from its change, or from more coins when the change is too small. Only a
     * send of this wallet with no block yet that signals it can be replaced; a coin a new build
     * would leave out for now (from another waiting send, or mined too recently) is never added.
     */
    fun bump(wallet: Wallet, network: Network, txid: String, feeRateTenths: Long): BuiltSend {
        checkNetwork(wallet, network)
        val id = checkBumpable(wallet, txid, feeRateTenths)
        val built = runCatching {
            BumpFeeTxBuilder(id, feeRateOf(feeRateTenths)).finish(wallet).use { psbt ->
                val refusal = when {
                    spendsHeldCoin(psbt, wallet) -> SendRefusal.NothingToBump()
                    !replacesFaithfully(psbt, wallet, txid) -> SendRefusal.Other("it would not match the waiting send")
                    else -> null
                }
                if (refusal != null) throw refusal
                describe(psbt, wallet, network).copy(replacesTxid = txid)
            }
        }
        return built.getOrElse { e -> throw bumpRefusal(e, lowestBumpTenths(wallet, txid)) }
    }

    /** The [tried] sends that can still go through: every coin they spend is still unspent in [wallet]. */
    fun stillOpen(wallet: Wallet, tried: List<List<String>>): List<List<String>> {
        if (tried.isEmpty()) return emptyList()
        val unspent = wallet.listUnspent().map { it.outpoint.key() }.toSet()
        return tried.filter { unspent.containsAll(it) }
    }

    private fun checkNetwork(wallet: Wallet, network: Network) {
        if (wallet.network() != network) throw SendRefusal.OtherWalletNetwork()
    }

    /**
     * Whether [psbt] replaces the waiting send [txid] of [wallet] as speed it up builds it: that
     * send can still be sped up ([canBump]); [psbt] spends every coin it spent, and any coin it
     * adds is one a block has; its payments (every output not to the wallet's change path) are
     * exactly the old ones, no more; it has at most one change output; and it pays a higher fee
     * rate and at least 1 sat/vB of its own size more in fee (BIP 125 rule 4).
     */
    fun replacesFaithfully(psbt: Psbt, wallet: Wallet, txid: String): Boolean {
        if (!canBump(wallet, txid)) return false
        val original = wallet.getTx(Txid.fromString(txid))?.transaction ?: return false
        val isChange = { out: org.bitcoindevkit.TxOut -> wallet.derivationOfSpk(out.scriptPubkey)?.keychain == KeychainKind.INTERNAL }
        // Every output not to the change path, as script and amount, in an order of their own.
        val payments = { tx: Transaction ->
            tx.output().filter { !isChange(it) }
                .map { it.scriptPubkey.toBytes().joinToString("") { b -> "%02x".format(b) } + ":" + it.value.toSat() }
                .sorted()
        }
        return original.use { old ->
            psbt.extractTxUncheckedFeeRate().use { new ->
                val oldCoins = old.input().map { it.previousOutput.key() }.toSet()
                val keepsCoins = new.input().map { it.previousOutput.key() }.containsAll(oldCoins)
                val addsOnlyMined = new.input().filter { it.previousOutput.key() !in oldCoins }
                    .all { wallet.getUtxo(it.previousOutput)?.chainPosition is ChainPosition.Confirmed }
                val samePayments = payments(old) == payments(new)
                val oneChange = new.output().count { isChange(it) } <= 1
                val oldFee = runCatching { wallet.calculateFee(old).toSat().toLong() }.getOrNull()
                val newFee = runCatching { inputsOf(psbt, new).sumOf { it.sats } - new.output().sumOf { it.value.toSat().toLong() } }
                    .getOrNull()
                val paysMore = oldFee != null && newFee != null && paysMoreThan(newFee, new, oldFee, old, wallet)
                keepsCoins && addsOnlyMined && samePayments && oneChange && paysMore
            }
        }
    }

    // A higher fee rate than the old send, and enough more fee to pay for its own size at 1 sat/vB.
    private fun paysMoreThan(newFee: Long, new: Transaction, oldFee: Long, old: Transaction, wallet: Wallet): Boolean {
        val newSize = signedVsize(new, wallet, wallet.network())
        val oldSize = old.vsize().toLong()
        return newFee - oldFee >= newSize && newFee * oldSize > oldFee * newSize
    }

    /** Whether the send [txid] can be sped up: a waiting replaceable send with one change output at most. */
    fun canBump(wallet: Wallet, txid: String): Boolean = isReplaceableSend(wallet, txid) && changeOutputs(wallet, txid) <= 1

    // The txid of a send [bump] can replace at [feeRateTenths], or the refusal saying why not.
    private fun checkBumpable(wallet: Wallet, txid: String, feeRateTenths: Long): Txid {
        val id = runCatching { Txid.fromString(txid) }.getOrNull()
        val refusal = when {
            feeRateTenths !in 1..MAX_RATE_TENTHS -> SendRefusal.FeeRateOutOfRange()
            id == null || !isReplaceableSend(wallet, txid) -> SendRefusal.NotReplaceable()
            changeOutputs(wallet, txid) > 1 -> SendRefusal.ChangeUnclear()
            else -> null
        }
        return id?.takeIf { refusal == null } ?: throw refusal ?: SendRefusal.NotReplaceable()
    }

    private fun bumpRefusal(e: Throwable, lowestTenths: Long?): Throwable = when (e) {
        is CreateTxException.FeeRateTooLow, is CreateTxException.FeeTooLow -> SendRefusal.BumpTooLow(lowestTenths)
        is CreateTxException.InsufficientFunds, is CreateTxException.CoinSelection -> SendRefusal.NothingToBump()
        is CreateTxException -> SendRefusal.Other(e.message ?: e.javaClass.simpleName)
        else -> e
    }

    /**
     * Whether [txid] is a send of this wallet with no block yet, every coin it spends this
     * wallet's own and signed by its keys, that signals it can be replaced (BIP 125: one input
     * signalling is enough). Building one again has the signer sign its payments, so one
     * somebody else made up must not count as this wallet's.
     */
    fun isReplaceableSend(wallet: Wallet, txid: String): Boolean {
        val canonical = runCatching { wallet.getTx(Txid.fromString(txid)) }.getOrNull() ?: return false
        if (canonical.chainPosition !is ChainPosition.Unconfirmed) return false
        return canonical.transaction.use { tx ->
            wallet.sentAndReceived(tx).sent.toSat() > 0uL &&
                tx.input().any { it.sequence < RBF_LIMIT } &&
                tx.input().all { ownOutput(wallet, it.previousOutput) != null } &&
                SignatureCheck.isValid(tx, wallet)
        }
    }

    // How many outputs of the send [txid] go to the wallet's change path: bdk takes the last as
    // the change it lowers, so with two it could lower one paid on purpose.
    private fun changeOutputs(wallet: Wallet, txid: String): Int =
        wallet.getTx(Txid.fromString(txid))?.transaction?.use { tx ->
            tx.output().count { wallet.derivationOfSpk(it.scriptPubkey)?.keychain == KeychainKind.INTERNAL }
        } ?: 0


    private const val RBF_LIMIT = 0xfffffffeu

    // How bdk names a signature over every input and output (rust-bitcoin's PsbtSighashType text).
    private val WHOLE_TX_SIGHASH = setOf("SIGHASH_ALL", "SIGHASH_DEFAULT")

    /**
     * A coin made by a send of this wallet that no block has yet, change or a payment to its own
     * address alike: it can be spent, and counts, only once that send is in a block, as the
     * send may never reach the network (its signatures are checked here for their shape only).
     */
    fun awaitsBlock(wallet: Wallet, coin: LocalOutput): Boolean {
        if (coin.chainPosition !is ChainPosition.Unconfirmed) return false
        val parent = wallet.getTx(coin.outpoint.txid) ?: return true
        return parent.transaction.use { wallet.sentAndReceived(it).sent.toSat() > 0uL }
    }

    /** Whether [psbt] spends a coin of [wallet] that a new build would leave out for now. */
    fun spendsHeldCoin(psbt: Psbt, wallet: Wallet): Boolean = psbt.extractTxUncheckedFeeRate().use { tx ->
        tx.input().any { txIn ->
            wallet.getUtxo(txIn.previousOutput)?.let { awaitsBlock(wallet, it) || isImmature(wallet, it) } == true
        }
    }

    /**
     * A mined coin (a coinbase output) that can't be spent yet: a block may spend it only once
     * it has 100 confirmations, counting its own block. bdk leaves these out when it picks coins.
     */
    fun isImmature(wallet: Wallet, coin: LocalOutput): Boolean {
        val parent = wallet.getTx(coin.outpoint.txid) ?: return false
        if (!parent.transaction.use { it.isCoinbase() }) return false
        val minedAt = (coin.chainPosition as? ChainPosition.Confirmed)?.confirmationBlockTime?.blockId?.height
        return isYoung(minedAt?.toLong(), wallet.latestCheckpoint().height.toLong())
    }

    /** A coinbase output mined at [minedAt] (null: in no block) can't be spent yet with [tip] the newest block. */
    internal fun isYoung(minedAt: Long?, tip: Long): Boolean = minedAt == null || tip - minedAt + 1 < COINBASE_MATURITY

    private const val COINBASE_MATURITY = 100L

    private fun checkNumbers(request: SendRequest) {
        if (request.feeRateTenths !in 1..MAX_RATE_TENTHS) throw SendRefusal.FeeRateOutOfRange()
        if (request.amountSats != null && request.amountSats <= 0) throw SendRefusal.AmountTooSmall()
    }

    fun describe(psbt: Psbt, wallet: Wallet, network: Network): BuiltSend {
        checkNetwork(wallet, network)
        val tx = psbt.extractTxUncheckedFeeRate()
        return tx.use {
            val inputs = inputsOf(psbt, tx)
            val outputs = tx.output().map { out ->
                val address = Address.fromScript(out.scriptPubkey, network).use { it.toString() }
                val kind = when (wallet.derivationOfSpk(out.scriptPubkey)?.keychain) {
                    KeychainKind.INTERNAL -> OutputKind.CHANGE
                    KeychainKind.EXTERNAL -> OutputKind.OWN_RECEIVE
                    null -> OutputKind.RECIPIENT
                }
                BuiltOutput(address, out.value.toSat().toLong(), kind)
            }
            val feeSats = inputs.sumOf { it.sats } - outputs.sumOf { it.sats }
            BuiltSend(
                psbtBase64 = psbt.serialize(),
                inputs = inputs,
                outputs = outputs,
                feeSats = feeSats,
                feeRateSatPerVb = feeSats.toDouble() / signedVsize(tx, wallet, network),
            )
        }
    }

    /**
     * Whether every coin [psbt] spends is an unspent coin of [wallet], with the script and
     * amount the PSBT says it has.
     */
    fun spendsOnlyOwnCoins(psbt: Psbt, wallet: Wallet, replaces: String? = null): Boolean = psbt.extractTxUncheckedFeeRate().use { tx ->
        val psbtInputs = psbt.input()
        // Each coin once, and each signature over the whole transaction, as builds here ask.
        if (tx.input().map { it.previousOutput.key() }.toSet().size != tx.input().size) return@use false
        // SIGHASH_DEFAULT exists only for taproot keys.
        val taproot = wallet.publicDescriptor(KeychainKind.EXTERNAL).startsWith("tr(")
        val whole = if (taproot) WHOLE_TX_SIGHASH else setOf("SIGHASH_ALL")
        if (psbtInputs.any { it.sighashType != null && it.sighashType !in whole }) return@use false
        // A replacement may also spend what the send it replaces spends, while that send waits.
        val replacedCoins = replaces?.takeIf { isReplaceableSend(wallet, it) }
            ?.let { id -> wallet.getTx(Txid.fromString(id))?.transaction?.use { r -> r.input().map { it.previousOutput.key() } } }
            .orEmpty()
        tx.input().withIndex().all { (i, txIn) ->
            val input = psbtInputs.getOrNull(i)
            val coin = wallet.getUtxo(txIn.previousOutput)?.txout
                ?: txIn.previousOutput.takeIf { it.key() in replacedCoins }?.let { ownOutput(wallet, it) }
            // Each form the PSBT gives the coin in must be that coin: the whole parent transaction
            // must also be the one the input names.
            val witness = input?.witnessUtxo
            val parent = input?.nonWitnessUtxo
            val parentAgrees = parent == null ||
                (parent.computeTxid().use { it.toString() } == txIn.previousOutput.txid.toString() &&
                    sameOutput(parent.output().getOrNull(txIn.previousOutput.vout.toInt()), coin))
            coin != null && (witness != null || parent != null) && (witness == null || sameOutput(witness, coin)) && parentAgrees
        }
    }

    // The output [outPoint] names, from this wallet's own copy of its transaction, if it pays this wallet.
    private fun ownOutput(wallet: Wallet, outPoint: org.bitcoindevkit.OutPoint): org.bitcoindevkit.TxOut? =
        wallet.getTx(outPoint.txid)?.transaction?.use { parent ->
            parent.output().getOrNull(outPoint.vout.toInt())?.takeIf { wallet.isMine(it.scriptPubkey) }
        }

    /** What [psbt] spends, and the address and amount of each output, read from the PSBT alone. */
    fun coinsAndPayments(psbt: Psbt, network: Network): Pair<List<BuiltInput>, List<Pair<String, Long>>> =
        psbt.extractTxUncheckedFeeRate().use { tx ->
            inputsOf(psbt, tx) to tx.output().map { out ->
                Address.fromScript(out.scriptPubkey, network).use { it.toString() } to out.value.toSat().toLong()
            }
        }

    private fun inputsOf(psbt: Psbt, tx: Transaction): List<BuiltInput> {
        val psbtInputs = psbt.input()
        return tx.input().mapIndexed { i, txIn ->
            val outpoint = txIn.previousOutput
            val sats = psbtInputs.getOrNull(i)?.let { input ->
                input.witnessUtxo?.value?.toSat()
                    ?: input.nonWitnessUtxo?.output()?.getOrNull(outpoint.vout.toInt())?.value?.toSat()
            }?.toLong() ?: throw SendRefusal.Other("an input has no amount")
            BuiltInput("${outpoint.txid}:${outpoint.vout}", sats)
        }
    }

    /**
     * The virtual size [tx] will have once signed, at most: its weight now, plus what signing
     * adds to each input of this wallet. A SegWit transaction also gains its two marker bytes,
     * and each input the byte that counts its witness items, which the unsigned transaction
     * leaves out and the satisfaction weight does not include.
     */
    private fun signedVsize(tx: Transaction, wallet: Wallet, network: Network): Long {
        val (perInput, segwit) = Descriptor(wallet.publicDescriptor(KeychainKind.EXTERNAL), network.kind()).use {
            it.maxWeightToSatisfy().toLong() to (it.descType() != DescriptorType.PKH)
        }
        val inputs = tx.input().size
        val segwitExtra = if (segwit) SEGWIT_MARKER_WEIGHT + inputs else 0
        val weight = tx.weight().toLong() + perInput * inputs + segwitExtra
        return (weight + WEIGHT_PER_VBYTE - 1) / WEIGHT_PER_VBYTE
    }

    private const val SEGWIT_MARKER_WEIGHT = 2L
    private const val WEIGHT_PER_VBYTE = 4L

    private fun parseAddress(text: String, network: Network): Address {
        val other = Network.entries.filter { it != network }
        return runCatching { Address(text, network) }.getOrElse {
            val forOther = other.any { n -> runCatching { Address(text, n).close() }.isSuccess }
            throw if (forOther) SendRefusal.AddressOtherNetwork() else SendRefusal.AddressUnreadable()
        }
    }

    // BDK reports too little as InsufficientFunds or as a coin selection error, depending on the path.
    private fun CreateTxException.toRefusal(availableSats: Long, withheldSats: Long): SendRefusal = when (this) {
        is CreateTxException.InsufficientFunds, is CreateTxException.CoinSelection ->
            SendRefusal.NotEnough(availableSats, withheldSats)
        is CreateTxException.NoUtxosSelected -> SendRefusal.NoCoins(withheldSats)
        is CreateTxException.OutputBelowDustLimit -> SendRefusal.AmountTooSmall()
        else -> SendRefusal.Other(message ?: javaClass.simpleName)
    }
}

// The same amount to the same script, both given.
private fun sameOutput(a: org.bitcoindevkit.TxOut?, b: org.bitcoindevkit.TxOut?): Boolean =
    a != null && b != null && a.value.toSat() == b.value.toSat() && a.scriptPubkey.toBytes().contentEquals(b.scriptPubkey.toBytes())

/**
 * The lowest rate, in tenths of a sat/vB, that speed it up can replace the waiting send
 * [txid] at: its own rate plus the 1 sat/vB more that [replacesFaithfully] and bdk ask for,
 * with a little room for the new send coming out a few bytes larger. Null when unknown.
 */
fun lowestBumpTenths(wallet: Wallet, txid: String): Long? = runCatching {
    val id = Txid.fromString(txid)
    val fee = wallet.calculateFee(wallet.getTx(id)!!.transaction).toSat().toLong()
    val weight = wallet.getTx(id)!!.transaction.use { it.weight().toLong() }
    lowestBumpTenths(fee, weight)
}.getOrNull()

/**
 * [lowestBumpTenths] for a send that paid [feeSats] at [weight] weight units. The exact weight,
 * not the size in vB, which is rounded up and so makes the old rate look lower than bdk counts it.
 */
fun lowestBumpTenths(feeSats: Long, weight: Long): Long {
    val paidPerKwu = roundedUp(feeSats * WEIGHT_PER_KWU, weight)
    return roundedUp(paidPerKwu + BUMP_ROOM_PER_KWU, KWU_PER_TENTH)
}

private fun roundedUp(a: Long, b: Long): Long = (a + b - 1) / b

/** A fee rate of [tenths] tenths of a sat/vB: 1 sat/vB is 250 sat per 1000 weight units. */
internal fun feeRateOf(tenths: Long): FeeRate = FeeRate.fromSatPerKwu((tenths * KWU_PER_TENTH).toULong())

/** [tenths] tenths of a sat/vB as typed: "2", "0.1", "2.1". */
fun tenthsText(tenths: Long): String =
    if (tenths % TENTHS == 0L) "${tenths / TENTHS}" else "${tenths / TENTHS}.${tenths % TENTHS}"

/** Tenths in a sat/vB, the unit fee rates are kept in. */
const val TENTHS = 10L

/** The highest rate taken, 1,000,000 sat/vB: what the form lets a user type, and far from overflowing. */
const val MAX_RATE_TENTHS = 10_000_000L
private const val WEIGHT_PER_KWU = 1_000L
private const val KWU_PER_TENTH = 25L
// 1 sat/vB, what a replacement must add, is 250 sat per 1000 weight units; a little more for rounding.
private const val BUMP_ROOM_PER_KWU = 260L

// One coin of each send in [open], the largest, or one picked already for another of them.
private fun sharedCoins(open: List<List<String>>, spendable: List<LocalOutput>): List<org.bitcoindevkit.OutPoint> {
    val picked = mutableListOf<LocalOutput>()
    open.sortedBy { it.size }.forEach { coins ->
        if (picked.any { it.outpoint.key() in coins }) return@forEach
        picked += spendable.filter { it.outpoint.key() in coins }.maxByOrNull { it.txout.value.toSat() }
            ?: throw SendRefusal.LastMayStillGo()
    }
    return picked.map { it.outpoint }
}

private fun org.bitcoindevkit.OutPoint.key(): String = "$txid:$vout"
