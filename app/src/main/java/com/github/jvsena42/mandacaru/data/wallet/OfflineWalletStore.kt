package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.ElectrumClient
import org.bitcoindevkit.Persister
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.UnconfirmedTx
import org.bitcoindevkit.Wallet
import java.io.File

/**
 * The coins of one [SpendableDescriptor], kept in a file so they are there with no internet.
 *
 * The coins come from the phone's own node: its Electrum server on 127.0.0.1 answers from the
 * node's wallet, which keeps answering while the phone is offline. Each descriptor and network
 * has its own file under [dir]. One wallet is open at a time.
 */
class OfflineWalletStore(
    private val dir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Mutex()
    private var open: OpenWallet? = null

    private class OpenWallet(val key: String, val wallet: Wallet, val persister: Persister) {
        fun close() {
            wallet.close()
            persister.close()
        }
    }

    /** Reads the coins again from the node's Electrum server at [electrumUrl] and saves them. */
    suspend fun sync(spendable: SpendableDescriptor, electrumUrl: String): Result<WalletSummary> =
        withWallet(spendable) { wallet, persister ->
            ElectrumClient(electrumUrl).use { client ->
                val request = wallet.startFullScan().use { it.build() }
                val update = request.use { client.fullScan(it, STOP_GAP, BATCH_SIZE, false) }
                update.use { wallet.applyUpdate(it) }
            }
            wallet.persist(persister)
            summaryOf(wallet)
        }

    /**
     * Builds a transaction for the signer from the saved coins; needs no node. A failure is a
     * [SendRefusal] saying what to change.
     */
    suspend fun build(spendable: SpendableDescriptor, request: SendRequest): Result<BuiltSend> =
        withWallet(spendable) { wallet, persister ->
            OfflineSend.build(wallet, spendable.network, request).also { wallet.persist(persister) }
        }

    /**
     * Records [signedRawHex], a transaction of this wallet that was just sent, as seen but not
     * yet in a block: its coins count as spent and its change as coming, so the next send works
     * with no internet. A later read from the node keeps it until a block has it.
     */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun applySent(spendable: SpendableDescriptor, signedRawHex: String, nowSeconds: Long): Result<WalletSummary> =
        withWallet(spendable) { wallet, persister ->
            Transaction(signedRawHex.hexToByteArray()).use { tx ->
                wallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(tx, nowSeconds.toULong())))
            }
            wallet.persist(persister)
            summaryOf(wallet)
        }

    /** What the saved file holds now, without asking the node. */
    suspend fun summary(spendable: SpendableDescriptor): Result<WalletSummary> =
        withWallet(spendable) { wallet, _ -> summaryOf(wallet) }

    /** Runs [block] on the open wallet for [spendable], opening its file first if needed. */
    suspend fun <T> withWallet(spendable: SpendableDescriptor, block: (Wallet, Persister) -> T): Result<T> =
        withContext(io) {
            lock.withLock {
                runCatching {
                    val opened = openLocked(spendable)
                    block(opened.wallet, opened.persister)
                }
            }
        }

    private fun openLocked(spendable: SpendableDescriptor): OpenWallet {
        open?.let { if (it.key == spendable.fileKey) return it }
        open?.close()
        open = null
        dir.mkdirs()
        val file = File(dir, spendable.fileKey + ".sqlite")
        val isNew = !file.exists()
        val persister = Persister.newSqlite(file.absolutePath)
        val wallet = try {
            Descriptor(spendable.text, spendable.network.kind()).use { descriptor ->
                if (isNew) {
                    Wallet.createFromTwoPathDescriptor(descriptor, spendable.network, persister, LOOKAHEAD)
                } else {
                    Wallet.loadFromTwoPathDescriptor(descriptor, persister, LOOKAHEAD)
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            persister.close()
            throw e
        }
        if (isNew) wallet.persist(persister)
        return OpenWallet(spendable.fileKey, wallet, persister).also { open = it }
    }

    private fun summaryOf(wallet: Wallet): WalletSummary {
        val balance = wallet.balance()
        val coins = wallet.listUnspent()
        return WalletSummary(
            confirmedSats = balance.confirmed.toSat().toLong(),
            pendingSats = (balance.trustedPending.toSat() + balance.untrustedPending.toSat()).toLong(),
            coinCount = coins.size,
            tipHeight = wallet.latestCheckpoint().height.toLong(),
        )
    }

    private companion object {
        // Unused addresses in a row after which a scan stops looking further.
        const val STOP_GAP = 20uL
        const val BATCH_SIZE = 10uL
        const val LOOKAHEAD = 25u
    }
}

/** [tipHeight] is the newest block the wallet has seen; 0 before its first sync. */
data class WalletSummary(
    val confirmedSats: Long,
    val pendingSats: Long,
    val coinCount: Int,
    val tipHeight: Long,
)
