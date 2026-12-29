package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Step
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OffgridSenderTest {

    private val link = FakeRadioLink()
    private val sender = OffgridSender(link, OffgridNetwork.BITCOIN, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT })

    private val exit = mesh(0xE817L)
    private val stranger = mesh(0x5712A46E2L)
    private val rawTx = ByteArray(500) { (it * 7).toByte() }
    private val txid = ByteArray(OffgridCodec.TXID_BYTES) { it.toByte() }
    private val sessionId = TxChunker.sessionIdOf(rawTx)
    private val parts = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, ATTEMPT)

    private fun sent(session: Int = sessionId, id: ByteArray = txid, attempt: Int = ATTEMPT) =
        OffgridCodec.encode(OffgridMessage.Sent(session, id, attempt))

    private fun failed(error: RelayError, detail: String = "") =
        OffgridCodec.encode(OffgridMessage.Failed(sessionId, error, detail, ATTEMPT))

    /** Starts a send and runs it until it waits for the exit's answer. */
    private fun TestScope.startSend(steps: MutableList<Step> = mutableListOf()) =
        async { sender.send(exit, rawTx, txid) { steps.add(it) } }.also { runCurrent() }

    // --- asking the exit which network it runs ---

    @Test
    fun `the exit's status counts only from the exit, encrypted, for this ask`() = runTest {
        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        assertArrayEquals(OffgridCodec.encode(OffgridMessage.StatusAsk(ATTEMPT)), link.sent.single().second)

        link.receive(stranger, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)))
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)), encrypted = false)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT + 1, OffgridNetwork.SIGNET.code)))
        runCurrent()
        assertFalse(status.isCompleted)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.BITCOIN.code)))

        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), status.await())
    }

    @Test
    fun `a confirm answer counts only from the exit, encrypted, for this ask and this txid`() = runTest {
        val txid = ByteArray(32) { 7 }
        val other = ByteArray(32) { 8 }
        val asked = async { sender.askConfirmation(exit, txid) }.also { runCurrent() }
        assertArrayEquals(OffgridCodec.encode(OffgridMessage.ConfirmAsk(ATTEMPT, OffgridNetwork.BITCOIN.code, txid)), link.sent.single().second)

        link.receive(stranger, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.CONFIRMED, 5)))
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.CONFIRMED, 5)), encrypted = false)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT + 1, txid, TxState.CONFIRMED, 5)))
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, other, TxState.CONFIRMED, 5)))
        runCurrent()
        assertFalse(asked.isCompleted)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.WAITING)))

        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.WAITING, 0), asked.await())
    }

    @Test
    fun `no answer by another key than the one kept for the exit is believed`() = runTest {
        link.exitKey = "07"
        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)), key = "08")
        runCurrent()
        assertFalse(status.isCompleted)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.BITCOIN.code)), key = "07")
        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), status.await())

        val txid = ByteArray(32) { 7 }
        val asked = async { sender.askConfirmation(exit, txid) }.also { runCurrent() }
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.CONFIRMED, 5)), key = "08")
        runCurrent()
        assertFalse(asked.isCompleted)
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.WAITING)), key = "07")
        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.WAITING, 0), asked.await())
    }

    @Test
    fun `an answer heard before the ask's delivery ends is used at once`() = runTest {
        val txid = ByteArray(32) { 7 }
        link.onSend = { _, _ ->
            link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.WAITING)))
            kotlinx.coroutines.awaitCancellation()
        }
        val asked = async { sender.askConfirmation(exit, txid) }.also { runCurrent() }
        assertTrue("answered without waiting for the delivery", asked.isCompleted)
        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.WAITING, 0), asked.await())

        link.onSend = { _, _ ->
            link.receive(exit, status())
            kotlinx.coroutines.awaitCancellation()
        }
        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS + 1)
        runCurrent()
        assertTrue("answered without waiting for the delivery", status.isCompleted)
        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), status.await())
    }

    private fun feeRates(attempt: Int = ATTEMPT, network: OffgridNetwork = OffgridNetwork.BITCOIN) =
        OffgridMessage.FeeRates(attempt, network.code, 25, 9, 3, 1, 60)

    private fun status(attempt: Int = ATTEMPT) = OffgridCodec.encode(OffgridMessage.Status(attempt, OffgridNetwork.BITCOIN.code))

    @Test
    fun `fee rates that come before the status are kept`() = runTest {
        val asked = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, OffgridCodec.encode(feeRates()))
        link.receive(exit, status())

        val answer = asked.await() as OffgridSender.ExitStatus.Answered

        assertEquals(9, answer.feeRates!!.halfHourTenths)
    }

    @Test
    fun `fee rates within 5 seconds after the status are kept, later ones are not`() = runTest {
        val soon = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, status())
        advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS - 1)
        link.receive(exit, OffgridCodec.encode(feeRates()))
        assertEquals(9, (soon.await() as OffgridSender.ExitStatus.Answered).feeRates!!.halfHourTenths)

        val late = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, status())
        advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS + 1)
        link.receive(exit, OffgridCodec.encode(feeRates()))
        assertEquals(null, (late.await() as OffgridSender.ExitStatus.Answered).feeRates)
    }

    @Test
    fun `on a link where fee rates take longer they are waited for, unless none can count`() = runTest {
        val slow = object : RadioLink by link {
            override val feeRatesWaitMs = SLOW_RATES_MS
        }
        val sender = OffgridSender(slow, OffgridNetwork.BITCOIN, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT })
        val asked = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, status())
        advanceTimeBy(SLOW_RATES_MS - 1)
        link.receive(exit, OffgridCodec.encode(feeRates()))
        assertEquals(9, (asked.await() as OffgridSender.ExitStatus.Answered).feeRates!!.halfHourTenths)

        for (network in listOf(OffgridNetwork.SIGNET.code, OffgridMessage.Status.NO_NODE)) {
            val other = async { sender.askStatus(exit) }.also { runCurrent() }
            link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, network)))
            advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS + 1)
            assertTrue("$network", other.isCompleted)
        }
    }

    @Test
    fun `fee rates count only from the exit, encrypted, for this ask and this phone's network`() = runTest {
        val asked = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(stranger, OffgridCodec.encode(feeRates()))
        link.receive(exit, OffgridCodec.encode(feeRates()), encrypted = false)
        link.receive(exit, OffgridCodec.encode(feeRates(attempt = ATTEMPT + 1)))
        link.receive(exit, OffgridCodec.encode(feeRates(network = OffgridNetwork.SIGNET)))
        link.receive(exit, status())
        advanceTimeBy(OffgridSender.FEE_RATES_WAIT_MS + 1)

        assertEquals(null, (asked.await() as OffgridSender.ExitStatus.Answered).feeRates)
    }

    @Test
    fun `the exit's answer is reported as a step before send returns`() = runTest {
        val steps = mutableListOf<Step>()
        val sending = startSend(steps)

        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, sending.await())
        assertEquals(Step.ExitAnswered(Report.ExitSaysSent), steps.last())
    }

    @Test
    fun `a sent answer with another txid is never reported as sent, not even as a step`() = runTest {
        val steps = mutableListOf<Step>()
        val sending = startSend(steps)

        link.receive(exit, sent(id = ByteArray(OffgridCodec.TXID_BYTES) { 9 }))

        assertEquals(Report.WrongAnswer, sending.await())
        assertTrue(steps.none { it == Step.ExitAnswered(Report.ExitSaysSent) })
        assertEquals(Step.ExitAnswered(Report.WrongAnswer), steps.last())
    }

    @Test
    fun `the 5 seconds for fee rates count from the status, not from the ask's acknowledgement`() = runTest {
        val acked = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSend = { _, _ ->
            acked.await()
            SendResult.Delivered
        }
        val asked = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, status())
        advanceTimeBy(8_000)
        link.receive(exit, OffgridCodec.encode(feeRates()))
        advanceTimeBy(1_000)
        acked.complete(Unit)

        assertEquals(null, (asked.await() as OffgridSender.ExitStatus.Answered).feeRates)
    }

    @Test
    fun `a status heard counts even when the ask's acknowledgement is lost`() = runTest {
        link.onSend = { _, _ ->
            link.receive(exit, status())
            SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        }

        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.BITCOIN, hasNode = true), sender.askStatus(exit))
    }

    @Test
    fun `fee rates for this phone's network are not kept when the exit says its node runs another`() = runTest {
        val asked = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, OffgridCodec.encode(feeRates()))
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)))

        val answer = asked.await() as OffgridSender.ExitStatus.Answered
        assertEquals(OffgridNetwork.SIGNET, answer.network)
        assertEquals(null, answer.feeRates)
    }

    @Test
    fun `a sent answer heard while the last part waits for its acknowledgement ends the send at once`() = runTest {
        val acked = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(OffgridCodec.encode(parts.last()))) {
                if (!acked.isCompleted) link.receive(exit, sent())
                acked.await()
                SendResult.Failed(SendFailureReason.NOT_CONNECTED)
            } else {
                SendResult.Delivered
            }
        }
        val steps = mutableListOf<Step>()
        val sending = startSend(steps)

        assertTrue("reported before the acknowledgement", steps.contains(Step.ExitAnswered(Report.ExitSaysSent)))
        assertTrue("the send ends with the answer, not after the acknowledgement", sending.isCompleted)
        assertEquals(Report.ExitSaysSent, sending.await())
        assertEquals(1, steps.count { it is Step.ExitAnswered })
    }

    @Test
    fun `an answer to the second ask ends the send while that ask still waits for its acknowledgement`() = runTest {
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val askBytes = OffgridCodec.encode(OffgridMessage.Ask(sessionId, ATTEMPT, OffgridNetwork.BITCOIN.code))
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(askBytes)) {
                link.receive(exit, sent())
                held.await()
            }
            SendResult.Delivered
        }
        val sending = startSend()
        advanceTimeBy(TIMEOUT_MS + 1)
        runCurrent()

        assertTrue("the ask went out", link.sent.any { it.second.contentEquals(askBytes) })
        assertTrue(sending.isCompleted)
        assertEquals(Report.ExitSaysSent, sending.await())
    }

    @Test
    fun `after a slow second ask is acknowledged the exit still gets the full wait to answer`() = runTest {
        val askBytes = OffgridCodec.encode(OffgridMessage.Ask(sessionId, ATTEMPT, OffgridNetwork.BITCOIN.code))
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(askBytes)) kotlinx.coroutines.delay(40_000)
            SendResult.Delivered
        }
        val sending = startSend()
        advanceTimeBy(TIMEOUT_MS + 1)
        advanceTimeBy(40_000 + TIMEOUT_MS - 10)
        assertFalse("still listening after the ask was acknowledged", sending.isCompleted)
        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, sending.await())
    }

    @Test
    fun `an exit with no node, no answer, and an ask that never left are told apart`() = runTest {
        val none = async { sender.askStatus(exit) }.also { runCurrent() }
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridMessage.Status.NO_NODE)))
        assertEquals(OffgridSender.ExitStatus.Answered(null, hasNode = false), none.await())

        val silent = async { sender.askStatus(exit) }.also { runCurrent() }
        advanceTimeBy(TIMEOUT_MS + 1)
        assertEquals(OffgridSender.ExitStatus.NoAnswer, silent.await())

        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN) }
        assertTrue(sender.askStatus(exit) is OffgridSender.ExitStatus.NotDelivered)
    }

    // --- sending the parts ---

    @Test
    fun `parts go to the exit in order, each once`() = runTest {
        val steps = mutableListOf<Step>()
        val report = startSend(steps)

        assertEquals(parts.size, link.sent.size)
        link.sent.forEachIndexed { index, (to, bytes) ->
            assertEquals(exit, to)
            assertArrayEquals(OffgridCodec.encode(parts[index]), bytes)
        }
        assertEquals(Step.WaitingForExit, steps.last())
        assertFalse(report.isCompleted)
        report.cancel()
    }

    @Test
    fun `the next part waits for the acknowledgement of the one before`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSend = { _, _ -> gate.await().let { SendResult.Delivered } }

        val report = startSend()

        assertEquals(1, link.sent.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(parts.size, link.sent.size)
        report.cancel()
    }

    @Test
    fun `a part that is not acknowledged is tried three times and then given up`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NO_ACK) }

        val report = startSend().await()

        val expected = Report.PartNotDelivered(0, parts.size, SendResult.Failed(SendFailureReason.NO_ACK), mayHaveArrived = true)
        assertEquals(expected, report)
        assertEquals(3, link.sent.size)
    }

    @Test
    fun `a part acknowledged on the second try lets the send go on`() = runTest {
        var calls = 0
        link.onSend = { _, _ -> if (++calls == 1) SendResult.Failed(SendFailureReason.NO_ACK) else SendResult.Delivered }

        val report = startSend()

        assertEquals(parts.size + 1, link.sent.size)
        assertArrayEquals(link.sent[0].second, link.sent[1].second)
        assertFalse(report.isCompleted)
        report.cancel()
    }

    @Test
    fun `an answer is still taken when only the last part's acknowledgement was lost`() = runTest {
        val last = OffgridCodec.encode(parts.last())
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(last)) SendResult.Failed(SendFailureReason.NO_ACK) else SendResult.Delivered
        }
        val report = startSend()

        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `an unacknowledged last part with no answer is reported as not delivered`() = runTest {
        val last = OffgridCodec.encode(parts.last())
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(last)) SendResult.Failed(SendFailureReason.NO_ACK) else SendResult.Delivered
        }
        val report = startSend()

        assertFalse(report.isCompleted)
        // A wait, an ask, and a second wait.
        advanceTimeBy(2 * TIMEOUT_MS + 2)

        val expected = Report.PartNotDelivered(
            index = parts.size - 1,
            count = parts.size,
            failure = SendResult.Failed(SendFailureReason.NO_ACK),
            mayHaveArrived = true,
        )
        assertEquals(expected, report.await())
    }

    /** The last part leaves the phone and its acknowledgement never comes. */
    private fun lastPartLeavesUnconfirmed() {
        val last = OffgridCodec.encode(parts.last())
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(last)) SendResult.Failed(SendFailureReason.NO_ACK) else SendResult.Delivered
        }
    }

    @Test
    fun `a last part that may have arrived is not sent again, the exit is asked instead`() = runTest {
        lastPartLeavesUnconfirmed()
        val report = startSend()

        assertEquals("not sent again", parts.size, link.sent.size)
        advanceTimeBy(TIMEOUT_MS + 1)
        assertEquals(parts.size + 1, link.sent.size)
        assertTrue(OffgridCodec.decode(link.sent.last().second) is OffgridMessage.Ask)
        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `a last part that may have arrived is never reported as surely not sent`() = runTest {
        lastPartLeavesUnconfirmed()
        val report = startSend()

        assertFalse("waits for the exit's answer", report.isCompleted)
        advanceTimeBy(2 * TIMEOUT_MS + 2)

        val result = report.await() as Report.PartNotDelivered
        assertEquals(SendFailureReason.NO_ACK, result.failure.reason)
        assertTrue(result.mayHaveArrived)
        assertTrue(result.isUncertain)
    }

    @Test
    fun `a radio lost while the last part waits for its acknowledgement is not surely not sent`() = runTest {
        val last = OffgridCodec.encode(parts.last())
        val lostOnTheWay = SendResult.Failed(SendFailureReason.NOT_CONNECTED, mayHaveLeft = true)
        link.onSend = { _, bytes -> if (bytes.contentEquals(last)) lostOnTheWay else SendResult.Delivered }
        val report = startSend()

        assertFalse("waits for the exit's answer", report.isCompleted)
        assertEquals("not tried again", parts.size, link.sent.size)
        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `a last part that surely never left is tried again and the send goes on`() = runTest {
        val last = OffgridCodec.encode(parts.last())
        var lastTries = 0
        link.onSend = { _, bytes ->
            if (bytes.contentEquals(last) && ++lastTries == 1) {
                SendResult.Failed(SendFailureReason.OTHER, mayHaveLeft = false)
            } else {
                SendResult.Delivered
            }
        }
        val report = startSend()

        assertEquals(2, lastTries)
        link.receive(exit, sent())
        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `a last part that never left the phone is not uncertain`() = runTest {
        val last = OffgridCodec.encode(parts.last())
        val neverLeft = SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        link.onSend = { _, bytes -> if (bytes.contentEquals(last)) neverLeft else SendResult.Delivered }

        val result = startSend().await() as Report.PartNotDelivered

        assertFalse(result.mayHaveArrived)
        assertFalse(result.isUncertain)
    }

    @Test
    fun `an earlier part that left the phone unconfirmed is not uncertain`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NO_ACK) }

        val result = startSend().await() as Report.PartNotDelivered

        assertEquals(0, result.index)
        assertTrue(result.mayHaveArrived)
        assertFalse("the exit cannot hold every part", result.isUncertain)
    }

    @Test
    fun `an answer that is already in counts when an earlier part of this try fails`() = runTest {
        link.onSend = { _, _ ->
            link.receive(exit, sent())
            SendResult.Failed(SendFailureReason.NO_ACK)
        }

        assertEquals(Report.ExitSaysSent, startSend().await())
    }

    @Test
    fun `an unacknowledged first part does not wait for an answer`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NO_ACK) }

        val report = startSend()

        assertTrue(report.isCompleted)
    }

    @Test
    fun `an unknown key stops at once`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN) }

        val report = startSend().await()

        assertEquals(Report.PartNotDelivered(0, parts.size, SendResult.Failed(SendFailureReason.KEY_UNKNOWN)), report)
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `an unknown key on a one part transaction does not wait for an answer`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN) }

        val report = async { sender.send(exit, ByteArray(100) { it.toByte() }, txid) }
        runCurrent()

        assertTrue(report.isCompleted)
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `a transaction too large for the radio is not sent`() = runTest {
        val report = sender.send(exit, ByteArray(TxChunker.MAX_TX_BYTES + 1), txid)

        assertEquals(Report.TooLarge, report)
        assertTrue(link.sent.isEmpty())
    }

    // --- the exit's answer ---

    @Test
    fun `an answer under the exit's id that was not encrypted to this radio is not believed`() = runTest {
        val steps = mutableListOf<Step>()
        val report = startSend(steps)

        link.receive(exit, sent(), encrypted = false)
        link.receive(exit, sent(), encrypted = false)
        runCurrent()

        assertFalse(report.isCompleted)
        assertEquals("said once", 1, steps.count { it == Step.IgnoredUnencrypted })

        link.receive(exit, sent())
        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `the exit's answer with the phone's own txid is reported as sent`() = runTest {
        val report = startSend()

        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `an answer from another radio is not believed`() = runTest {
        val report = startSend()

        link.receive(stranger, sent())
        runCurrent()

        assertFalse(report.isCompleted)
        advanceTimeBy(2 * TIMEOUT_MS + 1)
        assertEquals(Report.NoAnswer, report.await())
    }

    @Test
    fun `an answer for another transaction is not believed`() = runTest {
        val report = startSend()

        link.receive(exit, sent(session = sessionId + 1))
        runCurrent()

        assertFalse(report.isCompleted)
        report.cancel()
    }

    @Test
    fun `an answer with another txid is not reported as sent`() = runTest {
        val report = startSend()

        link.receive(exit, sent(id = ByteArray(OffgridCodec.TXID_BYTES) { 0x55 }))

        assertEquals(Report.WrongAnswer, report.await())
    }

    @Test
    fun `the exit's refusal is reported with its reason`() = runTest {
        val report = startSend()

        link.receive(exit, failed(RelayError.REJECTED_BY_NODE, "bad-txns"))

        assertEquals(Report.ExitRefused(RelayError.REJECTED_BY_NODE, "bad-txns"), report.await())
    }

    @Test
    fun `a transaction part or junk from the exit is not an answer`() = runTest {
        val report = startSend()

        link.receive(exit, OffgridCodec.encode(parts[0]))
        link.receive(exit, ByteArray(40) { 0x5A })
        runCurrent()

        assertFalse(report.isCompleted)
        report.cancel()
    }

    @Test
    fun `with no answer the exit is asked once for it and then it gives up`() = runTest {
        val steps = mutableListOf<Step>()
        val report = startSend(steps)

        advanceTimeBy(TIMEOUT_MS + 1)
        assertEquals(parts.size + 1, link.sent.size)
        val ask = OffgridCodec.decode(link.sent.last().second)
        assertTrue("got $ask", ask is OffgridMessage.Ask && ask.sessionId == parts.first().sessionId)
        assertEquals(Step.AskingAgain, steps.last())
        assertFalse(report.isCompleted)

        advanceTimeBy(TIMEOUT_MS + 1)
        assertEquals(Report.NoAnswer, report.await())
        assertEquals(parts.size + 1, link.sent.size)
    }

    @Test
    fun `an answer after asking again is still taken`() = runTest {
        val report = startSend()
        advanceTimeBy(TIMEOUT_MS + 1)

        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `an answer that arrives while parts are still going out is not missed`() = runTest {
        var answered = false
        link.onSend = { _, bytes ->
            if (!answered && bytes.contentEquals(OffgridCodec.encode(parts.last()))) {
                answered = true
                link.receive(exit, sent())
            }
            SendResult.Delivered
        }

        assertEquals(Report.ExitSaysSent, startSend().await())
        assertEquals(parts.size, link.sent.size)
    }

    @Test
    fun `an answer to another press of the same transaction is not this press's answer`() = runTest {
        val report = startSend()

        link.receive(exit, sent(attempt = ATTEMPT + 1))
        runCurrent()
        assertFalse(report.isCompleted)
        link.receive(exit, sent())

        assertEquals(Report.ExitSaysSent, report.await())
    }

    @Test
    fun `every message of one press carries its attempt`() = runTest {
        val report = startSend()
        advanceTimeBy(TIMEOUT_MS + 1)

        val attempts = link.sent.map { OffgridCodec.decode(it.second)?.attempt }
        assertEquals(List(parts.size + 1) { ATTEMPT }, attempts)
        report.cancel()
    }

    @Test
    fun `each send is a new press with its own attempt`() = runTest {
        val ids = ArrayDeque(listOf(7, 8))
        val pressing = OffgridSender(link, OffgridNetwork.BITCOIN, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ids.removeFirst() })

        for (attempt in listOf(7, 8)) {
            val report = async { pressing.send(exit, rawTx, txid) }
            runCurrent()
            link.receive(exit, sent(attempt = attempt))
            assertEquals(Report.ExitSaysSent, report.await())
        }

        val attempts = link.sent.map { OffgridCodec.decode(it.second)?.attempt }
        assertEquals(List(parts.size) { 7 } + List(parts.size) { 8 }, attempts)
    }

    @Test
    fun `every part and the ask name the network the sender was given`() = runTest {
        val onSignet = OffgridSender(link, OffgridNetwork.SIGNET, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT })
        val report = async { onSignet.send(exit, rawTx, txid) }
        runCurrent()
        advanceTimeBy(TIMEOUT_MS + 1)

        val networks = link.sent.map {
            when (val message = OffgridCodec.decode(it.second)) {
                is OffgridMessage.TxPart -> message.network
                is OffgridMessage.Ask -> message.network
                else -> null
            }
        }
        assertEquals(List(parts.size + 1) { OffgridNetwork.SIGNET.code }, networks)
        assertTrue(OffgridCodec.decode(link.sent.last().second) is OffgridMessage.Ask)
        report.cancel()
    }

    private companion object {
        const val TIMEOUT_MS = 1_000L
        const val SLOW_RATES_MS = 40_000L
        const val ATTEMPT = 0x1234
    }
}
