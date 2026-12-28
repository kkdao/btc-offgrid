package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OfflineSend
import com.github.jvsena42.mandacaru.data.wallet.PendingSend
import com.github.jvsena42.mandacaru.data.wallet.SendRequest
import com.github.jvsena42.mandacaru.data.wallet.SpendableDescriptor
import com.github.jvsena42.mandacaru.data.wallet.WalletFixtures
import com.github.jvsena42.mandacaru.data.wallet.kind
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.scan.BdkTransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.DecodedOutput
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.DefaultQrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.tooLongToShow
import com.github.jvsena42.mandacaru.domain.scan.withAddresses
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import androidx.lifecycle.viewModelScope
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
import org.junit.Assert.assertFalse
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
    private val scannedSent = mutableListOf<String>()
    private var scannedIsKnown = true
    private var isBadlySigned = false
    private var recordResult: Result<Unit> = Result.success(Unit)

    // What was kept with the draft while the wallet recorded it.
    private var keptWhileRecording: String? = null

    // Runs as the wallet records a sent transaction, before it answers.
    private var whileRecording: suspend () -> Unit = {}
    private var node: RunningNode? = SIGNET_NODE
    private val preferences = MapPreferences()
    private val radio = FakeRadioLink()
    private lateinit var settings: OffgridSettings

    // The wallet the node lists: the same key as [wallet], without its private part.
    private val spendable = WalletFixtures.spendable()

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
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "SIGNET"
        settings = OffgridSettings(preferences, CoroutineScope(dispatcher))
        viewModel = TransactionViewModel(
            rpc,
            DefaultQrTransactionScanner(),
            BdkTransactionDecoder(),
            radio,
            settings,
            RadioLog(),
            dispatcher,
            pending,
            onBuiltSent = { wallet, hex ->
                keptWhileRecording = pending.current()?.sentHex
                whileRecording()
                recorded += wallet to hex
                recordResult
            },
            onScannedSent = { hex ->
                scannedSent += hex
                scannedIsKnown
            },
            hasBadSignature = { isBadlySigned },
            runningNode = { node },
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
        OfflineSend.build(wallet, Network.SIGNET, SendRequest(address, amount, 20))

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

    // The exit answers every radio send of the sheet's transaction: sent.
    private fun exitSaysSent() {
        radio.onSend = { _, bytes ->
            val part = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(bytes)!!
            radio.receive(
                EXIT,
                com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                    com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Sent(
                        part.sessionId,
                        viewModel.uiState.value.decodedTx!!.txid.hexToByteArray(),
                        part.attempt,
                    ),
                ),
            )
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }
    }

    // What the person is told about sends with no sheet to show it: every card, or else a snackbar.
    private fun told(vm: TransactionViewModel = viewModel): String = vm.uiState.value.let { state ->
        val cards = listOfNotNull(state.recordNote?.text) + state.sendNotices.map { it.text }
        cards.joinToString("\n").ifEmpty { state.errorMessage }
    }

    private fun scan(signedPsbtBase64: String) {
        viewModel.onAction(TransactionAction.OnClickScan)
        viewModel.onAction(TransactionAction.OnQrFrameScanned(signedPsbtBase64, viewModel.uiState.value.scannerOpening))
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
        pending.set(built, spendable)

        scan(sign(built.psbtBase64))

        assertNotNull(viewModel.uiState.value.decodedTx)
        assertEquals("", viewModel.uiState.value.scanError)
    }

    @Test
    fun `the built transaction shows what it pays, what comes back and its checked fee`() {
        val built = build()
        pending.set(built, spendable)

        scan(sign(built.psbtBase64))

        val decoded = viewModel.uiState.value.decodedTx!!
        assertEquals(built.outputs.map { it.address to it.sats }, decoded.outputs.map { it.address to it.sats })
        assertEquals(PAYEE, decoded.outputs.single { !it.isOwn }.address)
        assertEquals(built.feeSats, decoded.feeSats)
        assertTrue(decoded.isBuiltHere)
    }

    @Test
    fun `a transaction built elsewhere shows every address and amount and counts as unchecked`() {
        val other = build(address = THIEF)

        scan(sign(other.psbtBase64))

        val decoded = viewModel.uiState.value.decodedTx!!
        assertEquals(other.outputs.map { it.address to it.sats }, decoded.outputs.map { it.address to it.sats })
        assertTrue(decoded.outputs.any { it.address == THIEF && it.sats == 30_000L })
        // Nothing here vouches for its fee, or for which output is change.
        assertFalse(decoded.isBuiltHere)
        assertTrue(decoded.outputs.none { it.isOwn })
    }

    @Test
    fun `addresses are written for this phone's network, and a script with none says so`() {
        val script = "0014751e76e8199196d454941c45d1b3a323f1433bd6"
        val outputs = listOf(script, "6a0568656c6c6f", "51").map { DecodedOutput(it, 1) }
        fun named(network: String?) = DecodedTransaction(
            "", "", 1, 3, 3, null, null, 1, 4, PayloadType.TRANSACTION, ScanTransport.SINGLE, outputs,
        ).withAddresses(network).outputs.map { it.address }

        assertEquals(PAYEE, named("SIGNET").first())
        assertEquals("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", named("BITCOIN").first())
        assertEquals("Data, no address: 6a0568656c6c6f", named("SIGNET")[1])
        assertEquals("No address, script 51", named("SIGNET")[2])
        assertTrue(named(null).all { it.startsWith("Address not shown, this phone's network is unknown.") })
    }

    @Test
    fun `every output and every script is shown whole, or the scan is refused`() {
        val long = "6a4d0802" + "ab".repeat(520)
        fun tx(outputs: List<DecodedOutput>) = DecodedTransaction(
            "", "", 1, outputs.size, 3, null, null, 1, 4, PayloadType.TRANSACTION, ScanTransport.SINGLE, outputs,
        )
        assertEquals("Data, no address: $long", tx(listOf(DecodedOutput(long, 0))).withAddresses("SIGNET").outputs.single().address)
        val pays = DecodedOutput("0014751e76e8199196d454941c45d1b3a323f1433bd6", 1)
        assertNull(tx(List(500) { pays }).tooLongToShow())
        assertNotNull(tx(List(501) { pays }).tooLongToShow())
        assertNotNull(tx(listOf(DecodedOutput("6a" + "00".repeat(25_000), 0))).tooLongToShow())
    }

    @Test
    fun `a scan that can't be shown whole opens no sheet`() {
        val script = "6a4e30750000" + "00".repeat(30_000)
        val hex = "02000000" + "0001" + "01" + "66".repeat(32) + "00000000" + "00" + "ffffffff" +
            "01" + "00".repeat(8) + "fd" + "3675" + script + "0140" + "11".repeat(64) + "00000000"
        viewModel.onAction(TransactionAction.OnClickScan)
        viewModel.onAction(TransactionAction.OnScanPasteSubmitted(hex))
        dispatcher.scheduler.advanceTimeBy(1_000)

        assertNull(viewModel.uiState.value.decodedTx)
        assertTrue(viewModel.uiState.value.scanError, viewModel.uiState.value.scanError.contains("too long to show"))
    }

    @Test
    fun `addresses shown for one network are not sent on another, by radio or this phone's node`() {
        scan(sign(build().psbtBase64))
        assertEquals("SIGNET", viewModel.uiState.value.decodedTx!!.network)
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "BITCOIN"
        settings.setExitId(EXIT)
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(radio.sent.isEmpty())
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.radioResult.contains("shown for signet"))

        node = SIGNET_NODE.copy(network = "BITCOIN")
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(viewModel.uiState.value.sheetSendProblem, viewModel.uiState.value.sheetSendProblem.contains("shown for signet"))
        assertTrue(pending.tried.all.value.isEmpty())
    }

    @Test
    fun `another payee is refused`() {
        pending.set(build(), spendable)

        scan(sign(build(address = THIEF).psbtBase64))

        assertRefused("other addresses or amounts")
    }

    @Test
    fun `another amount is refused`() {
        pending.set(build(), spendable)

        scan(sign(build(amount = 31_000).psbtBase64))

        assertRefused("other addresses or amounts")
    }

    @Test
    fun `a dropped change output is refused`() {
        pending.set(build(), spendable)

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
            .use { OfflineSend.describe(it, wallet, Network.SIGNET) }
        pending.set(built, spendable)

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
        pending.set(built, spendable)

        val forged = variant(built) { it.nlocktime(LockTime.Blocks(LOCK_HEIGHT)) }
        scan(sign(forged))

        assertRefused("lock time")
        assertTrue(!viewModel.uiState.value.scanError.contains("other addresses"))
        assertTrue(!viewModel.uiState.value.scanError.contains("other coins"))
    }

    @Test
    fun `a pasted transaction that isn't the built one is not broadcast`() {
        pending.set(build(), spendable)

        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(build(address = THIEF).psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(told().startsWith("This isn't the transaction built on this phone."))
    }

    @Test
    fun `the built transaction pasted is broadcast`() {
        val built = build()
        pending.set(built, spendable)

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
        nodeAnswersWith(viewModel.uiState.value.decodedTx!!.txid)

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

    private fun nodeAnswersWith(txid: String) {
        rpc.sendRawTransactionResult = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = txid))
    }

    @Test
    fun `the confirm sheet shows the fee of the coins built here`() {
        val built = build()
        pending.set(built, spendable)

        // A raw transaction carries no input amounts, so its QR alone gives no fee.
        scan(signedHex(built.psbtBase64))

        assertEquals(built.feeSats, viewModel.uiState.value.decodedTx!!.feeSats)
    }

    @Test
    fun `a scanned transaction is checked again against what is pending when it is sent`() {
        val first = build()
        pending.set(first, spendable)
        scan(sign(first.psbtBase64))
        assertNotNull(viewModel.uiState.value.decodedTx)
        // Built again before sending: the first one, already scanned, is not that one.
        pending.set(build(amount = 20_000), spendable)

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(viewModel.uiState.value.sheetSendProblem.contains("Nothing was sent."))
    }

    @Test
    fun `a scanned transaction is not sent once Start over cleared its build`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        pending.clear()

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(viewModel.uiState.value.sheetSendProblem.contains("changed since this one was scanned"))
    }

    @Test
    fun `with no node started nothing is broadcast, built here or not`() {
        node = null
        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(build(address = THIEF).psbtBase64)))

        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(told().contains("node isn't running"))
    }

    @Test
    fun `this phone's node gets nothing that pays beside an earlier send before the person says so`() {
        val built = build()
        val hex = signedHex(built.psbtBase64)
        // An earlier send to the same payee, from other coins.
        val other = built.copy(inputs = built.inputs.map { it.copy(outpoint = "ab".repeat(32) + ":0") })
        pending.tried.assume(PendingSend().set(other, spendable).getOrThrow(), "cd".repeat(32))

        for (isPasted in listOf(true, false)) {
            if (isPasted) viewModel.onAction(TransactionAction.OnRawTxChanged(hex)) else scan(hex)
            val send = if (isPasted) TransactionAction.OnClickBroadcast else TransactionAction.OnConfirmBroadcast
            viewModel.onAction(send)
            dispatcher.scheduler.advanceUntilIdle()
            assertEquals("cd".repeat(32), viewModel.uiState.value.payAgain?.earlierTxid)
            viewModel.onAction(TransactionAction.OnPayAgain(yes = false))
            dispatcher.scheduler.advanceUntilIdle()
            assertTrue(rpc.sentRawTransactions.isEmpty())

            viewModel.onAction(send)
            viewModel.onAction(TransactionAction.OnPayAgain(yes = true))
            dispatcher.scheduler.advanceUntilIdle()
            assertEquals(listOf(hex), rpc.sentRawTransactions.toList())
            rpc.sentRawTransactions.clear()
            pending.tried.all.value.filter { it.txids != listOf("cd".repeat(32)) }.forEach { pending.tried.remove(it.id) }
        }
    }

    @Test
    fun `text pasted while a broadcast runs is not cleared when it ends`() {
        val hex = signedHex(build().psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        viewModel.onAction(TransactionAction.OnRawTxChanged("next"))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, rpc.sentRawTransactions.size)
        assertEquals("next", viewModel.uiState.value.rawTxHex)
    }

    @Test
    fun `the broadcast goes to the node whose network was checked`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        nodeAnswersWith(viewModel.uiState.value.decodedTx!!.txid)

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(SIGNET_NODE), rpc.sentToNodes)
    }

    @Test
    fun `Start over while the build is being sent by radio removes nothing until the send ends`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        radio.onSend = { _, _ ->
            gate.await()
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(
                com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.NOT_CONNECTED,
            )
        }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()
        assertTrue(radio.sent.isNotEmpty())
        assertFalse(pending.clear())

        gate.complete(Unit)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(pending.clear())
    }

    @Test
    fun `stop after the exit's sent answer but before the last acknowledgement still records the send`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        val sentHex = viewModel.uiState.value.decodedTx!!.rawHex
        settings.setExitId(EXIT)
        val acked = kotlinx.coroutines.CompletableDeferred<Unit>()
        radio.onSend = { _, bytes ->
            val part = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(bytes)!!
            if (!acked.isCompleted) {
                radio.receive(
                    EXIT,
                    com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                        com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Sent(
                            part.sessionId,
                            viewModel.uiState.value.decodedTx!!.txid.hexToByteArray(),
                            part.attempt,
                        ),
                    ),
                )
            }
            acked.await()
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()
        assertFalse("the sent answer is in", acked.isCompleted)
        viewModel.onAction(TransactionAction.OnStopRadioSend)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(spendable to sentHex), recorded)
        assertNull(pending.built.value)
        assertEquals("The exit says it sent it.", viewModel.uiState.value.radioResult)
        assertTrue(viewModel.uiState.value.isRadioResultGood)
        assertFalse(viewModel.uiState.value.isSendingByRadio)
    }

    @Test
    fun `right after a refused radio send the sheet is free only once the draft is`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        radio.onSend = { _, _ ->
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(
                com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_UNKNOWN,
            )
        }
        val freeWhileReserved = mutableListOf<Boolean>()
        val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            viewModel.uiState.collect { freeWhileReserved += !it.isSendingByRadio && pending.isSending() }
        }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        watch.cancel()

        assertFalse("never shown free while the draft is still being sent", freeWhileReserved.any { it })
        assertFalse(pending.isSending())
    }

    @Test
    fun `a scanned transaction is checked again before a radio send`() {
        val first = build()
        pending.set(first, spendable)
        scan(sign(first.psbtBase64))
        pending.set(build(amount = 20_000), spendable)
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertTrue(viewModel.uiState.value.radioResult.contains("Nothing was sent."))
    }

    @Test
    fun `a transaction built for signet is not sent to a node on another network`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        node = SIGNET_NODE.copy(network = "BITCOIN")

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(viewModel.uiState.value.sheetSendProblem, viewModel.uiState.value.sheetSendProblem.contains("is for signet"))
    }

    @Test
    fun `a transaction built for signet is not sent by radio for another network`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "BITCOIN"
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.radioResult.contains("is for signet"))
    }

    @Test
    fun `if the wallet can't record it as sent, it stays pending and the person is told`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        nodeAnswersWith(viewModel.uiState.value.decodedTx!!.txid)
        recordResult = Result.failure(IllegalStateException("disk full"))

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(built, pending.built.value)
        // Kept, to record it again from the Send card.
        assertEquals(recorded.single().second, pending.current()!!.sentHex)
        assertTrue(told().contains("couldn't mark its coins spent"))
    }

    @Test
    fun `a node answering with another transaction id records nothing`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        nodeAnswersWith("00".repeat(32))

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(recorded.isEmpty())
        assertEquals(built, pending.built.value)
        // Not shown as sent, and still there to send again.
        assertEquals("", viewModel.uiState.value.broadcastResult)
        assertNotNull(viewModel.uiState.value.decodedTx)
        assertTrue(viewModel.uiState.value.sheetSendProblem.contains("isn't known whether it was sent"))
    }

    @Test
    fun `the built transaction with a signature that isn't valid is neither sent nor recorded`() {
        val built = build()
        pending.set(built, spendable)
        val broken = WalletFixtures.changeOneSignatureByte(signedHex(built.psbtBase64))

        // Pasted: not broadcast. Scanned: not offered.
        viewModel.onAction(TransactionAction.OnRawTxChanged(broken))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(told(), told().contains(NOT_VALID))

        scan(broken)
        assertRefused(NOT_VALID)
        assertTrue(recorded.isEmpty())
        assertEquals(built, pending.built.value)
    }

    @Test
    fun `a build already sent but not recorded is not sent again, by node or radio`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        scan(sign(built.psbtBase64))
        val hex = viewModel.uiState.value.decodedTx!!.rawHex
        // The send went; marking its coins spent failed, so it waits to be recorded.
        assertTrue(pending.markSent(draft, hex))
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(radio.sent.isEmpty())
        // Told once, on the draft's note, in the sheet and on its card.
        assertEquals("", viewModel.uiState.value.sheetSendProblem)
        assertEquals("", viewModel.uiState.value.radioResult)
        assertTrue(viewModel.uiState.value.recordNote!!.text.contains("already sent"))
        assertTrue(viewModel.uiState.value.sendNotices.isEmpty())
    }

    @Test
    fun `the sent transaction is kept with its draft before the wallet records it`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })

        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        // Had the app stopped while the wallet recorded it, the saved draft already said sent.
        assertEquals(hex, keptWhileRecording)
        assertNull(pending.current())
    }

    @Test
    fun `Start over while the build is being sent removes nothing, so its receipt is kept`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        recordResult = Result.failure(IllegalStateException("disk full"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        // Tapped while the node call runs.
        assertFalse(pending.clear())
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(hex, pending.current()?.sentHex)
        assertTrue(pending.clear())
    }

    @Test
    fun `what the sheet says about a broadcast is about its own transaction and stays until it closes or sends again`() {
        val built = build()
        pending.set(built, spendable)
        // A paste that failed earlier is told as a snackbar, not in the sheet opened next.
        viewModel.onAction(TransactionAction.OnRawTxChanged("zz"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        assertEquals("Invalid hex format", viewModel.uiState.value.errorMessage)
        scan(sign(built.psbtBase64))
        assertEquals("", viewModel.uiState.value.sheetSendProblem)

        nodeAnswersWith("00".repeat(32))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertNotNull(viewModel.uiState.value.decodedTx)
        assertTrue(viewModel.uiState.value.sheetSendProblem.contains("isn't known whether it was sent"))
        // Told in the sheet only: no snackbar of it outlives a retry that goes.
        assertEquals("Invalid hex format", viewModel.uiState.value.errorMessage)
        // An older snackbar ending, or a lookup's message, doesn't touch it.
        viewModel.onAction(TransactionAction.ClearSnackBarMessage(viewModel.uiState.value.errorMessage))
        assertTrue(viewModel.uiState.value.sheetSendProblem.contains("isn't known whether it was sent"))

        // Sending again starts with no old warning.
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        assertEquals("", viewModel.uiState.value.sheetSendProblem)
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertNull(viewModel.uiState.value.decodedTx)
        assertEquals("", viewModel.uiState.value.sheetSendProblem)
    }

    @Test
    fun `a sheet closed while its broadcast runs, or as its warning arrives, leaves the warning on screen`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        nodeAnswersWith("00".repeat(32))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)

        // Closed while the node call runs: the answer is told as a snackbar.
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(viewModel.uiState.value.decodedTx)
        assertTrue(told().contains("isn't known whether it was sent"))

        // Closed just after the warning reached the sheet: it moves to a snackbar.
                scan(sign(built.psbtBase64))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sheetSendProblem.isNotEmpty())
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertEquals("", viewModel.uiState.value.sheetSendProblem)
        assertTrue(told().contains("isn't known whether it was sent"))
    }

    @Test
    fun `a radio refusal the sheet was showing stays on screen once it closes`() {
        val first = build()
        pending.set(first, spendable)
        scan(sign(first.psbtBase64))
        pending.set(build(amount = 20_000), spendable)
        settings.setExitId(EXIT)
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        viewModel.onAction(TransactionAction.OnDismissConfirmation)

        assertTrue(told().contains("Nothing was sent."))
    }

    @Test
    fun `a pasted send's warning stays on its card, apart from other messages, until that transaction goes`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged("zz"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        val first = viewModel.uiState.value.errorMessage
        val hex = signedHex(build().psbtBase64)
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad-txns"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("bad-txns", viewModel.uiState.value.sendNotices.single().text)

        // Another message's snackbar ending doesn't touch it.
        viewModel.onAction(TransactionAction.ClearSnackBarMessage(first))
        assertEquals("", viewModel.uiState.value.errorMessage)
        assertEquals("bad-txns", viewModel.uiState.value.sendNotices.single().text)

        // The same transaction sent: the old warning goes.
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sendNotices.isEmpty())
        // An older success snackbar ending leaves a newer result.
        val result = viewModel.uiState.value.broadcastResult
        viewModel.onAction(TransactionAction.ClearBroadcastResult("older"))
        assertEquals(result, viewModel.uiState.value.broadcastResult)
    }

    @Test
    fun `a note asking to record a send goes once the send is recorded`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        recordResult = Result.failure(IllegalStateException("disk full"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.recordNote!!.text.contains("couldn't mark its coins spent"))

        // Recorded later, from the Send card: the draft is cleared.
        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.recordNote)
    }

    @Test
    fun `once the exit says it sent it, the sheet drops an earlier broadcast warning and keeps the wallet's note`() {
        val built = build()
        pending.set(built, spendable)
        val signed = sign(built.psbtBase64)
        scan(signed)
        // This phone's node first: no clear answer.
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sheetSendProblem.isNotEmpty())
        // Then by radio: the exit says it sent it, and the wallet can't record it.
        recordResult = Result.failure(IllegalStateException("disk full"))
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.isRadioResultGood)
        assertEquals("", viewModel.uiState.value.sheetSendProblem)

        viewModel.onAction(TransactionAction.OnDismissConfirmation)

        val told = told()
        assertFalse(told, told.contains("isn't known whether it was sent"))
        assertTrue(told, told.contains("couldn't mark its coins spent"))
    }

    @Test
    fun `a radio send that went takes away an older warning card about the same transaction`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertTrue(viewModel.uiState.value.sendNotices.isNotEmpty())

        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(viewModel.uiState.value.isRadioResultGood)
        assertTrue(viewModel.uiState.value.sendNotices.isEmpty())
    }

    @Test
    fun `a newer warning keeps the older ones, each closed on its own`() {
        val first = signedHex(build().psbtBase64)
        val second = signedHex(build(amount = 20_000).psbtBase64)
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(first))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad-txns"))
        repeat(2) {
            viewModel.onAction(TransactionAction.OnRawTxChanged(second))
            viewModel.onAction(TransactionAction.OnClickBroadcast)
            dispatcher.scheduler.advanceUntilIdle()
        }

        // Both outcomes stand, each about its own transaction; the same refusal twice is one card.
        val cards = viewModel.uiState.value.sendNotices
        assertEquals(2, cards.size)
        assertTrue(cards[0].text.contains("isn't known whether it was sent"))
        assertEquals("bad-txns", cards[1].text)
        assertTrue(cards.all { it.way == SendWay.NODE })
        assertTrue(cards[0].txid != cards[1].txid)

        viewModel.onAction(TransactionAction.OnDismissSendNotice(cards[0].id))

        assertEquals(listOf(cards[1]), viewModel.uiState.value.sendNotices)
    }

    @Test
    fun `sending it again after a send that wasn't recorded leaves only the note to record it`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        recordResult = Result.failure(IllegalStateException("disk full"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        val note = viewModel.uiState.value.recordNote!!.text

        // A second tap: refused, and the note asking to record it stays as it was.
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, rpc.sentRawTransactions.size)
        assertEquals(note, viewModel.uiState.value.recordNote?.text)
        assertTrue(viewModel.uiState.value.sendNotices.isEmpty())

        // Recorded from the Send card: nothing about it is left.
        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("", told())
    }

    @Test
    fun `closing the sheet after a radio send that wasn't recorded leaves only the note to record it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        recordResult = Result.failure(IllegalStateException("disk full"))
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.recordNote!!.text.contains("couldn't mark its coins spent"))
        // Sent again: refused, as it waits to be recorded; the exit's answer stays.
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("The exit says it sent it.", viewModel.uiState.value.radioResult)

        viewModel.onAction(TransactionAction.OnDismissConfirmation)

        assertTrue(viewModel.uiState.value.recordNote!!.text.contains("couldn't mark its coins spent"))
        assertTrue(viewModel.uiState.value.sendNotices.isEmpty())
        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("", told())
    }

    @Test
    fun `a send recorded from the Send card before its failed recording is told leaves no note`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        recordResult = Result.failure(IllegalStateException("disk full"))
        // Read the coins again records it while this send's own recording is still failing,
        // and the screen sees that before this send's failure comes back.
        whileRecording = {
            assertTrue(pending.clear(pending.current()!!))
            kotlinx.coroutines.yield()
        }
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.recordNote)
        assertEquals("", told())
        assertNull(pending.current())
    }

    @Test
    fun `a radio send recorded from the Send card before its failed recording is told leaves no note`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        recordResult = Result.failure(IllegalStateException("disk full"))
        whileRecording = {
            assertTrue(pending.clear(pending.current()!!))
            kotlinx.coroutines.yield()
        }
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isRadioResultGood)

        assertNull(viewModel.uiState.value.recordNote)
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertEquals("", told())
    }

    @Test
    fun `with the sheet still open, a send recorded later leaves no instruction to record it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        recordResult = Result.failure(IllegalStateException("disk full"))
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        val sentParts = radio.sent.size
        // Tried again by radio and by this phone's node, with no node running.
        viewModel.onAction(TransactionAction.OnSendByRadio)
        node = null
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(sentParts, radio.sent.size)
        assertTrue(rpc.sentRawTransactions.isEmpty())
        // The waiting send is what is told, not "no node, send it by radio".
        assertEquals("", viewModel.uiState.value.sheetSendProblem)
        assertTrue(viewModel.uiState.value.isRadioResultGood)

        // Read the coins again records it while the sheet is open.
        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.recordNote)
        assertEquals("", state.sheetSendProblem)
        assertEquals("The exit says it sent it.", state.radioResult)
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertEquals("", told())
    }

    @Test
    fun `a waiting send is told before a missing radio or exit`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        scan(sign(built.psbtBase64))
        assertTrue(pending.markSent(draft, viewModel.uiState.value.decodedTx!!.rawHex))
        // No exit picked.
        viewModel.onAction(TransactionAction.OnSendByRadio)

        assertEquals("", viewModel.uiState.value.radioResult)
        assertTrue(viewModel.uiState.value.recordNote!!.text.contains("already sent"))
    }

    @Test
    fun `an answer to a try stays on its card when the sheet tries again`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad-txns"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("bad-txns", viewModel.uiState.value.sheetSendProblem)

        viewModel.onAction(TransactionAction.OnDismissConfirmation)

        val cards = viewModel.uiState.value.sendNotices.map { it.text }
        assertEquals(2, cards.size)
        assertTrue(cards[0].contains("isn't known whether it was sent"))
        assertEquals("bad-txns", cards[1])
    }

    @Test
    fun `a radio answer stays on its card when the sheet tries again`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        // The exit gets every part but never answers.
        radio.onSend = { _, _ -> com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        val unsure = viewModel.uiState.value.radioResult
        assertTrue(unsure, unsure.contains("may or may not have been sent"))
        // Tried again, refused before anything goes: no radio now.
        settings.setExitId(null)
        viewModel.onAction(TransactionAction.OnSendByRadio)

        assertTrue(viewModel.uiState.value.radioResult.contains("Pick the exit"))
        assertEquals(listOf(unsure), viewModel.uiState.value.sendNotices.map { it.text })
        // The card names the exit that answered.
        assertEquals(EXIT, viewModel.uiState.value.sendNotices.single().exit)
    }

    @Test
    fun `when its send can't be saved and the wallet can't record it, the note goes once it is recorded`() {
        val file = java.io.File(kotlin.io.path.createTempDirectory().toFile(), "pending.json")
        val saved = PendingSend(file)
        val built = build()
        saved.set(built, spendable).getOrThrow()
        val vm = TransactionViewModel(
            rpc, DefaultQrTransactionScanner(), BdkTransactionDecoder(), radio, settings, RadioLog(), dispatcher, saved,
            onBuiltSent = { _, _ -> Result.failure(IllegalStateException("disk full")) },
            runningNode = { node },
        )
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        // A folder with something in it can't be written over.
        file.delete()
        file.mkdirs()
        java.io.File(file, "x").writeText("x")
        repeat(2) {
            vm.onAction(TransactionAction.OnRawTxChanged(hex))
            vm.onAction(TransactionAction.OnClickBroadcast)
            dispatcher.scheduler.advanceUntilIdle()
        }
        assertEquals(1, rpc.sentRawTransactions.size)
        assertTrue(vm.uiState.value.recordNote!!.text.contains("after a restart"))
        assertTrue(vm.uiState.value.sendNotices.isEmpty())

        // Storage works again and Read the coins again records it.
        file.deleteRecursively()
        assertTrue(saved.clear(saved.current()!!))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("", told(vm))
    }

    @Test
    fun `the scanner drops "already sent" once the send is recorded`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        val signed = sign(built.psbtBase64)
        assertTrue(pending.markSent(draft, signedHex(built.psbtBase64)))
        scan(signed)
        assertTrue(viewModel.uiState.value.scanError.contains("already sent"))
        assertNotNull(viewModel.uiState.value.recordNote)

        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.runCurrent()

        assertEquals("", viewModel.uiState.value.scanError)
        assertNull(viewModel.uiState.value.recordNote)
    }

    @Test
    fun `once the exit says it sent it, the sheet sends it no more`() {
        listOf(true, false).forEach { built ->
            radio.sent.clear()
            val send = build()
            if (built) pending.set(send, spendable)
            scan(sign(send.psbtBase64))
            settings.setExitId(EXIT)
            exitSaysSent()
            viewModel.onAction(TransactionAction.OnSendByRadio)
            dispatcher.scheduler.advanceUntilIdle()
            val parts = radio.sent.size

            viewModel.onAction(TransactionAction.OnSendByRadio)
            viewModel.onAction(TransactionAction.OnConfirmBroadcast)
            dispatcher.scheduler.advanceUntilIdle()

            assertEquals(parts, radio.sent.size)
            assertTrue(rpc.sentRawTransactions.isEmpty())
            assertEquals("The exit says it sent it.", viewModel.uiState.value.radioResult)
            assertEquals("", viewModel.uiState.value.sheetSendProblem)
            viewModel.onAction(TransactionAction.OnDismissConfirmation)
        }
    }

    @Test
    fun `older warnings go as soon as the send is confirmed, before the wallet records it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sendNotices.isNotEmpty())
        var cardsWhileRecording = -1
        whileRecording = { cardsWhileRecording = viewModel.uiState.value.sendNotices.size }
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, cardsWhileRecording)
    }

    @Test
    fun `older warnings go as soon as the node takes it, before the wallet records it`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sendNotices.isNotEmpty())
        var cardsWhileRecording = -1
        whileRecording = { cardsWhileRecording = viewModel.uiState.value.sendNotices.size }
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, cardsWhileRecording)
    }

    @Test
    fun `the scanner shows the draft's own note, and drops it once the send is recorded`() {
        val built = build()
        pending.set(built, spendable)
        val signed = sign(built.psbtBase64)
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        recordResult = Result.failure(IllegalStateException("disk full"))
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        scan(signed)
        assertTrue(viewModel.uiState.value.scanError.contains("couldn't mark its coins spent"))

        assertTrue(pending.clear(pending.current()!!))
        dispatcher.scheduler.runCurrent()
        assertEquals("", viewModel.uiState.value.scanError)
    }

    @Test
    fun `a send recorded while its scan is checked leaves the scanner free`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        val signed = sign(built.psbtBase64)
        assertTrue(pending.markSent(draft, signedHex(built.psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickScan)
        viewModel.onAction(TransactionAction.OnQrFrameScanned(signed, viewModel.uiState.value.scannerOpening))
        // Recorded after the scan was checked, before what it found is shown.
        CoroutineScope(dispatcher).launch { assertTrue(pending.clear(pending.current()!!)) }
        dispatcher.scheduler.advanceTimeBy(1)
        dispatcher.scheduler.runCurrent()

        val state = viewModel.uiState.value
        assertEquals("", state.scanError)
        assertFalse(state.isDecoding)
        assertNull(state.recordNote)
    }

    @Test
    fun `closing the sheet while a confirmed send is recorded brings back no older warning`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        // The exit gets every part but never answers.
        radio.onSend = { _, _ -> com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sendNotices.isNotEmpty())
        // Then this phone's node takes it, and the sheet is closed while the wallet records it.
        var cardsAfterClose = -1
        whileRecording = {
            viewModel.onAction(TransactionAction.OnDismissConfirmation)
            cardsAfterClose = viewModel.uiState.value.sendNotices.size
        }
        nodeAnswersWith(viewModel.uiState.value.decodedTx!!.txid)
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, cardsAfterClose)
    }

    @Test
    fun `once the exit says it sent it, the sheet's older node warning goes before the wallet records it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.sheetSendProblem.isNotEmpty())
        var whileRecorded: TransactionUiState? = null
        whileRecording = { whileRecorded = viewModel.uiState.value }
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("", whileRecorded!!.sheetSendProblem)
        assertEquals("The exit says it sent it.", whileRecorded!!.radioResult)
        assertTrue(whileRecorded!!.isRadioResultGood)
    }

    @Test
    fun `once the exit says it sent it, the sheet shows no progress and can close while the wallet records it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        var progressWhileRecording: String? = null
        var openAfterClose = true
        whileRecording = {
            progressWhileRecording = viewModel.uiState.value.radioProgress
            viewModel.onAction(TransactionAction.OnDismissConfirmation)
            openAfterClose = viewModel.uiState.value.decodedTx != null
        }
        settings.setExitId(EXIT)
        exitSaysSent()
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("", progressWhileRecording)
        assertFalse(openAfterClose)
        assertFalse(viewModel.uiState.value.isSendingByRadio)
        assertEquals("", told())
    }

    @Test
    fun `the scanner keeps the draft's note while it applies, and drops it when closed`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        val signed = sign(built.psbtBase64)
        assertTrue(pending.markSent(draft, signedHex(built.psbtBase64)))
        scan(signed)
        val note = viewModel.uiState.value.scanError
        assertTrue(note.contains("hasn't finished recording it"))

        dispatcher.scheduler.advanceTimeBy(30_000)
        dispatcher.scheduler.runCurrent()
        assertEquals(note, viewModel.uiState.value.scanError)

        viewModel.onAction(TransactionAction.OnDismissScanner)
        assertEquals("", viewModel.uiState.value.scanError)
    }

    @Test
    fun `a send cancelled before it starts leaves its draft free`() {
        val built = build()
        pending.set(built, spendable)
        val hex = signedHex(built.psbtBase64)
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        // The screen goes away while the send is still queued.
        viewModel.viewModelScope.cancel()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(pending.clear())
    }

    @Test
    fun `a radio send cancelled before it starts leaves its draft free`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        viewModel.onAction(TransactionAction.OnSendByRadio)

        viewModel.viewModelScope.cancel()
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertTrue(pending.clear())
    }

    // Scans the built transaction and sends it by radio, with [answer] to every radio message.
    private fun radioTry(answer: com.github.jvsena42.mandacaru.domain.offgrid.SendResult) {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        radio.onSend = { _, _ -> answer }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
    }

    private fun isTried() = pending.tried.all.value.any { it.id == pending.current()?.id }

    @Test
    fun `a radio send whose answer never comes is kept as maybe sent, and Start over doesn't forget it`() {
        radioTry(com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered)
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.radioResult.contains("may or may not"))
        assertTrue(isTried())
        val coins = pending.current()!!.built.inputs.map { it.outpoint }
        assertTrue(pending.clear())
        assertEquals(coins, pending.tried.all.value.single().coins)
    }

    // A build started over before it was signed, then its signed copy scanned and sent by radio.
    private fun startedOverThenSent(answer: com.github.jvsena42.mandacaru.domain.offgrid.SendResult): BuiltSend {
        val built = build()
        pending.set(built, spendable)
        assertTrue(pending.clear())
        scan(sign(built.psbtBase64))
        assertFalse(viewModel.uiState.value.decodedTx!!.isBuiltHere)
        settings.setExitId(EXIT)
        radio.onSend = { _, _ -> answer }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        return built
    }

    @Test
    fun `a build started over and then sent is kept as maybe sent, with its coins`() {
        val built = startedOverThenSent(com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered)
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.radioResult.contains("may or may not"))
        val tried = pending.tried.all.value.single()
        assertEquals(built.inputs.map { it.outpoint }, tried.coins)
        assertEquals(listOf(viewModel.uiState.value.decodedTx!!.txid), tried.txids)
        // The next build can't go through beside it.
        val coins = pending.tried.all.value.map { it.coins }
        repeat(10) {
            val next = OfflineSend.build(wallet, Network.SIGNET, SendRequest(PAYEE, 5_000, 20), coins)
            assertTrue(next.inputs.any { it.outpoint in tried.coins })
        }
    }

    @Test
    fun `a build started over whose signed copy never left isn't kept as maybe sent`() {
        startedOverThenSent(
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(
                com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_UNKNOWN,
            ),
        )
        assertTrue(pending.tried.all.value.isEmpty())
    }

    @Test
    fun `a transaction not built here that went is recorded, and stays maybe sent if that fails`() {
        startedOverThenSent(com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered)
        exitSaysSent()
        scannedIsKnown = false
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(viewModel.uiState.value.decodedTx!!.rawHex), scannedSent)
        assertEquals(1, pending.tried.all.value.size)

        scannedIsKnown = true
        val hex = viewModel.uiState.value.decodedTx!!.rawHex
        nodeAnswersWith(viewModel.uiState.value.decodedTx!!.txid)
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(hex, hex), scannedSent)
        assertTrue(pending.tried.all.value.isEmpty())
    }

    @Test
    fun `one not built here with a bad signature isn't given to this phone's node`() {
        val hex = signedHex(build().psbtBase64)
        val txid = org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() }
        nodeAnswersWith(txid)
        isBadlySigned = true
        viewModel.onAction(TransactionAction.OnRawTxChanged(hex))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(told(), told().contains("isn't valid for your coin"))
        assertFalse(viewModel.uiState.value.isBroadcasting)
        assertEquals("", viewModel.uiState.value.broadcastResult)
        assertTrue(scannedSent.isEmpty())
        assertTrue(pending.tried.all.value.isEmpty())

        isBadlySigned = false
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(txid, viewModel.uiState.value.broadcastResult)
    }

    @Test
    fun `a radio send is kept as maybe sent before its first part leaves`() {
        var keptAtFirstPart: Boolean? = null
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        radio.onSend = { _, _ ->
            if (keptAtFirstPart == null) keptAtFirstPart = isTried()
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(true, keptAtFirstPart)
    }

    @Test
    fun `a radio send that never left is not kept as maybe sent, unless an earlier try was`() {
        val never = com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Failed(
            com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason.KEY_UNKNOWN,
        )
        radioTry(never)
        assertFalse(isTried())
        radio.onSend = { _, _ -> com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(isTried())
        radio.onSend = { _, _ -> never }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(isTried())
    }

    @Test
    fun `a refusal from the exit still counts as maybe sent, as the exit has the signed transaction`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes ->
            val part = com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.decode(bytes)
                as? com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.TxPart
            if (part != null && part.index == part.count - 1) {
                radio.receive(
                    EXIT,
                    com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec.encode(
                        com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage.Failed(
                            part.sessionId,
                            com.github.jvsena42.mandacaru.domain.offgrid.RelayError.NODE_NOT_READY,
                            "",
                            part.attempt,
                        ),
                    ),
                )
            }
            com.github.jvsena42.mandacaru.domain.offgrid.SendResult.Delivered
        }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.radioResult, viewModel.uiState.value.radioResult.contains("not ready"))
        assertTrue(isTried())
    }

    @Test
    fun `this phone's node with no clear answer leaves it maybe sent, its refusal doesn't, and a send that went clears it`() {
        val built = build()
        pending.set(built, spendable)
        scan(sign(built.psbtBase64))
        val txid = viewModel.uiState.value.decodedTx!!.txid
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad-txns"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(isTried())
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(isTried())
        nodeAnswersWith(txid)
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(pending.tried.all.value.isEmpty())
    }

    @Test
    fun `nothing is sent when this phone can't save that it is being sent`() {
        val dir = java.nio.file.Files.createTempDirectory("tried").toFile()
        val file = java.io.File(dir, "pending.json")
        val kept = PendingSend(file)
        // A folder in the way of the list's file: it can't be written.
        java.io.File(file.path + ".tried.tmp").mkdirs()
        val vm = TransactionViewModel(
            rpc, DefaultQrTransactionScanner(), BdkTransactionDecoder(), radio, settings, RadioLog(), dispatcher, kept,
            runningNode = { node },
        )
        val built = build()
        kept.set(built, spendable)
        settings.setExitId(EXIT)
        vm.onAction(TransactionAction.OnClickScan)
        vm.onAction(TransactionAction.OnScanPasteSubmitted(sign(built.psbtBase64)))
        dispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.decodedTx)
        vm.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        vm.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(radio.sent.isEmpty())
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(vm.uiState.value.sheetSendProblem, vm.uiState.value.sheetSendProblem.contains("nothing was sent"))
        dir.deleteRecursively()
    }

    @Test
    fun `a build held as not matching its wallet is not sent`() {
        val built = build()
        val draft = pending.set(built, spendable).getOrThrow()
        assertTrue(pending.hold(draft, PendingSend.Hold.MISMATCH))

        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(built.psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(told().contains("on hold"))
    }

    @Test
    fun `a broadcast with no clear answer says it may have gone, a refusal says why`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(build().psbtBase64)))
        rpc.sendRawTransactionResult = Result.failure(java.io.IOException("timeout"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(told(), told().contains("isn't known whether it was sent"))
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad-txns"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("bad-txns", viewModel.uiState.value.sendNotices.last().text)

        // A refused connection never reached the node. Each try keeps its own card.
        rpc.sendRawTransactionResult = Result.failure(java.net.ConnectException("Connection refused"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Connection refused", viewModel.uiState.value.sendNotices.last().text)
        assertEquals(3, viewModel.uiState.value.sendNotices.size)
    }

    @Test
    fun `no other scan starts while a send is under way`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged(signedHex(build().psbtBase64)))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        viewModel.onAction(TransactionAction.OnClickScan)

        assertTrue(viewModel.uiState.value.errorMessage.contains("Wait for the send"))
        assertTrue(!viewModel.uiState.value.isScannerVisible)
        dispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun `sent and recorded but neither put away nor kept as sent, the person is told`() {
        val file = java.io.File(kotlin.io.path.createTempDirectory().toFile(), "pending.json")
        val saved = PendingSend(file)
        val built = build()
        saved.set(built, spendable).getOrThrow()
        val vm = TransactionViewModel(
            rpc, DefaultQrTransactionScanner(), BdkTransactionDecoder(), radio, settings, RadioLog(), dispatcher, saved,
            onBuiltSent = { wallet, hex ->
                recorded += wallet to hex
                Result.success(Unit)
            },
            runningNode = { node },
        )
        val hex = signedHex(built.psbtBase64)
        nodeAnswersWith(org.bitcoindevkit.Transaction(hex.hexToByteArray()).use { it.computeTxid().toString() })
        // A folder with something in it can be neither removed, emptied nor written over.
        file.delete()
        file.mkdirs()
        java.io.File(file, "x").writeText("x")

        vm.onAction(TransactionAction.OnRawTxChanged(hex))
        vm.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, recorded.size)
        assertTrue(told(vm), told(vm).contains("don't send it again"))
        // Kept as sent in memory: nothing sends it again in this run.
        assertEquals(hex, saved.current()?.sentHex)
        vm.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a nested SegWit input with its redeem script but no signature is not broadcast`() {
        val account = DescriptorSecretKey(NetworkKind.TEST, Mnemonic.fromString(MNEMONIC), null)
            .derive(DerivationPath("m/49'/1'/0'"))
        val key = account.toString().removeSuffix("/*")
        val public = account.asPublic().toString().removeSuffix("/*")
        val nestedPersister = Persister.newInMemory()
        val nested = Wallet(
            Descriptor("sh(wpkh($key/0/*))", Network.SIGNET.kind()),
            Descriptor("sh(wpkh($key/1/*))", Network.SIGNET.kind()),
            Network.SIGNET,
            nestedPersister,
            25u,
        )
        try {
            val script = nested.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            WalletFixtures.receive(nested, WalletFixtures.payment(script, 50_000, prevByte = 0x31))
            val built = OfflineSend.build(nested, Network.SIGNET, SendRequest(PAYEE, 30_000, 20))
            pending.set(built, WalletFixtures.spendable("sh(wpkh($public/<0;1>/*))"))
            val signed = Psbt(built.psbtBase64).use { psbt ->
                assertTrue(nested.sign(psbt, SIGN_OPTIONS))
                psbt.extractTx().use { it.serialize().toHexString() }
            }

            viewModel.onAction(TransactionAction.OnRawTxChanged(withoutWitness(signed)))
            viewModel.onAction(TransactionAction.OnClickBroadcast)
            dispatcher.scheduler.advanceUntilIdle()

            assertTrue(rpc.sentRawTransactions.isEmpty())
            assertTrue(told(), told().contains("Not every coin it spends is signed."))
        } finally {
            nested.close()
            nestedPersister.close()
        }
    }

    /** [signedHex] serialized as if it had no witness: each input keeps only its scriptSig. */
    private fun withoutWitness(signedHex: String): String {
        val b = signedHex.hexToByteArray()
        assertTrue("segwit", b[4].toInt() == 0 && b[5].toInt() == 1)
        var i = 6
        fun take(n: Int) = b.copyOfRange(i, i + n).also { i += n }
        val out = java.io.ByteArrayOutputStream()
        out.write(b, 0, 4)
        val inputs = b[i].toInt()
        out.write(take(1))
        repeat(inputs) {
            out.write(take(36))
            val len = b[i].toInt()
            out.write(take(1 + len + 4))
        }
        val outputs = b[i].toInt()
        out.write(take(1))
        repeat(outputs) {
            out.write(take(8))
            val len = b[i].toInt()
            out.write(take(1 + len))
        }
        out.write(b, b.size - 4, 4)
        return out.toByteArray().toHexString()
    }

    private companion object {
        val SIGNET_NODE = RunningNode("SIGNET", "38332", java.io.File("cookie"), "127.0.0.1:60601")
        val EXIT = mesh(0x0000_0002L)
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        // BIP173's P2WPKH examples for testnets: neither is this wallet's.
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        val THIEF: String = Address.fromScript(
            org.bitcoindevkit.Script(("0014" + "11".repeat(20)).hexToByteArray()),
            Network.SIGNET,
        ).toString()

        const val NOT_VALID = "A signature in it isn't valid for the coin it spends."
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
