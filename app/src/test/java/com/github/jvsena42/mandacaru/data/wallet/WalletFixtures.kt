package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Network
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.UnconfirmedTx
import org.bitcoindevkit.Wallet
import java.io.ByteArrayOutputStream

/** Test wallets from the BIP84 and BIP44 test mnemonic ("abandon" x11 "about"), on testnets. */
object WalletFixtures {
    const val ORIGIN_84 = "[73c5da0a/84'/1'/0']"
    const val XPUB_84 =
        "tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M"

    /** BIP84's first receive address for the test mnemonic on testnets. */
    const val FIRST_ADDRESS_84 = "tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl"

    val WPKH = "wpkh($ORIGIN_84$XPUB_84/<0;1>/*)"

    fun spendable(descriptor: String = WPKH, network: Network = Network.SIGNET): SpendableDescriptor =
        (SpendableDescriptor.check(descriptor, network) as SpendableCheck.Usable).descriptor

    /**
     * A transaction paying [sats] to [script] from a made up coin [prevByte] repeated. It has no
     * signature, which the wallet does not need to count it as received.
     */
    fun payment(script: ByteArray, sats: Long, prevByte: Int = 0x11, sequence: Long = 0xffffffffL): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(1)
        repeat(32) { out.write(prevByte) }
        out.write(le(0, 4))
        out.write(0)
        out.write(le(sequence, 4))
        out.write(1)
        out.write(le(sats, 8))
        out.write(script.size)
        out.write(script)
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    /** A transaction spending output [vout] of [coin] whole to [script], with nothing coming back. */
    fun sweep(coin: Transaction, script: ByteArray, sats: Long, vout: Int = 0): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(1)
        out.write(coin.computeTxid().use { it.serialize() })
        out.write(le(vout.toLong(), 4))
        out.write(0)
        out.write(le(0xffffffffL, 4))
        out.write(1)
        out.write(le(sats, 8))
        out.write(script.size)
        out.write(script)
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    /** One payment to several [outputs], scripts with their sats, from a made up coin [prevByte] repeated. */
    fun batch(outputs: List<Pair<ByteArray, Long>>, prevByte: Int): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(1)
        repeat(32) { out.write(prevByte) }
        out.write(le(0, 4))
        out.write(0)
        out.write(le(0xffffffffL, 4))
        out.write(outputs.size)
        outputs.forEach { (script, sats) ->
            out.write(le(sats, 8))
            out.write(script.size)
            out.write(script)
        }
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    /** A coinbase transaction paying [sats] to [script]: its one input spends no coin. */
    fun coinbase(script: ByteArray, sats: Long): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(1)
        repeat(32) { out.write(0) }
        out.write(le(0xffffffffL, 4))
        // The block height push and a filler byte.
        out.write(4)
        out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00))
        out.write(le(0xffffffffL, 4))
        out.write(1)
        out.write(le(sats, 8))
        out.write(script.size)
        out.write(script)
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    /** A real transaction built for the signer from [WPKH], paying [amount] of one [coin]. */
    fun built(coin: Long = 50_000, amount: Long = 30_000): BuiltSend {
        val persister = org.bitcoindevkit.Persister.newInMemory()
        val wallet = org.bitcoindevkit.Descriptor(WPKH, Network.SIGNET.kind()).use {
            Wallet.createFromTwoPathDescriptor(it, Network.SIGNET, persister, 25u)
        }
        return try {
            val script = wallet.peekAddress(org.bitcoindevkit.KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            receive(wallet, payment(script, coin))
            OfflineSend.build(wallet, Network.SIGNET, SendRequest("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", amount, 20))
        } finally {
            wallet.close()
            persister.close()
        }
    }

    /** The unsigned transaction of [psbtBase64], as hex. */
    @OptIn(ExperimentalStdlibApi::class)
    fun unsignedHex(psbtBase64: String): String = org.bitcoindevkit.Psbt(psbtBase64).use { psbt ->
        psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
    }

    /**
     * [psbtBase64]'s transaction with a P2WPKH shaped witness on each input: a 72 byte
     * signature ending in SIGHASH_ALL and a 33 byte key, made up. It has the shape of a signed one, not a signature.
     */
    fun signedLooking(psbtBase64: String, inputs: Int = 1): String {
        val hex = unsignedHex(psbtBase64)
        val witness = ("02" + "48" + "30" + "11".repeat(70) + "01" + "21" + "02" + "22".repeat(32)).repeat(inputs)
        return hex.take(8) + "0001" + hex.substring(8, hex.length - 8) + witness + hex.takeLast(8)
    }

    /** [psbtBase64] signed with the test mnemonic's key for [WPKH], as raw transaction hex. */
    @OptIn(ExperimentalStdlibApi::class)
    fun signed(psbtBase64: String, account: Int = 0): String {
        val key = secretAt("m/84'/1'/$account'")
        val persister = org.bitcoindevkit.Persister.newInMemory()
        // Private keys go in as two descriptors, receive and change.
        val wallet = org.bitcoindevkit.Descriptor("wpkh($key/0/*)", Network.SIGNET.kind()).use { receive ->
            org.bitcoindevkit.Descriptor("wpkh($key/1/*)", Network.SIGNET.kind()).use { change ->
                Wallet(receive, change, Network.SIGNET, persister, 25u)
            }
        }
        return try {
            org.bitcoindevkit.Psbt(psbtBase64).use { psbt ->
                wallet.sign(psbt, org.bitcoindevkit.SignOptions(true, null, false, true, true, true))
                psbt.extractTxUncheckedFeeRate().use { it.serialize().toHexString() }
            }
        } finally {
            wallet.close()
            persister.close()
        }
    }

    /** [tx] signed with the same key, its coins taken from [wallet], a [WPKH] one. */
    @OptIn(ExperimentalStdlibApi::class)
    fun signed(wallet: Wallet, tx: Transaction): Transaction =
        Transaction(signed(SignatureCheck.psbtOf(tx, wallet, org.bitcoindevkit.DescriptorType.WPKH)).hexToByteArray())

    private fun secretAt(path: String): String =
        org.bitcoindevkit.DescriptorSecretKey(Network.SIGNET.kind(), org.bitcoindevkit.Mnemonic.fromString(WORDS), null)
            .use { master -> org.bitcoindevkit.DerivationPath(path).use { p -> master.derive(p).use { it.toString() } } }
            .removeSuffix("/*")

    private const val WORDS =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    /**
     * [signedHex] with one byte of its first input's signature changed: the last of its s
     * value, so it is still a well formed signature, only not a valid one.
     */
    @OptIn(ExperimentalStdlibApi::class)
    fun changeOneSignatureByte(signedHex: String): String {
        val input = Transaction(signedHex.hexToByteArray()).use { it.input()[0] }
        val sig = input.witness.firstOrNull() ?: input.scriptSig.toBytes().let { it.copyOfRange(1, 1 + it[0]) }
        val sigHex = sig.toHexString()
        val last = if (sig.size == SCHNORR_SIZE) sigHex.length - 2 else sigHex.length - 4
        val changed = sigHex.substring(0, last) + "%02x".format(sigHex.substring(last, last + 2).toInt(16) xor 1) +
            sigHex.substring(last + 2)
        return signedHex.replace(sigHex, changed)
    }

    private const val SCHNORR_SIZE = 64

    /** Adds [tx] to [wallet] as seen but not yet in a block. */
    fun receive(wallet: Wallet, tx: Transaction) {
        wallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(tx, 1uL)))
    }

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
}
