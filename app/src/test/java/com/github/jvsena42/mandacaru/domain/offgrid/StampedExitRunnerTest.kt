package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Two phones and two radios, through the calls the app makes: [OffgridSender] on one side and
 * [ExitRunner] with an [ExitRelay] that asks for stamps on the other. Then each pairing of an
 * app from before stamps with one that has them. The app from before stamps is not run here:
 * this build with stamps switched off stands in for it, since it sends the same bytes and
 * drops a stamped ask and an opening as the old decoder drops their version and type.
 */
@OptIn(ExperimentalStdlibApi::class, ExperimentalCoroutinesApi::class)
class StampedExitRunnerTest {

    private val senderRadio = FakeRadioLink(SENDER)
    private val exitRadio = FakeRadioLink(EXIT)
    private val rpc = FakeFlorestaRpc().apply {
        sendRawTransactionResult = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = TXID))
    }
    private val decoder = object : TransactionDecoder {
        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            Result.success(decoded(payload.toHexString()))
    }
    private val node = { RunningNode("BITCOIN", "8332", File("cookie")) }
    private val log = RadioLog(nowMs = { 0L })

    /** The clock on the wall of the sender phone; the exit's stays at [WALL_MS]. */
    private var senderWallMs = WALL_MS

    /** The exit as the app builds it: its gate reads the exit radio's own id from the link. */
    private fun TestScope.newExit() = ExitRunner(
        exitRadio,
        ExitRelay(decoder, rpc, node, stamps = StampGate({ exitRadio.ownRadio.value?.id }, { WALL_MS }, BITS, log = log)) { testScheduler.currentTime },
        log,
    )

    /** An exit from before stamps. */
    private fun TestScope.oldExit() = ExitRunner(exitRadio, ExitRelay(decoder, rpc, node) { testScheduler.currentTime }, log)

    private val newSender = OffgridSender(senderRadio, OffgridNetwork.BITCOIN, stamper = Stamper(BITS, { senderWallMs }, EmptyCoroutineContext))

    /** A sender from before stamps. */
    private val oldSender = OffgridSender(senderRadio, OffgridNetwork.BITCOIN)

    private val rawTx = ByteArray(300) { (it * 7).toByte() }
    private val txid = TXID.hexToByteArray()

    /** Joins the two radios and starts [exit]. */
    private fun TestScope.start(exit: ExitRunner) {
        senderRadio.onSend = { to, bytes ->
            if (to == EXIT) exitRadio.receive(SENDER, bytes)
            SendResult.Delivered
        }
        exitRadio.onSend = { to, bytes ->
            if (to == SENDER) senderRadio.receive(EXIT, bytes)
            SendResult.Delivered
        }
        backgroundScope.launch { exit.run() }
        runCurrent()
    }

    private fun sentBySender() = senderRadio.sent.map { OffgridCodec.decode(it.second) }

    // --- both with stamps ---

    @Test
    fun `a stamped send reaches the node and the sender hears sent`() = runTest {
        start(newExit())

        val report = newSender.send(EXIT, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
        val sent = sentBySender()
        assertTrue("first the stamped opening", (sent.first() as OffgridMessage.Stamped).ask is OffgridMessage.Open)
        assertTrue("then the parts, as before stamps", sent.drop(1).all { it is OffgridMessage.TxPart })
        assertEquals(1 + 2, sent.size)
        assertTrue(log.lines.value.toString(), log.lines.value.any { it.contains("!00005e4d starts a send of 2 parts") })
    }

    @Test
    fun `a stamped exit check and block ask are answered at once`() = runTest {
        start(newExit())

        val status = newSender.askStatus(EXIT)
        val block = newSender.askConfirmation(EXIT, txid)

        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), status)
        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.NO_SERVER, 0), block)
        assertEquals("no plain ask was needed", 2, senderRadio.sent.size)
        assertTrue(sentBySender().all { it is OffgridMessage.Stamped })
    }

    @Test
    fun `a lost answer is asked for with a stamp and heard, and the node gets the transaction once`() = runTest {
        var answers = 0
        start(newExit())
        exitRadio.onSend = { to, bytes ->
            // The first answer is lost on the air; the radio still reports it acknowledged.
            if (to == SENDER && answers++ > 0) senderRadio.receive(EXIT, bytes)
            SendResult.Delivered
        }
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))

        val report = newSender.send(EXIT, rawTx, txid)

        assertEquals(Report.ExitRefused(RelayError.OUTCOME_UNKNOWN, ""), report)
        assertEquals(1, rpc.sentRawTransactions.size)
        assertTrue((sentBySender().last() as OffgridMessage.Stamped).ask is OffgridMessage.Ask)
    }

    @Test
    fun `a second press of a sent transaction hears sent from its opening alone`() = runTest {
        start(newExit())
        newSender.send(EXIT, rawTx, txid)
        val before = senderRadio.sent.size
        // A radio takes a moment to confirm a message, and the exit's answer comes in that moment.
        senderRadio.onSend = { to, bytes ->
            if (to == EXIT) exitRadio.receive(SENDER, bytes)
            delay(1_000)
            SendResult.Delivered
        }

        val report = newSender.send(EXIT, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
        assertEquals(1, rpc.sentRawTransactions.size)
        assertEquals("only the opening left the phone", 1, senderRadio.sent.size - before)
    }

    @Test
    fun `a sender whose clock is two days off is told its send was not sent`() = runTest {
        start(newExit())
        senderWallMs = WALL_MS + 2 * DAY_MS

        assertEquals(OffgridSender.ExitStatus.NoAnswer, newSender.askStatus(EXIT))
        assertEquals("nothing for the check", 0, exitRadio.sent.size)
        assertEquals(Report.ExitRefused(RelayError.NOT_A_TRANSACTION, ExitRelay.NOT_OPENED), newSender.send(EXIT, rawTx, txid))

        assertTrue(rpc.sentRawTransactions.isEmpty())
        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.contains("ignored an ask from !00005e4d, its stamp is more than a day from this phone's clock") })
    }

    // --- an app from before stamps on one side ---

    @Test
    fun `an old sender hears at once from an exit that asks for stamps that its send was not sent`() = runTest {
        start(newExit())

        val status = oldSender.askStatus(EXIT)
        val block = oldSender.askConfirmation(EXIT, txid)
        val started = currentTime
        val report = oldSender.send(EXIT, rawTx, txid)

        assertEquals(OffgridSender.ExitStatus.NoAnswer, status)
        assertEquals(OffgridSender.ConfirmStatus.NoAnswer, block)
        assertEquals(Report.ExitRefused(RelayError.NOT_A_TRANSACTION, ExitRelay.NOT_OPENED), report)
        assertEquals("with no wait", started, currentTime)
        assertTrue(rpc.sentRawTransactions.isEmpty())
        val lines = log.lines.value
        assertTrue(lines.toString(), lines.any { it.endsWith("ignored an ask from !00005e4d with no stamp") })
    }

    @Test
    fun `a new sender still sends through an old exit, which drops the opening unread`() = runTest {
        start(oldExit())

        val report = newSender.send(EXIT, rawTx, txid)

        assertEquals(Report.ExitSaysSent, report)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
        assertTrue(log.lines.value.toString(), log.lines.value.any { it.endsWith("ignored 17 bytes from !00005e4d") })
    }

    @Test
    fun `a new sender's exit check and block ask reach an old exit with the plain ask, 15 seconds later`() = runTest {
        start(oldExit())

        val status = newSender.askStatus(EXIT)
        val afterStatus = currentTime
        val block = newSender.askConfirmation(EXIT, txid)

        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), status)
        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.NO_SERVER, 0), block)
        // The status then waits its five seconds for fee rates, as it always did.
        assertEquals(OffgridSender.PLAIN_ASK_AFTER_MS + OffgridSender.FEE_RATES_WAIT_MS, afterStatus)
        assertEquals(OffgridSender.PLAIN_ASK_AFTER_MS, currentTime - afterStatus)
        val sent = sentBySender()
        assertEquals(4, sent.size)
        assertTrue(sent[0] is OffgridMessage.Stamped && sent[1] is OffgridMessage.StatusAsk)
        assertTrue(sent[2] is OffgridMessage.Stamped && sent[3] is OffgridMessage.ConfirmAsk)
    }

    @Test
    fun `a new sender's ask for a lost answer reaches an old exit with the plain ask`() = runTest {
        var answers = 0
        start(oldExit())
        exitRadio.onSend = { to, bytes ->
            if (to == SENDER && answers++ > 0) senderRadio.receive(EXIT, bytes)
            SendResult.Delivered
        }
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))

        val report = newSender.send(EXIT, rawTx, txid)

        assertEquals(Report.ExitRefused(RelayError.OUTCOME_UNKNOWN, ""), report)
        assertEquals(1, rpc.sentRawTransactions.size)
        assertFalse("the answer came to the plain ask, the last thing sent", sentBySender().last() is OffgridMessage.Stamped)
    }

    // --- texts, which carry no stamp ---

    /** The exit radio, with text answers that are never acknowledged. */
    private class UnconfirmedTexts(private val radio: FakeRadioLink) : RadioLink by radio {
        val tried = mutableListOf<RadioId>()

        override suspend fun sendText(to: RadioId, text: String): SendResult {
            tried.add(to)
            awaitCancellation()
        }
    }

    @Test
    fun `answers to texts wait in one place of their own, and stamped asks keep all four`() = runTest {
        val radio = UnconfirmedTexts(exitRadio)
        val exit = ExitRunner(
            radio,
            ExitRelay(decoder, rpc, node, stamps = StampGate({ EXIT }, { WALL_MS }, BITS)) { testScheduler.currentTime },
            log,
        )
        backgroundScope.launch { exit.run() }
        runCurrent()
        // No answer of the exit is ever acknowledged: each holds its place.
        exitRadio.onSend = { _, _ -> awaitCancellation() }
        val stamper = Stamper(BITS, { WALL_MS }, EmptyCoroutineContext)

        repeat(ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW) { exitRadio.receiveText(STRANGERS + it, "hello") }
        runCurrent()
        repeat(ExitRunner.MAX_ANSWERS_IN_FLIGHT + 1) {
            exitRadio.receive(FRESH + it, OffgridCodec.encode(stamper.stamp(EXIT, FRESH + it, OffgridMessage.StatusAsk(1))))
        }
        runCurrent()

        assertEquals("one text answer waits, the others were dropped", listOf(STRANGERS), radio.tried)
        assertEquals("every place for a stamped ask was still free", ExitRunner.MAX_ANSWERS_IN_FLIGHT, exitRadio.answered.size)
        val dropped = log.lines.value.count { it.endsWith("too many answers waiting, this one was dropped") }
        assertEquals("two text answers and the fifth stamped ask's", 3, dropped)
    }

    @Test
    fun `answers to parts nobody opened wait in the texts' one place, and stamped asks keep all four`() = runTest {
        backgroundScope.launch { newExit().run() }
        runCurrent()
        exitRadio.onSend = { _, _ -> awaitCancellation() }
        val stamper = Stamper(BITS, { WALL_MS }, EmptyCoroutineContext)
        val last = OffgridCodec.encode(TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, 1).last())

        repeat(ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW) { exitRadio.receive(STRANGERS + it, last) }
        runCurrent()
        assertEquals("one waits, the others were dropped", 1, exitRadio.answered.size)
        repeat(ExitRunner.MAX_ANSWERS_IN_FLIGHT) {
            exitRadio.receive(FRESH + it, OffgridCodec.encode(stamper.stamp(EXIT, FRESH + it, OffgridMessage.StatusAsk(1))))
        }
        runCurrent()

        assertEquals("every stamped ask got a place", 1 + ExitRunner.MAX_ANSWERS_IN_FLIGHT, exitRadio.answered.size)
    }

    private companion object {
        val STRANGERS = mesh(0x1000L)
        val FRESH = mesh(0x2000L)
        val SENDER = mesh(0x5E4DL)
        val EXIT = mesh(0xE817L)
        const val BITS = 12
        const val WALL_MS = 1_800_000_000_000L
        const val DAY_MS = 24 * 60 * 60 * 1000L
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
