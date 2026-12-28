package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Report
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender.Step
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.radioStepFraction
import com.github.jvsena42.mandacaru.presentation.ui.screens.transaction.radioStepText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/** A sender that makes stamps: what leaves the phone, and in what order. */
@OptIn(ExperimentalCoroutinesApi::class)
class OffgridSenderStampTest {

    private val link = FakeRadioLink(OWN)
    private val stamper = Stamper(BITS, { WALL_MS }, EmptyCoroutineContext)
    private val sender = OffgridSender(link, OffgridNetwork.SIGNET, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT }, stamper = stamper)

    private val exit = mesh(0xE817L)
    private val rawTx = ByteArray(300) { (it * 7).toByte() }
    private val txid = ByteArray(OffgridCodec.TXID_BYTES) { it.toByte() }
    private val sessionId = TxChunker.sessionIdOf(rawTx)
    private val parts = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, ATTEMPT, OffgridNetwork.SIGNET.code)

    private fun TestScope.startSend(steps: MutableList<Step> = mutableListOf()) =
        async { sender.send(exit, rawTx, txid) { steps.add(it) } }.also { runCurrent() }

    private fun sentMessages() = link.sent.map { OffgridCodec.decode(it.second) }

    /** The stamp on [message] counts for a message from radio [from] to the exit. */
    private fun assertStampCounts(message: OffgridMessage?, from: RadioId = OWN) {
        assertTrue("$message", message is OffgridMessage.Stamped)
        assertTrue(Stamps.zeroBits(Stamps.work(exit, from, message as OffgridMessage.Stamped)) >= BITS)
        assertEquals(WALL_MS / 1000, message.stamp.time)
    }

    @Test
    fun `a send starts with a stamped opening, then the parts as before`() = runTest {
        val steps = mutableListOf<Step>()
        val report = startSend(steps)

        assertEquals(1 + parts.size, link.sent.size)
        val first = sentMessages().first()
        assertStampCounts(first)
        val opening = (first as OffgridMessage.Stamped).ask as OffgridMessage.Open
        assertEquals(listOf(sessionId, parts.size, ATTEMPT, OffgridNetwork.SIGNET.code), listOf(opening.sessionId, opening.count, opening.attempt, opening.network))
        parts.forEachIndexed { index, part -> assertArrayEquals(OffgridCodec.encode(part), link.sent[index + 1].second) }
        // The form is told of nothing new: the first step is still the first part.
        assertEquals(Step.SendingPart(0, parts.size, 1), steps.first())
        assertTrue(steps.none { it is Step.OpeningAgain })
        report.cancel()
    }

    @Test
    fun `the first part waits for the opening's acknowledgement`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.onSend = { _, _ -> gate.await().let { SendResult.Delivered } }

        val report = startSend()

        assertTrue(sentMessages().single() is OffgridMessage.Stamped)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1 + parts.size, link.sent.size)
        report.cancel()
    }

    @Test
    fun `no part leaves when the opening is not acknowledged, and the report says so`() = runTest {
        val steps = mutableListOf<Step>()
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NO_ACK) }

        val report = startSend(steps).await()

        assertEquals(Report.PartNotDelivered(0, parts.size, SendResult.Failed(SendFailureReason.NO_ACK), mayHaveArrived = false), report)
        assertTrue((report as Report.PartNotDelivered).reachedNothing)
        assertEquals("the opening is tried three times", 3, link.sent.size)
        assertTrue(sentMessages().all { it is OffgridMessage.Stamped })
        // Each try waits for the exit radio, so the form says which try it is from the second on.
        assertEquals(listOf(Step.OpeningAgain(2), Step.OpeningAgain(3)), steps)
        assertEquals("The exit radio has not confirmed the start of the send, try 2", radioStepText(steps.first()))
        assertEquals(0f, radioStepFraction(steps.first(), now = null))
    }

    @Test
    fun `an opening the radio cannot send is not tried again`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_CHANGED) }

        val report = startSend().await()

        assertEquals(Report.PartNotDelivered(0, parts.size, SendResult.Failed(SendFailureReason.KEY_CHANGED), mayHaveArrived = false), report)
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `an answer to the opening ends the send before any part leaves`() = runTest {
        // An exit that already sent this transaction says so to the opening of a second press.
        link.onSend = { _, _ ->
            link.receive(exit, OffgridCodec.encode(OffgridMessage.Sent(sessionId, txid, ATTEMPT)))
            kotlinx.coroutines.awaitCancellation()
        }

        val report = startSend().await()

        assertEquals(Report.ExitSaysSent, report)
        assertTrue(sentMessages().single() is OffgridMessage.Stamped)
    }

    @Test
    fun `the ask for a lost answer is stamped, and the plain one follows after 15 seconds`() = runTest {
        val report = startSend()
        advanceTimeBy(TIMEOUT_MS + 1)

        assertEquals(1 + parts.size + 1, link.sent.size)
        val asked = sentMessages().last()
        assertStampCounts(asked)
        val ask = (asked as OffgridMessage.Stamped).ask as OffgridMessage.Ask
        assertEquals(listOf(sessionId, ATTEMPT, OffgridNetwork.SIGNET.code), listOf(ask.sessionId, ask.attempt, ask.network))

        advanceTimeBy(OffgridSender.PLAIN_ASK_AFTER_MS - 2)
        assertEquals(1 + parts.size + 1, link.sent.size)
        advanceTimeBy(2)
        assertArrayEquals(OffgridCodec.encode(OffgridMessage.Ask(sessionId, ATTEMPT, OffgridNetwork.SIGNET.code)), link.sent.last().second)

        // The wait for the answer is as long as it was before stamps.
        advanceTimeBy(TIMEOUT_MS - OffgridSender.PLAIN_ASK_AFTER_MS - 2)
        assertFalse(report.isCompleted)
        advanceTimeBy(3)
        assertEquals(Report.NoAnswer, report.await())
        assertEquals(1 + parts.size + 2, link.sent.size)
    }

    @Test
    fun `a status ask is stamped, and the plain one follows only when 15 seconds bring no answer`() = runTest {
        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        assertStampCounts(sentMessages().single())
        assertTrue((sentMessages().single() as OffgridMessage.Stamped).ask is OffgridMessage.StatusAsk)

        advanceTimeBy(OffgridSender.PLAIN_ASK_AFTER_MS - 1)
        assertEquals(1, link.sent.size)
        advanceTimeBy(2)
        assertEquals(2, link.sent.size)
        assertArrayEquals(OffgridCodec.encode(OffgridMessage.StatusAsk(ATTEMPT)), link.sent.last().second)

        // An exit from before stamps answers the plain ask, on the same attempt.
        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)))
        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.SIGNET, hasNode = true), status.await())
    }

    @Test
    fun `a link with no exits from before stamps gets no plain ask, and waits as long`() = runTest {
        val newLink = object : RadioLink by link {
            override val mayHaveOldExits = false
        }
        val sender = OffgridSender(newLink, OffgridNetwork.SIGNET, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT }, stamper = stamper)
        val status = async { sender.askStatus(exit) }.also { runCurrent() }

        advanceTimeBy(TIMEOUT_MS - 1)
        assertFalse(status.isCompleted)
        advanceTimeBy(2)

        assertEquals(OffgridSender.ExitStatus.NoAnswer, status.await())
        assertStampCounts(sentMessages().single())
    }

    @Test
    fun `a status heard inside 15 seconds sends no plain ask`() = runTest {
        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        advanceTimeBy(OffgridSender.PLAIN_ASK_AFTER_MS - 1)

        link.receive(exit, OffgridCodec.encode(OffgridMessage.Status(ATTEMPT, OffgridNetwork.SIGNET.code)))

        assertEquals(OffgridSender.ExitStatus.Answered(OffgridNetwork.SIGNET, hasNode = true), status.await())
        advanceTimeBy(TIMEOUT_MS)
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `with no answer at all a status ask ends when it did before stamps`() = runTest {
        val status = async { sender.askStatus(exit) }.also { runCurrent() }

        advanceTimeBy(TIMEOUT_MS - 1)
        assertFalse(status.isCompleted)
        advanceTimeBy(2)

        assertEquals(OffgridSender.ExitStatus.NoAnswer, status.await())
        assertEquals(2, link.sent.size)
    }

    @Test
    fun `a stamped status ask the exit radio never confirmed is not followed by a plain one`() = runTest {
        link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NO_ACK) }

        val status = async { sender.askStatus(exit) }.also { runCurrent() }
        advanceTimeBy(TIMEOUT_MS)

        assertEquals(OffgridSender.ExitStatus.NotDelivered(SendResult.Failed(SendFailureReason.NO_ACK)), status.await())
        assertEquals(1, link.sent.size)
    }

    @Test
    fun `a block ask is stamped, and the plain one follows after 15 seconds`() = runTest {
        val asked = async { sender.askConfirmation(exit, txid) }.also { runCurrent() }
        assertStampCounts(sentMessages().single())
        val ask = (sentMessages().single() as OffgridMessage.Stamped).ask as OffgridMessage.ConfirmAsk
        assertArrayEquals(txid, ask.txid)

        advanceTimeBy(OffgridSender.PLAIN_ASK_AFTER_MS + 1)
        assertArrayEquals(OffgridCodec.encode(OffgridMessage.ConfirmAsk(ATTEMPT, OffgridNetwork.SIGNET.code, txid)), link.sent.last().second)

        link.receive(exit, OffgridCodec.encode(OffgridMessage.Confirmation(ATTEMPT, txid, TxState.WAITING)))
        assertEquals(OffgridSender.ConfirmStatus.Answered(TxState.WAITING, 0), asked.await())
    }

    @Test
    fun `a stamp is made again when another radio was connected meanwhile`() = runTest {
        var asked = 0
        // The clock is read once at the start of each search: the radio changes during the first.
        val slow = Stamper(BITS, { if (asked++ == 0) link.ownRadio.value = OwnRadio(OTHER, "Other radio", "JP"); WALL_MS }, EmptyCoroutineContext)
        val changing = OffgridSender(link, OffgridNetwork.SIGNET, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT }, stamper = slow)

        val status = async { changing.askStatus(exit) }.also { runCurrent() }

        assertEquals("the stamp for the radio that left is never sent", 1, link.sent.size)
        assertStampCounts(sentMessages().single(), from = OTHER)
        assertEquals(2, asked)
        status.cancel()
    }

    /** The first try of the opening ends with [reason], and another radio is connected by then. */
    private fun TestScope.assertOtherRadioOpens(reason: SendFailureReason) {
        link.onSend = { _, _ ->
            if (link.sent.size > 1) SendResult.Delivered else {
                link.ownRadio.value = OwnRadio(OTHER, "Other radio", "JP")
                SendResult.Failed(reason)
            }
        }

        val report = startSend()

        assertStampCounts(sentMessages()[0])
        assertStampCounts(sentMessages()[1], from = OTHER)
        assertEquals("then every part", 2 + parts.size, link.sent.size)
        report.cancel()
    }

    @Test
    fun `a radio connected between two tries of the opening opens the send itself`() = runTest {
        assertOtherRadioOpens(SendFailureReason.NO_ACK)
    }

    @Test
    fun `a radio connected in place of one that went away opens the send itself`() = runTest {
        assertOtherRadioOpens(SendFailureReason.NOT_CONNECTED)
    }

    @Test
    fun `a radio that went away with no other connected ends the send at once`() = runTest {
        for (left in listOf(null, link.ownRadio.value)) {
            link.sent.clear()
            link.ownRadio.value = OwnRadio(OWN, "Own radio", "JP")
            link.onSend = { _, _ -> SendResult.Failed(SendFailureReason.NOT_CONNECTED).also { link.ownRadio.value = left } }

            val report = startSend().await()

            assertEquals(Report.PartNotDelivered(0, parts.size, SendResult.Failed(SendFailureReason.NOT_CONNECTED), mayHaveArrived = false), report)
            assertEquals(1, link.sent.size)
        }
    }

    @Test
    fun `a radio connected while the opening was acknowledged opens the send before any part`() = runTest {
        link.onSend = { _, _ -> SendResult.Delivered.also { link.ownRadio.value = OwnRadio(OTHER, "Other radio", "JP") } }

        val report = startSend()

        assertStampCounts(sentMessages()[0])
        assertStampCounts(sentMessages()[1], from = OTHER)
        assertTrue(sentMessages()[2] is OffgridMessage.TxPart)
        assertEquals(2 + parts.size, link.sent.size)
        report.cancel()
    }

    @Test
    fun `while this radio's id is not known nothing is sent, and each call ends as not connected`() = runTest {
        // A plain ask or parts with no opening would leave an exit that asks for stamps silent.
        link.ownRadio.value = null
        val notConnected = SendResult.Failed(SendFailureReason.NOT_CONNECTED)

        assertEquals(OffgridSender.ExitStatus.NotDelivered(notConnected), sender.askStatus(exit))
        assertEquals(OffgridSender.ConfirmStatus.NotDelivered(notConnected), sender.askConfirmation(exit, txid))
        val report = sender.send(exit, rawTx, txid)

        assertEquals(Report.PartNotDelivered(0, parts.size, notConnected, mayHaveArrived = false), report)
        assertTrue((report as Report.PartNotDelivered).reachedNothing)
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun `a sender with no stamper sends what it sent before stamps`() = runTest {
        val plain = OffgridSender(link, OffgridNetwork.SIGNET, resultTimeoutMs = TIMEOUT_MS, newAttempt = { ATTEMPT })

        val report = async { plain.send(exit, rawTx, txid) }.also { runCurrent() }

        assertEquals(null, link.stamper)
        assertEquals(parts.size, link.sent.size)
        assertTrue(sentMessages().all { it is OffgridMessage.TxPart })
        report.cancel()
    }

    @Test
    fun `a send stopped during the work for its stamp sends nothing`() = runBlocking {
        // No hash has 256 zero bits, so this search never ends by itself.
        val endless = Stamper(bits = 256, context = Dispatchers.Default)
        val stuck = OffgridSender(link, OffgridNetwork.SIGNET, stamper = endless)
        val job = launch { stuck.send(exit, rawTx, txid) }
        delay(50)

        withTimeout(5_000) { job.cancelAndJoin() }

        assertTrue(link.sent.isEmpty())
    }

    private companion object {
        val OWN = mesh(0x5E4DL)
        val OTHER = mesh(0x07E4L)
        const val TIMEOUT_MS = 60_000L
        const val ATTEMPT = 0x1234
        const val BITS = 12
        const val WALL_MS = 1_800_000_000_000L
    }
}
