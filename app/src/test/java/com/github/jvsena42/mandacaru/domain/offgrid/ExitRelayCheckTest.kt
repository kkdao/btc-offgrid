package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The exit's test of a transaction with a bitcoin server before its own node gets it. */
@OptIn(ExperimentalStdlibApi::class)
class ExitRelayCheckTest {

    private var now = 0L
    private val rpc = FakeFlorestaRpc().apply { sendRawTransactionResult = nodeAnswers(TXID) }
    private val web = FakeWeb()
    private var rates: FetchedFeeRates? = null
    private val node = RunningNode(OffgridNetwork.SIGNET.name, "38332", File("cookie"))
    private val relay = ExitRelay(Decoder(), rpc, { node }, web, { rates }) { now }

    private val alice = mesh(0xA11CEL)
    private var attempts = 0

    private fun tx(seed: Int = 1) = ByteArray(300) { (it * 7 + seed).toByte() }

    /** Feeds every part of [tx] from [sender] and returns the exit's answer to the last one. */
    private suspend fun deliver(tx: ByteArray, sender: RadioId = alice): ExitRelay.Answer? {
        var answer: ExitRelay.Answer? = null
        for (part in TxChunker.split(tx, TxChunker.MESH_MESSAGE_BYTES, ++attempts, OffgridNetwork.SIGNET.code)) {
            answer = relay.answer(sender, OffgridCodec.encode(part))
        }
        return answer
    }

    private fun refused(reason: String) = TestAnswer.Refused(reason)

    private fun assertStopped(answer: ExitRelay.Answer?, phrase: String) {
        val reply = OffgridCodec.decode(answer!!.bytes)
        assertTrue("expected Failed, got $reply", reply is OffgridMessage.Failed)
        assertEquals(RelayError.REJECTED_BY_NODE, (reply as OffgridMessage.Failed).error)
        assertEquals(phrase, reply.detail)
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(answer.record!!.stopped)
        assertEquals(TXID, answer.record!!.txid)
    }

    private fun assertSentWithNote(answer: ExitRelay.Answer?, note: String) {
        assertTrue(OffgridCodec.decode(answer!!.bytes) is OffgridMessage.Sent)
        assertEquals(1, rpc.sentRawTransactions.size)
        assertFalse(answer.record!!.stopped)
        assertEquals(note, answer.record!!.note)
    }

    // --- what stops ---

    @Test
    fun `an absurd fee is stopped and nothing reaches the node`() = runTest {
        web.answer = refused("max-fee-exceeded")

        assertStopped(deliver(tx()), ServerCheck.ABSURD_FEE)
    }

    @Test
    fun `a bad signature is stopped in the words of Core 27 to 30`() = runTest {
        val reasons = listOf(
            "mandatory-script-verify-flag-failed",
            "mandatory-script-verify-flag-failed (Signature must be zero for failed CHECK(MULTI)SIG operation)",
            "block-script-verify-flag-failed (Invalid Schnorr signature)",
            "mempool-script-verify-flag-failed (Script evaluated without error but finished with a false/empty top stack element)",
        )
        for ((seed, reason) in reasons.withIndex()) {
            web.answer = refused(reason)
            assertStopped(deliver(tx(seed + 1), sender = alice + seed), ServerCheck.BAD_SCRIPT)
        }
    }

    @Test
    fun `the server is asked with the exact bytes, on the exit's network`() = runTest {
        val sent = tx()
        web.answer = TestAnswer.Allowed

        deliver(sent)

        assertEquals(listOf(OffgridNetwork.SIGNET to sent.toHexString()), web.asked)
    }

    // --- what goes on ---

    @Test
    fun `an allowed transaction goes to the node with no note`() = runTest {
        web.answer = TestAnswer.Allowed

        assertSentWithNote(deliver(tx()), "")
    }

    @Test
    fun `every other refusal goes to the node with a fixed note, never the server's words`() = runTest {
        val cases = listOf(
            "non-mandatory-script-verify-flag (Witness program hash mismatch)" to ServerCheck.NON_STANDARD,
            "min relay fee not met, 100 < 141" to ServerCheck.FEE_TOO_LOW,
            "txn-mempool-conflict" to ServerCheck.CONFLICT,
            "bad-txns-spends-conflicting-tx" to ServerCheck.CONFLICT,
            "non-final" to ServerCheck.NOT_FINAL,
            "dust" to ServerCheck.NON_STANDARD,
            "missing-inputs" to ServerCheck.MISSING_COINS,
            "txn-already-known" to ServerCheck.ALREADY_KNOWN,
            "visit evil.example to unlock your coins" to ServerCheck.OTHER,
        )
        for ((seed, case) in cases.withIndex()) {
            rpc.sentRawTransactions.clear()
            web.answer = refused(case.first)
            assertSentWithNote(deliver(tx(seed + 1), sender = alice + seed), case.second)
        }
    }

