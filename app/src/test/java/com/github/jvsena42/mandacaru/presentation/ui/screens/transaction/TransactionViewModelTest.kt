package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.RelayError
import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetBlockchainInfoResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.Result as BlockchainInfo
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.QrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.ScanState
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecodeException
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var rpc: FakeFlorestaRpc
    private lateinit var scanner: FakeQrScanner
    private lateinit var decoder: FakeTransactionDecoder
    private lateinit var radio: FakeRadioLink
    private lateinit var settings: OffgridSettings
    private lateinit var preferences: MapPreferences
    private lateinit var radioLog: RadioLog
    private lateinit var viewModel: TransactionViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        rpc = FakeFlorestaRpc()
        scanner = FakeQrScanner()
        decoder = FakeTransactionDecoder()
        radio = FakeRadioLink()
        preferences = MapPreferences()
        settings = OffgridSettings(preferences, CoroutineScope(dispatcher))
        radioLog = RadioLog()
        viewModel = TransactionViewModel(rpc, scanner, decoder, radio, settings, radioLog, dispatcher, runningNode = { NODE })
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a phone started as sender only says its node is off`() {
        preferences.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        val senderOnly = OffgridSettings(preferences, CoroutineScope(dispatcher))
        val vm = TransactionViewModel(rpc, scanner, decoder, radio, senderOnly, radioLog, dispatcher, runningNode = { NODE })
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.isNodeOff)
    }

    @Test
    fun `a phone that runs its node keeps Broadcast`() {
        dispatcher.scheduler.advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isNodeOff)
    }

    // --- broadcast validation (the VM-side guard before hitting the node) ---

    @Test
    fun `non-hex broadcast input is rejected without calling the node`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged("zzz-not-hex"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        assertEquals("Invalid hex format", viewModel.uiState.value.errorMessage)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `empty broadcast input does nothing`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged(""))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertFalse(viewModel.uiState.value.isBroadcasting)
    }

    @Test
    fun `pasted unsigned transaction is rejected without calling the node`() {
        decoder.result = Result.failure(TransactionDecodeException("This transaction isn't fully signed"))

        viewModel.onAction(TransactionAction.OnRawTxChanged("deadbeef"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("This transaction isn't fully signed", viewModel.uiState.value.errorMessage)
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertFalse(viewModel.uiState.value.isBroadcasting)
    }

    @Test
    fun `odd-length hex is rejected without calling the node`() {
        viewModel.onAction(TransactionAction.OnRawTxChanged("abc"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        assertEquals("Invalid hex format", viewModel.uiState.value.errorMessage)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `valid hex is broadcast and the txid is surfaced`() {
        decoder.result = Result.success(decodedTransaction())
        rpc.sendRawTransactionResult =
            Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = "the-txid"))

        viewModel.onAction(TransactionAction.OnRawTxChanged("deadbeef"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        assertTrue("isBroadcasting should flip synchronously", viewModel.uiState.value.isBroadcasting)

        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("deadbeef"), rpc.sentRawTransactions)
        assertEquals("the-txid", viewModel.uiState.value.broadcastResult)
        assertFalse(viewModel.uiState.value.isBroadcasting)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a second tap while a broadcast runs sends nothing more`() {
        decoder.result = Result.success(decodedTransaction())
        viewModel.onAction(TransactionAction.OnRawTxChanged("deadbeef"))

        viewModel.onAction(TransactionAction.OnClickBroadcast)
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("deadbeef"), rpc.sentRawTransactions)

        openConfirmation()
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `hex wrapped across lines is decoded without the line breaks`() {
        decoder.result = Result.success(decodedTransaction())

        viewModel.onAction(TransactionAction.OnRawTxChanged(" dead\nbe ef\r\n"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)

        assertEquals("deadbeef", decoder.lastPayload?.toHexString())
        assertTrue(viewModel.uiState.value.errorMessage.isNullOrEmpty())
    }

    @Test
    fun `broadcast failure surfaces the error`() {
        decoder.result = Result.success(decodedTransaction())
        rpc.sendRawTransactionResult =
            Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("node rejected"))

        viewModel.onAction(TransactionAction.OnRawTxChanged("deadbeef"))
        viewModel.onAction(TransactionAction.OnClickBroadcast)
        dispatcher.scheduler.advanceUntilIdle()

        // On the send notice card, where it stays until closed.
        assertEquals("node rejected", viewModel.uiState.value.sendNotices.single().text)
        assertFalse(viewModel.uiState.value.isBroadcasting)
    }

    // --- search validation & sync-aware messaging ---

    @Test
    fun `malformed txid search is rejected without calling the node`() {
        viewModel.onAction(TransactionAction.OnSearchChanged("not-a-txid"))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("Invalid transaction ID format", viewModel.uiState.value.errorMessage)
        assertTrue(rpc.getTransactionCalls.isEmpty())
    }

    @Test
    fun `not-found during IBD reports a syncing message`() {
        val txid = "a".repeat(64)
        rpc.transactionResult = Result.failure(RuntimeException("Transaction not found"))
        rpc.blockchainInfoResults = listOf(Result.success(blockchainInfo(ibd = true, progress = 0.5f)))

        viewModel.onAction(TransactionAction.OnSearchChanged(txid))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(txid), rpc.getTransactionCalls)
        assertTrue(viewModel.uiState.value.errorMessage.contains("still syncing"))
    }

    // --- scan state machine ---

    @Test
    fun `completed scan decodes and opens the confirmation`() {
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        decoder.result = Result.success(decodedTransaction())

        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals("the-txid", viewModel.uiState.value.decodedTx?.txid)
        assertFalse(viewModel.uiState.value.isScannerVisible)
        assertFalse(viewModel.uiState.value.isDecoding)
    }

    @Test
    fun `failed decode surfaces a scan error`() {
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        decoder.result = Result.failure(TransactionDecodeException("isn't fully signed"))

        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))
        // runCurrent executes the decode without advancing into the 10s error cooldown.
        dispatcher.scheduler.runCurrent()

        assertEquals("isn't fully signed", viewModel.uiState.value.scanError)
    }

    @Test
    fun `a decode still running when the scanner is closed opens no sheet`() {
        decoder.result = Result.success(decodedTransaction())
        viewModel.onAction(TransactionAction.OnClickScan)
        // Opening the scanner starts it afresh, so the scan it completes is set after.
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))

        viewModel.onAction(TransactionAction.OnDismissScanner)
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.decodedTx)
    }

    @Test
    fun `the same scan with the scanner left open opens the sheet`() {
        decoder.result = Result.success(decodedTransaction())
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))

        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(decodedTransaction().txid, viewModel.uiState.value.decodedTx?.txid)
    }

    @Test
    fun `a frame with the scanner closed is not used`() {
        decoder.result = Result.success(decodedTransaction())
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)

        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.decodedTx)
        assertNull(decoder.lastPayload)
    }

    @Test
    fun `a frame read by the camera of an earlier opening is not used in the next one`() {
        decoder.result = Result.success(decodedTransaction())
        viewModel.onAction(TransactionAction.OnClickScan)
        val earlier = viewModel.uiState.value.scannerOpening
        viewModel.onAction(TransactionAction.OnDismissScanner)
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)

        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", earlier))
        dispatcher.scheduler.advanceUntilIdle()

        assertNull(decoder.lastPayload)
        assertNull(viewModel.uiState.value.decodedTx)
    }

    @Test
    fun `a decode error from a scanner closed and opened again is not shown in the new one`() {
        decoder.result = Result.failure(IllegalStateException("bad QR"))
        decoder.whileDecoding = {
            viewModel.onAction(TransactionAction.OnDismissScanner)
            viewModel.onAction(TransactionAction.OnClickScan)
        }
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))

        // Checked before the old error's pause would have ended.
        dispatcher.scheduler.runCurrent()

        assertTrue(viewModel.uiState.value.isScannerVisible)
        assertEquals("", viewModel.uiState.value.scanError)

        // The new opening's own error shows, and clears after its pause.
        scanner.nextState = ScanState.Error("unreadable QR")
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame 2", viewModel.uiState.value.scannerOpening))
        dispatcher.scheduler.runCurrent()
        assertEquals("unreadable QR", viewModel.uiState.value.scanError)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("", viewModel.uiState.value.scanError)
    }

    @Test
    fun `a decode from a scanner closed and opened again opens no sheet`() {
        decoder.result = Result.success(decodedTransaction())
        decoder.whileDecoding = {
            viewModel.onAction(TransactionAction.OnDismissScanner)
            viewModel.onAction(TransactionAction.OnClickScan)
        }
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))

        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.decodedTx)
    }

    @Test
    fun `a decode the scanner was closed during opens no sheet`() {
        decoder.result = Result.success(decodedTransaction())
        // A decode can't be stopped once it runs: the scanner closes while it does.
        decoder.whileDecoding = { viewModel.onAction(TransactionAction.OnDismissScanner) }
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))

        dispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.uiState.value.decodedTx)
    }

    @Test
    fun `scanner error state is shown`() {
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Error("unreadable QR")

        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))
        // Shown on the main thread; the test's main dispatcher runs it here.
        dispatcher.scheduler.runCurrent()

        assertEquals("unreadable QR", viewModel.uiState.value.scanError)
    }

    // --- send by radio ---

    @Test
    fun `send by radio goes to the picked exit and shows what the exit says`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes))) }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("The exit says it sent it.", state.radioResult)
        assertTrue(state.isRadioResultGood)
        assertFalse(state.isSendingByRadio)
        assertEquals(listOf(EXIT), radio.sent.map { it.first })
        val part = OffgridCodec.decode(radio.sent.single().second) as OffgridMessage.TxPart
        assertTrue(part.data.contentEquals(RADIO_TX))
        assertEquals("no network setting means bitcoin", OffgridNetwork.BITCOIN.code, part.network)
        assertTrue("the phone's own node is not used", rpc.sentRawTransactions.isEmpty())
        assertTrue(radioLog.lines.value.any { it.endsWith("Sender: The exit says it sent it.") })
        val txid = viewModel.uiState.value.decodedTx!!.txid
        assertTrue(radioLog.lines.value.toString(), radioLog.lines.value.any { it.contains("Sender: sending ${txid.take(4)}… (") })
        assertFalse("the full txid stays out of a log users share", radioLog.lines.value.any { it.contains(txid) })
    }

    @Test
    fun `a radio send names the network of this phone's setting`() {
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "SIGNET"
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes))) }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        val part = OffgridCodec.decode(radio.sent.single().second) as OffgridMessage.TxPart
        assertEquals(OffgridNetwork.SIGNET.code, part.network)
    }

    @Test
    fun `nothing goes out by radio when this phone's network setting is unknown`() {
        preferences.strings[PreferenceKeys.CURRENT_NETWORK] = "LIQUID"
        openConfirmation()
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(radio.sent.isEmpty())
        assertEquals("Couldn't read this phone's bitcoin network setting.", state.radioResult)
        assertFalse(state.isSendingByRadio)
        assertFalse(state.isRadioResultGood)
    }

    @Test
    fun `what the exit said about one transaction is not shown beside the next`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes))) }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isRadioResultGood)

        // The sheet sends it no more, by node either; closing it clears the exit's answer.
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(rpc.sentRawTransactions.isEmpty())
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertEquals("", viewModel.uiState.value.radioResult)
        assertFalse(viewModel.uiState.value.isRadioResultGood)

        openConfirmation(decodedTransaction().copy(txid = "cd".repeat(OffgridCodec.TXID_BYTES)))

        val state = viewModel.uiState.value
        assertEquals("cd".repeat(OffgridCodec.TXID_BYTES), state.decodedTx?.txid)
        assertEquals("", state.radioResult)
        assertFalse(state.isRadioResultGood)
    }

    @Test
    fun `while a radio send runs the node sends nothing, and its answer is not shown beside the next`() {
        openConfirmation()
        settings.setExitId(EXIT)
        val exitAnswers = kotlinx.coroutines.CompletableDeferred<Unit>()
        radio.onSend = { _, bytes ->
            exitAnswers.await()
            answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes)))
        }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        // A tap on the node's broadcast meanwhile would send it twice; then the exit answers.
        viewModel.onAction(TransactionAction.OnConfirmBroadcast)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(rpc.sentRawTransactions.isEmpty())
        exitAnswers.complete(Unit)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isRadioResultGood)

        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        openConfirmation(decodedTransaction().copy(txid = "cd".repeat(OffgridCodec.TXID_BYTES)))

        assertEquals("", viewModel.uiState.value.radioResult)
        assertFalse(viewModel.uiState.value.isRadioResultGood)
    }

    @Test
    fun `no other transaction is scanned while one is sent by radio, so its answer shows with it`() {
        openConfirmation()
        val first = viewModel.uiState.value.decodedTx!!.rawHex
        settings.setExitId(EXIT)
        val exitAnswers = kotlinx.coroutines.CompletableDeferred<Unit>()
        radio.onSend = { _, bytes ->
            exitAnswers.await()
            answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes)))
        }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        // A scan while the first one's send waits is refused; then the exit answers.
        viewModel.onAction(TransactionAction.OnClickScan)
        assertTrue(viewModel.uiState.value.errorMessage.contains("Wait for the send"))
        assertFalse(viewModel.uiState.value.isScannerVisible)
        exitAnswers.complete(Unit)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(first, state.decodedTx?.rawHex)
        assertTrue(state.isRadioResultGood)
        assertFalse(state.isSendingByRadio)
    }

    @Test
    fun `an exit answering with another transaction id is not shown as sent`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, ByteArray(TXID_BYTES) { 9 }, attemptIn(bytes))) }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isRadioResultGood)
        assertTrue(state.radioResult.startsWith("The exit answered with another transaction id"))
    }

    @Test
    fun `a part the exit radio never confirms is shown as not sent`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN) }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isRadioResultGood)
        assertTrue(state.radioResult.startsWith("A usable key for the exit radio was unavailable for this send"))
        assertFalse(state.isSendingByRadio)
    }

    @Test
    fun `nothing goes out by radio without a connected radio`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.state.value = RadioState.Disconnected

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertEquals("Connect a radio on the Radio screen first.", viewModel.uiState.value.radioResult)
        assertFalse(viewModel.uiState.value.isRadioResultGood)
    }

    @Test
    fun `nothing goes out by radio before an exit is picked`() {
        openConfirmation()

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertEquals("Pick the exit on the Radio screen first.", viewModel.uiState.value.radioResult)
    }

    @Test
    fun `a transaction id that is not 32 bytes is not sent by radio`() {
        openConfirmation(decodedTransaction().copy(rawHex = RADIO_TX_HEX, txid = "abcd"))
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertEquals("Couldn't read this transaction.", viewModel.uiState.value.radioResult)
    }

    @Test
    fun `the confirmation stays open while a radio send is running`() {
        openConfirmation()
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.isSendingByRadio)

        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertTrue("still open while sending", viewModel.uiState.value.decodedTx != null)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()
        assertEquals("a second tap does not send again", 1, radio.sent.size)

        dispatcher.scheduler.advanceUntilIdle()
        viewModel.onAction(TransactionAction.OnDismissConfirmation)
        assertTrue(viewModel.uiState.value.decodedTx == null)
        assertEquals("", viewModel.uiState.value.radioResult)
    }

    // --- stopping a radio send ---

    @Test
    fun `stop before any answer ends the send, says what may still happen, and frees the sheet`() {
        openConfirmation()
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.canStopRadio)

        viewModel.onAction(TransactionAction.OnStopRadioSend)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isSendingByRadio)
        assertFalse(state.canStopRadio)
        assertFalse(state.isRadioResultGood)
        assertTrue(state.radioResult, state.radioResult.startsWith("Stopped."))
        assertTrue(state.radioResult.contains("Sending the same transaction again is safe."))

        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes))) }
        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("a send right after a stop goes out", "The exit says it sent it.", viewModel.uiState.value.radioResult)
    }

    @Test
    fun `stop before the send even starts leaves nothing running`() {
        openConfirmation()
        settings.setExitId(EXIT)

        viewModel.onAction(TransactionAction.OnSendByRadio)
        viewModel.onAction(TransactionAction.OnStopRadioSend)
        dispatcher.scheduler.advanceUntilIdle()

        assertTrue(radio.sent.isEmpty())
        assertFalse(viewModel.uiState.value.isSendingByRadio)
        assertTrue(viewModel.uiState.value.radioResult.startsWith("Stopped."))
    }

    @Test
    fun `stop goes away once the exit answers, and a stop after that changes nothing`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes -> answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes))) }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(viewModel.uiState.value.canStopRadio)

        viewModel.onAction(TransactionAction.OnStopRadioSend)
        dispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("The exit says it sent it.", state.radioResult)
        assertTrue(state.isRadioResultGood)
        assertFalse(radioLog.lines.value.any { it.contains("Stopped.") })
    }

    @Test
    fun `the exit's server test shows under its answer, only for this transaction from this exit`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes ->
            radio.receive(EXIT, OffgridCodec.encode(OffgridMessage.Checked(SESSION, CheckNote.FEE_TOO_LOW, attemptIn(bytes))))
            radio.receive(EXIT + 1, OffgridCodec.encode(OffgridMessage.Checked(SESSION, CheckNote.CHECKED, attemptIn(bytes))))
            radio.receive(EXIT, OffgridCodec.encode(OffgridMessage.Checked(SESSION + 1, CheckNote.CHECKED, attemptIn(bytes))))
            answerFromExit(OffgridMessage.Sent(SESSION, RADIO_TXID, attemptIn(bytes)))
        }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()

        val state = viewModel.uiState.value
        assertEquals("The exit says it sent it.", state.radioResult)
        assertEquals("The exit's server warned: fee too low, and it may not have checked the signatures. The exit sent it anyway.", state.radioCheck)
        assertTrue(state.isRadioCheckWarning)
        assertEquals(state.radioCheck, state.shownRadioCheck)
    }

    @Test
    fun `a server test note beside a failed answer is not shown`() {
        openConfirmation()
        settings.setExitId(EXIT)
        radio.onSend = { _, bytes ->
            radio.receive(EXIT, OffgridCodec.encode(OffgridMessage.Checked(SESSION, CheckNote.FEE_TOO_LOW, attemptIn(bytes))))
            answerFromExit(OffgridMessage.Failed(SESSION, RelayError.REJECTED_BY_NODE, "no", attemptIn(bytes)))
        }

        viewModel.onAction(TransactionAction.OnSendByRadio)
        dispatcher.scheduler.runCurrent()

        val state = viewModel.uiState.value
        assertFalse(state.isRadioResultGood)
        assertEquals("", state.shownRadioCheck)
        // The log never says it went when the exit's answer says it didn't.
        assertFalse(radioLog.lines.value.toString(), radioLog.lines.value.any { it.contains("sent it") && it.contains("server") })
    }

    // --- helpers / fakes ---

    private fun openConfirmation(
        decoded: DecodedTransaction = decodedTransaction().copy(rawHex = RADIO_TX_HEX, txid = RADIO_TXID_HEX),
    ) {
        viewModel.onAction(TransactionAction.OnClickScan)
        scanner.nextState = ScanState.Complete(byteArrayOf(1, 2, 3), ScanTransport.SINGLE)
        decoder.result = Result.success(decoded)
        viewModel.onAction(TransactionAction.OnQrFrameScanned("frame", viewModel.uiState.value.scannerOpening))
        dispatcher.scheduler.advanceUntilIdle()
    }

    /** The press a message the sender sent belongs to, so the fake exit answers that press. */
    private fun attemptIn(bytes: ByteArray): Int = requireNotNull(OffgridCodec.decode(bytes)).attempt

    private suspend fun answerFromExit(answer: OffgridMessage): SendResult {
        radio.receive(EXIT, OffgridCodec.encode(answer))
        return SendResult.Delivered
    }

    private fun blockchainInfo(ibd: Boolean, progress: Float): GetBlockchainInfoResponse =
        GetBlockchainInfoResponse(
            id = 1,
            jsonrpc = "2.0",
            result = BlockchainInfo(
                bestBlock = "00",
                chain = "main",
                difficulty = 1f,
                height = 100,
                ibd = ibd,
                latestBlockTime = 0,
                latestWork = "00",
                leafCount = 0,
                rootCount = 0,
                rootHashes = emptyList(),
                validated = (progress * 100).toInt(),
            ),
        )

    private fun decodedTransaction(): DecodedTransaction = DecodedTransaction(
        rawHex = "deadbeef",
        txid = "the-txid",
        inputCount = 1,
        outputCount = 1,
        totalOutSats = 1_000L,
        feeSats = null,
        feeRateSatVb = null,
        vsize = 110L,
        weight = 440L,
        payloadType = PayloadType.TRANSACTION,
        transport = ScanTransport.SINGLE,
    )

    private companion object {
        val EXIT = mesh(0x0000_00E1L)
        const val TXID_BYTES = 32
        val NODE = com.github.jvsena42.mandacaru.domain.floresta.RunningNode("BITCOIN", "8332", java.io.File("cookie"))
        const val RADIO_TX_HEX = "0200000001aabbccdd"
        val RADIO_TX = byteArrayOf(2, 0, 0, 0, 1, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val RADIO_TXID = ByteArray(TXID_BYTES) { (it + 1).toByte() }
        val RADIO_TXID_HEX = RADIO_TXID.joinToString("") { "%02x".format(it) }
        val SESSION = TxChunker.sessionIdOf(RADIO_TX)
    }

    private class FakeQrScanner : QrTransactionScanner {
        var nextState: ScanState = ScanState.Idle
        override fun ingest(raw: String): ScanState = nextState
        override fun reset() { nextState = ScanState.Idle }
    }

    private class FakeTransactionDecoder : TransactionDecoder {
        var result: kotlin.Result<DecodedTransaction> =
            Result.failure(TransactionDecodeException("not set"))

        var lastPayload: ByteArray? = null

        /** Runs while decoding, as something the person does during a slow decode. */
        var whileDecoding: () -> Unit = {}

        override fun decode(payload: ByteArray, transport: ScanTransport): kotlin.Result<DecodedTransaction> {
            lastPayload = payload
            whileDecoding()
            return result
        }
    }
}
