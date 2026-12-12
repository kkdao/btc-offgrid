@file:OptIn(ExperimentalStdlibApi::class)

package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Address
import org.bitcoindevkit.ChainPosition
import org.bitcoindevkit.Network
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
    send.txids.any { id -> runCatching { Txid.fromString(id) }.getOrNull()?.use { wallet.getTx(it) } != null }
}

/**
 * Refuses a build paying [address] that could pay it a second time where spending a shared coin
 * can't prevent it: an earlier send went after all and nobody was told yet, or one to the same
 * address can still win over the waiting send that took its coins and pays someone else.
 */
internal fun checkNotPaidAlready(wallet: Wallet, tried: TriedSends, address: String) {
    if (sendsThatWent(wallet, tried).isNotEmpty()) throw SendRefusal.LastWent()
    val payee = scriptHexOf(address, wallet.network()) ?: return
    val sends = tried.all.value.filter { payee in it.pays }
    if (sends.isEmpty()) return
    // Each waiting transaction's coins, and whether it pays the same address.
    val waiting = wallet.transactions().filter { it.chainPosition is ChainPosition.Unconfirmed }.map { seen ->
        seen.transaction.use { tx ->
            val coins = tx.input().map { "${it.previousOutput.txid}:${it.previousOutput.vout}" }
            coins to tx.output().any { it.scriptPubkey.toBytes().toHexString() == payee }
        }
    }
    val canStillWin = sends.any { send ->
        val inItsPlace = waiting.filter { (coins, _) -> coins.any { it in send.coins } }
        inItsPlace.isNotEmpty() && inItsPlace.none { (_, paysSame) -> paysSame }
    }
    if (canStillWin) throw SendRefusal.LastMayStillGo()
}

/** The script [address] pays on [network], as hex; null when it isn't an address there. */
internal fun scriptHexOf(address: String, network: Network): String? =
    runCatching { Address(address.trim(), network).use { it.scriptPubkey().toBytes().toHexString() } }.getOrNull()

private const val BLOCK_TIME_SLACK = 2 * 60 * 60L
