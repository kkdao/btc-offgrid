package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.runBlocking
import org.bitcoindevkit.BlockHash
import org.bitcoindevkit.BlockId
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.minutes

/**
 * Reads a signet wallet's coins from real signet nodes over compact block filters. It needs
 * the internet, so it runs only with PEERS_NETWORK_TEST=1 and is skipped otherwise.
 */
class OfflineWalletStorePeersTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a signet wallet is read from ordinary signet nodes, then read again from where it ended`() {
        Assume.assumeTrue(System.getenv("PEERS_NETWORK_TEST") == "1")
        runBlocking {
            val store = OfflineWalletStore(folder.root)
            val start = BlockId(
                296_870u,
                BlockHash.fromString("000000068d38e9cfa53268a08b32dab55118a58e5212729b016ee3c9c66387a6"),
            )

            val first = store.syncFromPeers(WalletFixtures.spendable(), start, 15.minutes).getOrThrow()
            println("first read: $first")
            assertTrue(first.tipHeight > 334_000)

            val again = store.syncFromPeers(WalletFixtures.spendable(), start, 15.minutes).getOrThrow()
            println("second read: $again")
            assertTrue(again.tipHeight >= first.tipHeight)
        }
    }
}
