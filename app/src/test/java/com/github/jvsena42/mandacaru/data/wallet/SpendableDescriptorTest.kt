package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures.ORIGIN_84
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures.WPKH
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures.XPUB_84
import org.bitcoindevkit.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpendableDescriptorTest {

    private fun check(descriptor: String, network: Network = Network.SIGNET) =
        SpendableDescriptor.check(descriptor, network)

    @Test
    fun `a single key multipath descriptor is usable`() {
        listOf(
            WPKH,
            "sh(wpkh($ORIGIN_84$XPUB_84/<0;1>/*))",
            "pkh($ORIGIN_84$XPUB_84/<0;1>/*)",
            "tr($ORIGIN_84$XPUB_84/<0;1>/*)",
        ).forEach { descriptor ->
            val result = check(descriptor)
            assertTrue(descriptor, result is SpendableCheck.Usable)
            assertTrue((result as SpendableCheck.Usable).descriptor.hasKeyOrigin)
        }
    }

    @Test
    fun `multisig and script trees are not single key`() {
        assertEquals(
            SpendableCheck.NotSingleKey,
            check("wsh(sortedmulti(1,$ORIGIN_84$XPUB_84/<0;1>/*,$ORIGIN_84$XPUB_84/<2;3>/*))"),
        )
        assertEquals(
            SpendableCheck.NotSingleKey,
            check("tr($ORIGIN_84$XPUB_84/<0;1>/*,pk($ORIGIN_84$XPUB_84/<2;3>/*))"),
        )
    }

    @Test
    fun `a descriptor with one path has no change path`() {
        assertEquals(SpendableCheck.NoChangePath, check("wpkh($ORIGIN_84$XPUB_84/0/*)"))
    }

    @Test
    fun `paths other than receive 0 and change 1 are not used`() {
        assertEquals(SpendableCheck.NoChangePath, check("wpkh($ORIGIN_84$XPUB_84/<1;0>/*)"))
        assertEquals(SpendableCheck.NoChangePath, check("wpkh($ORIGIN_84$XPUB_84/<2;3>/*)"))
    }

    @Test
    fun `a descriptor for another network or not a descriptor is unreadable`() {
        assertEquals(SpendableCheck.Unreadable, check(WPKH, Network.BITCOIN))
        assertEquals(SpendableCheck.Unreadable, check("not a descriptor"))
    }

    @Test
    fun `a key with no origin is usable but says so`() {
        val result = check("wpkh($XPUB_84/<0;1>/*)") as SpendableCheck.Usable
        assertFalse(result.descriptor.hasKeyOrigin)
    }

    @Test
    fun `the file key follows the descriptor and the network`() {
        val signet = WalletFixtures.spendable()
        assertEquals(signet.fileKey, WalletFixtures.spendable().fileKey)
        assertNotEquals(signet.fileKey, WalletFixtures.spendable(network = Network.TESTNET4).fileKey)
        assertNotEquals(signet.fileKey, WalletFixtures.spendable("pkh($ORIGIN_84$XPUB_84/<0;1>/*)").fileKey)
    }
}
