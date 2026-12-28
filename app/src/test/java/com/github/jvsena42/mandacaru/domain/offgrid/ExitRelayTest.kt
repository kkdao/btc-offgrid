package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecodeException
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.domain.scan.UnsignedTransactionException
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.io.File
import java.net.SocketTimeoutException

@OptIn(ExperimentalStdlibApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ExitRelayTest {

    private var now = 0L
    private val rpc = FakeFlorestaRpc().apply { sendRawTransactionResult = nodeAnswers(TXID) }
    private val decoder = FakeDecoder()
    /** The network the exit's node runs; null while it is not running. */
    private var exitNetwork: OffgridNetwork? = OffgridNetwork.BITCOIN
    private val exitNode = { exitNetwork?.let { RunningNode(it.name, "8332", File("cookie")) } }
    private val relay = ExitRelay(decoder, rpc, exitNode) { now }

    private val alice = mesh(0xA11CEL)
    private val rawTx = transaction(seed = 1)

    private fun transaction(seed: Int, size: Int = 500) = ByteArray(size) { (it * 7 + seed).toByte() }

    private fun nodeAnswers(txid: String) =
        Result.success(SendRawTransactionResponse(id = 1, jsonrpc = "2.0", result = txid))

    private fun partsOf(tx: ByteArray, attempt: Int = 0) = TxChunker.split(tx, TxChunker.MESH_MESSAGE_BYTES, attempt)

    /** Each [deliver] is a new press of Send, with its own attempt. */
    private var attempts = 0
    private val lastAttempt = HashMap<Pair<RadioId, Int>, Int>()

    /** An ask for [sender]'s last press of [tx] (attempt 0 for parts fed by hand). */
    private fun askFor(tx: ByteArray, sender: RadioId = alice, attempt: Int = lastAttempt[sender to TxChunker.sessionIdOf(tx)] ?: 0) =
        OffgridCodec.encode(OffgridMessage.Ask(TxChunker.sessionIdOf(tx), attempt))

    /** Feeds every part of [tx] through the exit and returns its answer to the last one. */
    private suspend fun deliver(sender: RadioId, tx: ByteArray): OffgridMessage? {
        var reply: ByteArray? = null
        val attempt = ++attempts
        lastAttempt[sender to TxChunker.sessionIdOf(tx)] = attempt
        for (part in partsOf(tx, attempt)) reply = relay.onMessage(sender, OffgridCodec.encode(part))
        return reply?.let(OffgridCodec::decode)
    }

    private fun assertFailed(expected: RelayError, reply: OffgridMessage?) {
        assertTrue("expected Failed($expected), got $reply", reply is OffgridMessage.Failed)
        assertEquals(expected, (reply as OffgridMessage.Failed).error)
        assertEquals(TxChunker.sessionIdOf(rawTx), reply.sessionId)
    }

    private fun assertSent(tx: ByteArray, reply: OffgridMessage?) {
        assertTrue("expected Sent, got $reply", reply is OffgridMessage.Sent)
        assertEquals(TxChunker.sessionIdOf(tx), (reply as OffgridMessage.Sent).sessionId)
        assertEquals(TXID, reply.txid.toHexString())
    }

    // --- the good case ---

    @Test
    fun `a complete signed transaction is broadcast once with the exact bytes`() = runTest {
        val reply = deliver(alice, rawTx)

        assertSent(rawTx, reply)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
    }

    @Test
    fun `nothing is broadcast before the last part arrives`() = runTest {
        val parts = partsOf(rawTx)

        assertNull(relay.onMessage(alice, OffgridCodec.encode(parts[0])))
        assertNull(relay.onMessage(alice, OffgridCodec.encode(parts[1])))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `an ask gets the same answer and no second broadcast`() = runTest {
        val parts = partsOf(rawTx)
        val first = parts.map { relay.onMessage(alice, OffgridCodec.encode(it)) }.last()

        val second = relay.onMessage(alice, askFor(rawTx))

        assertNotNull(first)
        assertArrayEquals(first, second)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a status ask hears the network of the running node, or that none runs`() = runTest {
        val running = OffgridCodec.decode(relay.onMessage(alice, OffgridCodec.encode(OffgridMessage.StatusAsk(7)))!!)
        exitNetwork = null
        val none = OffgridCodec.decode(relay.onMessage(alice, OffgridCodec.encode(OffgridMessage.StatusAsk(8)))!!)

        assertEquals(OffgridNetwork.BITCOIN.code, (running as OffgridMessage.Status).network)
        assertEquals(7, running.attempt)
        assertEquals(OffgridMessage.Status.NO_NODE, (none as OffgridMessage.Status).network)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `status asks are answered only a few times a window`() = runTest {
        val answers = (1..10).count { relay.onMessage(alice, OffgridCodec.encode(OffgridMessage.StatusAsk(it))) != null }

        assertEquals(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW, answers)
    }

    @Test
    fun `an ask for a transaction the exit never took gets no answer`() = runTest {
        assertNull(relay.onMessage(alice, askFor(rawTx)))
        assertEquals(0, rpc.sentRawTransactions.size)
    }

    @Test
    fun `the whole transaction sent again is not broadcast twice`() = runTest {
        deliver(alice, rawTx)

        assertSent(rawTx, deliver(alice, rawTx))
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    // --- bad input never reaches the node ---

    @Test
    fun `junk bytes are ignored`() = runTest {
        assertNull(relay.onMessage(alice, ByteArray(40) { 0x5A }))
        assertNull(relay.onMessage(alice, ByteArray(0)))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a result message arriving at the exit is ignored`() = runTest {
        val sent = OffgridCodec.encode(OffgridMessage.Sent(TxChunker.sessionIdOf(rawTx), ByteArray(OffgridCodec.TXID_BYTES)))
        val failed = OffgridCodec.encode(OffgridMessage.Failed(1, RelayError.UNKNOWN, "x"))

        assertNull(relay.onMessage(alice, sent))
        assertNull(relay.onMessage(alice, failed))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a damaged part stops the transaction`() = runTest {
        val parts = partsOf(rawTx)
        val damaged = parts[1].data.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val forged = OffgridMessage.TxPart(parts[1].sessionId, 1, parts.size, damaged)

        relay.onMessage(alice, OffgridCodec.encode(parts[0]))
        relay.onMessage(alice, OffgridCodec.encode(forged))

        assertNull(relay.onMessage(alice, OffgridCodec.encode(parts[2])))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a made up session id stops the transaction`() = runTest {
        var reply: ByteArray? = null
        for (part in partsOf(rawTx)) {
            val forged = OffgridMessage.TxPart(part.sessionId + 1, part.index, part.count, part.data)
            reply = relay.onMessage(alice, OffgridCodec.encode(forged))
        }

        assertNull(reply)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a PSBT is refused`() = runTest {
        val psbt = PSBT_MAGIC + ByteArray(100) { it.toByte() }

        val reply = deliver(alice, psbt)

        assertTrue(reply is OffgridMessage.Failed)
        assertEquals(RelayError.NOT_A_TRANSACTION, (reply as OffgridMessage.Failed).error)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `bytes the decoder refuses are not broadcast`() = runTest {
        decoder.result = { Result.failure(TransactionDecodeException("Couldn't read this transaction.")) }

        val reply = deliver(alice, rawTx)

        assertFailed(RelayError.NOT_A_TRANSACTION, reply)
        assertEquals("Couldn't read this transaction.", (reply as OffgridMessage.Failed).detail)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a transaction with an unsigned input is answered as not fully signed`() = runTest {
        decoder.result = { Result.failure(UnsignedTransactionException("This transaction isn't fully signed.")) }

        val reply = deliver(alice, rawTx)

        assertFailed(RelayError.NOT_FULLY_SIGNED, reply)
        assertEquals("Sign it on your signing device first.", (reply as OffgridMessage.Failed).detail)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `bytes the decoder reads as another transaction are not broadcast`() = runTest {
        decoder.result = { Result.success(decoded(rawHex = transaction(seed = 2).toHexString())) }

        assertFailed(RelayError.NOT_A_TRANSACTION, deliver(alice, rawTx))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a decoder txid that is not 32 bytes is not broadcast`() = runTest {
        decoder.result = { Result.success(decoded(rawHex = it.toHexString(), txid = "abcd")) }

        assertFailed(RelayError.UNKNOWN, deliver(alice, rawTx))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    // --- limits ---

    @Test
    fun `a second transaction inside a minute gets one refusal then silence`() = runTest {
        val second = transaction(seed = 2)
        val third = transaction(seed = 3)
        deliver(alice, rawTx)

        now = ExitRelay.WINDOW_MS - 1
        val refusal = deliver(alice, second)
        val silence = deliver(alice, third)

        assertTrue(refusal is OffgridMessage.Failed)
        assertEquals(RelayError.TOO_MANY_REQUESTS, (refusal as OffgridMessage.Failed).error)
        assertEquals(TxChunker.sessionIdOf(second), refusal.sessionId)
        assertNull(silence)
        assertEquals(listOf(rawTx.toHexString()), rpc.sentRawTransactions)
    }

    @Test
    fun `a sender may send again after a minute`() = runTest {
        val second = transaction(seed = 2)
        deliver(alice, rawTx)

        now = ExitRelay.WINDOW_MS

        assertSent(second, deliver(alice, second))
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a refused transaction also uses up the sender's minute`() = runTest {
        decoder.result = { Result.failure(TransactionDecodeException("no")) }
        deliver(alice, rawTx)
        decoder.result = null

        val reply = deliver(alice, transaction(seed = 2))

        assertEquals(RelayError.TOO_MANY_REQUESTS, (reply as OffgridMessage.Failed).error)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `all senders together are limited per minute`() = runTest {
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW) { assertSent(transaction(it), deliver(mesh(it.toLong()), transaction(it))) }

        val late = transaction(seed = 99)
        val reply = deliver(mesh(0xBEEFL), late)

        assertTrue(reply is OffgridMessage.Failed)
        assertEquals(RelayError.TOO_MANY_REQUESTS, (reply as OffgridMessage.Failed).error)
        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW, rpc.sentRawTransactions.size)

        now = ExitRelay.WINDOW_MS
        assertSent(late, deliver(mesh(0xBEEFL), late))
    }

    @Test
    fun `a full sender table does not free a sender from its minute`() = runTest {
        // Nine others early, so their places in the overall limit run out before alice's minute does.
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW - 1) { deliver(STRANGERS + it, transaction(seed = it)) }
        now = 50_000L
        assertSent(rawTx, deliver(alice, rawTx))
        // More refused strangers than the table holds push alice's record out.
        repeat(ExitRelay.MAX_TRACKED_SENDERS + 1) { deliver(CROWD + it, transaction(seed = 100 + it)) }
        val sentBefore = rpc.sentRawTransactions.size

        now = ExitRelay.WINDOW_MS + 1_000L
        val second = transaction(seed = 77)
        val reply = deliver(alice, second)

        assertFalse("alice sent 11 seconds ago, got $reply", reply is OffgridMessage.Sent)
        assertEquals(sentBefore, rpc.sentRawTransactions.size)
    }

    @Test
    fun `too many requests is answered only so often for all senders together`() = runTest {
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW) { deliver(STRANGERS + it, transaction(seed = it)) }

        // Every new radio id is a new sender, and each would get its own "too many requests".
        val answers = (0 until 3 * ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW).mapNotNull {
            deliver(CROWD + it, transaction(seed = 100 + it))
        }

        assertEquals(10, ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW)
        assertEquals(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW, answers.size)
        assertTrue(answers.all { (it as? OffgridMessage.Failed)?.error == RelayError.TOO_MANY_REQUESTS })
        assertEquals(ExitRelay.MAX_ATTEMPTS_PER_WINDOW, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a repeated refusal counts toward the limit for all senders together`() = runTest {
        decoder.result = { Result.failure(TransactionDecodeException("Couldn't read this transaction.")) }
        assertFailed(RelayError.NOT_A_TRANSACTION, deliver(alice, rawTx))
        decoder.result = null
        val last = askFor(rawTx)
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW - 1) { deliver(STRANGERS + it, transaction(seed = it)) }
        repeat(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW) { deliver(CROWD + it, transaction(seed = 100 + it)) }

        assertNull("the shared limit is used up", relay.onMessage(alice, last))
    }

    @Test
    fun `what other radios make the exit say does not use up the repeat of a sent`() = runTest {
        assertSent(rawTx, deliver(alice, rawTx))
        val last = askFor(rawTx)
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW - 1) { deliver(STRANGERS + it, transaction(seed = it)) }
        repeat(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW) { deliver(CROWD + it, transaction(seed = 100 + it)) }
        // The answers that hand nothing to the node are used up: a status ask hears nothing.
        assertNull(relay.onMessage(CROWD + 500, OffgridCodec.encode(OffgridMessage.StatusAsk(7))))

        // Alice's "sent" was lost on the way back. She still hears it when she asks.
        assertSent(rawTx, relay.onMessage(alice, last)?.let(OffgridCodec::decode))
    }

    @Test
    fun `an unclear outcome is repeated from the same count as a sent`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        val last = askFor(rawTx)
        repeat(ExitRelay.MAX_ATTEMPTS_PER_WINDOW - 1) { deliver(STRANGERS + it, transaction(seed = it)) }
        repeat(ExitRelay.MAX_EXTRA_ANSWERS_PER_WINDOW) { deliver(CROWD + it, transaction(seed = 100 + it)) }

        assertFailed(RelayError.OUTCOME_UNKNOWN, relay.onMessage(alice, last)?.let(OffgridCodec::decode))
    }

    @Test
    fun `repeats of a sent are limited for all senders together`() = runTest {
        // One more sender than the count allows, each with a transaction the node took.
        val senders = ExitRelay.MAX_NODE_REPEATS_PER_WINDOW + 1
        val sent = (0 until senders).map { transaction(seed = 200 + it) }
        sent.forEachIndexed { i, tx -> assertTrue(deliver(STRANGERS + i, tx) is OffgridMessage.Sent) }

        val repeats = sent.mapIndexedNotNull { i, tx -> relay.answer(STRANGERS + i, askFor(tx, STRANGERS + i)) }

        // Each repeat is the "sent" and, beside it, the note of the server test: two messages.
        assertEquals(6, ExitRelay.MAX_NODE_REPEATS_PER_WINDOW)
        assertEquals(ExitRelay.MAX_NODE_REPEATS_PER_WINDOW, repeats.sumOf { if (it.extra == null) 1 else 2 as Int })
        assertTrue(repeats.all { OffgridCodec.decode(it.bytes) is OffgridMessage.Sent })
        // A minute on, the count is free again.
        now = ExitRelay.WINDOW_MS + 1
        assertNotNull(relay.onMessage(STRANGERS, askFor(sent.first(), STRANGERS)))
    }

    @Test
    fun `asking again after an unclear outcome hears that outcome, not too many requests`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))
        val last = askFor(rawTx)

        now = ExitRelay.WINDOW_MS - 1
        val again = relay.onMessage(alice, last)?.let(OffgridCodec::decode)

        assertFailed(RelayError.OUTCOME_UNKNOWN, again)
        assertEquals("not handed to the node twice", 1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a new try from the first part hands a refused transaction to the node again`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(ConnectException("Connection refused"))
        assertFailed(RelayError.NODE_NOT_READY, deliver(alice, rawTx))
        rpc.sendRawTransactionResult = nodeAnswers(TXID)

        now = ExitRelay.WINDOW_MS
        val later = deliver(alice, rawTx)

        assertSent(rawTx, later)
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `sent is kept for an hour against a second broadcast`() = runTest {
        assertEquals(60 * 60 * 1000L, ExitRelay.KEEP_ANSWER_MS)
        deliver(alice, rawTx)

        now = ExitRelay.KEEP_ANSWER_MS - 1
        assertSent(rawTx, deliver(alice, rawTx))
        assertEquals(1, rpc.sentRawTransactions.size)

        now = ExitRelay.KEEP_ANSWER_MS
        assertSent(rawTx, deliver(alice, rawTx))
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a one part transaction sent again after a refusal goes to the node after the sender's minute`() = runTest {
        val small = transaction(seed = 5, size = 100)
        rpc.sendRawTransactionResult = Result.failure(ConnectException("Connection refused"))
        deliver(alice, small)
        rpc.sendRawTransactionResult = nodeAnswers(TXID)

        now = ExitRelay.WINDOW_MS
        val later = deliver(alice, small)

        assertTrue("expected Sent, got $later", later is OffgridMessage.Sent)
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a lost answer is still there when the sender asks again`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))

        // Three tries of the last part, then the sender's wait: about the latest it asks.
        now = 3 * 70_000L + OffgridSender.RESULT_TIMEOUT_MS
        val again = relay.onMessage(alice, askFor(rawTx))?.let(OffgridCodec::decode)

        assertFailed(RelayError.OUTCOME_UNKNOWN, again)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `an ask never hands a transaction to the node, even once its answer is forgotten`() = runTest {
        val small = transaction(seed = 5, size = 100)
        assertEquals(1, partsOf(small).size)
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        deliver(alice, small)

        now = ExitRelay.KEEP_ANSWER_MS
        val again = relay.onMessage(alice, askFor(small))

        assertNull(again)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a node call cut short leaves not known, not the older answer`() = runTest {
        val hangingRelay = ExitRelay(decoder, NodeThatHangsAfter(rpc, answered = 1), exitNode) { now }
        rpc.sendRawTransactionResult = Result.failure(NodeRejectedException("bad-txns-inputs-missingorspent"))
        partsOf(rawTx, attempt = 1).forEach { hangingRelay.onMessage(alice, OffgridCodec.encode(it)) }

        // Pressed again after the sender's minute; exit mode is switched off while its node call runs.
        now = ExitRelay.WINDOW_MS
        val call = launch { partsOf(rawTx, attempt = 2).forEach { hangingRelay.onMessage(alice, OffgridCodec.encode(it)) } }
        runCurrent()
        call.cancelAndJoin()

        val asked = hangingRelay.onMessage(alice, askFor(rawTx, attempt = 2))?.let(OffgridCodec::decode)
        assertFailed(RelayError.OUTCOME_UNKNOWN, asked)
    }

    @Test
    fun `a refusal is kept for the whole hour, for its own sender only`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(NodeRejectedException("bad-txns-inputs-missingorspent"))
        deliver(alice, rawTx)

        now = ExitRelay.KEEP_ANSWER_MS - 1
        assertNull("another radio asking", relay.onMessage(STRANGERS, askFor(rawTx)))
        assertFailed(RelayError.REJECTED_BY_NODE, relay.onMessage(alice, askFor(rawTx))?.let(OffgridCodec::decode))
    }

    @Test
    fun `each press hears its own answer`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(ConnectException("Connection refused"))
        deliver(alice, rawTx)
        val first = attempts
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        now = ExitRelay.WINDOW_MS
        deliver(alice, rawTx)

        assertFailed(RelayError.NODE_NOT_READY, relay.onMessage(alice, askFor(rawTx, attempt = first))?.let(OffgridCodec::decode))
        assertSent(rawTx, relay.onMessage(alice, askFor(rawTx))?.let(OffgridCodec::decode))
    }

    @Test
    fun `every answer carries the attempt of the press it answers`() = runTest {
        assertEquals(attempts + 1, deliver(alice, rawTx)?.attempt)
        val busy = deliver(alice, transaction(seed = 9))
        assertEquals(RelayError.TOO_MANY_REQUESTS, (busy as? OffgridMessage.Failed)?.error)
        assertEquals(attempts, busy?.attempt)
        val asked = relay.onMessage(alice, askFor(rawTx, attempt = 77))?.let(OffgridCodec::decode)
        assertEquals("sent is true for every press", 77, asked?.attempt)
    }

    @Test
    fun `a part left by an earlier press never joins a part of the next press`() = runTest {
        val earlier = partsOf(rawTx, attempt = 1)
        relay.onMessage(alice, OffgridCodec.encode(earlier.last()))

        val next = partsOf(rawTx, attempt = 2)
        val replies = next.dropLast(1).map { relay.onMessage(alice, OffgridCodec.encode(it)) }

        assertTrue(replies.all { it == null })
        assertTrue(rpc.sentRawTransactions.isEmpty())
        assertSent(rawTx, relay.onMessage(alice, OffgridCodec.encode(next.last()))?.let(OffgridCodec::decode))
    }

    @Test
    fun `a retried part of an answered press is not taken as a new submission`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        val press = partsOf(rawTx, attempt = 5).map(OffgridCodec::encode)
        press.forEach { relay.onMessage(alice, it) }

        // Past the sender's minute, its retries of this press arrive.
        now = ExitRelay.WINDOW_MS + 1
        press.dropLast(1).forEach { assertNull(relay.onMessage(alice, it)) }
        val last = relay.onMessage(alice, press.last())?.let(OffgridCodec::decode)

        assertEquals(RelayError.OUTCOME_UNKNOWN, (last as? OffgridMessage.Failed)?.error)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a late part of a sent transaction does not end the next one being joined`() = runTest {
        val sentPress = partsOf(rawTx, attempt = 1).map(OffgridCodec::encode)
        sentPress.forEach { relay.onMessage(alice, it) }
        now = ExitRelay.WINDOW_MS
        val other = transaction(seed = 9)
        val next = partsOf(other, attempt = 2).map(OffgridCodec::encode)

        relay.onMessage(alice, next.first())
        relay.onMessage(alice, sentPress.first())
        next.drop(1).dropLast(1).forEach { relay.onMessage(alice, it) }
        val reply = relay.onMessage(alice, next.last())?.let(OffgridCodec::decode)

        assertTrue("got $reply", reply is OffgridMessage.Sent)
        assertEquals(2, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a transaction meant for another network never reaches the node`() = runTest {
        exitNetwork = OffgridNetwork.SIGNET
        var reply: OffgridMessage? = null
        partsOf(rawTx).forEach { reply = relay.onMessage(alice, OffgridCodec.encode(it))?.let(OffgridCodec::decode) }

        assertFailed(RelayError.WRONG_NETWORK, reply)
        assertEquals("signet", (reply as OffgridMessage.Failed).detail)
        assertTrue(rpc.sentRawTransactions.isEmpty())

        exitNetwork = OffgridNetwork.BITCOIN
        val signetParts = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt = 1, network = OffgridNetwork.SIGNET.code)
        signetParts.forEach { reply = relay.onMessage(mesh(0xB0BL), OffgridCodec.encode(it))?.let(OffgridCodec::decode) }

        assertFailed(RelayError.WRONG_NETWORK, reply)
        assertEquals("bitcoin", (reply as OffgridMessage.Failed).detail)
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a sent answer for one network is never the answer for a press on another`() = runTest {
        assertSent(rawTx, deliver(alice, rawTx))
        val signetAsk = OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), attempt = 77, network = OffgridNetwork.SIGNET.code)

        assertNull("an ask for signet", relay.onMessage(alice, OffgridCodec.encode(signetAsk)))

        // The exit's node now runs signet; a signet press of the same bytes goes to that node.
        exitNetwork = OffgridNetwork.SIGNET
        now = ExitRelay.WINDOW_MS
        val signetPress = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt = 78, network = OffgridNetwork.SIGNET.code)
        val replies = signetPress.map { relay.onMessage(alice, OffgridCodec.encode(it))?.let(OffgridCodec::decode) }

        assertTrue("no part answered from the bitcoin submission", replies.dropLast(1).all { it == null })
        assertSent(rawTx, replies.last())
        assertEquals(2, rpc.sentRawTransactions.size)
        val again = OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), attempt = 78, network = OffgridNetwork.SIGNET.code)
        assertSent(rawTx, relay.onMessage(alice, OffgridCodec.encode(again))?.let(OffgridCodec::decode))
    }

    @Test
    fun `the transaction goes to the node whose network was checked`() = runTest {
        val checked = RunningNode("BITCOIN", "8332", File("bitcoin-cookie"))
        val next = RunningNode("SIGNET", "38332", File("signet-cookie"))
        var reads = 0
        val changing = ExitRelay(decoder, rpc, { if (reads++ == 0) checked else next }) { now }

        var reply: OffgridMessage? = null
        partsOf(rawTx).forEach { reply = changing.onMessage(alice, OffgridCodec.encode(it))?.let(OffgridCodec::decode) }

        assertSent(rawTx, reply)
        assertEquals(listOf(checked), rpc.sentToNodes)
    }

    @Test
    fun `the kept attempt on another network is not its answer`() = runTest {
        val bitcoin = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt = 5)
        bitcoin.forEach { relay.onMessage(alice, OffgridCodec.encode(it)) }
        val sameAttemptOnSignet = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt = 5, network = OffgridNetwork.SIGNET.code)
        val ask = OffgridMessage.Ask(TxChunker.sessionIdOf(rawTx), attempt = 5, network = OffgridNetwork.SIGNET.code)

        assertNull(relay.onMessage(alice, OffgridCodec.encode(ask)))
        now = ExitRelay.WINDOW_MS
        var reply: OffgridMessage? = null
        sameAttemptOnSignet.forEach { reply = relay.onMessage(alice, OffgridCodec.encode(it))?.let(OffgridCodec::decode) }

        assertFailed(RelayError.WRONG_NETWORK, reply)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `an exit whose node is not running hands nothing on`() = runTest {
        exitNetwork = null

        assertFailed(RelayError.NODE_NOT_READY, deliver(alice, rawTx))
        assertTrue(rpc.sentRawTransactions.isEmpty())
    }

    @Test
    fun `a late part of an unfinished press does not end the next press being joined`() = runTest {
        val earlier = partsOf(rawTx, attempt = 1).map(OffgridCodec::encode)
        val next = partsOf(rawTx, attempt = 2).map(OffgridCodec::encode)
        relay.onMessage(alice, earlier.first())

        relay.onMessage(alice, next.first())
        relay.onMessage(alice, earlier[1])
        next.drop(1).dropLast(1).forEach { relay.onMessage(alice, it) }
        val reply = relay.onMessage(alice, next.last())?.let(OffgridCodec::decode)

        assertSent(rawTx, reply)
        assertEquals(2, reply?.attempt)
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    @Test
    fun `a first part arriving again does not erase the kept answer`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))

        now = 5_000L
        relay.onMessage(alice, OffgridCodec.encode(partsOf(rawTx).first()))
        val again = relay.onMessage(alice, askFor(rawTx))?.let(OffgridCodec::decode)

        assertFailed(RelayError.OUTCOME_UNKNOWN, again)
    }

    @Test
    fun `a kept answer counts from when the transaction was taken, not from the node's answer`() = runTest {
        val small = transaction(seed = 5, size = 100)
        val slowRelay = ExitRelay(decoder, SlowNode(rpc, delayMs = 20_000L) { now += it }, exitNode) { now }
        rpc.sendRawTransactionResult = Result.failure(ConnectException("Connection refused"))
        slowRelay.onMessage(alice, OffgridCodec.encode(partsOf(small).single()))

        now = ExitRelay.KEEP_ANSWER_MS
        assertNull(slowRelay.onMessage(alice, askFor(small)))
    }

    @Test
    fun `a crowd of new radio ids does not push out a kept answer`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(SocketTimeoutException("timeout"))
        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))
        rpc.sendRawTransactionResult = nodeAnswers(TXID)
        repeat(ExitRelay.MAX_TRACKED_SENDERS + 1) { deliver(CROWD + it, transaction(seed = 100 + it)) }
        val sentBefore = rpc.sentRawTransactions.size

        // Past the crowd's own limits, inside the time the answer is kept.
        now = ExitRelay.WINDOW_MS + 1_000L
        val again = relay.onMessage(alice, askFor(rawTx))?.let(OffgridCodec::decode)

        assertFailed(RelayError.OUTCOME_UNKNOWN, again)
        assertEquals(sentBefore, rpc.sentRawTransactions.size)
    }

    @Test
    fun `the answer to a sent transaction is repeated only a few times a minute`() = runTest {
        deliver(alice, rawTx)
        val last = askFor(rawTx)

        assertEquals(3, ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW)
        repeat(ExitRelay.MAX_REPEATED_ANSWERS_PER_WINDOW) { assertNotNull(relay.onMessage(alice, last)) }
        assertNull(relay.onMessage(alice, last))
        assertNull(relay.onMessage(alice, last))

        now = ExitRelay.WINDOW_MS
        assertNotNull(relay.onMessage(alice, last))
        assertEquals(1, rpc.sentRawTransactions.size)
    }

    // --- the node's answer ---

    @Test
    fun `a node refusal is reported`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(NodeRejectedException("bad-txns-inputs-missingorspent"))

        val reply = deliver(alice, rawTx)

        assertFailed(RelayError.REJECTED_BY_NODE, reply)
        assertEquals("bad-txns-inputs-missingorspent", (reply as OffgridMessage.Failed).detail)
    }

    @Test
    fun `a node that cannot be reached is reported as not ready`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(ConnectException("Connection refused"))

        assertFailed(RelayError.NODE_NOT_READY, deliver(alice, rawTx))
    }

    @Test
    fun `a node that turns the request away while starting is reported as not ready`() = runTest {
        rpc.sendRawTransactionResult = Result.failure(NodeNotReadyException("still starting"))

        assertFailed(RelayError.NODE_NOT_READY, deliver(alice, rawTx))
    }

    @Test
    fun `an answer lost after the request went out is not reported as a refusal`() = runTest {
        val unclear = listOf(
            SocketTimeoutException("timeout"),
            IOException("unexpected end of stream"),
            Exception("Failed to parse response: x"),
            IllegalStateException("anything else"),
        )
        for ((index, error) in unclear.withIndex()) {
            rpc.sendRawTransactionResult = Result.failure(error)
            now = index * ExitRelay.WINDOW_MS

            val reply = deliver(alice, rawTx)

            assertFailed(RelayError.OUTCOME_UNKNOWN, reply)
            assertEquals("what went wrong stays on the exit", "", (reply as OffgridMessage.Failed).detail)
        }
    }

    @Test
    fun `a node call that throws is reported as not known and does not crash the exit`() = runTest {
        val throwing = object : FakeFlorestaRpc() {
            override fun sendRawTransaction(txHex: String): Flow<Result<SendRawTransactionResponse>> =
                flow { throw IOException("socket closed") }
        }
        val relay = ExitRelay(decoder, throwing, exitNode) { now }
        var reply: ByteArray? = null
        for (part in partsOf(rawTx)) reply = relay.onMessage(alice, OffgridCodec.encode(part))

        assertFailed(RelayError.OUTCOME_UNKNOWN, reply?.let(OffgridCodec::decode))
    }

    @Test
    fun `a node that gives no answer is reported as not known`() = runTest {
        val silent = object : FakeFlorestaRpc() {
            override fun sendRawTransaction(txHex: String): Flow<Result<SendRawTransactionResponse>> = flow { }
        }
        val relay = ExitRelay(decoder, silent, exitNode) { now }
        var reply: ByteArray? = null
        for (part in partsOf(rawTx)) reply = relay.onMessage(alice, OffgridCodec.encode(part))

        assertFailed(RelayError.OUTCOME_UNKNOWN, reply?.let(OffgridCodec::decode))
    }

    @Test
    fun `a node answering another txid is not reported as sent`() = runTest {
        rpc.sendRawTransactionResult = nodeAnswers("cd".repeat(OffgridCodec.TXID_BYTES))

        assertFailed(RelayError.OUTCOME_UNKNOWN, deliver(alice, rawTx))
    }

    /** A node whose every broadcast takes [delayMs] on the test clock. */
    private class SlowNode(
        private val node: FakeFlorestaRpc,
        private val delayMs: Long,
        private val advance: (Long) -> Unit,
    ) : FakeFlorestaRpc() {
        override fun sendRawTransaction(txHex: String): Flow<Result<SendRawTransactionResponse>> = flow {
            advance(delayMs)
            emit(node.sendRawTransaction(txHex).first())
        }
    }

    /** A node that answers its first [answered] broadcasts and never answers after that. */
    private class NodeThatHangsAfter(private val node: FakeFlorestaRpc, private var answered: Int) : FakeFlorestaRpc() {
        override fun sendRawTransaction(txHex: String): Flow<Result<SendRawTransactionResponse>> = flow {
            if (answered-- <= 0) awaitCancellation()
            emit(node.sendRawTransaction(txHex).first())
        }
    }

    private class FakeDecoder : TransactionDecoder {
        /** Null means: read the bytes as a signed transaction whose txid is [TXID]. */
        var result: ((ByteArray) -> Result<DecodedTransaction>)? = null

        override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> =
            result?.invoke(payload) ?: Result.success(decoded(rawHex = payload.toHexString()))
    }

    private companion object {
        val TXID = "ab".repeat(OffgridCodec.TXID_BYTES)
        val STRANGERS = mesh(0x1000L)
        val CROWD = mesh(0x2000L)
        val PSBT_MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xFF.toByte())

        fun decoded(rawHex: String, txid: String = TXID) = DecodedTransaction(
            rawHex = rawHex,
            txid = txid,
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
