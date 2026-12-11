package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.DerivationPath
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorSecretKey
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Mnemonic
import org.bitcoindevkit.Network
import org.bitcoindevkit.Persister
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.SignOptions
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.Wallet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Each kind of single key wallet the app takes: a send built from its public descriptor and
 * signed with its key passes; the same send with one signature byte changed does not.
 */
@OptIn(ExperimentalStdlibApi::class)
class SignatureCheckTest {

    // The signer's PSBT from the last [withSigned], finalized.
    private var lastSignedPsbt = ""

    private val kinds = listOf("wpkh" to "84", "sh(wpkh" to "49", "pkh" to "44", "tr" to "86")

    @Test
    fun `each kind of wallet's own signature passes`() {
        kinds.forEach { (kind, purpose) ->
            withSigned(kind, purpose) { built, wallet, signed ->
                assertEquals(kind, emptyList<String>(), BuiltMatch.differences(signed, built, wallet))
            }
        }
    }

    @Test
    fun `each kind of wallet refuses a well shaped signature that is not valid`() {
        kinds.forEach { (kind, purpose) ->
            withSigned(kind, purpose) { built, wallet, signed ->
                assertEquals(kind, listOf(NOT_VALID), BuiltMatch.differences(WalletFixtures.changeOneSignatureByte(signed), built, wallet))
            }
        }
    }

    @Test
    fun `a signature that doesn't sign the whole transaction is refused`() {
        withSigned("wpkh", "84") { built, wallet, signed ->
            val sig = Transaction(signed.hexToByteArray()).use { it.input()[0].witness[0].toHexString() }
            // SIGHASH_NONE in place of SIGHASH_ALL.
            val none = signed.replace(sig, sig.dropLast(2) + "02")
            assertEquals(listOf(NOT_ALL), BuiltMatch.differences(none, built, wallet))
        }
        withSigned("tr", "86") { built, wallet, signed ->
            val sig = Transaction(signed.hexToByteArray()).use { it.input()[0].witness[0].toHexString() }
            val none = signed.replace("40$sig", "41${sig}02")
            assertEquals(listOf(NOT_ALL), BuiltMatch.differences(none, built, wallet))
        }
    }

    @Test
    fun `a stored build that is final already is not trusted`() {
        withSigned("wpkh", "84") { built, wallet, signed ->
            // The stored PSBT carries final unlocking data: finalizing would skip it unchecked.
            assertEquals(listOf(NOT_VALID), BuiltMatch.differences(signed, built.copy(psbtBase64 = lastSignedPsbt), wallet))
        }
    }

    @Test
    fun `a made up witness of the right shape is refused`() {
        val built = WalletFixtures.built()
        val looking = WalletFixtures.signedLooking(built.psbtBase64)
        assertEquals(listOf(NOT_VALID), BuiltMatch.differences(looking, built, WalletFixtures.spendable()))
    }

    @Test
    fun `a signature from another key is refused`() {
        val built = WalletFixtures.built()
        val other = WalletFixtures.signed(built.psbtBase64, account = 1)
        assertFalse(BuiltMatch.differences(other, built, WalletFixtures.spendable()).isEmpty())
    }

    /** Builds a send from the public [kind] wallet at [purpose]' and signs it with its key. */
    private fun withSigned(kind: String, purpose: String, check: (BuiltSend, SpendableDescriptor, String) -> Unit) {
        val close = if (kind.startsWith("sh(")) "))" else ")"
        val account = DescriptorSecretKey(Network.SIGNET.kind(), Mnemonic.fromString(WORDS), null)
            .derive(DerivationPath("m/$purpose'/1'/0'"))
        val key = account.toString().removeSuffix("/*")
        val public = account.asPublic().toString().removeSuffix("/*")
        val watched = WalletFixtures.spendable("$kind($public/<0;1>/*$close")
        val persisters = listOf(Persister.newInMemory(), Persister.newInMemory())
        val watch = Descriptor(watched.text, Network.SIGNET.kind()).use {
            Wallet.createFromTwoPathDescriptor(it, Network.SIGNET, persisters[0], 25u)
        }
        val signer = Wallet(
            Descriptor("$kind($key/0/*$close", Network.SIGNET.kind()),
            Descriptor("$kind($key/1/*$close", Network.SIGNET.kind()),
            Network.SIGNET,
            persisters[1],
            25u,
        )
        try {
            val script = watch.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            val coin = WalletFixtures.payment(script, 50_000)
            WalletFixtures.receive(watch, coin)
            WalletFixtures.receive(signer, WalletFixtures.payment(script, 50_000))
            val built = OfflineSend.build(watch, Network.SIGNET, SendRequest(PAYEE, 30_000, 20))
            val signed = Psbt(built.psbtBase64).use { psbt ->
                signer.sign(psbt, SignOptions(true, null, false, true, true, true))
                lastSignedPsbt = psbt.serialize()
                psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
            }
            check(built, watched, signed)
        } finally {
            watch.close()
            signer.close()
            persisters.forEach { it.close() }
        }
    }

    private companion object {
        const val NOT_VALID = "A signature in it isn't valid for the coin it spends."
        const val NOT_ALL = "A signature in it doesn't sign the whole transaction."
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        const val WORDS = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    }
}