    @Test
    fun `a server saying already known cannot fake a send, the node's own answer decides`() = runTest {
        web.answer = refused("txn-already-known")
        rpc.sendRawTransactionResult = Result.failure(com.github.jvsena42.mandacaru.data.NodeRejectedException("bad"))

        val reply = OffgridCodec.decode(deliver(tx())!!.bytes)

        assertTrue(reply is OffgridMessage.Failed)
    }

    @Test
    fun `no server, or no answer from it, goes to the node marked not checked`() = runTest {
        web.answer = null

        assertSentWithNote(deliver(tx()), ServerCheck.NOT_CHECKED)
    }

    @Test
    fun `a server that never answers is given up on after 15 seconds`() = runTest {
        web.hang = true

        val answer = deliver(tx())

        assertSentWithNote(answer, ServerCheck.NOT_CHECKED)
    }

    @Test
    fun `slow tests use up 45 seconds a minute, then sends go on unchecked without asking`() = runTest {
        web.answer = TestAnswer.Allowed
        web.takesMs = 15_000
        web.clock = { now += it }
        for (seed in 1..3) deliver(tx(seed), sender = alice + seed)
        assertEquals(3, web.asked.size)
        rpc.sentRawTransactions.clear()

        val fourth = deliver(tx(9), sender = alice + 9)

        assertEquals(3, web.asked.size)
        assertSentWithNote(fourth, ServerCheck.NOT_CHECKED)
    }

    @Test
    fun `a test never gets more than what is left of the minute's 45 seconds`() = runTest {
        web.answer = TestAnswer.Allowed
        web.takesMs = 14_000
        web.clock = { now += it }
        for (seed in 1..3) deliver(tx(seed), sender = alice + seed)
        web.takesMs = 0
        web.hang = true
        rpc.sentRawTransactions.clear()

        val started = testScheduler.currentTime
        val fourth = deliver(tx(9), sender = alice + 9)

        assertEquals(3_000L, testScheduler.currentTime - started)
        assertSentWithNote(fourth, ServerCheck.NOT_CHECKED)
    }

    @Test
    fun `a test cut short when exit mode goes off still counts its time`() = runTest {
        web.answer = TestAnswer.Allowed
        web.takesMs = 15_000
        web.clock = { now += it }
        for (seed in 1..2) deliver(tx(seed), sender = alice + seed)
        web.takesMs = 10_000
        web.hang = true
        val cut = launch { deliver(tx(3), sender = alice + 3) }
        runCurrent()
        cut.cancel()
        runCurrent()
        web.takesMs = 0

        val started = testScheduler.currentTime
        deliver(tx(9), sender = alice + 9)

        assertEquals("only what is left of 45 seconds", 5_000L, testScheduler.currentTime - started)
    }

    @Test
    fun `a send tells its sender what the server test said, and a stop sends no note`() = runTest {
        web.answer = TestAnswer.Allowed
        val checked = OffgridCodec.decode(deliver(tx(1), sender = alice + 1)!!.extra!!) as OffgridMessage.Checked
        assertEquals(CheckNote.CHECKED, checked.note)

        web.answer = refused("min relay fee not met")
        val low = OffgridCodec.decode(deliver(tx(2), sender = alice + 2)!!.extra!!) as OffgridMessage.Checked
        assertEquals(CheckNote.FEE_TOO_LOW, low.note)

        web.answer = null
        val unchecked = OffgridCodec.decode(deliver(tx(3), sender = alice + 3)!!.extra!!) as OffgridMessage.Checked
        assertEquals(CheckNote.NOT_CHECKED, unchecked.note)

        web.answer = refused("max-fee-exceeded")
        assertEquals(null, deliver(tx(4), sender = alice + 4)!!.extra)
    }

    @Test
    fun `a repeated sent answer carries the server test's note again`() = runTest {
        web.answer = null
        val sent = tx(1)
        assertNotNull(deliver(sent)!!.extra)
        val ask = OffgridCodec.encode(OffgridMessage.Ask(TxChunker.sessionIdOf(sent), attempts, OffgridNetwork.SIGNET.code))

        val again = relay.answer(alice, ask)!!

        assertTrue(OffgridCodec.decode(again.bytes) is OffgridMessage.Sent)
        val note = OffgridCodec.decode(again.extra!!) as OffgridMessage.Checked
        assertEquals(CheckNote.NOT_CHECKED, note.note)
        assertEquals(attempts, note.attempt)
    }

