package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoindevkit.Network
import org.bitcoindevkit.Transaction
import kotlin.time.Duration.Companion.seconds

/**
 * Sends of a transaction scanned or pasted with no build waiting. It may still be one of a wallet
 * kept on this phone, such as a build started over before the signer signed it.
 */
class ScannedSends(private val store: OfflineWalletStore, private val wallets: SavedWallets) {

    /**
     * After [signedRawHex] was sent: marks its coins spent in the kept wallet that has them all.
     * False when a wallet couldn't be read, so it isn't known whether the coins are its own, or
     * when it spends a kept wallet's coins with a signature that isn't valid for them.
     */
    suspend fun record(signedRawHex: String, nowSeconds: Long): Boolean {
        var isKnown = true
        for (network in Network.entries) {
            for (text in wallets.list(network) ?: return false) {
                val wallet = (SpendableDescriptor.check(text, network) as? SpendableCheck.Usable)?.descriptor ?: continue
                val recorded = store.applyIfHeld(wallet, signedRawHex, nowSeconds).getOrNull()
                if (recorded == true) return true
                if (recorded == null) isKnown = false
            }
        }
        return isKnown
    }

    /**
     * Whether [signedRawHex], about to be sent, spends only coins of one kept wallet with a
     * signature that isn't valid for them. False when that can't be found out, also when a read
     * of the coins keeps the wallet busy: the send then goes as any other.
     */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun hasBadSignature(signedRawHex: String): Boolean = withTimeoutOrNull(CHECK_LIMIT) {
        Network.entries.any { network ->
            wallets.list(network).orEmpty().any { text ->
                val wallet = (SpendableDescriptor.check(text, network) as? SpendableCheck.Usable)?.descriptor
                wallet != null && store.withWallet(wallet) { held, _ ->
                    Transaction(signedRawHex.hexToByteArray()).use { SignatureCheck.isBad(it, held) }
                }.getOrDefault(false)
            }
        }
    } ?: false

    private companion object {
        val CHECK_LIMIT = 3.seconds
    }
}
