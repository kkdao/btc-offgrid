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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Each kind of single key wallet the app takes: a send built from its public descriptor and
 * signed with its key passes; the same send with one signature byte changed does not.
 */
@OptIn(ExperimentalStdlibApi::class)
class SignatureCheckTest {

    // The signer's PSBT from the last [withSigned], finalized.
    private var lastSignedPsbt = ""
    // The wallet the last [withSigned] built from, with its coin.
    private lateinit var lastWatch: Wallet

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
    fun `each kind of wallet checks a signed transaction against its own coins`() {
        kinds.forEach { (kind, purpose) ->
            withSigned(kind, purpose) { _, _, signed ->
                Transaction(signed.hexToByteArray()).use { assertTrue(kind, SignatureCheck.isValid(it, lastWatch)) }
                Transaction(WalletFixtures.changeOneSignatureByte(signed).hexToByteArray())
                    .use { assertFalse(kind, SignatureCheck.isValid(it, lastWatch)) }
                // Another amount under the same signature.
                val sats = Transaction(signed.hexToByteArray()).use { tx -> tx.output().first().value.toSat() }
                val amount = { sats: ULong -> ByteArray(8) { (sats shr (8 * it)).toByte() }.toHexString() }
                Transaction(signed.replace(amount(sats), amount(sats - 1uL)).hexToByteArray())
                    .use { assertFalse(kind, SignatureCheck.isValid(it, lastWatch)) }
            }
        }
    }

    @Test
    fun `each kind of wallet's own signature that leaves the payments open is not valid for it`() {
        kinds.forEach { (kind, purpose) ->
            // SIGHASH_NONE, signed for real: anyone could change where the money goes.
            withSigned(kind, purpose, sighash = 0x02) { _, _, signed ->
                Transaction(signed.hexToByteArray()).use { tx ->
                    assertTrue(kind, tx.input()[0].let { it.witness.isNotEmpty() || it.scriptSig.toBytes().isNotEmpty() })
                    assertFalse(kind, SignatureCheck.isValid(tx, lastWatch))
                    // But the network may take it, so it isn't called bad.
                    assertFalse(kind, SignatureCheck.isBad(tx, lastWatch))
                }
            }
        }
    }

    @Test
    fun `each kind of wallet calls only a wrong signature bad`() {
        kinds.forEach { (kind, purpose) ->
            withSigned(kind, purpose) { _, _, signed ->
                Transaction(signed.hexToByteArray()).use { assertFalse(kind, SignatureCheck.isBad(it, lastWatch)) }
                Transaction(WalletFixtures.changeOneSignatureByte(signed).hexToByteArray())
                    .use { assertTrue(kind, SignatureCheck.isBad(it, lastWatch)) }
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
    fun `another key's real signature with its own redeem script doesn't count for a nested SegWit coin`() {
        withSigned("sh(wpkh", "49") { built, _, _ ->
            val forged = Transaction(signedByOther(built).hexToByteArray())
            forged.use { tx ->
                assertEquals(2, tx.input()[0].witness.size)
                assertFalse(SignatureCheck.isValid(tx, lastWatch))
            }
        }
    }

    // [built]'s transaction signed by another account's nested SegWit key, told the coin is its own.
    private fun signedByOther(built: BuiltSend): String {
        val key = DescriptorSecretKey(Network.SIGNET.kind(), Mnemonic.fromString(WORDS), null)
            .derive(DerivationPath("m/49'/1'/1'")).toString().removeSuffix("/*")
        val persister = Persister.newInMemory()
        val other = Wallet(
            Descriptor("sh(wpkh($key/0/*))", Network.SIGNET.kind()),
            Descriptor("sh(wpkh($key/1/*))", Network.SIGNET.kind()),
            Network.SIGNET,
            persister,
            25u,
        )
        val script = other.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
        val tx = Psbt(built.psbtBase64).use { it.extractTxUncheckedFeeRate() }
        val bare = Base64.getDecoder().decode(Psbt.fromUnsignedTx(tx).use { it.serialize() })
        // The one input's empty map, then one for each output: the coin goes in the input's.
        val at = bare.size - 1 - tx.output().size
        val coin = ByteArray(8) { (built.inputs.single().sats shr (8 * it)).toByte() } + script.size.toByte() + script
        val withCoin = bare.copyOfRange(0, at) + byteArrayOf(1, 1, coin.size.toByte()) + coin + bare.copyOfRange(at, bare.size)
        return Psbt(Base64.getEncoder().encodeToString(withCoin)).use { psbt ->
            other.sign(psbt, SignOptions(true, null, false, true, true, true))
            psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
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
    private fun withSigned(
        kind: String,
        purpose: String,
        sighash: Int? = null,
        check: (BuiltSend, SpendableDescriptor, String) -> Unit,
    ) {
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
            lastWatch = watch
            val script = watch.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            val coin = WalletFixtures.payment(script, 50_000)
            WalletFixtures.receive(watch, coin)
            WalletFixtures.receive(signer, WalletFixtures.payment(script, 50_000))
            val built = OfflineSend.build(watch, Network.SIGNET, SendRequest(PAYEE, 30_000, 20))
            val toSign = sighash?.let { PsbtEdit.withSighash(built.psbtBase64, it) } ?: built.psbtBase64
            val signed = Psbt(toSign).use { psbt ->
                signer.sign(psbt, SignOptions(true, null, sighash != null, true, true, true))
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
