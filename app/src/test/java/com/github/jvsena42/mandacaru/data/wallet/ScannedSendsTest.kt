package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.BlockHash
import org.bitcoindevkit.BlockId
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalStdlibApi::class, ExperimentalCoroutinesApi::class)
class ScannedSendsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val spendable = WalletFixtures.spendable()
    private val preferences = MapPreferences()
    private val wallets = SavedWallets(preferences)
    private val store by lazy { OfflineWalletStore(folder.root) }
    private val signed = WalletFixtures.signed(WalletFixtures.built().psbtBase64)

    private suspend fun coinSats(): Long = store.summary(spendable).getOrThrow().let { it.confirmedSats + it.pendingSats }

    // The check has a time limit: its file work must run on the same clock, or the test's jumps past it.
    private fun TestScope.onTestClock() = OfflineWalletStore(folder.root, StandardTestDispatcher(testScheduler))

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
    fun `a bad signature over a kept wallet's coins is told, a good one and other people's coins aren't`() = runTest {
        val psbt = WalletFixtures.built().psbtBase64
        val bad = listOf(WalletFixtures.signedLooking(psbt), WalletFixtures.changeOneSignatureByte(signed), WalletFixtures.unsignedHex(psbt))
        wallets.add(Network.SIGNET, spendable.text)
        val before = ScannedSends(onTestClock(), wallets)
        (bad + signed).forEach { assertFalse("not this wallet's coin yet", before.hasBadSignature(it)) }
        fund()
        // Opened after the coin came: a store keeps its wallet open and wouldn't see it.
        val sends = ScannedSends(onTestClock(), wallets)
        bad.forEach { assertTrue(sends.hasBadSignature(it)) }
        assertFalse(sends.hasBadSignature(signed))
        assertEquals("only looked at", 50_000L, coinSats())
    }

    @Test
    fun `with a wallet or list that can't be read no signature is called bad`() = runTest {
        val bad = WalletFixtures.signedLooking(WalletFixtures.built().psbtBase64)
        wallets.add(Network.SIGNET, spendable.text)
        File(folder.root, spendable.fileKey + ".sqlite").writeText("not a wallet file at all")
        assertFalse(ScannedSends(onTestClock(), wallets).hasBadSignature(bad))
        preferences.failReads = true
        assertFalse(ScannedSends(onTestClock(), wallets).hasBadSignature(bad))
    }

    @Test
    fun `a wallet busy with a long read holds a send up for seconds only`() = runTest {
        val busy = OfflineWalletStore(folder.root, StandardTestDispatcher(testScheduler), peersRead = { _, _, _ -> awaitCancellation() })
        wallets.add(Network.SIGNET, spendable.text)
        val genesis = BlockId(0u, BlockHash.fromString("00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6"))
        val read = launch { busy.syncFromPeers(spendable, genesis, 30.minutes) }
        runCurrent()
        assertFalse(ScannedSends(busy, wallets).hasBadSignature(WalletFixtures.signedLooking(WalletFixtures.built().psbtBase64)))
        assertTrue("$currentTime", currentTime in 1..5_000)
        assertTrue(read.isActive)
        read.cancel()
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
