package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalStdlibApi::class)
class ScannedSendsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val spendable = WalletFixtures.spendable()
    private val preferences = MapPreferences()
    private val wallets = SavedWallets(preferences)
    private val store by lazy { OfflineWalletStore(folder.root) }
    private val signed = WalletFixtures.signed(WalletFixtures.built().psbtBase64)

    private suspend fun coinSats(): Long = store.summary(spendable).getOrThrow().let { it.confirmedSats + it.pendingSats }

    // The same coin as [WalletFixtures.built] spends.
    private suspend fun fund() = store.withWallet(spendable) { wallet, persister ->
        val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
        WalletFixtures.receive(wallet, WalletFixtures.payment(script, 50_000))
        wallet.persist(persister)
    }.getOrThrow()

    @Test
    fun `a sent transaction marks its coins spent in the kept wallet that has them`() = runTest {
        wallets.add(Network.SIGNET, spendable.text)
        fund()
        assertEquals(50_000L, coinSats())
        assertTrue(ScannedSends(store, wallets).record(signed, 2))
        assertEquals(0L, coinSats())
    }

    @Test
    fun `one that spends no kept wallet's coins changes nothing`() = runTest {
        assertTrue(ScannedSends(store, wallets).record(signed, 2))
        wallets.add(Network.SIGNET, spendable.text)
        assertTrue(ScannedSends(store, wallets).record(signed, 2))
        assertEquals(0, store.history(spendable).getOrThrow().size)
    }

    @Test
    fun `with a wallet that can't be read it isn't known whose coins it spent`() = runTest {
        wallets.add(Network.SIGNET, spendable.text)
        File(folder.root, spendable.fileKey + ".sqlite").writeText("not a wallet file at all")
        assertFalse(ScannedSends(store, wallets).record(signed, 2))
    }

    @Test
    fun `with a wallet list that can't be read it isn't known whose coins it spent`() = runTest {
        preferences.failReads = true
        assertFalse(ScannedSends(store, wallets).record(signed, 2))
    }

    @Test
    fun `one with a made up or changed signature is not taken as the wallet's own send`() = runTest {
        wallets.add(Network.SIGNET, spendable.text)
        fund()
        val built = WalletFixtures.built()
        listOf(
            WalletFixtures.signedLooking(built.psbtBase64),
            WalletFixtures.changeOneSignatureByte(signed),
            WalletFixtures.signed(built.psbtBase64, account = 1),
            WalletFixtures.unsignedHex(built.psbtBase64),
        ).forEach { bad ->
            // Not known to have gone, so it stays among the sends that may have.
            assertFalse(ScannedSends(store, wallets).record(bad, 2))
            assertEquals(50_000L, coinSats())
            assertEquals(1, store.history(spendable).getOrThrow().size)
        }
    }

    @Test
    fun `one with a bad signature recorded by an older version can't be sped up`() = runTest {
        fund()
        val bad = org.bitcoindevkit.Transaction(WalletFixtures.signedLooking(WalletFixtures.built().psbtBase64).hexToByteArray())
        store.withWallet(spendable) { wallet, persister ->
            WalletFixtures.receive(wallet, bad)
            wallet.persist(persister)
        }.getOrThrow()
        val line = store.history(spendable).getOrThrow().single { it.sentSats > 0 }

        assertFalse(line.canSpeedUp)
        assertTrue(store.bump(spendable, line.txid, 60).exceptionOrNull() is SendRefusal.NotReplaceable)
    }

    @Test
    fun `one signed by the wallet's own key can be sped up`() = runTest {
        wallets.add(Network.SIGNET, spendable.text)
        fund()
        assertTrue(ScannedSends(store, wallets).record(signed, 2))
        val line = store.history(spendable).getOrThrow().single { it.sentSats > 0 }

        assertTrue(line.canSpeedUp)
        assertEquals(line.txid, store.bump(spendable, line.txid, 60).getOrThrow().replacesTxid)
    }
}
