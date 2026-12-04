package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecodeException
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A sender phone and an exit phone joined by two fake radios: the whole path to the node. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStdlibApi::class)
class ExitRunnerTest {

    private val senderId = 0x5E4DL
    private val exitId = 0xE817L
    private val senderRadio = FakeRadioLink(senderId)
    private val exitRadio = FakeRadioLink(exitId)

    private val rpc = FakeFlorestaRpc().apply {
        sendRawTransactionResult = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = TXID))
    }
    private var decodeFailure: Throwable? = null
    private val decoder = object : TransactionDecoder {
        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            decodeFailure?.let { Result.failure(it) } ?: Result.success(decoded(payload.toHexString()))
    }
    private val log = RadioLog(nowMs = { 0L })
    private val runner = ExitRunner(exitRadio, ExitRelay(decoder, rpc) { 0L }, log)
    private val sender = OffgridSender(senderRadio)

    private val rawTx = ByteArray(500) { (it * 7).toByte() }
    private val txid = TXID.hexToByteArray()

    /** Joins the two radios and starts the exit. */
    private fun TestScope.startExit() {
        // Each radio only hears what is addressed to it.
        senderRadio.onSend = { to, bytes ->
            if (to == exitId) exitRadio.receive(senderId, bytes)
            SendResult.Delivered
        }
        exitRadio.onSend = { to, bytes ->
            if (to == senderId) senderRadio.receive(exitId, bytes)
            SendResult.Delivered
        }
        backgroundScope.launch { runner.run() }
        runCurrent()
    }

    @Test
    fun `a transaction sent by radio reaches the node and the sender hears back`() = runTest {
        startExit()

        val report = sender.send(exitId, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
    }

    @Test
    fun `a transaction the exit refuses is not broadcast and the sender is told why`() = runTest {
        decodeFailure = TransactionDecodeException("This transaction isn't fully signed.")
        startExit()

        val report = sender.send(exitId, rawTx, txid)

        assertEquals(Report.ExitRefused(RelayError.NOT_A_TRANSACTION, "This transaction isn't fully signed."), report)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `the answer goes back to the radio the transaction came from`() = runTest {
        startExit()

        sender.send(exitId, rawTx, txid)

        assertEquals(listOf(senderId), exitRadio.sent.map { it.first })
    }

    @Test
    fun `a transaction that was not encrypted to the exit's radio reaches no node`() = runTest {
        startExit()

        for (part in TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES)) {
            exitRadio.receive(senderId, OffgridCodec.encode(part), encrypted = false)
        }
        runCurrent()

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(exitRadio.sent.isEmpty())
        assertTrue(log.lines.value.last().endsWith("it was not encrypted to this radio"))
    }

    @Test
    fun `junk from a stranger gets no answer and reaches no node`() = runTest {
        startExit()

        exitRadio.receive(0xBADL, ByteArray(60) { 0x5A })
        runCurrent()

        assertTrue(exitRadio.sent.isEmpty())
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `an answer nobody acknowledges does not hold up the next sender`() = runTest {
        startExit()
        val never = CompletableDeferred<SendResult>()
        exitRadio.onSend = { to, bytes ->
            if (to == senderId) senderRadio.receive(exitId, bytes).let { SendResult.Delivered } else never.await()
        }
        // A stranger's transaction whose answer is never acknowledged.
        val other = ByteArray(100) { (it + 3).toByte() }
        for (part in TxChunker.split(other, TxChunker.MESH_MESSAGE_BYTES)) exitRadio.receive(0xBADL, OffgridCodec.encode(part))
        runCurrent()

        val report = sender.send(exitId, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
    }

    @Test
    fun `the log says what the exit did`() = runTest {
        startExit()

        sender.send(exitId, rawTx, txid)
        runCurrent()

        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.contains("part 1 of 3 from !00005e4d") })
        assertTrue(lines.toString(), lines.any { it.contains("sent, txid $TXID") })
        assertTrue(lines.toString(), lines.any { it.contains("answer reached !00005e4d") })
    }

    private companion object {
        val TXID = "ab".repeat(OffgridCodec.TXID_BYTES)

        fun decoded(rawHex: String) = DecodedTransaction(
            rawHex = rawHex,
            txid = TXID,
            inputCount = 1,
            outputCount = 2,
            totalOutSats = 1_000,
            feeSats = null,
            feeRateSatVb = null,
            vsize = 150,
            weight = 600,
            payloadType = PayloadType.TRANSACTION,
            transport = ScanTransport.SINGLE,
        )
    }
}
