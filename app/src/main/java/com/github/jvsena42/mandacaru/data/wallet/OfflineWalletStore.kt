package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoindevkit.BlockId
import org.bitcoindevkit.CbfBuilder
import org.bitcoindevkit.CbfComponents
import org.bitcoindevkit.ChainPosition
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.ElectrumClient
import org.bitcoindevkit.Info
import org.bitcoindevkit.LoadWithPersistException
import org.bitcoindevkit.Persister
import org.bitcoindevkit.RecoveryPoint
import org.bitcoindevkit.ScanType
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.UnconfirmedTx
import org.bitcoindevkit.Wallet
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Duration

/**
 * The coins of one [SpendableDescriptor], kept in a file so they are there with no internet.
 *
 * The coins come from the phone's own node, whose Electrum server on 127.0.0.1 answers from the
 * node's wallet ([sync]), or from ordinary nodes of the network over compact block filters
 * ([syncFromPeers]). Each descriptor and network has its own file under [dir]. One wallet is
 * open at a time.
 */
class OfflineWalletStore(
    private val dir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** One read from peers into the wallet; a test's stand in for the network. */
    private val peersRead: (suspend (Wallet, File, ScanType) -> Unit)? = null,
    /** The sends that may have gone out with no word back: a build spends a coin of each. */
    private val tried: TriedSends = TriedSends(),
) {
    private val lock = Mutex()
    private var open: OpenWallet? = null
    // The last read from peers, until its node has stopped.
    private var stopping: CbfComponents? = null

    private class OpenWallet(val key: String, val wallet: Wallet, val persister: Persister) {
        private var closed = false

        fun close() {
            if (closed) return
            closed = true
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
     * Reads the coins again from ordinary nodes of the wallet's network over compact block
     * filters (BIP 157/158) and saves them; no node of this phone takes part. A wallet never
     * read before is scanned from [start], which must be a block of the chain; after that each
     * read starts a few saved blocks before where the last one ended ([readFrom]). Gives up after
     * [limit]. Nothing is saved unless the whole read works.
     */
    suspend fun syncFromPeers(
        spendable: SpendableDescriptor,
        start: BlockId,
        limit: Duration,
        onProgress: (ReadProgress) -> Unit = {},
    ): Result<WalletSummary> =
        withContext(io) {
            lock.withLock {
                runSuspendCatching {
                    // The read works on a copy of the wallet's file, under a name of its own each
                    // time; the file itself changes only once the whole read has worked, by one
                    // rename as the last step.
                    openLocked(spendable)
                    dropOpen()
                    removeCopies(spendable)
                    val copy = File(dir, spendable.fileKey + READING_MARK + System.nanoTime() + ".sqlite")
                    try {
                        walletFile(spendable).copyTo(copy)
                        var reading = load(copy, spendable)
                        val summary = try {
                            val from = readFrom(reading.wallet.checkpoints(), start)
                            val headers = File(dir, PEERS_DIR_PREFIX + spendable.fileKey).apply { mkdirs() }
                            var pass = 1
                            val read = peersRead ?: { w, h, scan ->
                                readPeers(w, h, scan) { percent, height -> onProgress(ReadProgress(pass, percent, height)) }
                            }
                            // A pass applies its blocks newest first, so a spend paying nothing back to
                            // this wallet is missed when the coin it spends is found in the same pass.
                            // Passes over the same blocks go on until one finds nothing new, no
                            // transaction, coin or address: by then every coin it could find was known
                            // before it began, so it saw each one's spend. After each pass the copy is
                            // saved and opened again: opening indexes every transaction held against
                            // every address now watched, which applying a pass doesn't do for a
                            // transaction held already. Only the time limit ends a read that keeps
                            // finding more.
                            withTimeoutOrNull(limit) {
                                var known = seen(reading.wallet)
                                do {
                                    read(reading.wallet, headers, ScanType.Recovery(SCAN_SCRIPTS, RecoveryPoint.Other(from)))
                                    reading.wallet.persist(reading.persister)
                                    reading.close()
                                    reading = load(copy, spendable)
                                    val before = known
                                    known = seen(reading.wallet)
                                    pass++
                                } while (known != before)
                            } ?: error("no answer from the network's nodes in time")
                            summaryOf(reading.wallet)
                        } finally {
                            reading.close()
                        }
                        // Atomic or not at all: a rename that fails leaves the wallet's file as it was.
                        Files.move(copy.toPath(), walletFile(spendable).toPath(), StandardCopyOption.ATOMIC_MOVE)
                        summary
                    } finally {
                        removeCopies(spendable)
                    }
                }
            }
        }

    // Copies a read left behind, a stopped app's included, with SQLite's files beside them.
    private fun removeCopies(spendable: SpendableDescriptor) {
        dir.listFiles { f -> f.name.startsWith(spendable.fileKey + READING_MARK) }?.forEach { it.delete() }
    }

    // What a pass can add: transactions, coins the wallet has held (a known transaction can gain
    // one once a further address is watched), and the addresses watched.
    private fun seen(wallet: Wallet): List<Any?> = listOf(
        wallet.transactions().map { it.transaction.use { tx -> tx.computeTxid().use { id -> id.toString() } } }.toSet(),
        wallet.listOutput().map { "${it.outpoint.txid}:${it.outpoint.vout}" }.toSet(),
        wallet.derivationIndex(KeychainKind.EXTERNAL),
        wallet.derivationIndex(KeychainKind.INTERNAL),
    )

    // One read from peers: its node runs on a thread of its own until stopped here.
    private suspend fun readPeers(wallet: Wallet, headers: File, scan: ScanType, onProgress: (Int, Long) -> Unit) {
        check(stopLastPeers()) { "the last read from the network's nodes is still stopping; try again" }
        val parts = CbfBuilder().dataDir(headers.absolutePath).scanType(scan).build(wallet)
        parts.node.run()
        // Its own scope, never waited for: a wait for the next report ends only at shutdown.
        val watching = CoroutineScope(SupervisorJob() + io)
        watching.launch {
            while (isActive) {
                val info = runCatching { parts.client.nextInfo() }.getOrNull() ?: break
                if (info is Info.Progress) {
                    // The library gives 0 to 100 (bip157 Progress.percentage_complete).
                    onProgress(info.filtersDownloadedPercent.toInt().coerceIn(0, PERCENT), info.chainHeight.toLong())
                }
            }
        }
        try {
            parts.client.update().use { wallet.applyUpdate(it) }
        } finally {
            watching.cancel()
            runCatching { parts.client.shutdown() }
            stopping = parts
            stopLastPeers()
        }
    }

    // Waits a little for the last read's node to stop, then frees it; false while it still runs,
    // as a new read would share its headers folder.
    private fun stopLastPeers(): Boolean {
        val last = stopping ?: return true
        val until = System.nanoTime() + SHUTDOWN_WAIT_NANOS
        while (last.client.isRunning()) {
            if (System.nanoTime() > until) return false
            Thread.sleep(STOP_POLL_MILLIS)
        }
        last.destroy()
        stopping = null
        return true
    }

    private fun dropOpen() {
        open?.let { runCatching { it.close() } }
        open = null
    }

    /**
     * Builds a transaction for the signer from the saved coins; needs no node. A failure is a
     * [SendRefusal] saying what to change.
     */
    suspend fun build(spendable: SpendableDescriptor, request: SendRequest): Result<BuiltSend> =
        withWallet(spendable) { wallet, persister ->
            checkNoneWent(wallet, tried)
            OfflineSend.build(wallet, spendable.network, request, coinsToShare(wallet, tried)).also {
                if (!request.payAgain) checkNotPaidBeside(it, tried, request.address, spendable.network)
                wallet.persist(persister)
            }
        }

    /** Whether the next build takes the place of a send that may have gone out ([TriedSends]). */
    suspend fun replacesTried(spendable: SpendableDescriptor): Boolean =
        withWallet(spendable) { wallet, _ -> OfflineSend.stillOpen(wallet, coinsToShare(wallet, tried)).isNotEmpty() }
            .getOrDefault(false)

    /** The sends that may have gone out and, as [spendable]'s wallet now shows, did. */
    suspend fun wentOut(spendable: SpendableDescriptor): List<TriedSends.Tried> =
        withWallet(spendable) { wallet, _ -> sendsThatWent(wallet, tried) }.getOrDefault(emptyList())

    /** The sends that, as [spendable]'s wallet now shows, can't go through any more. */
    suspend fun overtaken(spendable: SpendableDescriptor): List<TriedSends.Tried> =
        withWallet(spendable) { wallet, _ -> sendsOvertaken(wallet, tried) }.getOrDefault(emptyList())

    /** Builds the waiting send [txid] again at [feeRateTenths] tenths of a sat/vB ([OfflineSend.bump]); needs no node. */
    suspend fun bump(spendable: SpendableDescriptor, txid: String, feeRateTenths: Long): Result<BuiltSend> =
        withWallet(spendable) { wallet, persister ->
            OfflineSend.bump(wallet, spendable.network, txid, feeRateTenths).also { wallet.persist(persister) }
        }

    /**
     * Records [signedRawHex], a transaction of this wallet that was just sent, as seen but not
     * yet in a block: its coins count as spent and its change as coming, so the next send works
     * with no internet. A later read from the node keeps it until a block has it. Fails, and
     * records nothing, unless every coin it spends is one this wallet has held, as it would
     * mark nothing spent in another, and every signature is valid for its coin: the node that
     * took it may not check, and a send recorded here can be built again for the signer.
     */
    suspend fun applySent(spendable: SpendableDescriptor, signedRawHex: String, nowSeconds: Long): Result<WalletSummary> =
        withWallet(spendable) { wallet, persister ->
            check(applyIfHeld(wallet, persister, signedRawHex, nowSeconds)) { "this wallet doesn't hold the coins it spends" }
            summaryOf(wallet)
        }

    /** As [applySent], for a transaction that may not be this wallet's: false, and nothing recorded, when its coins aren't. */
    suspend fun applyIfHeld(spendable: SpendableDescriptor, signedRawHex: String, nowSeconds: Long): Result<Boolean> =
        withWallet(spendable) { wallet, persister -> applyIfHeld(wallet, persister, signedRawHex, nowSeconds) }

    @OptIn(ExperimentalStdlibApi::class)
    private fun applyIfHeld(wallet: Wallet, persister: Persister, signedRawHex: String, nowSeconds: Long): Boolean =
        Transaction(signedRawHex.hexToByteArray()).use { tx ->
            if (!tx.input().all { heldCoin(wallet, it.previousOutput) }) return@use false
            check(SignatureCheck.isValid(tx, wallet)) { "a signature in it isn't valid for the coin it spends" }
            // Recorded once: a second Read the coins again after a cut short first leaves it as is.
            if (tx.computeTxid().use { wallet.getTx(it) } == null) {
                wallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(tx, nowSeconds.toULong())))
            }
            wallet.persist(persister)
            true
        }

    // A coin this wallet has held, spent or not: its transaction is in the wallet and pays this wallet there.
    private fun heldCoin(wallet: Wallet, outPoint: org.bitcoindevkit.OutPoint): Boolean {
        val parent = wallet.getTx(outPoint.txid) ?: return false
        return parent.transaction.use { tx ->
            tx.output().getOrNull(outPoint.vout.toInt())?.let { wallet.isMine(it.scriptPubkey) } == true
        }
    }

    /** What the saved file holds now, without asking the node. */
    suspend fun summary(spendable: SpendableDescriptor): Result<WalletSummary> =
        withWallet(spendable) { wallet, _ -> summaryOf(wallet) }

    /**
     * The wallet's transactions as last read, newest first: waiting ones (sent by this phone,
     * or seen but in no block yet) before confirmed ones, which go by height.
     */
    suspend fun history(spendable: SpendableDescriptor): Result<List<HistoryLine>> =
        withWallet(spendable) { wallet, _ -> historyOf(wallet) }

    /**
     * The first receive address no transaction has paid yet, with its number on the receive
     * path; the same one until it is paid, so asking again gives no gap in the addresses.
     * [paid] holds the script hashes, in hex, of addresses that were paid by what the radio
     * brought, before any coins were read.
     */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun receiveAddress(spendable: SpendableDescriptor, paid: Set<String> = emptySet()): Result<ReceiveAddress> =
        withWallet(spendable) { wallet, persister ->
            // Each address is read once: bdk hands out the same one again, also after it was closed.
            fun next(): Pair<ReceiveAddress, String> {
                val info = wallet.nextUnusedAddress(KeychainKind.EXTERNAL)
                return info.address.use { address ->
                    ReceiveAddress(address.toString(), info.index.toLong()) to
                        address.scriptPubkey().use { scriptHashOf(it.toBytes()).toHexString() }
                }
            }
            var (address, hash) = next()
            // Marked used in memory only: the wallet's own coins are read as before.
            while (hash in paid && wallet.markUsed(KeychainKind.EXTERNAL, address.index.toUInt())) {
                next().let { (nextAddress, nextHash) -> address = nextAddress; hash = nextHash }
            }
            wallet.persist(persister)
            address
        }

    /** Runs [block] on the open wallet for [spendable], opening its file first if needed. */
    suspend fun <T> withWallet(spendable: SpendableDescriptor, block: (Wallet, Persister) -> T): Result<T> =
        withContext(io) {
            lock.withLock {
                runCatching {
                    val opened = openLocked(spendable)
                    block(opened.wallet, opened.persister)
                }.onFailure {
                    // The wallet in memory may hold a change that isn't saved: open the file again next time.
                    dropOpen()
                }
            }
        }

    private fun openLocked(spendable: SpendableDescriptor): OpenWallet {
        open?.let { if (it.key == spendable.fileKey) return it }
        open?.close()
        open = null
        dir.mkdirs()
        return load(walletFile(spendable), spendable).also { open = it }
    }

    private fun walletFile(spendable: SpendableDescriptor) = File(dir, spendable.fileKey + ".sqlite")

    private fun load(file: File, spendable: SpendableDescriptor): OpenWallet {
        val persister = Persister.newSqlite(file.absolutePath)
        val wallet = try {
            Descriptor(spendable.text, spendable.network.kind()).use { descriptor ->
                // A file holding no wallet yet (stopped before its first save) is started afresh.
                try {
                    Wallet.loadFromTwoPathDescriptor(descriptor, persister, LOOKAHEAD)
                } catch (_: LoadWithPersistException.CouldNotLoad) {
                    Wallet.createFromTwoPathDescriptor(descriptor, spendable.network, persister, LOOKAHEAD)
                        .also { it.persist(persister) }
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            persister.close()
            throw e
        }
        return OpenWallet(spendable.fileKey, wallet, persister)
    }

    // Coins from unconfirmed spends of this wallet are shown apart, not as money to spend; mined
    // coins too young to spend count as pending, with what no block has yet.
    private fun historyOf(wallet: Wallet): List<HistoryLine> = wallet.transactions().map { canonical ->
        val tx = canonical.transaction
        val values = wallet.sentAndReceived(tx)
        val fee = runCatching { wallet.calculateFee(tx).toSat().toLong() }.getOrNull()
        val position = canonical.chainPosition
        val height: Long? = (position as? ChainPosition.Confirmed)?.confirmationBlockTime?.blockId?.height?.toLong()
        val time: Long? = when (position) {
            is ChainPosition.Confirmed -> position.confirmationBlockTime.confirmationTime.toLong()
            is ChainPosition.Unconfirmed -> position.timestamp?.toLong()
        }
        HistoryLine(
            txid = tx.computeTxid().use { id -> id.toString() },
            sentSats = values.sent.toSat().toLong(),
            receivedSats = values.received.toSat().toLong(),
            feeSats = fee,
            height = height,
            time = time,
            canSpeedUp = height == null && OfflineSend.canBump(wallet, tx.computeTxid().use { it.toString() }),
            feeRateSatPerVb = fee?.let { it.toDouble() / tx.vsize().toLong() },
            lowestBumpTenths = fee?.let { lowestBumpTenths(it, tx.weight().toLong()) },
        )
    }.sortedWith(HISTORY_ORDER)

    private fun summaryOf(wallet: Wallet): WalletSummary {
        val (awaiting, others) = wallet.listUnspent().partition { OfflineSend.awaitsBlock(wallet, it) }
        val (young, coins) = others.partition { OfflineSend.isImmature(wallet, it) }
        val (confirmed, pending) = coins.partition { it.chainPosition is ChainPosition.Confirmed }
        return WalletSummary(
            confirmedSats = confirmed.sumOf { it.txout.value.toSat() }.toLong(),
            pendingSats = pending.sumOf { it.txout.value.toSat() }.toLong(),
            coinCount = coins.size,
            tipHeight = wallet.latestCheckpoint().height.toLong(),
            awaitingSats = awaiting.sumOf { it.txout.value.toSat() }.toLong(),
            youngSats = young.sumOf { it.txout.value.toSat() }.toLong(),
        )
    }

    private companion object {
        // Unused addresses in a row after which a scan stops looking further.
        const val STOP_GAP = 20uL
        const val BATCH_SIZE = 10uL
        // Unused addresses of each kind past the last used one that the wallet watches. A read from
        // peers looks for as many, and drops a block's payment to an address past them.
        const val LOOKAHEAD = 100u
        const val PEERS_DIR_PREFIX = "peers-"
        const val READING_MARK = ".reading-"
        // Addresses a read's filters look for, counted from the first past the last used one:
        // LOOKAHEAD + 1, as the client stops one short of what the wallet watches.
        const val SCAN_SCRIPTS = 101u
        const val SHUTDOWN_WAIT_NANOS = 5_000_000_000L
        const val STOP_POLL_MILLIS = 50L

        // Waiting ones first, then by height and time, newest first.
        val HISTORY_ORDER: Comparator<HistoryLine> = compareBy<HistoryLine> { it.height != null }
            .thenByDescending { it.height ?: 0L }
            .thenByDescending { it.time ?: 0L }
    }
}

/**
 * [tipHeight] is the newest block the wallet has seen; 0 before its first sync. [awaitingSats]
 * come from spends of this wallet that no block has yet, and [youngSats] are mined coins with
 * fewer than 100 confirmations; neither is in any other number.
 */
data class WalletSummary(
    val confirmedSats: Long,
    val pendingSats: Long,
    val coinCount: Int,
    val tipHeight: Long,
    val awaitingSats: Long = 0,
    val youngSats: Long = 0,
)

// Saved blocks back from the newest where a later read starts: bdk's own reorg depth.
private const val REORG_DEPTH = 7

/**
 * Where a read from peers starts, given the wallet's [saved] blocks: the one [REORG_DEPTH] back
 * from the newest, as bdk does in case the newest were replaced, and [start] for a wallet never
 * read. Never before [start]: a wallet with few saved blocks would go back to the first block.
 */
internal fun readFrom(saved: List<BlockId>, start: BlockId): BlockId {
    val newestFirst = saved.sortedByDescending { it.height }
    val back = newestFirst.getOrNull(REORG_DEPTH) ?: newestFirst.lastOrNull()
    return back?.takeIf { it.height > start.height } ?: start
}

/** How far a read from the network's nodes is: [percent] of [pass], at chain height [height]. */
data class ReadProgress(val pass: Int, val percent: Int, val height: Long)

private const val PERCENT = 100

/**
 * One transaction of the wallet: what it took from the wallet ([sentSats], fee included) and
 * paid into it ([receivedSats]); [feeSats] when the wallet knows every coin it spends. [height]
 * is null while it waits for a block; [time] is the block's time, or when it was first seen.
 */
data class HistoryLine(
    val txid: String,
    val sentSats: Long,
    val receivedSats: Long,
    val feeSats: Long?,
    val height: Long?,
    val time: Long?,
    /** A send of this wallet still waiting for a block that can be replaced at a higher fee. */
    val canSpeedUp: Boolean = false,
    /** The fee over its size, once [feeSats] is known. */
    val feeRateSatPerVb: Double? = null,
    /** The lowest rate speed it up can replace it at, in tenths of a sat/vB, once [feeSats] is known. */
    val lowestBumpTenths: Long? = null,
) {
    /** What the wallet gained (above 0) or lost (below 0), fee included. */
    val netSats: Long get() = receivedSats - sentSats
}

/** A receive address of the wallet and its [index] on the receive path (…/0/index). */
data class ReceiveAddress(val address: String, val index: Long)
