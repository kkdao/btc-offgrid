package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.UnsignedTransactionException
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A sender phone and an exit phone joined by two fake radios: the whole path to the node. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalStdlibApi::class)
class ExitRunnerTest {

    private val senderId = mesh(0x5E4DL)
    private val exitId = mesh(0xE817L)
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
    private val sends = ExitSends(nowMs = { 0L })
    private var now = 0L
    private val runner = ExitRunner(exitRadio, ExitRelay(decoder, rpc, { RunningNode("BITCOIN", "8332", java.io.File("cookie")) }) { now }, log, sends)
    private val sender = OffgridSender(senderRadio, OffgridNetwork.BITCOIN)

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
        // Sent as an answer: an exit holds nobody who wrote to it to a key.
        assertEquals(exitRadio.sent.size, exitRadio.answered.size)
    }

    @Test
    fun `a transaction the exit sends is listed once with its full id and sender`() = runTest {
        startExit()

        sender.send(exitId, rawTx, txid)
        sender.send(exitId, rawTx, txid)

        // This exit uses no bitcoin server, so the send is listed as not checked.
        assertEquals(listOf(ExitSends.Sent(TXID, senderId, 0L, note = ServerCheck.NOT_CHECKED)), sends.list.value)
    }

    @Test
    fun `a transaction the exit refuses is not listed as sent`() = runTest {
        decodeFailure = UnsignedTransactionException("This transaction isn't fully signed.")
        startExit()

        sender.send(exitId, rawTx, txid)

        assertTrue(sends.list.value.isEmpty())
    }

    @Test
    fun `a transaction the exit refuses is not broadcast and the sender is told why`() = runTest {
        decodeFailure = UnsignedTransactionException("This transaction isn't fully signed.")
        startExit()

        val report = sender.send(exitId, rawTx, txid)

        assertEquals(Report.ExitRefused(RelayError.NOT_FULLY_SIGNED, "Sign it on your signing device first."), report)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `the answer goes back to the radio the transaction came from`() = runTest {
        startExit()

        sender.send(exitId, rawTx, txid)

        // The answer and, beside it, what the server test said: both to the sender alone.
        assertEquals(listOf(senderId), exitRadio.sent.map { it.first }.distinct())
        assertTrue(exitRadio.sent.any { OffgridCodec.decode(it.second) is OffgridMessage.Sent })
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a transaction typed in any Meshtastic app is sent, and the answer goes back as text`() = runTest {
        startExit()

        exitRadio.receiveText(senderId, "bitcoin " + rawTx.toHexString(), encrypted = false)
        runCurrent()
        assertTrue("unencrypted text reaches no node", rpc.sentRawTransactions.isEmpty())

        exitRadio.receiveText(senderId, "bitcoin " + rawTx.toHexString())
        runCurrent()
        assertEquals(1, rpc.sentRawTransactions.size)
        val (to, text) = exitRadio.sentTexts.single()
        assertEquals(senderId, to)
        assertTrue(text, text.startsWith("Sent to the network. txid "))
        assertTrue(exitRadio.sent.isEmpty())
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

        exitRadio.receive(mesh(0xBADL), ByteArray(60) { 0x5A })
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
        for (part in TxChunker.split(other, TxChunker.MESH_MESSAGE_BYTES)) exitRadio.receive(mesh(0xBADL), OffgridCodec.encode(part))
        runCurrent()

        val report = sender.send(exitId, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
    }

    @Test
    fun `answers nobody acknowledges do not keep the first answer to a new transaction from going out`() = runTest {
        startExit()
        exitRadio.onSend = { _, bytes ->
            val answer = OffgridCodec.decode(bytes) as? OffgridMessage.Failed
            if (answer?.error == RelayError.TOO_MANY_REQUESTS) awaitCancellation() else SendResult.Delivered
        }
        // Each stranger sends twice in a minute; every second one gets a "too many requests" nobody acknowledges.
        for (stranger in 0 until ExitRunner.MAX_ANSWERS_IN_FLIGHT) {
            for (seed in 0..1) exitRadio.receive(STRANGERS + stranger, oneMessageTransaction(seed = 10 * stranger + seed))
        }
        runCurrent()
        val busy = exitRadio.sent.count { (OffgridCodec.decode(it.second) as? OffgridMessage.Failed)?.error == RelayError.TOO_MANY_REQUESTS }
        assertEquals("every place is taken", ExitRunner.MAX_ANSWERS_IN_FLIGHT, busy)
        assertTrue(log.lines.value.toString(), log.lines.value.any { it.endsWith("request turned down, too many requests") })

        exitRadio.receive(senderId, oneMessageTransaction(seed = 99))
        runCurrent()

        val toSender = exitRadio.sent.filter { it.first == senderId }.map { OffgridCodec.decode(it.second) }
        assertTrue("got $toSender", toSender.filterNot { it is OffgridMessage.Checked }.single() is OffgridMessage.Sent)
    }

    @Test
    fun `extra answers get only the few places and each place comes back`() = runTest {
        startExit()
        val waiting = mutableListOf<CompletableDeferred<SendResult>>()
        exitRadio.onSend = { _, bytes ->
            val answer = OffgridCodec.decode(bytes) as? OffgridMessage.Failed
            if (answer?.error == RelayError.TOO_MANY_REQUESTS) CompletableDeferred<SendResult>().also { waiting += it }.await() else SendResult.Delivered
        }
        fun busyAnswersSent() =
            exitRadio.sent.count { (OffgridCodec.decode(it.second) as? OffgridMessage.Failed)?.error == RelayError.TOO_MANY_REQUESTS }
        suspend fun twoTransactionsFrom(stranger: Int) {
            for (seed in 0..1) exitRadio.receive(STRANGERS + stranger, oneMessageTransaction(seed = 10 * stranger + seed))
        }

        for (stranger in 0..ExitRunner.MAX_ANSWERS_IN_FLIGHT) twoTransactionsFrom(stranger)
        runCurrent()
        assertEquals("one more than the places is dropped", ExitRunner.MAX_ANSWERS_IN_FLIGHT, busyAnswersSent())

        waiting.first().complete(SendResult.Failed(SendFailureReason.NO_ACK))
        twoTransactionsFrom(ExitRunner.MAX_ANSWERS_IN_FLIGHT + 1)
        runCurrent()
        assertEquals("the freed place is used", ExitRunner.MAX_ANSWERS_IN_FLIGHT + 1, busyAnswersSent())
    }

    @Test
    fun `one phone on Reticulum leaves places for others, and gets its own back`() = runTest {
        val silent = checkNotNull(RadioId.reticulum("ab".repeat(16)))
        val other = checkNotNull(RadioId.reticulum("cd".repeat(16)))
        startExit()
        val waiting = mutableListOf<CompletableDeferred<SendResult>>()
        exitRadio.onSend = { to, _ -> if (to == other) SendResult.Delivered else CompletableDeferred<SendResult>().also { waiting += it }.await() }
        fun answersTo(id: RadioId) = exitRadio.sent.count { it.first == id && OffgridCodec.decode(it.second) is OffgridMessage.Status }

        for (attempt in 1..2) exitRadio.receive(silent, OffgridCodec.encode(OffgridMessage.StatusAsk(attempt)))
        runCurrent()
        assertEquals(ExitRunner.MAX_SHARED_PLACES_EACH, answersTo(silent))
        exitRadio.receive(silent, OffgridCodec.encode(OffgridMessage.StatusAsk(3)))
        exitRadio.receive(other, OffgridCodec.encode(OffgridMessage.StatusAsk(1)))
        runCurrent()
        assertEquals("the third one is dropped", ExitRunner.MAX_SHARED_PLACES_EACH, answersTo(silent))
        assertEquals("the other phone is answered", 1, answersTo(other))

        waiting.toList().forEach { it.complete(SendResult.Failed(SendFailureReason.NO_ACK)) }
        runCurrent()
        now += ExitRelay.WINDOW_MS
        exitRadio.receive(silent, OffgridCodec.encode(OffgridMessage.StatusAsk(4)))
        runCurrent()
        assertEquals("its places came back", ExitRunner.MAX_SHARED_PLACES_EACH + 1, answersTo(silent))
    }

    @Test
    fun `one Meshtastic radio is answered as often as before`() = runTest {
        startExit()
        exitRadio.onSend = { _, _ -> awaitCancellation() }
        for (attempt in 1..ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW) exitRadio.receive(STRANGERS, OffgridCodec.encode(OffgridMessage.StatusAsk(attempt)))
        runCurrent()
        assertEquals(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW, exitRadio.sent.size)
    }

    @Test
    fun `the log tells an answer that may have arrived from one that cannot have`() = runTest {
        startExit()
        exitRadio.onSend = { to, _ ->
            if (to == senderId) {
                SendResult.Failed(SendFailureReason.NO_ACK)
            } else {
                SendResult.Failed(SendFailureReason.NOT_CONNECTED)
            }
        }

        exitRadio.receive(senderId, oneMessageTransaction(seed = 1))
        exitRadio.receive(STRANGERS, oneMessageTransaction(seed = 2))
        runCurrent()

        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.contains("answer to !00005e4d was not confirmed (NO_ACK)") })
        assertTrue(lines.toString(), lines.any { it.contains("answer did not reach !00001000 (NOT_CONNECTED)") })
    }

    private fun oneMessageTransaction(seed: Int): ByteArray =
        OffgridCodec.encode(TxChunker.split(ByteArray(60) { (it + seed).toByte() }, TxChunker.MESH_MESSAGE_BYTES).single())

    @Test
    fun `a one part transaction whose answer was lost is asked for, not sent to the node again`() = runTest {
        startExit()
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))
        var answers = 0
        exitRadio.onSend = { to, bytes ->
            // The first answer is lost on the air; the radio still reports it acknowledged.
            if (to == senderId && answers++ > 0) senderRadio.receive(exitId, bytes)
            SendResult.Delivered
        }
        val small = ByteArray(100) { (it * 3).toByte() }

        val report = sender.send(exitId, small, txid)

        assertEquals(Report.ExitRefused(RelayError.OUTCOME_UNKNOWN, ""), report)
        assertEquals(1, rpc.sentRawTransactions.size)
        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.endsWith("could not confirm whether the node took the transaction") })
    }

    @Test
    fun `one press reaches the node once when the acknowledgement and the answer are both lost`() = runTest {
        // The exit's clock is the test's, so the sender's waits pass on it too.
        val clockedRunner = ExitRunner(exitRadio, ExitRelay(decoder, rpc, { RunningNode("BITCOIN", "8332", java.io.File("cookie")) }) { testScheduler.currentTime }, log)
        senderRadio.onSend = { to, bytes ->
            if (to == exitId) exitRadio.receive(senderId, bytes)
            // The exit radio got it, but no acknowledgement comes back within the wait.
            if (OffgridCodec.decode(bytes) is OffgridMessage.TxPart) {
                delay(70_000L)
                SendResult.Failed(SendFailureReason.NO_ACK)
            } else {
                SendResult.Delivered
            }
        }
        var answers = 0
        exitRadio.onSend = { to, bytes ->
            if (to == senderId && answers++ > 0) senderRadio.receive(exitId, bytes)
            SendResult.Delivered
        }
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))
        backgroundScope.launch { clockedRunner.run() }
        runCurrent()

        val report = sender.send(exitId, ByteArray(100) { (it * 5).toByte() }, txid)

        assertEquals(Report.ExitRefused(RelayError.OUTCOME_UNKNOWN, ""), report)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `the log says what the exit did`() = runTest {
        startExit()

        sender.send(exitId, rawTx, txid)
        runCurrent()

        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.contains("part 1 of 3 from !00005e4d") })
        assertTrue(lines.toString(), lines.any { it.endsWith("sent, txid abab…") })
        assertFalse("the full txid stays out of a log users share", lines.any { it.contains(TXID) })
        assertTrue(lines.toString(), lines.any { it.contains("answer reached !00005e4d") })
    }

    private companion object {
        val TXID = "ab".repeat(OffgridCodec.TXID_BYTES)
        val STRANGERS = mesh(0x1000L)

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
