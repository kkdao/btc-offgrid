package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletChoiceTest {

    @Test
    fun `a wallet is named by its key's fingerprint and kind`() {
        val choice = WalletChoice.of("wpkh([D34DB33F/84h/1h/0h]tpubX/<0;1>/*)#abcd", Network.SIGNET, isInUse = true)

        assertEquals("d34db33f", choice.fingerprint)
        assertEquals(WalletChoice.Type.NATIVE_SEGWIT, choice.type)
        assertFalse(choice.isPublicTestSeed)
    }

    @Test
    fun `every kind of descriptor is told apart`() {
        assertEquals(WalletChoice.Type.NESTED_SEGWIT, WalletChoice.of("sh(wpkh([d34db33f/49h/1h/0h]tpubX/0/*))", null, false).type)
        assertEquals(WalletChoice.Type.TAPROOT, WalletChoice.of("tr([d34db33f/86h/1h/0h]tpubX/0/*)", null, false).type)
        assertEquals(WalletChoice.Type.LEGACY, WalletChoice.of("pkh([d34db33f/44h/1h/0h]tpubX/0/*)", null, false).type)
        assertEquals(WalletChoice.Type.MULTISIG, WalletChoice.of("wsh(sortedmulti(2,[aaaaaaaa]tpubA/0/*,[bbbbbbbb]tpubB/0/*))", null, false).type)
        assertEquals(WalletChoice.Type.OTHER, WalletChoice.of("addr(tb1qxyz)", null, false).type)
    }

    @Test
    fun `a key with no fingerprint has none`() {
        assertNull(WalletChoice.of("wpkh(tpubX/0/*)", null, false).fingerprint)
    }

    @Test
    fun `the public test seed is recognised by its fingerprint`() {
        assertTrue(WalletChoice.of("wpkh([73c5da0a/84h/1h/0h]tpubX/<0;1>/*)", Network.SIGNET, true).isPublicTestSeed)
        assertTrue(WalletChoice.of("wpkh([73C5DA0A/84'/0'/0']xpubX/0/*)", Network.BITCOIN, true).isPublicTestSeed)
    }

    @Test
    fun `the public test seed's key is named so whatever fingerprint is written before it`() {
        val relabelled = WalletChoice.of("wpkh([0badf00d/84h/1h/0h]${WalletFixtures.XPUB_84}/<0;1>/*)", Network.SIGNET, isInUse = true)

        org.junit.Assert.assertTrue(relabelled.isPublicTestSeed)
    }

    @Test
    fun `an account other than 0 is named`() {
        val first = WalletChoice.of(WalletFixtures.WPKH, Network.SIGNET, isInUse = true)
        val second = WalletChoice.of("wpkh([73c5da0a/84h/1h/1h]${WalletFixtures.XPUB_84}/<0;1>/*)", Network.SIGNET, isInUse = false)

        org.junit.Assert.assertNull(first.account)
        org.junit.Assert.assertEquals(1L, second.account)
    }
}
