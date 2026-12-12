package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.ChainPosition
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

private const val BLOCK_TIME_SLACK = 2 * 60 * 60L
