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
    fun payment(script: ByteArray, sats: Long, prevByte: Int = 0x11): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(1)
        repeat(32) { out.write(prevByte) }
        out.write(le(0, 4))
        out.write(0)
        out.write(le(0xffffffffL, 4))
        out.write(1)
        out.write(le(sats, 8))
        out.write(script.size)
        out.write(script)
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    /** Adds [tx] to [wallet] as seen but not yet in a block. */
    fun receive(wallet: Wallet, tx: Transaction) {
        wallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(tx, 1uL)))
    }

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
}