    @Test
    fun `a confirm ask gets what the server says, within the repeat budget`() = runTest {
        val txid = ByteArray(32) { 0xab.toByte() }
        web.found = TxLookup.Confirmed(123)
        val first = OffgridCodec.decode(relay.answer(alice, OffgridCodec.encode(OffgridMessage.ConfirmAsk(1, OffgridNetwork.SIGNET.code, txid)))!!.bytes)
            as OffgridMessage.Confirmation
        assertEquals(TxState.CONFIRMED, first.state)
        assertEquals(123, first.height)
        assertEquals(OffgridNetwork.SIGNET to "ab".repeat(32), web.looked.single())
        web.found = null
        val second = OffgridCodec.decode(relay.answer(alice, OffgridCodec.encode(OffgridMessage.ConfirmAsk(2, OffgridNetwork.SIGNET.code, txid)))!!.bytes)
            as OffgridMessage.Confirmation
        assertEquals(TxState.UNKNOWN, second.state)
        web.found = TxLookup.NoServer
        val third = OffgridCodec.decode(relay.answer(alice, OffgridCodec.encode(OffgridMessage.ConfirmAsk(3, OffgridNetwork.SIGNET.code, txid)))!!.bytes)
            as OffgridMessage.Confirmation
        assertEquals(TxState.NO_SERVER, third.state)
        // A sender's repeats are spent: the next ask gets nothing and asks no server.
        assertEquals(null, relay.answer(alice, OffgridCodec.encode(OffgridMessage.ConfirmAsk(4, OffgridNetwork.SIGNET.code, txid))))
        assertEquals(3, web.looked.size)
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a transaction sent as text goes through the same checks and node`() = runTest {
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        val answer = relay.answerText(alice, "signet " + tx(1).toHexString())!!
        assertTrue(answer.isFirst)
        assertEquals("Sent to the network. txid $TXID.", answer.text)
        assertEquals(1, rpc.sentRawTransactions.size)
        assertEquals(TXID, answer.record!!.txid)

        // The network word must match the exit's node.
        val wrong = relay.answerText(alice + 1, "bitcoin " + tx(2).toHexString())!!
        assertEquals("Not sent: this exit's node runs signet.", wrong.text)
        assertEquals(1, rpc.sentRawTransactions.size)

        // A stop by the server is a stop here too.
        web.answer = refused("max-fee-exceeded")
        val stopped = relay.answerText(alice + 2, "signet " + tx(3).toHexString())!!
        assertTrue(stopped.text, stopped.text.startsWith("Not sent: "))
        assertEquals(1, rpc.sentRawTransactions.size)

        // A warning from before the signatures are looked at says so, in one text message.
        web.answer = refused("min relay fee not met")
        val warned = relay.answerText(alice + 9, "signet " + tx(9).toHexString())!!
        assertEquals("Sent to the network. txid $TXID. Its server warned: fee too low, and may not have checked the signatures.", warned.text)
        assertTrue(warned.text.length <= ExitRunner.MAX_TEXT_CHARS)
        rpc.sentRawTransactions.removeAt(1)

        // A node answer the exit can't read may still mean it went: never "Not sent".
        web.answer = null
        rpc.sendRawTransactionResult = nodeAnswers("ee".repeat(32))
        val unknown = relay.answerText(alice + 3, "signet " + tx(4).toHexString())!!
        assertEquals(2, rpc.sentRawTransactions.size)
        assertTrue(unknown.text, unknown.text.startsWith("Maybe sent: "))
    }

    @Test
    fun `one sender's texts can't use up the exit's text answers`() = runTest {
        repeat(3) { assertNotNull(relay.answerText(alice, "hello")) }
        repeat(20) { assertNull(relay.answerText(alice, "hello")) }

        assertNotNull(relay.answerText(alice + 1, "hello"))
        now += ExitRelay.WINDOW_MS
        assertNotNull(relay.answerText(alice, "hello"))
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `an exit never answers another exit's text`() = runTest {
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        val said = mutableListOf<String>()
        var from = 0x3000L
        suspend fun say(text: String) = said.add(relay.answerText(mesh(from++), text)!!.text)
        say("hello")
        say("signet zz")
        say("signet " + "ab".repeat(TextJoiner.MAX_HEX_CHARS))
        say("signet 0")
        say("signet " + tx(1).toHexString())
        say("bitcoin " + tx(2).toHexString())
        rpc.sendRawTransactionResult = nodeAnswers("ee".repeat(32))
        say("signet " + tx(3).toHexString())
        val again = mesh(from)
        relay.answerText(again, "signet " + tx(4).toHexString())
        said.add(relay.answerText(again, "signet " + tx(5).toHexString())!!.text)
        assertEquals("$said", 8, said.map { it.take(12) }.distinct().size)

        now += ExitRelay.WINDOW_MS
        said.forEachIndexed { i, text -> assertNull(text, relay.answerText(mesh(0x4000L) + i, text.take(ExitRunner.MAX_TEXT_CHARS))) }
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a btcmesh style message is not sent, since it names no network`() = runTest {
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        val answer = relay.answerText(alice, "BTC_TX|abc|1/1|" + tx(4).toHexString())
        assertNotNull(answer)
        assertNull(answer!!.record)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a sent transaction is recorded once, a repeat records nothing`() = runTest {
        web.answer = TestAnswer.Allowed
        val sent = tx()
        val first = deliver(sent)
        val ask = OffgridCodec.encode(OffgridMessage.Ask(TxChunker.sessionIdOf(sent), attempts, OffgridNetwork.SIGNET.code))

        val again = relay.answer(alice, ask)

        assertNotNull(first!!.record)
        assertNull(again!!.record)
        assertFalse(again.isFirst)
    }

    // --- fee rates beside a status ---

    private fun statusAsk(attempt: Int = 7) = OffgridCodec.encode(OffgridMessage.StatusAsk(attempt))

    private fun freshRates(atMs: Long = 0L) = FetchedFeeRates(OffgridNetwork.SIGNET, 25, 9, 3, 1, atMs)

    @Test
    fun `fresh rates for the node's network go beside the status, on the ask's attempt`() = runTest {
        rates = freshRates()
        now = 60_000

        val answer = relay.answer(alice, statusAsk(attempt = 41))!!
        val sent = OffgridCodec.decode(answer.extra!!) as OffgridMessage.FeeRates

        assertEquals(41, sent.attempt)
        assertEquals(OffgridNetwork.SIGNET.code, sent.network)
        assertEquals(9, sent.halfHourTenths)
        assertEquals(60, sent.ageSeconds)
    }

    @Test
    fun `rates 30 minutes old, or for another network, are not sent`() = runTest {
        rates = freshRates(atMs = 0)
        now = ExitRelay.MAX_RATES_AGE_MS
        assertNull(relay.answer(alice, statusAsk())!!.extra)

        rates = freshRates(atMs = now).copy(network = OffgridNetwork.BITCOIN)
        assertNull(relay.answer(alice + 1, statusAsk())!!.extra)
    }

    @Test
    fun `a status with rates counts once for its sender and twice for everyone`() = runTest {
        rates = freshRates()
        // Five strangers with rates use the ten shared answers; a sixth hears nothing.
        for (i in 1..5) assertNotNull(relay.answer(mesh(0x1000L) + i, statusAsk())!!.extra)
        assertNull(relay.answer(mesh(0x2000L), statusAsk()))
    }

    @Test
    fun `with one shared answer left the status goes alone`() = runTest {
        rates = freshRates()
        for (i in 1..4) relay.answer(mesh(0x1000L) + i, statusAsk())
        relay.answer(mesh(0x1005L), statusAsk().also { rates = null })
        rates = freshRates()

        val last = relay.answer(mesh(0x2000L), statusAsk())!!

        assertNull(last.extra)
        assertTrue(OffgridCodec.decode(last.bytes) is OffgridMessage.Status)
    }

    @Test
    fun `a sender keeps its own repeats after checking the exit`() = runTest {
        rates = freshRates()
        assertNotNull(relay.answer(alice, statusAsk())!!.extra)
        assertNotNull(relay.answer(alice, statusAsk()))
        assertNotNull(relay.answer(alice, statusAsk()))
        assertNull(relay.answer(alice, statusAsk()))
    }

    private class FakeWeb : ExitWeb {
        var answer: TestAnswer? = TestAnswer.Allowed
        var hang = false
        var takesMs = 0L
        var clock: (Long) -> Unit = {}
        val asked = mutableListOf<Pair<OffgridNetwork, String>>()

        var found: TxLookup? = null
        val looked = mutableListOf<Pair<OffgridNetwork, String>>()

        override suspend fun txState(network: OffgridNetwork, txidHex: String): TxLookup? {
            looked += network to txidHex
            return found
        }

        override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? {
            asked += network to rawHex
            clock(takesMs)
            if (hang) awaitCancellation()
            return answer
        }
    }

    private class Decoder : TransactionDecoder {
        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            Result.success(
                DecodedTransaction(
                    rawHex = payload.toHexString(),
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
                ),
            )
    }

    private companion object {
        val TXID = "ab".repeat(OffgridCodec.TXID_BYTES)

        fun nodeAnswers(txid: String) = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = txid))
    }
}
