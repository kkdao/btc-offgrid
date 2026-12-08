package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
}
