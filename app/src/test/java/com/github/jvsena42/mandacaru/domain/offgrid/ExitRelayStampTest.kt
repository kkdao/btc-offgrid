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
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext

/**
 * An exit that asks for stamps. Every test of something it ignores ends the same way: no
 * answer, nothing at the node, and every count still whole, shown by using each count up
 * afterwards with stamped asks.
 */
@OptIn(ExperimentalStdlibApi::class)
class ExitRelayStampTest {

    /** The relay's own clock, which counts its windows. */
    private var now = 0L

    /** The clock on the wall of both phones, which goes in a stamp. */
    private var wallMs = WALL_MS
    private val rpc = FakeFlorestaRpc().apply {
        sendRawTransactionResult = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = TXID))
    }
    private val decoder = object : TransactionDecoder {
        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            Result.success(decoded(payload.toHexString()))
    }
    private val node = { RunningNode("BITCOIN", "8332", File("cookie")) }
    private val relay = ExitRelay(decoder, rpc, node, stamps = StampGate({ EXIT }, { wallMs }, BITS)) { now }
    private val stamper = Stamper(BITS, { wallMs }, EmptyCoroutineContext)

    private val alice = mesh(0xA11CEL)
    private val rawTx = transaction(seed = 1)

    private fun transaction(seed: Int, size: Int = 300) = ByteArray(size) { (it * 7 + seed).toByte() }

    private fun partsOf(tx: ByteArray, attempt: Int) = TxChunker.split(tx, TxChunker.MESH_MESSAGE_BYTES, attempt)

    private fun openingOf(tx: ByteArray, attempt: Int) = partsOf(tx, attempt).first().let { OffgridMessage.Open(it.sessionId, it.count, attempt, it.network) }

    /** [ask] with the stamp radio [by] makes for the exit [to]. */
    private suspend fun stamped(by: RadioId, ask: OffgridMessage, to: RadioId = EXIT) = OffgridCodec.encode(stamper.stamp(to, by, ask))

    private suspend fun hear(sender: RadioId, bytes: ByteArray) = relay.onMessage(sender, bytes)?.let(OffgridCodec::decode)

    /** Every part of [tx], with no opening, and the exit's answer to the last one. */
    private suspend fun partsOnly(sender: RadioId, tx: ByteArray, attempt: Int): OffgridMessage? {
        var reply: OffgridMessage? = null
        for (part in partsOf(tx, attempt)) reply = hear(sender, OffgridCodec.encode(part))
        return reply
    }

    /** How many times the exit said "not sent" to the last part of a send nobody opened. */
    private var toldNotSent = 0

    /** The parts of a send nobody opened: the exit takes none, and says at most that it was not sent. */
    private suspend fun assertPartsNotTaken(sender: RadioId, tx: ByteArray, attempt: Int) {
        val before = rpc.sentRawTransactions.size
        val reply = partsOnly(sender, tx, attempt)
        if (reply != null) {
            assertEquals(ExitRelay.NOT_OPENED, (reply as OffgridMessage.Failed).detail)
            toldNotSent++
        }
        assertEquals(before, rpc.sentRawTransactions.size)
    }

    /** A whole stamped send: the opening, then every part. */
    private suspend fun send(sender: RadioId, tx: ByteArray, attempt: Int): OffgridMessage? {
        assertNull(hear(sender, stamped(sender, openingOf(tx, attempt))))
        return partsOnly(sender, tx, attempt)
    }

    private suspend fun statusAsk(sender: RadioId, attempt: Int) = hear(sender, stamped(sender, OffgridMessage.StatusAsk(attempt)))

    /**
     * Uses up every count the exit keeps, with stamped asks from radios not seen before: all
     * ten sends of the window reach the node and the eleventh does not, and all ten shared
     * answers go out and the eleventh does not. Anything ignored before took none of them, but
     * for the [spent] times a send nobody opened was told "not sent" in this window.
     */
    private suspend fun assertEveryCountIsWhole(spent: Int = 0) {
        val before = rpc.sentRawTransactions.size
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW) {
            assertTrue("send ${it + 1}", send(FRESH + it, transaction(seed = 100 + it), attempt = 1) is OffgridMessage.Sent)
        }
        assertEquals(before + ExitRelay.MAX_ATTEMPTS_PER_WINDOW, rpc.sentRawTransactions.size)
        // The eleventh is told "too many", which takes the first of the shared answers.
        val over = send(FRESH + 50, transaction(seed = 150), attempt = 1)
        assertEquals(RelayError.TOO_MANY_REQUESTS, (over as OffgridMessage.Failed).error)
        repeat(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW - 1 - spent) {
            assertTrue("answer ${it + 2}", statusAsk(FRESH + 60 + it, attempt = 1) is OffgridMessage.Status)
        }
        assertNull(statusAsk(FRESH + 90, attempt = 1))
    }

    // --- with a stamp ---

    @Test
    fun `a stamped send reaches the node once with the exact bytes`() = runTest {
        val reply = send(alice, rawTx, attempt = 1)

        assertTrue("$reply", reply is OffgridMessage.Sent)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
    }

    @Test
    fun `stamped asks are answered`() = runTest {
        val txid = ByteArray(OffgridCodec.TXID_BYTES) { 3 }

        assertTrue(statusAsk(alice, attempt = 1) is OffgridMessage.Status)
        assertTrue(hear(alice, stamped(alice, OffgridMessage.ConfirmAsk(2, OffgridNetwork.BITCOIN.code, txid))) is OffgridMessage.Confirmation)
        send(alice, rawTx, attempt = 3)
        assertTrue(hear(alice, stamped(alice, OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), 3))) is OffgridMessage.Sent)
    }

    // --- with no stamp ---

    @Test
    fun `asks with no stamp get no answer and use up nothing`() = runTest {
        val txid = ByteArray(OffgridCodec.TXID_BYTES) { 3 }
        send(alice, rawTx, attempt = 1)
        val plain = listOf(
            OffgridMessage.StatusAsk(2),
            OffgridMessage.ConfirmAsk(2, OffgridNetwork.BITCOIN.code, txid),
            // The exit holds an answer for this one, and still says nothing to an ask with no stamp.
            OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), 1),
        )

        repeat(20) { round ->
            plain.forEach { assertNull("$it", relay.answer(alice, OffgridCodec.encode(it))) }
            plain.forEach { assertNull("$it", relay.answer(STRANGERS + round, OffgridCodec.encode(it))) }
        }

        // Alice's own three answers a window are all still there.
        repeat(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW) { assertNotNull(statusAsk(alice, attempt = 10 + it)) }
        assertNull(statusAsk(alice, attempt = 20))
        now += ExitRelay.WINDOW_MS
        assertEveryCountIsWhole()
    }

    @Test
    fun `parts of a send nobody opened reach no node, and three a window hear they were not sent`() = runTest {
        repeat(20) { assertPartsNotTaken(STRANGERS + it, transaction(seed = it), attempt = 1) }
        // Alice's own send of the window is still hers, though parts under her id came first.
        assertPartsNotTaken(alice, rawTx, attempt = 1)
        assertEquals(ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW, toldNotSent)

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(send(alice, rawTx, attempt = 2) is OffgridMessage.Sent)
        now += ExitRelay.WINDOW_MS
        assertEveryCountIsWhole()
    }

    @Test
    fun `parts of sends nobody opened take no place from a send that was opened`() = runTest {
        val parts = partsOf(rawTx, attempt = 1)
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))
        assertNull(hear(alice, OffgridCodec.encode(parts.first())))

        // More first parts than the exit has places for unfinished sends.
        repeat(3 * TxReassembler.MAX_SESSIONS) {
            assertNull(hear(STRANGERS + it, OffgridCodec.encode(partsOf(transaction(seed = it), attempt = 1).first())))
        }

        assertTrue(hear(alice, OffgridCodec.encode(parts.last())) is OffgridMessage.Sent)
    }

    @Test
    fun `asks with no stamp from many radios push out no sender's record`() = runTest {
        send(alice, rawTx, attempt = 1)
        // Alice uses up her own three answers of the window.
        repeat(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW) { assertNotNull(statusAsk(alice, attempt = 10 + it)) }
        assertNull(statusAsk(alice, attempt = 20))

        // More radios than the exit keeps records for.
        repeat(2 * ExitRelay.MAX_TRACKED_SENDERS) {
            assertNull(relay.answer(STRANGERS + it, OffgridCodec.encode(OffgridMessage.StatusAsk(1))))
            assertPartsNotTaken(STRANGERS + it, transaction(seed = it), attempt = 1)
        }

        // Her record is still there: a fresh one would give her three more.
        assertNull(statusAsk(alice, attempt = 21))
    }

    @Test
    fun `parts under another radio's id do not join a send someone else opened`() = runTest {
        val bob = mesh(0xB0BL)
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))

        assertPartsNotTaken(bob, rawTx, attempt = 1)

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue(partsOnly(alice, rawTx, attempt = 1) is OffgridMessage.Sent)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `parts sent before their opening are not kept for it`() = runTest {
        val parts = partsOf(rawTx, attempt = 1)
        assertNull(hear(alice, OffgridCodec.encode(parts.first())))

        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))
        // The opening made room, so these are held; the exit waits for the one it dropped.
        for (part in parts.drop(1)) assertNull(hear(alice, OffgridCodec.encode(part)))

        assertTrue("the first part was dropped, so the send never became whole", rpc.sentRawTransactions.isEmpty())
    }

    // --- with a stamp that does not count ---

    /** Each of [openings] is ignored, and so are the parts that follow it. */
    private suspend fun assertIgnored(openings: List<ByteArray>, tx: ByteArray = rawTx, sender: RadioId = alice) {
        for (opening in openings) {
            assertNull(relay.answer(sender, opening))
            assertPartsNotTaken(sender, tx, attempt = 1)
        }
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertEveryCountIsWhole(spent = toldNotSent)
    }

    @Test
    fun `a stamp made for another exit is ignored`() = runTest {
        assertIgnored(listOf(stamped(alice, openingOf(rawTx, 1), to = EXIT + 1)))
    }

    @Test
    fun `a stamp made by another radio is ignored`() = runTest {
        // What a radio that overheard alice's opening could send under its own id.
        assertIgnored(listOf(stamped(alice, openingOf(rawTx, 1))), sender = alice + 1)
    }

    @Test
    fun `a stamp made for another transaction or another press is ignored`() = runTest {
        val other = stamper.stamp(EXIT, alice, openingOf(transaction(seed = 2), attempt = 1)).stamp
        val earlier = stamper.stamp(EXIT, alice, openingOf(rawTx, attempt = 7)).stamp

        assertIgnored(
            listOf(
                OffgridCodec.encode(OffgridMessage.Stamped(openingOf(rawTx, 1), other)),
                OffgridCodec.encode(OffgridMessage.Stamped(openingOf(rawTx, 1), earlier)),
            ),
        )
    }

    @Test
    fun `a stamp with too little work is ignored`() = runTest {
        val easy = Stamper(bits = 0, nowMs = { wallMs }, context = EmptyCoroutineContext)

        assertIgnored(listOf(OffgridCodec.encode(easy.stamp(EXIT, alice, openingOf(rawTx, 1)))))
    }

    @Test
    fun `a stamp more than a day old, or more than a day ahead, is ignored`() = runTest {
        wallMs = WALL_MS - DAY_MS - 1000
        val old = stamped(alice, openingOf(rawTx, 1))
        wallMs = WALL_MS + DAY_MS + 1000
        val early = stamped(alice, openingOf(rawTx, 1))
        wallMs = WALL_MS

        assertIgnored(listOf(old, early))
    }

    @Test
    fun `a stamped ask sent again is ignored and uses up nothing`() = runTest {
        val ask = stamped(alice, OffgridMessage.StatusAsk(1))
        assertTrue(hear(alice, ask) is OffgridMessage.Status)

        repeat(20) { assertNull(relay.answer(alice, ask)) }

        // One of alice's three answers went to the first copy, and none to the others.
        repeat(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW - 1) { assertNotNull(statusAsk(alice, attempt = 10 + it)) }
        assertNull(statusAsk(alice, attempt = 20))
        now += ExitRelay.WINDOW_MS
        assertEveryCountIsWhole()
    }

    @Test
    fun `an opening sent again opens nothing new`() = runTest {
        val opening = stamped(alice, openingOf(rawTx, attempt = 1))
        val parts = partsOf(rawTx, attempt = 1)
        assertNull(relay.answer(alice, opening))
        assertNull(hear(alice, OffgridCodec.encode(parts.first())))

        // The copy changes nothing: the part already held stays, and the rest completes the send.
        assertNull(relay.answer(alice, opening))
        var reply: OffgridMessage? = null
        for (part in parts.drop(1)) reply = hear(alice, OffgridCodec.encode(part))

        assertTrue("$reply", reply is OffgridMessage.Sent)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    // --- "not sent" stays true once it was said ---

    @Test
    fun `a send told it was not sent stays so when its opening and its part come after that`() = runTest {
        val tx = ByteArray(100) { it.toByte() }
        val part = OffgridCodec.encode(partsOf(tx, attempt = 1).single())
        assertEquals(ExitRelay.NOT_OPENED, (hear(alice, part) as OffgridMessage.Failed).detail)

        val late = hear(alice, stamped(alice, openingOf(tx, attempt = 1)))
        assertEquals("the opening hears the same answer", ExitRelay.NOT_OPENED, (late as OffgridMessage.Failed).detail)
        assertNull(hear(alice, part))

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue("another press sends it", send(alice, tx, attempt = 2) is OffgridMessage.Sent)
    }

    @Test
    fun `a send told it was not sent stays so for as long as its opening can count`() = runTest {
        val tx = ByteArray(100) { it.toByte() }
        val part = OffgridCodec.encode(partsOf(tx, attempt = 1).single())
        assertEquals(ExitRelay.NOT_OPENED, (hear(alice, part) as OffgridMessage.Failed).detail)
        // Two days, less a minute, of as many others told the same as the exit ever tells.
        val minutes = 2 * DAY_MS / ExitRelay.WINDOW_MS - 1
        var told = 0
        repeat(minutes.toInt()) { minute ->
            now += ExitRelay.WINDOW_MS
            repeat(ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW) { if (hear(STRANGERS + 3L * minute + it, part) != null) told++ }
        }
        assertEquals(minutes * ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW, told.toLong())
        now += ExitRelay.WINDOW_MS - 1

        assertNull(hear(alice, stamped(alice, openingOf(tx, attempt = 1))))
        hear(alice, part)

        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertTrue("another press sends it", send(alice, tx, attempt = 2) is OffgridMessage.Sent)
    }

    @Test
    fun `a send told busy or refused stays so when its used stamp was forgotten`() = runTest {
        // This gate remembers one stamp, so the next one frees the last one to be used again.
        val relay = ExitRelay(decoder, rpc, node, stamps = StampGate({ EXIT }, { wallMs }, BITS, maxUsed = 1)) { now }
        suspend fun whole(sender: RadioId, tx: ByteArray, opening: ByteArray): OffgridMessage? {
            var reply = relay.onMessage(sender, opening)
            for (part in partsOf(tx, attempt = 1)) reply = relay.onMessage(sender, OffgridCodec.encode(part))
            return reply?.let(OffgridCodec::decode)
        }
        val busy = transaction(seed = 4)
        val refused = transaction(seed = 5)
        val openings = listOf(rawTx, busy, refused).map { stamped(alice, openingOf(it, attempt = 1)) }
        assertTrue(whole(alice, rawTx, openings[0]) is OffgridMessage.Sent)
        assertEquals(RelayError.TOO_MANY_REQUESTS, (whole(alice, busy, openings[1]) as OffgridMessage.Failed).error)
        now += ExitRelay.WINDOW_MS
        val works = rpc.sendRawTransactionResult
        rpc.sendRawTransactionResult = Result.failure(java.net.ConnectException("refused"))
        assertEquals(RelayError.NODE_NOT_READY, (whole(alice, refused, openings[2]) as OffgridMessage.Failed).error)
        rpc.sendRawTransactionResult = works
        val handedOn = rpc.sentRawTransactions.size
        now += ExitRelay.KEEP_ANSWER_MS + 1

        whole(alice, busy, openings[1])
        now += ExitRelay.WINDOW_MS
        whole(alice, refused, openings[2])

        assertEquals(handedOn, rpc.sentRawTransactions.size)
    }

    @Test
    fun `the ended presses remembered are more than two days of them`() {
        val aWindow = ExitRelay.MAX_ATTEMPTS_PER_WINDOW + ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW
        assertTrue(ExitRelay.MAX_ENDED > aWindow * (2 * DAY_MS / ExitRelay.WINDOW_MS))
    }

    @Test
    fun `a last part that comes again after its answer was let go is not told it was not sent`() = runTest {
        val last = OffgridCodec.encode(partsOf(rawTx, attempt = 1).last())
        send(alice, rawTx, attempt = 1)
        val unsure = transaction(seed = 3)
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))
        assertEquals(RelayError.OUTCOME_UNKNOWN, (send(STRANGERS, unsure, attempt = 1) as OffgridMessage.Failed).error)
        val refused = transaction(seed = 2)
        rpc.sendRawTransactionResult = Result.failure(java.net.ConnectException("refused"))
        assertEquals(RelayError.NODE_NOT_READY, (send(FRESH, refused, attempt = 1) as OffgridMessage.Failed).error)

        now += ExitRelay.KEEP_ANSWER_MS + 1

        assertNull(hear(alice, last))
        assertNull("nor from another radio", hear(alice + 1, last))
        assertNull(hear(STRANGERS, OffgridCodec.encode(partsOf(unsure, attempt = 1).last())))
        // The node surely did not take this one. Its press had that answer and hears no other, and a new one that nobody opened may hear so.
        assertNull(hear(FRESH, OffgridCodec.encode(partsOf(refused, attempt = 1).last())))
        assertEquals(ExitRelay.NOT_OPENED, (hear(FRESH, OffgridCodec.encode(partsOf(refused, attempt = 2).last())) as OffgridMessage.Failed).detail)
    }

    @Test
    fun `a sure refusal changes nothing in what may have been sent, and the oldest is let go`() = runTest {
        val maybeSent = MaybeSent(max = 2)
        suspend fun hand(id: Int, error: RelayError) = maybeSent.during(id, 0) { OffgridMessage.Failed(id, error, "") }
        maybeSent.during(1, 0) { OffgridMessage.Sent(1, ByteArray(OffgridCodec.TXID_BYTES)) }
        hand(2, RelayError.OUTCOME_UNKNOWN)
        assertFalse("on that network only", maybeSent.has(1, 1))

        // Neither a refused one that is new nor a refused second send of one that is held.
        hand(3, RelayError.REJECTED_BY_NODE)
        hand(1, RelayError.REJECTED_BY_NODE)
        assertEquals(listOf(true, true, false), (1..3).map { maybeSent.has(it, 0) })

        // A call that was cut short may have been sent. It takes the place of the oldest, still 1.
        runCatching { maybeSent.during(4, 0) { throw kotlinx.coroutines.CancellationException("cut short") } }
        assertEquals(listOf(false, true, false, true), (1..4).map { maybeSent.has(it, 0) })
    }

    // --- a transaction is still never handed on twice ---

    @Test
    fun `an opening for a transaction already sent hears sent, and its parts reach no node`() = runTest {
        send(alice, rawTx, attempt = 1)

        val reply = hear(alice, stamped(alice, openingOf(rawTx, attempt = 2)))

        assertTrue("$reply", reply is OffgridMessage.Sent)
        assertEquals("on the new press's attempt", 2, reply!!.attempt)
        now += ExitRelay.WINDOW_MS
        assertNull(partsOnly(alice, rawTx, attempt = 2))
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `two presses opened side by side reach the node once`() = runTest {
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 2))))
        assertTrue(partsOnly(alice, rawTx, attempt = 1) is OffgridMessage.Sent)

        now += ExitRelay.WINDOW_MS
        assertNull("the second press's parts are dropped", partsOnly(alice, rawTx, attempt = 2))

        assertEquals(1, rpc.sentRawTransactions.size)
        val asked = hear(alice, stamped(alice, OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), 2)))
        assertTrue("and its ask hears sent", asked is OffgridMessage.Sent)
    }

    @Test
    fun `a last part that arrives again gets no answer, since it carries no stamp`() = runTest {
        send(alice, rawTx, attempt = 1)
        val last = OffgridCodec.encode(partsOf(rawTx, attempt = 1).last())

        repeat(20) { assertNull(relay.answer(alice, last)) }

        assertEquals(1, rpc.sentRawTransactions.size)
        // The ask for the answer, stamped, still hears it: the copies took none of its repeats.
        repeat(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW) {
            // A second later each time: the same ask in the same second gives the same stamp, which counts once.
            wallMs += 1000
            assertTrue(hear(alice, stamped(alice, OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), 1))) is OffgridMessage.Sent)
        }
    }

    @Test
    fun `a second opening for a send under way keeps the parts it holds`() = runTest {
        val parts = partsOf(rawTx, attempt = 1)
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))
        assertNull(hear(alice, OffgridCodec.encode(parts.first())))

        // A second later, so it is another stamp and the gate takes it.
        wallMs += 1000
        assertNull(hear(alice, stamped(alice, openingOf(rawTx, attempt = 1))))

        assertTrue(hear(alice, OffgridCodec.encode(parts.last())) is OffgridMessage.Sent)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
    }

    // --- text messages carry no stamp ---

    @Test
    fun `texts get three of the ten sends a window, and the other seven stay for stamped senders`() = runTest {
        repeat(ExitRelay.MAX_TEXT_ATTEMPTS_PER_WINDOW) {
            val answer = relay.answerText(STRANGERS + it, "bitcoin " + transaction(seed = it).toHexString())!!
            assertTrue(answer.text, answer.isFirst)
        }
        repeat(20) {
            val answer = relay.answerText(STRANGERS + 10 + it, "bitcoin " + transaction(seed = 10 + it).toHexString())
            assertTrue("a fourth text send reaches no node", answer == null || !answer.isFirst)
        }
        assertEquals(ExitRelay.MAX_TEXT_ATTEMPTS_PER_WINDOW, rpc.sentRawTransactions.size)

        val left = ExitRelay.MAX_ATTEMPTS_PER_WINDOW - ExitRelay.MAX_TEXT_ATTEMPTS_PER_WINDOW
        repeat(left) { assertTrue(send(FRESH + it, transaction(seed = 100 + it), attempt = 1) is OffgridMessage.Sent) }
        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW, rpc.sentRawTransactions.size)
    }

    @Test
    fun `texts get three of the ten shared answers a window, and the other seven stay for stamped senders`() = runTest {
        var answered = 0
        repeat(20) { if (relay.answerText(STRANGERS + it, "hello") != null) answered++ }

        assertEquals(ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW, answered)
        val left = ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW - ExitRelay.MAX_TEXT_ANSWERS_PER_WINDOW
        repeat(left) { assertTrue(statusAsk(FRESH + it, attempt = 1) is OffgridMessage.Status) }
        assertNull(statusAsk(FRESH + 50, attempt = 1))
    }

    @Test
    fun `texts get one server test's time of the window, and the rest stays for stamped senders`() = runTest {
        var tests = 0
        val slow = object : ExitWeb {
            override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? {
                tests++
                delay(SLOW_TEST_MS)
                return null
            }
        }
        val relay = ExitRelay(decoder, rpc, node, web = slow, stamps = StampGate({ EXIT }, { wallMs }, BITS)) { testScheduler.currentTime }

        // The first text's test takes 14 of the 15 seconds, the second is cut off after the last one.
        repeat(3) { assertTrue(relay.answerText(STRANGERS + it, "bitcoin " + transaction(seed = it).toHexString())!!.isFirst) }

        assertEquals("the third text goes to the node with no test", 2, tests)
        assertEquals(ExitRelay.TEST_TIMEOUT_MS, testScheduler.currentTime)
        assertEquals(3, rpc.sentRawTransactions.size)

        // A stamped send still gets a whole test.
        val tx = transaction(seed = 50)
        relay.onMessage(FRESH, stamped(FRESH, openingOf(tx, 1)))
        partsOf(tx, 1).forEach { relay.onMessage(FRESH, OffgridCodec.encode(it)) }

        assertEquals(3, tests)
        assertEquals(ExitRelay.TEST_TIMEOUT_MS + SLOW_TEST_MS, testScheduler.currentTime)
        assertEquals(4, rpc.sentRawTransactions.size)
    }

    private companion object {
        const val SLOW_TEST_MS = 14_000L
        val EXIT = mesh(0xE817L)
        val STRANGERS = mesh(0x1000L)
        val FRESH = mesh(0x2000L)

        /** Easy enough for a test, hard enough that a wrong stamp does not pass by luck. */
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
