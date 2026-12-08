package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineSend
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SendRequest
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.github.jvsena42.mandacaru.data.wallet.kind
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.scan.BdkTransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.DefaultQrTransactionScanner
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.bitcoindevkit.Address
import org.bitcoindevkit.Amount
import org.bitcoindevkit.DerivationPath
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorSecretKey
import org.bitcoindevkit.FeeRate
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.LockTime
import org.bitcoindevkit.Mnemonic
import org.bitcoindevkit.Network
import org.bitcoindevkit.NetworkKind
import org.bitcoindevkit.Persister
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.ScriptAmount
import org.bitcoindevkit.SignOptions
import org.bitcoindevkit.TxBuilder
import org.bitcoindevkit.TxOrdering
import org.bitcoindevkit.Wallet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A signed transaction scanned or pasted while one built on this phone is pending must be that
 * one. The other transactions here are signed with the wallet's own key, as if whoever handed
 * over the QR had the key too: each must give no transaction to send.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStdlibApi::class)
class BuiltSendCheckTest {

    private val dispatcher = StandardTestDispatcher()
    private val rpc = FakeFlorestaRpc()
    private val pending = PendingSend()
    private val persister = Persister.newInMemory()
    private lateinit var wallet: Wallet
    private lateinit var viewModel: TransactionViewModel
    private val recorded = mutableListOf<Pair<SpendableDescriptor, String>>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val account = DescriptorSecretKey(NetworkKind.TEST, Mnemonic.fromString(MNEMONIC), null)
            .derive(DerivationPath("m/84'/1'/0'"))
            .toString()
        // A private key can't take a two path descriptor, so receive and change come apart.
        val key = account.removeSuffix("/*")
        val receive = Descriptor("wpkh($key/0/*)", Network.SIGNET.kind())
        val change = Descriptor("wpkh($key/1/*)", Network.SIGNET.kind())
        wallet = Wallet(receive, change, Network.SIGNET, persister, 25u)
        listOf(50_000L, 15_000L).forEachIndexed { i, sats ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, i.toUInt()).address.scriptPubkey().toBytes()
            WalletFixtures.receive(wallet, WalletFixtures.payment(script, sats, prevByte = 0x11 + i))
        }
        val preferences = MapPreferences()
        viewModel = TransactionViewModel(
            rpc,
            DefaultQrTransactionScanner(),
            BdkTransactionDecoder(),
            FakeRadioLink(),
            OffgridSettings(preferences, CoroutineScope(dispatcher)),
            RadioLog(),
            dispatcher,
            pending,
            onBuiltSent = { wallet, hex -> recorded += wallet to hex },
        )
        dispatcher.scheduler.advanceUntilIdle()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        wallet.close()
        persister.close()
    }

    private fun build(address: String = PAYEE, amount: Long? = 30_000): BuiltSend =
        OfflineSend.build(wallet, Network.SIGNET, SendRequest(address, amount, 2))

    /** Signs and finalizes [psbtBase64] with the wallet's key; returns the signed PSBT. */
    private fun sign(psbtBase64: String): String = Psbt(psbtBase64).use { psbt ->
        assertTrue("signed", wallet.sign(psbt, SIGN_OPTIONS))
        psbt.serialize()
    }

    private fun signedHex(psbtBase64: String): String =
        Psbt(sign(psbtBase64)).use { it.extractTx().use { tx -> tx.serialize().toHexString() } }

    /** A transaction like [built], made by hand, with what [change] does to it. */
    private fun variant(built: BuiltSend, change: (TxBuilder) -> TxBuilder): String {
        val unsigned = Psbt(built.psbtBase64).use { it.extractTxUncheckedFeeRate() }
        val recipients = unsigned.output().map { ScriptAmount(it.scriptPubkey, it.value) }
        val coins = unsigned.input().map { it.previousOutput }
        val base = TxBuilder()
            .setRecipients(recipients)
            .addUtxos(coins)
            .manuallySelectedOnly()
            .ordering(TxOrdering.UNTOUCHED)
            .nlocktime(LockTime.Blocks(unsigned.lockTime()))
            .feeAbsolute(Amount.fromSat(built.feeSats.toULong()))
        return change(base).finish(wallet).use { it.serialize() }
    }

    private fun scan(signedPsbtBase64: String) {
        viewModel.onAction(TransactionAction.OnClickScan)
        viewModel.onAction(TransactionAction.OnQrFrameScanned(signedPsbtBase64))
        dispatcher.scheduler.advanceTimeBy(1)
        dispatcher.scheduler.runCurrent()
    }

    private fun assertRefused(reason: String) {
        val state = viewModel.uiState.value
        assertNull("nothing to send", state.decodedTx)
        assertTrue(state.scanError, state.scanError.startsWith("This isn't the transaction built on this phone."))
        assertTrue(state.scanError, state.scanError.contains(reason))
    }

    @Test
    fun `the built transaction, signed, is offered to send`() {
        val built = build()
        pending.set(built)

        scan(sign(built.psbtBase64))

        assertNotNull(viewModel.uiState.value.decodedTx)
        assertEquals("", viewModel.uiState.value.scanError)
    }

    @Test
    fun `another payee is refused`() {
        pending.set(build())

        scan(sign(build(address = THIEF).psbtBase64))

        assertRefused("other addresses or amounts")
    }

    @Test
    fun `another amount is refused`() {
        pending.set(build())

        scan(sign(build(amount = 31_000).psbtBase64))

        assertRefused("other addresses or amounts")
    }

    @Test
    fun `a dropped change output is refused`() {
        pending.set(build())

        scan(sign(build(amount = null).psbtBase64))

        assertRefused("other addresses or amounts")
    }

    @Test
    fun `an extra coin spent with the same outputs is refused`() {
        val coins = wallet.listUnspent().sortedByDescending { it.txout.value.toSat() }
        val (big, small) = coins[0] to coins[1]
        val payee = Address(PAYEE, Network.SIGNET).use { it.scriptPubkey() }
        // Built from the big coin alone, so the small one is left to add.
        val built = TxBuilder()
            .addRecipient(payee, Amount.fromSat(30_000uL))
            .addUtxos(listOf(big.outpoint))
            .manuallySelectedOnly()
            .feeRate(FeeRate.fromSatPerVb(2uL))
            .finish(wallet)
            .use { OfflineSend.describe(it, wallet, Network.SIGNET, 2) }
        pending.set(built)

        val forged = variant(built) {
            it.addUtxos(listOf(small.outpoint))
                .feeAbsolute(Amount.fromSat(built.feeSats.toULong() + small.txout.value.toSat()))
        }
        scan(sign(forged))

        assertRefused("It spends other coins.")
        assertTrue(!viewModel.uiState.value.scanError.contains("other addresses"))
    }

    @Test
    fun `another lock time with the same coins and outputs is refused`() {
        val built = build()
        pending.set(built)

        val forged = variant(built) { it.nlocktime(LockTime.Blocks(LOCK_HEIGHT)) }
        scan(sign(forged))

        assertRefused("lock time")
        assertTrue(!viewModel.uiState.value.scanError.contains("other addresses"))
        assertTrue(!viewModel.uiState.value.scanError.contains("other coins"))
    }

    @Test
    fun `a pasted transaction that isn't the built one is not broadcast`() {
        pending.set(build())

        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(build(address = THIEF).psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(viewModel.uiState.value.errorMessage.startsWith("This isn't the transaction built on this phone."))
    }

    @Test
    fun `the built transaction pasted is broadcast`() {
        val built = build()
        pending.set(built)

        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(built.psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `once the built transaction is broadcast its coins are recorded spent and nothing is pending`() {
        val built = build()
        val wallet = WalletFixtures.spendable()
        pending.set(built, wallet)
        scan(sign(built.psbtBase64))
        val sentHex = viewModel.uiState.value.decodedTx!!.rawHex

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(wallet to sentHex), recorded)
        assertNull(pending.built.value)
    }

    @Test
    fun `a failed broadcast keeps it pending and records nothing`() {
        val built = build()
        pending.set(built, WalletFixtures.spendable())
        scan(sign(built.psbtBase64))
        rpc.sendRawTransactionResult = Result.failure(IllegalStateException("no peers"))

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(recorded.isEmpty())
        assertEquals(built, pending.built.value)
    }

    @Test
    fun `with nothing built, any signed transaction is offered as before`() {
        scan(sign(build(address = THIEF).psbtBase64))

        assertNotNull(viewModel.uiState.value.decodedTx)
    }

    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        // BIP173's P2WPKH examples for testnets: neither is this wallet's.
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        val THIEF: String = Address.fromScript(
            org.bitcoindevkit.Script(("0014" + "11".repeat(20)).hexToByteArray()),
            Network.SIGNET,
        ).toString()

        const val LOCK_HEIGHT = 100u

        // BDK's defaults: check each input's amount against its previous transaction, then finalize.
        val SIGN_OPTIONS = SignOptions(
            trustWitnessUtxo = false,
            assumeHeight = null,
            allowAllSighashes = false,
            tryFinalize = true,
            signWithTapInternalKey = true,
            allowGrinding = true,
        )
    }
}
