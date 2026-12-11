package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Network
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.Persister
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Wallet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OfflineSendTest {

    private val persister = Persister.newInMemory()
    private val wallet: Wallet = Descriptor(WalletFixtures.WPKH, Network.SIGNET.kind()).use {
        Wallet.createFromTwoPathDescriptor(it, Network.SIGNET, persister, 25u)
    }

    @After
    fun close() {
        wallet.close()
        persister.close()
    }

    private fun fund(vararg sats: Long) {
        sats.forEachIndexed { i, amount ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, i.toUInt()).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, amount, prevByte = 0x11 + i))
        }
    }

    private fun build(address: String = OTHER, amount: Long? = 30_000, rate: Long = 20) =
        OfflineSend.build(wallet, Network.SIGNET, SendRequest(address, amount, rate))

    private inline fun <reified T : SendRefusal> refused(block: () -> Unit): T {
        try {
            block()
        } catch (e: SendRefusal) {
            assertTrue("refused with ${e.javaClass.simpleName}: ${e.message}", e is T)
            return e as T
        }
        fail("built a transaction")
        error("unreachable")
    }

    @Test
    fun `pays the address and amount and sends the rest back as change`() {
        fund(50_000)

        val built = build()

        val recipient = built.outputs.single { it.kind == OutputKind.RECIPIENT }
        assertEquals(OTHER, recipient.address)
        assertEquals(30_000L, recipient.sats)
        val change = built.outputs.single { it.kind == OutputKind.CHANGE }
        assertEquals(50_000L, built.inputs.sumOf { it.sats })
        assertEquals(50_000L - 30_000L - change.sats, built.feeSats)
        // One P2WPKH input and two outputs weigh about 141 vB.
        assertTrue("fee ${built.feeSats}", built.feeSats in 2 * 140L..2 * 150L)
        // What it pays once signed, at most: no less than asked, and not much more.
        assertTrue("rate ${built.feeRateSatPerVb}", built.feeRateSatPerVb in 1.95..2.1)
    }

    @Test
    fun `send all spends every coin into one output`() {
        fund(20_000, 15_000)

        val built = build(amount = null)

        assertEquals(2, built.inputs.size)
        val only = built.outputs.single()
        assertEquals(OutputKind.RECIPIENT, only.kind)
        assertEquals(35_000L - built.feeSats, only.sats)
    }

    @Test
    fun `each input carries what a signer needs to sign and check it`() {
        fund(50_000)

        Psbt(build().psbtBase64).use { psbt ->
            psbt.input().forEach { input ->
                assertNotNull("previous transaction", input.nonWitnessUtxo)
                assertNotNull("amount", input.witnessUtxo)
                val origin = input.bip32Derivation.values.single()
                assertEquals("73c5da0a", origin.fingerprint)
                assertEquals("84'/1'/0'/0/0", origin.path.toString())
            }
        }
    }

    @Test
    fun `refuses more than the wallet holds and says how much it has`() {
        fund(10_000)

        val refusal = refused<SendRefusal.NotEnough> { build(amount = 20_000) }

        assertEquals(10_000L, refusal.availableSats)
    }

    @Test
    fun `refuses an empty wallet`() {
        refused<SendRefusal.NoCoins> { build() }
        refused<SendRefusal.NoCoins> { build(amount = null) }
    }

    @Test
    fun `refuses an address for another network or no address`() {
        fund(50_000)
        refused<SendRefusal.AddressOtherNetwork> { build(address = MAINNET) }
        refused<SendRefusal.AddressUnreadable> { build(address = "hello") }
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `change from a send no block has yet is not spent again`() {
        fund(50_000)
        val sent = build()
        org.bitcoindevkit.Psbt(sent.psbtBase64).use { psbt ->
            psbt.extractTxUncheckedFeeRate().use { WalletFixtures.receive(wallet, it) }
        }

        val refusal = refused<SendRefusal.NoCoins> { build(amount = 5_000) }

        assertTrue(refusal.message, refusal.message!!.contains("from unconfirmed spends of this wallet"))
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a payment to this wallet's own address is not spent again before a block has it`() {
        fund(50_000)
        val own = wallet.peekAddress(KeychainKind.EXTERNAL, 5u).address.toString()
        val sweep = build(address = own, amount = null)
        WalletFixtures.receive(wallet, org.bitcoindevkit.Transaction(WalletFixtures.unsignedHex(sweep.psbtBase64).hexToByteArray()))

        refused<SendRefusal.NoCoins> { build(amount = 5_000) }
    }

    @Test
    fun `a mined coin can be spent from its 100th confirmation, counting its own block`() {
        assertTrue(OfflineSend.isYoung(minedAt = 100, tip = 198))
        assertFalse(OfflineSend.isYoung(minedAt = 100, tip = 199))
        assertTrue(OfflineSend.isYoung(minedAt = null, tip = 1_000))
    }

    @Test
    fun `a mined coin too young to spend is not counted as available`() {
        val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
        WalletFixtures.receive(wallet, WalletFixtures.coinbase(script, 50_000))

        refused<SendRefusal.NoCoins> { build(amount = 5_000) }
    }

    @Test
    fun `refuses a dust amount, a zero amount and a zero fee rate`() {
        fund(50_000)
        refused<SendRefusal.AmountTooSmall> { build(amount = 100) }
        refused<SendRefusal.AmountTooSmall> { build(amount = 0) }
        refused<SendRefusal.FeeRateOutOfRange> { build(rate = 0) }
    }

    private companion object {
        // BIP173's P2WPKH example for testnets: not this wallet's.
        const val OTHER = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"

        // BIP84's first receive address for the test mnemonic on mainnet.
        const val MAINNET = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
    }
}
