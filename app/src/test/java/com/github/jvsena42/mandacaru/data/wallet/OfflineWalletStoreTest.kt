package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.junit.Assert.assertEquals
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
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, 2)).getOrThrow()
        val change = built.outputs.single { it.kind == OutputKind.CHANGE }.sats
        // The wallet does not check signatures, so the unsigned transaction stands in for the signed one.
        val sentHex = org.bitcoindevkit.Psbt(built.psbtBase64).use { psbt ->
            psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
        }

        val summary = store.applySent(spendable, sentHex, nowSeconds = 2).getOrThrow()

        assertEquals(1, summary.coinCount)
        assertEquals(change, summary.pendingSats)
        val again = OfflineWalletStore(folder.root).build(spendable, SendRequest(PAYEE, 30_000, 2))
        assertTrue(again.exceptionOrNull() is SendRefusal.NotEnough)
    }

    private companion object {
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
    }
}
