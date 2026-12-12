@file:OptIn(ExperimentalStdlibApi::class)

package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Address
import org.bitcoindevkit.ChainPosition
import org.bitcoindevkit.Network
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.Txid
import org.bitcoindevkit.Wallet

/**
 * The coins the next build from [wallet] must spend one of each group of, so it can't go through
 * beside an earlier send that may have gone out: one group for each send in [tried], and each
 * coin there was when a saved list couldn't be read, as that list may have named any of them.
 */
internal fun coinsToShare(wallet: Wallet, tried: TriedSends): List<List<String>> =
    tried.all.value.map { it.coins } + tried.lostAt?.let { coinsFromBefore(wallet, it) }.orEmpty().map { listOf(it) }

// Coins still to spend that were there at [seconds]. A block's time can be two hours off.
private fun coinsFromBefore(wallet: Wallet, seconds: Long): List<String> = wallet.listUnspent().filter { coin ->
    val since = when (val at = coin.chainPosition) {
        is ChainPosition.Confirmed -> at.confirmationBlockTime.confirmationTime.toLong() - BLOCK_TIME_SLACK
        is ChainPosition.Unconfirmed -> at.timestamp?.toLong() ?: 0L
    }
    since <= seconds && !OfflineSend.awaitsBlock(wallet, coin) && !OfflineSend.isImmature(wallet, coin)
}.map { "${it.outpoint.txid}:${it.outpoint.vout}" }

/** The sends in [tried] that [wallet] has read, or recorded, since: they went out. */
internal fun sendsThatWent(wallet: Wallet, tried: TriedSends): List<TriedSends.Tried> = tried.all.value.filter { send ->
    if (send.txids.isEmpty()) {
        // Its id isn't known: whatever spent its coins and pays the same is it.
        wallet.transactions().any { seen ->
            seen.transaction.use { tx -> spends(tx, send) && scriptsOf(tx).containsAll(send.pays) }
        }
    } else {
        send.txids.any { id -> runCatching { Txid.fromString(id) }.getOrNull()?.use { wallet.getTx(it) } != null }
    }
}

/** The sends in [tried] that can't go any more: a block has another transaction that spent one of their coins. */
internal fun sendsOvertaken(wallet: Wallet, tried: TriedSends): List<TriedSends.Tried> {
    val went = sendsThatWent(wallet, tried)
    return (tried.all.value - went.toSet()).filter { send ->
        wallet.transactions().any { seen ->
            seen.chainPosition is ChainPosition.Confirmed && seen.transaction.use { spends(it, send) }
        }
    }
}

private fun spends(tx: Transaction, send: TriedSends.Tried): Boolean =
    tx.input().any { "${it.previousOutput.txid}:${it.previousOutput.vout}" in send.coins }

private fun scriptsOf(tx: Transaction): List<String> = tx.output().map { it.scriptPubkey.toBytes().toHexString() }

/** Refuses a build when an earlier send went out after all and nobody was told yet. */
internal fun checkNoneWent(wallet: Wallet, tried: TriedSends) {
    if (sendsThatWent(wallet, tried).isNotEmpty()) throw SendRefusal.LastWent()
}

/**
 * Refuses [built], which pays [address], when an earlier send that pays it too may still go
 * through and shares no coin with it: both could, whatever wallet or amount either has. The
 * person may know better, so a request can say to go on ([SendRequest.payAgain]).
 */
internal fun checkNotPaidBeside(built: BuiltSend, tried: TriedSends, address: String, network: Network) {
    val payee = scriptHexOf(address, network) ?: return
    tried.payingBeside(listOf(payee), built.inputs.map { it.outpoint })?.let {
        throw SendRefusal.MayPayTwice(it.txids.lastOrNull().orEmpty())
    }
}

/** The script [address] pays on [network], as hex; null when it isn't an address there. */
internal fun scriptHexOf(address: String, network: Network): String? =
    runCatching { Address(address.trim(), network).use { it.scriptPubkey().toBytes().toHexString() } }.getOrNull()

private const val BLOCK_TIME_SLACK = 2 * 60 * 60L
