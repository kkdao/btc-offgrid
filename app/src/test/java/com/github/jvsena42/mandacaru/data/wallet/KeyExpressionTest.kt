package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A signer's public key QR, "[fingerprint/path]key", read as a single-key wallet. */
class KeyExpressionTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val tpub = WalletFixtures.XPUB_84
    private val vpub = DescriptorUtils.electrumKeyFor(WalletFixtures.WPKH)!!

    private fun read(text: String): Result<String>? = DescriptorUtils.keyExpressionDescriptor(text)

    private fun refusal(text: String): String? = read(text)?.exceptionOrNull()?.message

    @Test
    fun `the key a signer shows becomes its wallet, with the same first address`() = runTest {
        val descriptor = read("[73c5da0a/84h/1h/0h]$tpub")!!.getOrThrow()

        assertEquals("wpkh([73c5da0a/84h/1h/0h]$tpub/<0;1>/*)", descriptor)
        val check = SpendableDescriptor.check(descriptor, org.bitcoindevkit.Network.SIGNET)
        val spendable = (check as SpendableCheck.Usable).descriptor
        assertTrue(spendable.hasKeyOrigin)
        val address = OfflineWalletStore(folder.root).receiveAddress(spendable).getOrThrow()
        assertEquals(WalletFixtures.FIRST_ADDRESS_84, address.address)
    }

    @Test
    fun `a vpub, apostrophes and a capital fingerprint read as the same wallet`() {
        val expected = "wpkh([73c5da0a/84'/1'/0']$tpub/<0;1>/*)"

        assertEquals(vpub.take(4), "vpub")
        assertEquals(expected, read("[73C5DA0A/84'/1'/0']$vpub")!!.getOrThrow())
        assertEquals(expected, DescriptorUtils.wrapDescriptorIfNeeded(" [73c5da0a/84'/1'/0']$vpub\n"))
        assertEquals(expected, DescriptorUtils.extractDescriptor("[73c5da0a/84'/1'/0']$vpub"))
    }

    @Test
    fun `the path's first step names the address type`() {
        assertEquals("pkh([73c5da0a/44h/1h/0h]$tpub/<0;1>/*)", read("[73c5da0a/44h/1h/0h]$tpub")!!.getOrThrow())
        assertEquals("sh(wpkh([73c5da0a/49h/1h/0h]$tpub/<0;1>/*))", read("[73c5da0a/49h/1h/0h]$tpub")!!.getOrThrow())
        assertEquals("tr([73c5da0a/86h/1h/0h]$tpub/<0;1>/*)", read("[73c5da0a/86h/1h/0h]$tpub")!!.getOrThrow())
    }

    @Test
    fun `a vpub on a path for another address type is refused`() {
        val reason = refusal("[73c5da0a/44h/1h/0h]$vpub")

        assertTrue(reason, reason!!.contains("different address types"))
    }

    @Test
    fun `a multisig path, or a first step that isn't hardened, is refused`() {
        val multisig = refusal("[73c5da0a/48h/1h/0h]$tpub")
        val soft = refusal("[73c5da0a/84/1h/0h]$tpub")

        assertTrue(multisig, multisig!!.contains("not one for a single-key wallet"))
        assertTrue(soft, soft!!.contains("not one for a single-key wallet"))
    }

    @Test
    fun `a path that isn't the key's is refused`() {
        val otherAccount = refusal("[73c5da0a/84h/1h/1h]$tpub")
        val shorter = refusal("[73c5da0a/84h/0h]$tpub")
        val softLast = refusal("[73c5da0a/84h/1h/0]$tpub")

        listOf(otherAccount, shorter, softLast).forEach { assertTrue(it, it!!.contains("doesn't match the key")) }
    }

    @Test
    fun `a key with a changed character is refused`() {
        val changed = tpub.dropLast(1) + if (tpub.last() == 'a') 'b' else 'a'

        assertTrue(refusal("[73c5da0a/84h/1h/0h]$changed")!!.contains("bad checksum"))
    }

    @Test
    fun `text that isn't a key with its origin is left to the other readers`() {
        assertNull(read(WalletFixtures.WPKH))
        assertNull(read(tpub))
        assertNull(read("[73c5da0a/84h/1h/0h]$tpub/<0;1>/*"))
        assertNull(read("[73c5da0a/84h/1h/0h]xprv9s21ZrQH143K3QTDL4LXw2F7HEK3wJUD2nW2nRk4stbPy6cq3jPPqjiChkVvvNKmPGJxWUtg6LnF5kejMRNNU3TGtRBeJgk33yuGBxrMPHi"))
    }

    @Test
    fun `a capital H for hardened reads as the same wallet, written so it loads`() {
        val descriptor = read("[73c5da0a/84H/1H/0H]$tpub")!!.getOrThrow()

        assertEquals("wpkh([73c5da0a/84h/1h/0h]$tpub/<0;1>/*)", descriptor)
        assertTrue(SpendableDescriptor.check(descriptor, org.bitcoindevkit.Network.SIGNET) is SpendableCheck.Usable)
    }

    @Test
    fun `a vpub with a path after it is converted, the path kept`() {
        assertEquals("wpkh($tpub/0/*)", DescriptorUtils.wrapDescriptorIfNeeded("$vpub/0/*"))
    }
}
