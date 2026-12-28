package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext

/**
 * An exit flooded by radio ids that each carry a good stamp, as a computer with a radio can
 * make them: a radio that sent a new payment before still gets its send, its answers and its
 * place. What it takes to be such a radio, and how it ends, is tested here too.
 */
@OptIn(ExperimentalStdlibApi::class, ExperimentalCoroutinesApi::class)
class ExitRelayPayerTest {

    /** The bitcoin server: it would take a transaction, unless [known] says it has it already. */
    private class Server : ExitWeb {
        val known = mutableSetOf<String>()
        var isUp = true
        override var isSwitchedOn = true
        var tookMs = 0L
        var tests = 0

        override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? {
            tests++
            delay(tookMs)
            return when {
                !isUp -> null
                rawHex in known -> TestAnswer.Refused("txn-already-in-mempool")
                else -> TestAnswer.Allowed
            }
        }
    }

    private val server = Server()
    private val rpc = FakeFlorestaRpc().apply {
        sendRawTransactionResult = Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = TXID))
    }
    private val decoder = object : TransactionDecoder {
        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            Result.success(decoded(payload.toHexString()).copy(coins = coinsOf(payload.toHexString())))
    }

    /** What each transaction spends: a coin of its own, unless [sameCoin] holds it. */
    private val sameCoin = mutableSetOf<String>()

    private fun coinsOf(rawHex: String) = listOf(if (rawHex in sameCoin) "shared:0" else "$rawHex:0", "$rawHex:1")

    private val stamper = Stamper(BITS, { WALL_MS }, EmptyCoroutineContext)
    private val alice = mesh(0xA11CEL)
    private var attempts = 0

    private fun TestScope.newRelay() = ExitRelay(
        decoder,
        rpc,
        { RunningNode("BITCOIN", "8332", File("cookie")) },
        web = server,
        stamps = StampGate({ EXIT }, { WALL_MS }, BITS),
    ) { testScheduler.currentTime }

    private fun transaction(seed: Int) = ByteArray(300) { (it * 7 + seed * 31 + seed / 8).toByte() }

    private suspend fun ExitRelay.hear(sender: RadioId, bytes: ByteArray) = onMessage(sender, bytes)?.let(OffgridCodec::decode)

    private suspend fun stamped(sender: RadioId, ask: OffgridMessage) = OffgridCodec.encode(stamper.stamp(EXIT, sender, ask))

    private suspend fun ExitRelay.open(sender: RadioId, tx: ByteArray, attempt: Int) {
        val first = TxChunker.split(tx, TxChunker.MESH_MESSAGE_BYTES, attempt).first()
        assertNull(hear(sender, stamped(sender, OffgridMessage.Open(first.sessionId, first.count, attempt, first.network))))
    }

    private suspend fun ExitRelay.parts(sender: RadioId, tx: ByteArray, attempt: Int): OffgridMessage? {
        var reply: OffgridMessage? = null
        for (part in TxChunker.split(tx, TxChunker.MESH_MESSAGE_BYTES, attempt)) reply = hear(sender, OffgridCodec.encode(part))
        return reply
    }

    private suspend fun ExitRelay.send(sender: RadioId, tx: ByteArray): OffgridMessage? {
        val attempt = ++attempts
        open(sender, tx, attempt)
        return parts(sender, tx, attempt)
    }

    private suspend fun ExitRelay.status(sender: RadioId) = hear(sender, stamped(sender, OffgridMessage.StatusAsk(++attempts)))

    /** [count] radios never seen before each send a transaction the bitcoin network has already. */
    private suspend fun ExitRelay.flood(count: Int, from: RadioId = STRANGERS): Int = (0 until count).count {
        val tx = transaction(seed = 40 + it)
        server.known += tx.toHexString()
        send(from + it, tx) is OffgridMessage.Sent
    }

    private fun TestScope.nextWindow() = testScheduler.advanceTimeBy(ExitRelay.WINDOW_MS + 1)

    @Test
    fun `a radio that paid before still sends while a flood of stamped sends goes on`() = runTest {
        val relay = newRelay()
        assertTrue(relay.send(alice, transaction(seed = 1)) is OffgridMessage.Sent)
        nextWindow()

        val taken = relay.flood(30)

        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW - ExitRelay.PAYER_PLACES_PER_WINDOW, taken)
        assertTrue(relay.send(alice, transaction(seed = 2)) is OffgridMessage.Sent)
        nextWindow()
        relay.flood(30, from = STRANGERS + 100)
        assertTrue("and again in the next minute", relay.send(alice, transaction(seed = 3)) is OffgridMessage.Sent)
    }

    @Test
    fun `with nobody who paid every place is open to all`() = runTest {
        val relay = newRelay()

        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW, relay.flood(30))
    }

    @Test
    fun `sending what the network has already keeps no place, and ends one`() = runTest {
        val relay = newRelay()
        relay.flood(1)
        assertFalse(relay.isPayer(STRANGERS))

        relay.send(alice, transaction(seed = 1))
        assertTrue(relay.isPayer(alice))
        nextWindow()
        relay.flood(1, from = alice)
        assertFalse("the place is for the next new payment, once", relay.isPayer(alice))
    }

    @Test
    fun `one payment sent from several radios before the server has seen it earns one place`() = runTest {
        val relay = newRelay()

        repeat(4) { assertTrue(relay.send(STRANGERS + it, transaction(seed = 1)) is OffgridMessage.Sent) }

        assertEquals(listOf(true, false, false, false), List(4) { relay.isPayer(STRANGERS + it) })
    }

    @Test
    fun `another payment of a coin that earned a place earns none`() = runTest {
        val relay = newRelay()
        val payments = List(3) { transaction(seed = 1 + it) }
        sameCoin += payments.map { it.toHexString() }

        payments.forEachIndexed { i, tx -> assertTrue(relay.send(STRANGERS + i, tx) is OffgridMessage.Sent) }

        assertEquals(listOf(true, false, false), List(3) { relay.isPayer(STRANGERS + it) })
        nextWindow()
        assertTrue(relay.send(STRANGERS + 1, transaction(seed = 9)) is OffgridMessage.Sent)
        assertTrue("a payment of another coin still earns one", relay.isPayer(STRANGERS + 1))
    }

    @Test
    fun `the coins remembered are the last ones that earned a place`() {
        val payers = Payers(max = 4, maxCoins = 2)
        payers.note(mesh(1), listOf("a"))
        payers.note(mesh(2), listOf("b"))
        payers.note(mesh(3), listOf("c"))

        payers.note(mesh(4), listOf("b"))
        assertFalse(mesh(4) in payers)
        payers.note(mesh(4), listOf("a"))
        assertTrue("the oldest one was let go", mesh(4) in payers)
    }

    @Test
    fun `a send the server did not test keeps no place`() = runTest {
        val relay = newRelay()
        server.isUp = false

        assertTrue(relay.send(alice, transaction(seed = 1)) is OffgridMessage.Sent)

        assertFalse(relay.isPayer(alice))
    }

    @Test
    fun `a new payment the node gave no answer to keeps no place`() = runTest {
        val relay = newRelay()
        rpc.sendRawTransactionResult = Result.failure(java.net.SocketTimeoutException("timeout"))

        relay.send(alice, transaction(seed = 1))

        assertEquals(1, rpc.sentRawTransactions.size)
        assertFalse(relay.isPayer(alice))
    }

    @Test
    fun `a radio that paid is still answered while a flood asks for answers`() = runTest {
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        nextWindow()

        var answered = 0
        repeat(30) { if (relay.status(STRANGERS + it) != null) answered++ }

        assertEquals(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW - ExitRelay.PAYER_PLACES_PER_WINDOW, answered)
        assertTrue(relay.status(alice) is OffgridMessage.Status)
        val block = OffgridMessage.ConfirmAsk(++attempts, OffgridNetwork.BITCOIN.code, ByteArray(OffgridCodec.TXID_BYTES) { 3 })
        assertTrue(relay.hear(alice, stamped(alice, block)) is OffgridMessage.Confirmation)
    }

    @Test
    fun `a radio that paid still hears its lost answer while a flood asks for answers again`() = runTest {
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        val alicesAttempt = attempts
        relay.flood(4)

        var repeated = 0
        repeat(20) {
            val sender = STRANGERS + it % 4
            val ask = OffgridMessage.Ask(TxChunker.sessionIdOf(transaction(seed = 40 + it % 4)), 100 + it)
            if (relay.hear(sender, stamped(sender, ask)) is OffgridMessage.Sent) repeated++
        }

        assertTrue("the flood did ask", repeated > 0)
        val asked = relay.hear(alice, stamped(alice, OffgridMessage.Ask(TxChunker.sessionIdOf(transaction(seed = 1)), alicesAttempt)))
        assertTrue("$asked", asked is OffgridMessage.Sent)
    }

    @Test
    fun `a flood of openings does not push out the send of a radio that paid`() = runTest {
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        nextWindow()
        val attempt = ++attempts
        relay.open(alice, transaction(seed = 2), attempt)

        repeat(3 * TxReassembler.MAX_SESSIONS) { relay.open(STRANGERS + it, transaction(seed = 40 + it), attempt = 1) }

        assertTrue(relay.parts(alice, transaction(seed = 2), attempt) is OffgridMessage.Sent)
    }

    @Test
    fun `with every unfinished send one of a radio that paid, only another such radio pushes one out`() = runTest {
        val relay = newRelay()
        val paid = List(TxReassembler.MAX_SESSIONS / TxReassembler.MAX_PER_SENDER + 1) { FRESH + it }
        paid.forEachIndexed { i, radio ->
            relay.send(radio, transaction(seed = 40 + i))
            assertTrue(relay.isPayer(radio))
            nextWindow()
        }
        val sends = paid.dropLast(1).flatMapIndexed { i, radio -> List(2) { radio to transaction(seed = 80 + 2 * i + it) } }
        sends.forEach { (radio, tx) -> relay.open(radio, tx, attempt = 1) }

        relay.open(STRANGERS, transaction(seed = 100), attempt = 1)

        val (first, tx) = sends[0]
        assertTrue("the oldest is still there", relay.parts(first, tx, attempt = 1) is OffgridMessage.Sent)
        val refused = relay.parts(STRANGERS, transaction(seed = 100), attempt = 1)
        assertEquals(ExitRelay.NOT_OPENED, (refused as OffgridMessage.Failed).detail)
        // Full again, and then one more of a radio that paid: the oldest makes room for it.
        relay.open(first, transaction(seed = 101), attempt = 2)
        relay.open(paid.last(), transaction(seed = 102), attempt = 1)
        nextWindow()
        assertTrue(relay.parts(paid.last(), transaction(seed = 102), attempt = 1) is OffgridMessage.Sent)
        val gone = relay.parts(first, sends[1].second, attempt = 1)
        assertEquals(ExitRelay.NOT_OPENED, (gone as OffgridMessage.Failed).detail)
    }

    @Test
    fun `with the server switched off no place is kept for who paid before`() = runTest {
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        nextWindow()

        server.isSwitchedOn = false

        assertFalse(relay.isPayer(alice))
        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW, relay.flood(30))
        nextWindow()
        assertEquals(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW, (0 until 30).count { relay.status(STRANGERS + 200 + it) != null })
        server.isSwitchedOn = true
        assertTrue("switched on again, its place is back", relay.isPayer(alice))
    }

    @Test
    fun `slow server tests of a flood leave one whole test for a radio that paid`() = runTest {
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        nextWindow()
        server.tookMs = SLOW_TEST_MS
        // Four tests of 14 seconds would not fit in the 45 of a window.
        relay.flood(4)
        val before = server.tests

        relay.send(alice, transaction(seed = 2))

        assertEquals(before + 1, server.tests)
        assertTrue("its test ran to the end", relay.isPayer(alice))
    }

    @Test
    fun `only so many radios have a place, the last ones that paid`() = runTest {
        val relay = newRelay()
        repeat(ExitRelay.MAX_PAYERS + 1) {
            assertTrue(relay.send(FRESH + it, transaction(seed = 40 + it)) is OffgridMessage.Sent)
            nextWindow()
        }

        assertFalse(relay.isPayer(FRESH))
        assertTrue(relay.isPayer(FRESH + 1))
        assertTrue(relay.isPayer(FRESH + ExitRelay.MAX_PAYERS))
    }

    @Test
    fun `answers waiting on a flood leave a place for a radio that paid`() = runTest {
        val radio = FakeRadioLink(EXIT)
        val relay = newRelay()
        relay.send(alice, transaction(seed = 1))
        nextWindow()
        backgroundScope.launch { ExitRunner(radio, relay, RadioLog(nowMs = { 0L })).run() }
        runCurrent()
        // No answer is ever acknowledged: each holds its place.
        radio.onSend = { _, _ -> awaitCancellation() }

        repeat(ExitRunner.MAX_ANSWERS_IN_FLIGHT + 1) { radio.receive(STRANGERS + it, stamped(STRANGERS + it, OffgridMessage.StatusAsk(1))) }
        runCurrent()
        assertEquals(ExitRunner.MAX_ANSWERS_IN_FLIGHT, radio.answered.size)
        radio.receive(alice, stamped(alice, OffgridMessage.StatusAsk(1)))
        runCurrent()

        assertEquals(ExitRunner.MAX_ANSWERS_IN_FLIGHT + 1, radio.answered.size)
    }

    private companion object {
        const val SLOW_TEST_MS = 14_000L
        val EXIT = mesh(0xE817L)
        val STRANGERS = mesh(0x1000L)
        val FRESH = mesh(0x2000L)
        const val BITS = 8
        const val WALL_MS = 1_800_000_000_000L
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
