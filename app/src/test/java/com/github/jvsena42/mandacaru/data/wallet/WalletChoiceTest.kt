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

    @Test
    fun `the public test seed's key written with no parent data is still named`() {
        // The same key and chain code with depth, parent fingerprint and child number cleared, as
        // a QR that leaves out the key's origin can give it.
        val bare = com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils.base58CheckDecode(WalletFixtures.XPUB_84)!!
            .also { it.fill(0, 4, 13) }
        val choice = WalletChoice.of("wpkh(${base58Check(bare)}/<0;1>/*)", Network.SIGNET, isInUse = true)

        assertTrue(choice.isPublicTestSeed)
    }

    @Test
    fun `a wallet with one key of the public test seed among others is not named anyone can spend`() {
        val other = org.bitcoindevkit.DescriptorSecretKey(
            org.bitcoindevkit.NetworkKind.TEST,
            org.bitcoindevkit.Mnemonic(org.bitcoindevkit.WordCount.WORDS12),
            null,
        ).use { secret ->
            org.bitcoindevkit.Descriptor.newBip84(secret, org.bitcoindevkit.KeychainKind.EXTERNAL, org.bitcoindevkit.NetworkKind.TEST)
                .use { Regex("""\[[^\]]+\]tpub[1-9A-HJ-NP-Za-km-z]+""").find(it.toString())!!.value }
        }
        val joint = "wsh(sortedmulti(2,$ORIGIN_OF_TEST${WalletFixtures.XPUB_84}/<0;1>/*,$other/<0;1>/*))"

        org.junit.Assert.assertFalse(WalletChoice.of(joint, Network.SIGNET, isInUse = true).isPublicTestSeed)
    }

    private fun base58Check(payload: ByteArray): String {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val data = payload + sha.digest(sha.digest(payload)).copyOf(4)
        var n = java.math.BigInteger(1, data)
        val out = StringBuilder()
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        while (n > java.math.BigInteger.ZERO) {
            val (q, r) = n.divideAndRemainder(java.math.BigInteger.valueOf(58))
            out.append(alphabet[r.toInt()])
            n = q
        }
        data.takeWhile { it == 0.toByte() }.forEach { _ -> out.append('1') }
        return out.reverse().toString()
    }

    private companion object {
        const val ORIGIN_OF_TEST = "[73c5da0a/48h/1h/0h/2h]"
    }
}
