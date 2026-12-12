package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalStdlibApi::class)
class OfflineWalletStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a new wallet starts empty and gives the descriptor's first address`() = runTest {
        val store = OfflineWalletStore(folder.root)
        val summary = store.summary(WalletFixtures.spendable()).getOrThrow()
        assertEquals(WalletSummary(0, 0, 0, 0), summary)
        val address = store.withWallet(WalletFixtures.spendable()) { wallet, _ ->
            wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.toString()
        }.getOrThrow()
        assertEquals(WalletFixtures.FIRST_ADDRESS_84, address)
    }

    @Test
    fun `a file holding no wallet yet is started afresh`() = runTest {
        val spendable = WalletFixtures.spendable()
        // As if the app stopped after the file was made, before the wallet was first saved.
        org.bitcoindevkit.Persister.newSqlite(java.io.File(folder.root, spendable.fileKey + ".sqlite").absolutePath).close()

        val summary = OfflineWalletStore(folder.root).summary(spendable).getOrThrow()

        assertEquals(WalletSummary(0, 0, 0, 0), summary)
    }

    @Test
    fun `coins saved in the file are there after a restart`() = runTest {
        val spendable = WalletFixtures.spendable()
        OfflineWalletStore(folder.root).withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 100_000))
            wallet.persist(persister)
        }.getOrThrow()

        val summary = OfflineWalletStore(folder.root).summary(spendable).getOrThrow()

        assertEquals(100_000L, summary.pendingSats)
        assertEquals(1, summary.coinCount)
    }

    @Test
    fun `each descriptor has its own file`() = runTest {
        val store = OfflineWalletStore(folder.root)
        val wpkh = WalletFixtures.spendable()
        store.withWallet(wpkh) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 5_000))
            wallet.persist(persister)
        }.getOrThrow()
        val pkh = WalletFixtures.spendable("pkh(${WalletFixtures.ORIGIN_84}${WalletFixtures.XPUB_84}/<0;1>/*)")

        assertEquals(0, store.summary(pkh).getOrThrow().coinCount)
        assertEquals(1, store.summary(wpkh).getOrThrow().coinCount)
        assertEquals(2, folder.root.listFiles()!!.count { it.name.endsWith(".sqlite") })
    }

    @Test
    fun `a sent transaction's coins count as spent and its change as coming`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            wallet.persist(persister)
        }.getOrThrow()
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        val change = built.outputs.single { it.kind == OutputKind.CHANGE }.sats
        // The wallet does not check signatures, so the unsigned transaction stands in for the signed one.
        val sentHex = org.bitcoindevkit.Psbt(built.psbtBase64).use { psbt ->
            psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
        }

        val summary = store.applySent(spendable, sentHex, nowSeconds = 2).getOrThrow()

        // The spent coin is gone, and the change is shown apart until a block has the send.
        assertEquals(0, summary.coinCount)
        assertEquals(0L, summary.pendingSats)
        assertEquals(change, summary.awaitingSats)
        val again = OfflineWalletStore(folder.root).build(spendable, SendRequest(PAYEE, 30_000, 20))
        assertTrue(again.exceptionOrNull() is SendRefusal.NoCoins)
    }

    @Test
    fun `the receive address stays the same until it is paid, then the next one is given`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)

        val first = store.receiveAddress(spendable).getOrThrow()
        assertEquals(first, store.receiveAddress(spendable).getOrThrow())
        assertEquals(0L, first.index)
        assertTrue(first.address.startsWith("tb1q"))

        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            wallet.persist(persister)
        }.getOrThrow()

        assertEquals(1L, OfflineWalletStore(folder.root).receiveAddress(spendable).getOrThrow().index)
    }

    @Test
    fun `the history lists a send made here before the coin it spent, with its fee`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            wallet.persist(persister)
        }.getOrThrow()
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        val change = built.outputs.single { it.kind == OutputKind.CHANGE }.sats
        val sentHex = org.bitcoindevkit.Psbt(built.psbtBase64).use { psbt ->
            psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
        }
        store.applySent(spendable, sentHex, nowSeconds = 2).getOrThrow()

        val history = store.history(spendable).getOrThrow()

        assertEquals(2, history.size)
        val (sent, received) = history
        assertEquals(change - 50_000, sent.netSats)
        assertEquals(50_000 - 30_000 - change, sent.feeSats)
        assertEquals(null, sent.height)
        assertEquals(2L, sent.time)
        assertEquals(50_000L, received.netSats)
    }

    /** A wallet funded with one 50,000 sat coin that sent 30,000 of it at [feeRate], not yet in a block. */
    private suspend fun sentOnce(store: OfflineWalletStore, feeRate: Long = 20): Pair<BuiltSend, String> {
        val spendable = WalletFixtures.spendable()
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            wallet.persist(persister)
        }.getOrThrow()
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, feeRate)).getOrThrow()
        val hex = org.bitcoindevkit.Psbt(built.psbtBase64).use { psbt ->
            psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
        }
        store.applySent(spendable, hex, nowSeconds = 2).getOrThrow()
        return built to store.history(spendable).getOrThrow().first().txid
    }

    private fun unsignedHex(built: BuiltSend): String = org.bitcoindevkit.Psbt(built.psbtBase64).use { psbt ->
        psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
    }

    @Test
    fun `a waiting send is built again with a higher fee from its change, and replaces it once sent`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val (first, txid) = sentOnce(store)

        val faster = store.bump(spendable, txid, 60).getOrThrow()

        assertEquals(txid, faster.replacesTxid)
        assertEquals(first.inputs, faster.inputs)
        assertEquals(30_000L, faster.outputs.single { it.kind == OutputKind.RECIPIENT }.sats)
        assertTrue(faster.feeSats > first.feeSats)
        // Worked out over the largest size it can have once signed, as for any send: just under 6.
        assertTrue("${faster.feeRateSatPerVb}", faster.feeRateSatPerVb > 5.9 && faster.feeRateSatPerVb < 6.5)
        store.applySent(spendable, unsignedHex(faster), nowSeconds = 3).getOrThrow()
        val history = store.history(spendable).getOrThrow()
        assertEquals(2, history.size)
        assertEquals(-(30_000 + faster.feeSats), history.first().netSats)
    }

    @Test
    fun `the lowest rate the history offers for a speed up builds, and a rate below the old one names it`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        // A send at 1 sat/vB, as on the phone: it pays a little over 1 once signed.
        val (_, txid) = sentOnce(store, feeRate = 10)
        val line = store.history(spendable).getOrThrow().single { it.txid == txid }
        val lowest = line.lowestBumpTenths!!
        // The fixture records the send unsigned, so it looks smaller and its rate a little higher than 1.
        assertTrue("$lowest", lowest in 20L..24L)

        val faster = store.bump(spendable, txid, lowest).getOrThrow()
        assertEquals(txid, faster.replacesTxid)

        val refusal = store.bump(spendable, txid, 10).exceptionOrNull()
        assertTrue("$refusal", refusal is SendRefusal.BumpTooLow && refusal.message!!.contains(tenthsText(lowest)))
    }

    @Test
    fun `the rate offered for a speed up is taken as it is, whatever the send paid`() = runTest {
        val spendable = WalletFixtures.spendable()
        listOf(1L, 10L, 200L, 333L, 500L, 1_000L, 2_000L, 5_000L).forEach { paid ->
            val store = OfflineWalletStore(folder.newFolder())
            store.withWallet(spendable) { wallet, persister ->
                val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
                WalletFixtures.receive(wallet, WalletFixtures.payment(script, 1_000_000))
                wallet.persist(persister)
            }.getOrThrow()
            val built = store.build(spendable, SendRequest(PAYEE, 30_000, paid)).getOrThrow()
            // Signed for real: the signature's size is part of the rate the library works out.
            store.applySent(spendable, WalletFixtures.signed(built.psbtBase64), nowSeconds = 2).getOrThrow()
            val line = store.history(spendable).getOrThrow().first()
            val lowest = line.lowestBumpTenths!!

            val faster = store.bump(spendable, line.txid, lowest)
            assertEquals("paid $paid, offered $lowest", line.txid, faster.getOrNull()?.replacesTxid)
            // Just high enough: two tenths less is refused, and the refusal names the same rate.
            val refusal = store.bump(spendable, line.txid, lowest - 2).exceptionOrNull()
            assertTrue("$refusal", refusal is SendRefusal.BumpTooLow && refusal.message!!.contains(" ${tenthsText(lowest)} or more"))
        }
    }

    @Test
    fun `the lowest speed up rate is the old rate plus a little over 1, rounded up to a tenth`() {
        // 141 sats over 564 weight units is 1 sat/vB: 2.05, rounded up to 2.1.
        assertEquals(21L, lowestBumpTenths(141, 564))
        // 423 over 564 is 3: 4.05 rounds up to 4.1.
        assertEquals(41L, lowestBumpTenths(423, 564))
        // 14,100 over 561 is 100.53, though 100 over its 141 vB rounded up: 101.58, so 101.6.
        assertEquals(1_016L, lowestBumpTenths(14_100, 561))
        assertEquals("2.1", tenthsText(21))
        assertEquals("2", tenthsText(20))
        assertEquals("0.1", tenthsText(1))
    }

    @Test
    fun `a rate too high to be meant is refused before it can wrap around`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val (_, txid) = sentOnce(store)
        // Times 25 these come out as small numbers once they no longer fit.
        listOf(MAX_RATE_TENTHS + 1, Long.MAX_VALUE, Long.MAX_VALUE / 25 * 4 + 1_000).forEach { rate ->
            assertTrue(store.bump(spendable, txid, rate).exceptionOrNull() is SendRefusal.FeeRateOutOfRange)
            assertTrue(store.build(spendable, SendRequest(PAYEE, 1_000, rate)).exceptionOrNull() is SendRefusal.FeeRateOutOfRange)
        }
    }

    @Test
    fun `a speed up at no higher rate, of a payment received, or of no send is refused`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val (_, txid) = sentOnce(store, feeRate = 40)
        val received = store.history(spendable).getOrThrow().last().txid

        assertTrue(store.bump(spendable, txid, 40).exceptionOrNull() is SendRefusal.BumpTooLow)
        assertTrue(store.bump(spendable, received, 90).exceptionOrNull() is SendRefusal.NotReplaceable)
        assertTrue(store.bump(spendable, "00".repeat(32), 90).exceptionOrNull() is SendRefusal.NotReplaceable)
    }

    @Test
    fun `a received payment that allows replacing is not one to speed up`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000, sequence = 0xfffffffdL))
            wallet.persist(persister)
        }.getOrThrow()
        val received = store.history(spendable).getOrThrow().single()

        assertTrue(!received.canSpeedUp)
        assertTrue(store.bump(spendable, received.txid, 90).exceptionOrNull() is SendRefusal.NotReplaceable)
    }

    @Test
    fun `a speed up never adds the change of another waiting send`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val payee = org.bitcoindevkit.Address(PAYEE, org.bitcoindevkit.Network.SIGNET).use { it.scriptPubkey() }
        val (sendAll, other) = store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            val a = WalletFixtures.payment(script, 50_000, prevByte = 0x11)
            val b = WalletFixtures.payment(script, 40_000, prevByte = 0x22)
            WalletFixtures.receive(wallet, a)
            WalletFixtures.receive(wallet, b)
            fun coin(tx: org.bitcoindevkit.Transaction) = org.bitcoindevkit.OutPoint(tx.computeTxid(), 0u)
            val rate = org.bitcoindevkit.FeeRate.fromSatPerVb(2uL)
            // All of coin a to the payee, no change; and part of coin b, with change.
            val first = org.bitcoindevkit.TxBuilder().addUtxo(coin(a)).manuallySelectedOnly().drainTo(payee).feeRate(rate).finish(wallet)
            val second = org.bitcoindevkit.TxBuilder().addUtxo(coin(b)).manuallySelectedOnly()
                .addRecipient(payee, org.bitcoindevkit.Amount.fromSat(10_000uL)).feeRate(rate).finish(wallet)
            wallet.persist(persister)
            first.extractTxUncheckedFeeRate().use { it.serialize().toHexString() } to
                second.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
        }.getOrThrow()
        store.applySent(spendable, sendAll, 2).getOrThrow()
        store.applySent(spendable, other, 2).getOrThrow()
        val sendAllId = org.bitcoindevkit.Transaction(sendAll.hexToByteArray()).use { tx -> tx.computeTxid().use { it.toString() } }

        val result = store.bump(spendable, sendAllId, 90)

        // The only coin that could pay more is the second send's change, which waits for a block.
        assertTrue(result.toString(), result.exceptionOrNull() is SendRefusal.NothingToBump)
    }

    @Test
    fun `a speed up passes the own coins check only while the send it replaces waits`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val (_, txid) = sentOnce(store)
        val faster = store.bump(spendable, txid, 60).getOrThrow()

        store.withWallet(spendable) { wallet, _ ->
            org.bitcoindevkit.Psbt(faster.psbtBase64).use { psbt ->
                assertTrue(OfflineSend.spendsOnlyOwnCoins(psbt, wallet, replaces = txid))
                // Without naming what it replaces, its coin is already spent.
                assertTrue(!OfflineSend.spendsOnlyOwnCoins(psbt, wallet))
                assertTrue(!OfflineSend.spendsOnlyOwnCoins(psbt, wallet, replaces = "00".repeat(32)))
            }
        }.getOrThrow()
    }

    @Test
    fun `a sent transaction spending coins this wallet never held is not recorded`() = runTest {
        val store = OfflineWalletStore(folder.root)
        // Built from a coin of another wallet file: this one never held it.
        val elsewhere = WalletFixtures.built()

        val result = store.applySent(WalletFixtures.spendable(), WalletFixtures.unsignedHex(elsewhere.psbtBase64), 2)

        assertTrue(result.isFailure)
        assertEquals(0L, store.summary(WalletFixtures.spendable()).getOrThrow().awaitingSats)
    }

    @Test
    fun `a sent transaction spending an output of a known transaction that pays someone else is not recorded`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val other = org.bitcoindevkit.Address(PAYEE, org.bitcoindevkit.Network.SIGNET).use { it.scriptPubkey().toBytes() }
        // Pays this wallet at 0 and someone else at 1.
        val known = store.withWallet(spendable) { wallet, persister ->
            val ours = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            val tx = org.bitcoindevkit.Transaction(
                ("02000000" + "01" + "22".repeat(32) + "00000000" + "00" + "ffffffff" + "02" +
                    output(50_000, ours) + output(10_000, other) + "00000000").hexToByteArray(),
            )
            WalletFixtures.receive(wallet, tx)
            wallet.persist(persister)
            tx.computeTxid().toString()
        }.getOrThrow()
        val spendsTheirs = "02000000" + "01" + known.hexToByteArray().reversedArray().toHexString() + "01000000" +
            "00" + "ffffffff" + "01" + output(9_000, other) + "00000000"

        val result = store.applySent(spendable, spendsTheirs, 2)

        assertTrue(result.isFailure)
    }

    @Test
    fun `recording the same sent transaction again works`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            wallet.persist(persister)
        }.getOrThrow()
        val hex = WalletFixtures.unsignedHex(store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow().psbtBase64)

        assertTrue(store.applySent(spendable, hex, 2).isSuccess)
        assertTrue(store.applySent(spendable, hex, 3).isSuccess)
    }

    // Three coins, so a build that is free to choose can leave out the ones of an earlier send.
    private suspend fun threeCoins(store: OfflineWalletStore) {
        store.withWallet(WalletFixtures.spendable()) { wallet, persister ->
            listOf(50_000L, 60_000L, 100_000L).forEachIndexed { i, sats ->
                val script = wallet.peekAddress(KeychainKind.EXTERNAL, i.toUInt()).address.scriptPubkey().toBytes()
                WalletFixtures.receive(wallet, WalletFixtures.payment(script, sats, prevByte = 0x11 + i))
            }
            wallet.persist(persister)
        }.getOrThrow()
    }

    private fun coins(built: BuiltSend) = built.inputs.map { it.outpoint }.toSet()

    @Test
    fun `a build after a send that may have gone out always spends one of its coins, restart included`() = runTest {
        val spendable = WalletFixtures.spendable()
        val file = java.io.File(folder.root, "pending.json")
        val pending = PendingSend(file)
        val store = OfflineWalletStore(folder.root, tried = pending.tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        val draft = pending.set(first, spendable).getOrThrow()
        assertTrue(pending.tried.add(draft, "ab".repeat(32)).getOrThrow())
        assertTrue(pending.clear())

        // As after the app was closed: only the files are left.
        val later = OfflineWalletStore(folder.root, tried = PendingSend(file).tried)
        assertTrue(later.replacesTried(spendable))
        // bdk may pick coins at random: many builds, every one has to share a coin.
        listOf(1_000L, 30_000L, 45_000L, 55_000L, 90_000L, 150_000L, null).forEach { amount ->
            repeat(10) {
                val next = later.build(spendable, SendRequest(PAYEE, amount, 20)).getOrThrow()
                assertTrue("$amount", coins(next).intersect(coins(first)).isNotEmpty())
            }
        }
    }

    @Test
    fun `a build shares a coin with each of two sends that may have gone out`() = runTest {
        val spendable = WalletFixtures.spendable()
        val pending = PendingSend()
        val store = OfflineWalletStore(folder.root, tried = pending.tried)
        threeCoins(store)
        val all = store.build(spendable, SendRequest(PAYEE, null, 20)).getOrThrow()
        // Two sends with no coin in common: one coin can't stand for both.
        val tried = all.inputs.take(2).map { input ->
            pending.tried.add(pending.set(all.copy(inputs = listOf(input)), spendable).getOrThrow(), input.outpoint)
            input.outpoint
        }
        assertEquals(2, pending.tried.all.value.size)
        repeat(10) {
            val next = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
            assertTrue(coins(next).containsAll(tried))
        }
    }

    @Test
    fun `with no coin of a send that may have gone out free to spend, nothing is built`() = runTest {
        val spendable = WalletFixtures.spendable()
        val pending = PendingSend()
        val store = OfflineWalletStore(folder.root, tried = pending.tried)
        threeCoins(store)
        val went = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        store.applySent(spendable, WalletFixtures.signed(went.psbtBase64), 2).getOrThrow()
        // Its change waits for a block, so no build may spend it.
        val change = store.withWallet(spendable) { wallet, _ ->
            wallet.listUnspent().single { it.keychain == KeychainKind.INTERNAL }.outpoint
        }.getOrThrow()
        val draft = pending.set(went, spendable).getOrThrow()
        val onChange = went.copy(inputs = went.inputs.map { it.copy(outpoint = "${change.txid}:${change.vout}") })
        pending.tried.add(draft.copy(built = onChange), "a")

        val refused = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).exceptionOrNull()
        assertTrue("$refused", refused is SendRefusal.LastMayStillGo)
    }

    @Test
    fun `once a send that may have gone out is recorded, the next build is free of it`() = runTest {
        val spendable = WalletFixtures.spendable()
        val pending = PendingSend()
        val store = OfflineWalletStore(folder.root, tried = pending.tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        pending.tried.add(pending.set(first, spendable).getOrThrow(), "a")
        pending.clear()
        store.applySent(spendable, WalletFixtures.signed(first.psbtBase64), 2).getOrThrow()

        assertFalse(store.replacesTried(spendable))
        val next = store.build(spendable, SendRequest(PAYEE, 10_000, 20, payAgain = true)).getOrThrow()
        assertTrue(coins(next).intersect(coins(first)).isEmpty())
    }

    @Test
    fun `mined coins too young to spend are shown apart, not as coins to spend`() = runTest {
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root)
        val summary = store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.coinbase(script, 50_000))
            wallet.persist(persister)
        }.let { store.summary(spendable).getOrThrow() }

        assertEquals(50_000L, summary.youngSats)
        assertEquals(0L, summary.confirmedSats + summary.pendingSats)
        assertEquals(0, summary.coinCount)
    }

    private companion object {
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
    }

    private fun output(sats: Long, script: ByteArray): String =
        ByteArray(8) { (sats shr (8 * it)).toByte() }.toHexString() + "%02x".format(script.size) + script.toHexString()


    private val start = org.bitcoindevkit.BlockId(
        296_870u,
        org.bitcoindevkit.BlockHash.fromString("000000068d38e9cfa53268a08b32dab55118a58e5212729b016ee3c9c66387a6"),
    )
    private val elsewhere = ByteArray(22).also { it[1] = 0x14 }
    private val scans = mutableListOf<org.bitcoindevkit.ScanType>()

    private fun script(wallet: org.bitcoindevkit.Wallet, index: UInt) =
        wallet.peekAddress(KeychainKind.EXTERNAL, index).address.scriptPubkey().toBytes()

    // Stands in for passes of a read from peers: pass n does passes[n - 1], or finds nothing new
    // past the end. A pass applies its blocks newest first, so a coin's spend paying nothing back
    // to the wallet is only kept by a pass after the one that found the coin.
    private fun peersStore(vararg passes: (org.bitcoindevkit.Wallet) -> Unit) =
        OfflineWalletStore(folder.root, peersRead = { wallet, _, scan ->
            scans += scan
            passes.getOrNull(scans.size - 1)?.invoke(wallet)
        })

    private val coin0 = { w: org.bitcoindevkit.Wallet -> WalletFixtures.payment(script(w, 0u), 50_000, prevByte = 0x21) }
    private val coin1 = { w: org.bitcoindevkit.Wallet -> WalletFixtures.payment(script(w, 1u), 40_000, prevByte = 0x22) }

    @Test
    fun `a coin spent within one read from peers is found spent`() = runTest {
        val store = peersStore(
            { w -> WalletFixtures.receive(w, coin0(w)) },
            { w -> WalletFixtures.receive(w, WalletFixtures.sweep(coin0(w), elsewhere, 49_000)) },
        )

        val summary = store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("1m")).getOrThrow()

        assertEquals(0, summary.coinCount)
        // Until a pass finds nothing new, each over the same blocks from the same start.
        assertEquals(3, scans.size)
        scans.forEach {
            val again = it as org.bitcoindevkit.ScanType.Recovery
            assertEquals(296_870u, (again.checkpoint as org.bitcoindevkit.RecoveryPoint.Other).birthday.height)
            // The client looks at this many addresses from the first: one past the 100 the wallet watches.
            assertEquals(101u, again.usedScriptIndex)
        }
    }

    @Test
    fun `a coin found only by a later pass is found spent too`() = runTest {
        // The second pass watches a further address and finds its coin, but not yet its spend.
        val store = peersStore(
            { w -> WalletFixtures.receive(w, coin0(w)) },
            { w -> WalletFixtures.receive(w, coin1(w)) },
            { w -> WalletFixtures.receive(w, WalletFixtures.sweep(coin1(w), elsewhere, 39_000)) },
        )

        val summary = store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("1m")).getOrThrow()

        assertEquals(1, summary.coinCount)
        assertEquals(50_000L, summary.pendingSats)
        assertEquals(4, scans.size)
    }

    @Test
    fun `a coin of a known transaction found by a later pass is found spent too`() = runTest {
        // One payment to the 141st address, past the 100 watched at first, and to the 51st: taken
        // in once, the wallet holds only the second coin. A pass sees a coin's spend only if that
        // coin was held before it began.
        val batch = { w: org.bitcoindevkit.Wallet ->
            WalletFixtures.batch(listOf(script(w, 140u) to 20_000L, script(w, 50u) to 30_000L), prevByte = 0x23)
        }
        val store = OfflineWalletStore(folder.root, peersRead = { wallet, _, scan ->
            scans += scan
            val payment = batch(wallet)
            val farCoin = wallet.listOutput().any { out ->
                out.outpoint.vout == 0u && out.outpoint.txid.toString() == payment.computeTxid().toString()
            }
            when {
                scans.size == 1 -> WalletFixtures.receive(wallet, payment)
                farCoin -> WalletFixtures.receive(wallet, WalletFixtures.sweep(payment, elsewhere, 19_000, vout = 0))
            }
        })

        val summary = store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("1m")).getOrThrow()

        assertEquals(1, summary.coinCount)
        assertEquals(30_000L, summary.pendingSats)
    }

    @Test
    fun `a coin of a held payment the wallet only indexes when reopened is found spent`() = runTest {
        // One payment to the 231st, 151st and 100th addresses, in that order. Taken in once, the
        // wallet holds only its last coin; as with a pass's update, later passes don't index a
        // payment held already. A pass sees a coin's spend only if that coin was held before it.
        val batch = { w: org.bitcoindevkit.Wallet ->
            WalletFixtures.batch(
                listOf(script(w, 230u) to 20_000L, script(w, 150u) to 30_000L, script(w, 99u) to 40_000L),
                prevByte = 0x24,
            )
        }
        val spendable = WalletFixtures.spendable()
        val store = OfflineWalletStore(folder.root, peersRead = { wallet, _, scan ->
            scans += scan
            val payment = batch(wallet)
            val farCoin = wallet.listOutput().any { out ->
                out.outpoint.vout == 0u && out.outpoint.txid.toString() == payment.computeTxid().toString()
            }
            when {
                scans.size == 1 -> WalletFixtures.receive(wallet, payment)
                farCoin -> WalletFixtures.receive(wallet, WalletFixtures.sweep(payment, elsewhere, 19_000, vout = 0))
            }
        })

        store.syncFromPeers(spendable, start, kotlin.time.Duration.parse("1m")).getOrThrow()

        // Opened again from its file, as after a restart, the wallet shows only coins not spent.
        val reopened = OfflineWalletStore(folder.root).summary(spendable).getOrThrow()
        assertEquals(2, reopened.coinCount)
        assertEquals(70_000L, reopened.pendingSats)
    }

    @Test
    fun `copies a stopped read left behind are removed, and a read leaves none`() = runTest {
        val spendable = WalletFixtures.spendable()
        val leftover = java.io.File(folder.root, spendable.fileKey + ".reading-1.sqlite").apply { writeText("old") }
        val journal = java.io.File(folder.root, spendable.fileKey + ".reading-1.sqlite-journal").apply { writeText("old") }

        peersStore({ w -> WalletFixtures.receive(w, coin0(w)) })
            .syncFromPeers(spendable, start, kotlin.time.Duration.parse("1m")).getOrThrow()

        assertTrue(!leftover.exists() && !journal.exists())
        assertTrue(folder.root.listFiles()!!.none { it.name.contains(".reading-") })
        assertEquals(1, OfflineWalletStore(folder.root).summary(spendable).getOrThrow().coinCount)
    }

    @Test
    fun `a read whose passes keep finding new transactions saves nothing`() = runTest {
        val store = OfflineWalletStore(folder.root, peersRead = { wallet, _, scan ->
            scans += scan
            kotlinx.coroutines.delay(10)
            WalletFixtures.receive(wallet, WalletFixtures.payment(script(wallet, 0u), 1_000, prevByte = scans.size % 256))
        })

        val result = store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("2s"))

        assertTrue(result.isFailure)
        assertEquals(0, store.summary(WalletFixtures.spendable()).getOrThrow().coinCount)
    }

    @Test
    fun `a later read starts seven saved blocks back, never before the start`() {
        fun at(height: Int) = org.bitcoindevkit.BlockId(
            height.toUInt(),
            org.bitcoindevkit.BlockHash.fromString("%064x".format(height)),
        )
        val genesis = at(0)

        assertEquals(296_870u, readFrom(listOf(genesis), start).height)
        assertEquals(300_002u, readFrom(listOf(genesis) + (300_000..300_009).map(::at), start).height)
        assertEquals(296_870u, readFrom(listOf(genesis) + (300_000..300_002).map(::at), start).height)
    }

    @Test
    fun `a read from peers that fails part way saves nothing and keeps nothing in memory`() = runTest {
        val store = peersStore(
            { w -> WalletFixtures.receive(w, coin0(w)) },
            { _ -> error("no peers") },
        )

        val result = store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("1m"))

        assertTrue(result.isFailure)
        assertEquals(0, store.summary(WalletFixtures.spendable()).getOrThrow().coinCount)
    }

    @Test
    fun `a read from peers that finds nothing new is not repeated`() = runTest {
        val store = OfflineWalletStore(folder.root, peersRead = { _, _, scan -> scans += scan })

        store.syncFromPeers(WalletFixtures.spendable(), start, kotlin.time.Duration.parse("1m")).getOrThrow()

        assertEquals(1, scans.size)
    }

    @Test
    fun `a change that fails before it is saved is not kept in memory`() = runTest {
        val store = OfflineWalletStore(folder.root)
        val spendable = WalletFixtures.spendable()

        val result = store.withWallet(spendable) { wallet, _ ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
            error("the save failed")
        }

        assertTrue(result.isFailure)
        assertEquals(0, store.summary(spendable).getOrThrow().coinCount)
    }
}
