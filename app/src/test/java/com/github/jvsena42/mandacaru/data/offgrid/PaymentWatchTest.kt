package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.offgrid.ExitRelay
import com.github.jvsena42.mandacaru.domain.offgrid.ExitRunner
import com.github.jvsena42.mandacaru.domain.offgrid.ExitWeb
import com.github.jvsena42.mandacaru.domain.offgrid.FoundPayment
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentProof
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatcher
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentWatches
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentsLookup
import com.github.jvsena42.mandacaru.domain.offgrid.ProofLookup
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.offgrid.StampGate
import com.github.jvsena42.mandacaru.domain.offgrid.Stamper
import com.github.jvsena42.mandacaru.domain.offgrid.TestAnswer
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker
import com.github.jvsena42.mandacaru.domain.offgrid.WatchNote
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import com.github.jvsena42.mandacaru.domain.scan.TransactionDecoder
import com.github.jvsena42.mandacaru.fakes.FakeFlorestaRpc
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.TestChain
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Two phones and two radios, through the calls the app makes: [PaymentWatch] on the receiver, and
 * [ExitRunner] with [PaymentWatcher] on the exit. Only the radio and the bitcoin server are made up.
 */
@OptIn(ExperimentalStdlibApi::class, ExperimentalCoroutinesApi::class)
class PaymentWatchTest {

    private val receiverRadio = FakeRadioLink(RECEIVER).apply { stamper = Stamper(BITS, { WALL_MS }, EmptyCoroutineContext) }
    private val exitRadio = FakeRadioLink(EXIT)
    private val preferences = MapPreferences()
    private val picked = MutableStateFlow<RadioId?>(EXIT)
    private var network = REGTEST
    private val server = Server()

    /** Whether the radios lose what the exit sends, counted from 0. */
    private var losesAnswer: (Int) -> Boolean = { false }
    private var answers = 0

    /** A bitcoin server that knows [payments], each in a chain of its own. */
    private class Server : ExitWeb {
        class Payment(val tx: ByteArray, var blocks: Int, val script: ByteArray = SCRIPT, chain: List<ByteArray>? = null) {
            val txid = TestChain.doubleSha(tx).reversedArray().toHexString()
            val chain = chain ?: TestChain.over(tx, PaymentProof.MAX_HEADERS)
        }

        val payments = mutableListOf<Payment>()
        var isDown = false
        var isTooLong = false
        var isUnread = false
        var bytes = 0
        var isTooLarge = false
        var isUsedUp = false
        var asked = 0
        var proofs = 0
        var proof: (Payment) -> ByteArray = { encode(it.tx, it.chain.take(maxOf(it.blocks, 1).coerceAtMost(PaymentProof.MAX_HEADERS))) }

        override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? = null

        override suspend fun payments(network: OffgridNetwork, scriptHash: ByteArray, receiver: RadioId): PaymentsLookup? {
            asked++
            if (isDown) return null
            if (isTooLong) return PaymentsLookup.TooLong
            if (isUnread) return PaymentsLookup.Unread
            return PaymentsLookup.Found(
                payments.filter { scriptHashOf(it.script).contentEquals(scriptHash) }.map { FoundPayment(it.txid, satsOf(it.tx), it.blocks) },
                bytes = bytes,
            )
        }

        override suspend fun proof(network: OffgridNetwork, payment: FoundPayment, receiver: RadioId): ProofLookup =
            when {
                isTooLarge.also { proofs++ } -> ProofLookup.TooLarge
                isUsedUp -> ProofLookup.UsedUp
                else -> ProofLookup.Ready(proof(payments.first { it.txid == payment.txid }))
            }
    }

    /** What each receiver of a test told its user since it was last read. */
    private val told = mutableMapOf<PaymentWatch, MutableList<ToldPayment>>()

    /** A receiver as the app builds it. With [isTelling] false it dies before it can tell anything. */
    private fun TestScope.receiver(isTelling: Boolean = true) =
        PaymentWatch(receiverRadio, picked, { network }, preferences, RadioLog({ 0 })) { WALL_MS + testScheduler.currentTime }.also { watch ->
            val list = mutableListOf<ToldPayment>().also { told[watch] = it }
            if (isTelling) backgroundScope.launch { watch.tell { list += it } }
        }

    private fun TestScope.join() {
        receiverRadio.onSend = { to, bytes ->
            if (to == EXIT) exitRadio.receive(RECEIVER, bytes)
            SendResult.Delivered
        }
        exitRadio.onSend = { to, bytes ->
            if (losesAnswer(answers++)) {
                SendResult.Failed(SendFailureReason.NO_ACK)
            } else {
                if (to == RECEIVER) receiverRadio.receive(EXIT, bytes)
                SendResult.Delivered
            }
        }
    }

    /** Starts an exit as the app builds it. */
    private fun TestScope.startExit(): Job {
        val now = { testScheduler.currentTime }
        val decoder = object : TransactionDecoder {
            override fun decode(payload: ByteArray, transport: ScanTransport): Result<DecodedTransaction> = Result.failure(IllegalStateException())
        }
        val watches = PaymentWatches(now)
        val gate = StampGate({ EXIT }, { WALL_MS + testScheduler.currentTime }, BITS)
        val relay = ExitRelay(decoder, FakeFlorestaRpc(), { RunningNode("REGTEST", "1", File("cookie")) }, server, stamps = gate, watches = watches, nowMs = now)
        return backgroundScope.launch {
            launch { ExitRunner(exitRadio, relay, RadioLog({ 0 })).run() }
            launch { PaymentWatcher(exitRadio, server, watches, RadioLog({ 0 }), now).run() }
        }
    }

    private suspend fun PaymentWatch.want() {
        setWanted(true)
        watch("wallet", network, "address", SCRIPT)
    }

    private fun PaymentWatch.payments() = state.value.addresses.flatMap { it.payments }

    private fun PaymentWatch.buzzes() = told.getValue(this).toList().also { told.getValue(this).clear() }

    private fun asks() = receiverRadio.sent.mapNotNull { (OffgridCodec.decode(it.second) as? OffgridMessage.Stamped)?.ask as? OffgridMessage.WatchAsk }

    private suspend fun fromExit(message: OffgridMessage, from: RadioId = EXIT, encrypted: Boolean = true) =
        receiverRadio.receive(from, OffgridCodec.encode(message), encrypted)

    private suspend fun proofFromExit(bytes: ByteArray, from: RadioId = EXIT, encrypted: Boolean = true, of: OffgridNetwork = network) =
        TxChunker.split(bytes, TxChunker.MESH_MESSAGE_BYTES, 0, of.code).forEach { fromExit(OffgridMessage.ProofPart(it), from, encrypted) }

    private fun news(note: WatchNote, txid: String, sats: Long) =
        OffgridMessage.WatchNews(ByteBuffer.wrap(scriptHashOf(SCRIPT)).int, note, txid.hexToByteArray(), if (note == WatchNote.GONE) 0 else sats, network = network.code)

    // --- the normal way ---

    @Test
    fun `a payment shows as seen, then as in a block, and buzzes once`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
        assertTrue(watch.payments().isEmpty())

        val payment = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 0).also { server.payments += it }
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(WatchedPayment(payment.txid, 10_000, PaymentStage.SEEN)), watch.payments())
        assertTrue(watch.buzzes().isEmpty())

        payment.blocks = 2
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(WatchedPayment(payment.txid, 10_000, PaymentStage.PROVED, BLOCK_TIME)), watch.payments())
        assertEquals(1, watch.buzzes().size)

        val sent = exitRadio.sent.size
        payment.blocks = 5
        advanceTimeBy(HOURS_3)
        assertTrue(watch.buzzes().isEmpty())
        val proofs = exitRadio.sent.drop(sent).count { OffgridCodec.decode(it.second) is OffgridMessage.ProofPart }
        assertEquals("the proof is not sent again", 0, proofs)
    }

    @Test
    fun `a large payment is only final with more blocks on top`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val payment = Server.Payment(TestChain.pay(SCRIPT, 100_000_000), blocks = 5).also { server.payments += it }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(PaymentStage.SEEN, watch.payments().single().stage)
        payment.blocks = 6
        advanceTimeBy(MINUTES_5)
        assertEquals(PaymentStage.PROVED, watch.payments().single().stage)
    }

    @Test
    fun `a small payment first does not hide the real one after it`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 546), blocks = 2)
        watch.want()
        advanceTimeBy(MINUTES_5)
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000, seed = 3), blocks = 2)
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(546L, 10_000L), watch.buzzes().map { it.sats })
    }

    // --- cheating ---

    @Test
    fun `a double spend never shows as received`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val payment = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 0).also { server.payments += it }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(PaymentStage.SEEN, watch.payments().single().stage)

        server.payments.clear()
        server.payments += Server.Payment(TestChain.pay(OTHER_SCRIPT, 10_000), blocks = 2, script = OTHER_SCRIPT)
        advanceTimeBy(HOURS_3)

        assertEquals(listOf(WatchedPayment(payment.txid, 10_000, PaymentStage.GONE)), watch.payments())
        assertTrue(watch.buzzes().isEmpty())
    }

    @Test
    fun `a lying exit cannot make a payment show as received`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        network = OffgridNetwork.BITCOIN
        watch.want()
        runCurrent()
        val mine = TestChain.pay(SCRIPT, 10_000)
        val other = TestChain.pay(OTHER_SCRIPT, 10_000)
        // Too little work for mainnet, for someone else, and in a block it is not in.
        proofFromExit(encode(mine, TestChain.over(mine, 2)))
        proofFromExit(encode(other, TestChain.over(other, 2)))
        proofFromExit(encode(mine, TestChain.over(other, 2)))
        fromExit(news(WatchNote.SEEN, "ab".repeat(32), 10_000))
        runCurrent()
        assertEquals(listOf(PaymentStage.SEEN), watch.payments().map { it.stage })
        assertTrue(watch.buzzes().isEmpty())
    }

    @Test
    fun `an exit does not pass on a proof that does not add up`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.proof = { encode(it.tx, TestChain.over(ByteArray(3), 2)) }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertTrue(exitRadio.sent.none { OffgridCodec.decode(it.second) is OffgridMessage.ProofPart })
    }

    @Test
    fun `nothing from another radio or without encryption counts`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        val proof = encode(tx, TestChain.over(tx, 2))
        proofFromExit(proof, from = EXIT + 1)
        proofFromExit(proof, encrypted = false)
        fromExit(news(WatchNote.SEEN, "ab".repeat(32), 1), from = EXIT + 1)
        fromExit(news(WatchNote.SEEN, "ab".repeat(32), 1), encrypted = false)
        runCurrent()
        assertTrue(watch.payments().isEmpty())

        proofFromExit(proof)
        runCurrent()
        assertEquals("the same proof from the exit counts", 1, watch.buzzes().size)
    }

    @Test
    fun `a late seen or gone never takes a proved payment back`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val payment = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        proofFromExit(encode(payment.tx, payment.chain.take(2)))
        listOf(WatchNote.SEEN, WatchNote.GONE, WatchNote.TOO_LARGE).forEach { fromExit(news(it, payment.txid, 5)) }
        runCurrent()
        assertEquals(WatchedPayment(payment.txid, 10_000, PaymentStage.PROVED, BLOCK_TIME), watch.payments().single())
    }

    // --- radios that lose things ---

    @Test
    fun `lost and late messages still end in one buzz`() = runTest {
        join()
        startExit()
        // Every message has to be sent twice.
        losesAnswer = { it % 2 == 0 }
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        watch.want()
        advanceTimeBy(HOURS_3)
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `a proof that breaks off half way is sent again and shown once`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        // An output with a long script beside the payment, so the proof has several parts.
        server.payments += Server.Payment(TestChain.pay(SCRIPT, *LongArray(20) { 500 }), blocks = 2)
        var proofParts = 0
        losesAnswer = { proofParts++ in 1..3 }
        advanceTimeBy(PaymentWatcher.EVERY_MS)
        assertTrue(watch.buzzes().isEmpty())
        // Each message nobody confirms makes the exit wait longer.
        advanceTimeBy(4 * MINUTES_5)
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `an address shown with no radio is asked about once one connects`() = runTest {
        join()
        startExit()
        receiverRadio.state.value = RadioState.Disconnected
        picked.value = null
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        assertEquals(WatchContact.NO_EXIT, watch.state.value.contact)
        picked.value = EXIT
        runCurrent()
        assertEquals(WatchContact.NO_RADIO, watch.state.value.contact)
        assertTrue(asks().isEmpty())
        receiverRadio.state.value = RadioState.Connected
        runCurrent()
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
    }

    @Test
    fun `an exit whose server gives no answer says nothing and looks again`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 0)
        watch.want()
        advanceTimeBy(MINUTES_5)
        server.isDown = true
        advanceTimeBy(HOURS_3)
        assertEquals("down is not gone", PaymentStage.SEEN, watch.payments().single().stage)
        server.isDown = false
        server.payments.single().blocks = 2
        advanceTimeBy(MINUTES_5)
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `an exit that does not know the question shows as no answer`() = runTest {
        receiverRadio.onSend = { _, _ -> SendResult.Delivered }
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(WatchContact.NO_ANSWER, watch.state.value.contact)
    }

    // --- restarts, storage and time ---

    @Test
    fun `after a restart the addresses are still watched and a told payment does not buzz again`() = runTest {
        join()
        startExit()
        val first = receiver()
        val running = backgroundScope.launch { first.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        first.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(1, first.buzzes().size)
        running.cancel()
        runCurrent()

        val second = receiver()
        backgroundScope.launch { second.run() }
        advanceTimeBy(MINUTES_5)
        assertEquals(first.state.value.addresses, second.state.value.addresses)
        assertTrue(second.buzzes().isEmpty())
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 2_000, seed = 2), blocks = 2)
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(2_000L), second.buzzes().map { it.sats })
    }

    @Test
    fun `an exit that forgot everything does not send a proof the receiver already has`() = runTest {
        join()
        val exit = startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        watch.want()
        advanceTimeBy(MINUTES_5)
        exit.cancel()
        runCurrent()
        startExit()
        val before = exitRadio.sent.size
        advanceTimeBy(HOURS_3)
        assertEquals(1, asks().last().known.size)
        assertTrue(exitRadio.sent.drop(before).none { OffgridCodec.decode(it.second) is OffgridMessage.ProofPart })
    }

    @Test
    fun `a phone that cannot save still shows the payment`() = runTest {
        join()
        startExit()
        preferences.isFull = true
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `a saved list that is damaged is left out and ends nothing`() = runTest {
        for (text in listOf("{", "[]", """{"wanted":true,"addresses":[{"wallet":1},{}]}""", """{"wanted":"x"}""")) {
            preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] = text
            assertTrue(text, receiver().apply { load() }.state.value.addresses.isEmpty())
        }
        val good = WatchedAddress("w", REGTEST, "good", "aa".repeat(32), WALL_MS)
        preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] =
            PaymentWatchState(true, listOf(good)).stored().replace("\"addresses\":[", "\"addresses\":[{\"wallet\":1},")
        assertEquals("the rest counts", listOf(good), receiver().apply { load() }.state.value.addresses)
    }

    @Test
    fun `an address is watched for a week and one from a clock ahead counts from now`() = runTest {
        val old = WatchedAddress("w", REGTEST, "old", "aa".repeat(32), WALL_MS - PaymentWatch.KEEP_MS)
        val ahead = old.copy(address = "ahead", scriptHash = "bb".repeat(32), sinceMs = WALL_MS * 2)
        preferences.strings[PreferenceKeys.OFFGRID_PAYMENT_WATCH] = PaymentWatchState(true, listOf(old, ahead)).stored()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        runCurrent()
        assertEquals(listOf(ahead.copy(sinceMs = WALL_MS)), watch.state.value.addresses)
        advanceTimeBy(PaymentWatch.KEEP_MS + HOURS_3)
        assertTrue(watch.state.value.addresses.isEmpty())
        assertFalse(watch.state.value.isBusy)
    }

    @Test
    fun `an address shown again is watched for a week from then`() = runTest {
        val watch = receiver()
        watch.want()
        val halfAWeek = PaymentWatch.KEEP_MS / 2
        advanceTimeBy(halfAWeek)
        watch.want()
        advanceTimeBy(halfAWeek + HOURS_3)
        watch.tidy()
        assertEquals(listOf("address"), watch.state.value.addresses.map { it.address })
        advanceTimeBy(halfAWeek)
        watch.tidy()
        assertTrue(watch.state.value.addresses.isEmpty())
    }

    @Test
    fun `a payment in test coins is not told after a switch to mainnet`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        network = OffgridNetwork.BITCOIN
        val tx = TestChain.pay(SCRIPT, 10_000)
        val proof = encode(tx, TestChain.over(tx, 2))
        proofFromExit(proof)
        runCurrent()
        assertTrue(watch.buzzes().isEmpty())
        assertTrue(watch.payments().isEmpty())
        assertTrue("so the exit sends it again later", watch.state.value.told.isEmpty())

        network = REGTEST
        proofFromExit(proof)
        runCurrent()
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `what could not be read is read later, beside what was picked meanwhile`() = runTest {
        receiver().want()
        preferences.failReads = true
        val watch = receiver()
        assertFalse("not known is not nothing to wait for", watch.load())
        watch.setWanted(true)
        watch.watch("wallet", network, "another", OTHER_SCRIPT)
        preferences.failReads = false
        assertTrue(watch.load())
        assertEquals(listOf("address", "another"), watch.state.value.addresses.map { it.address })
        watch.tidy()
        val restarted = receiver().apply { load() }
        assertEquals(listOf("address", "another"), restarted.state.value.addresses.map { it.address })
    }

    @Test
    fun `a no given while nothing could be read holds`() = runTest {
        receiver().want()
        preferences.failReads = true
        val watch = receiver()
        watch.setWanted(false)
        preferences.failReads = false
        watch.load()
        assertEquals(false, watch.state.value.isWanted)
        assertTrue(watch.state.value.addresses.isEmpty())
    }

    @Test
    fun `an answer that could not be saved says so until the next tap on Receive saves it`() = runTest {
        val watch = receiver()
        preferences.isFull = true
        watch.want()
        assertTrue(watch.state.value.isUnsaved)
        watch.load()
        assertTrue("still no space", watch.state.value.isUnsaved)
        preferences.isFull = false
        watch.load()
        assertFalse(watch.state.value.isUnsaved)
        assertEquals(watch.state.value.addresses, receiver().apply { load() }.state.value.addresses)
        preferences.isFull = true
        watch.setWanted(false)
        assertTrue("a no can be lost too", watch.state.value.isUnsaved)
    }

    @Test
    fun `a wake up asks again at once`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(1, asks().size)
        watch.wake()
        runCurrent()
        assertEquals(2, asks().size)
    }

    // --- the user ---

    @Test
    fun `showing the same address again watches it once`() = runTest {
        val watch = receiver()
        watch.want()
        watch.want()
        assertEquals(1, watch.state.value.addresses.size)
    }

    @Test
    fun `turned off, nothing is asked and nothing is shown`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.watch("wallet", network, "address", SCRIPT)
        runCurrent()
        assertNull(watch.state.value.isWanted)
        assertTrue("not asked before the user said yes", asks().isEmpty())
        watch.want()
        runCurrent()
        watch.setWanted(false)
        val before = asks().size
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        advanceTimeBy(HOURS_3)
        assertEquals(before, asks().size)
        assertTrue(watch.buzzes().isEmpty() && watch.payments().isEmpty())
    }

    @Test
    fun `an address is asked about only while its network is in use`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        network = OffgridNetwork.SIGNET
        val before = asks().size
        advanceTimeBy(HOURS_3)
        assertEquals(before, asks().size)
    }

    // --- an exit asked for too much ---

    @Test
    fun `the exit watches a fixed number of addresses and lets the oldest go`() = runTest {
        var now = 0L
        val watches = PaymentWatches { now }
        fun ask(sender: Int, script: Int = 0) =
            watches.add(EXIT + sender, REGTEST, OffgridMessage.WatchAsk(0, REGTEST.code, ByteArray(32) { script.toByte() }))
        repeat(5) { ask(sender = 1, script = it) }
        assertEquals(listOf(2, 3, 4), watches.due().map { it.scriptHash[0].toInt() })
        now = PaymentWatches.QUIET_MS
        repeat(40) { ask(sender = 10 + it) }
        assertEquals(PaymentWatches.MAX_WATCHES, watches.due().size)
        assertTrue("the quiet ones made room", watches.due().none { it.sender == EXIT + 1 })
        now += PaymentWatches.QUIET_MS
        assertTrue(ask(sender = 1))
        assertEquals(EXIT + 1, watches.due().last().sender)
        now += PaymentWatches.KEEP_MS
        assertTrue(watches.due().isEmpty())
    }

    @Test
    fun `a full list keeps those who still ask and refuses a new one`() = runTest {
        var now = 0L
        val watches = PaymentWatches { now }
        fun ask(sender: Int) =
            watches.answer(EXIT + sender, OffgridMessage.WatchAsk(0, REGTEST.code, ByteArray(32)), hasServer = true)?.note
        repeat(PaymentWatches.MAX_WATCHES) { assertEquals(WatchNote.WATCHING, ask(it)) }
        now = PaymentWatches.QUIET_MS - 1
        assertNull("no answer, so the receiver knows it is not watched", ask(100))
        repeat(PaymentWatches.MAX_WATCHES) { assertEquals(WatchNote.WATCHING, ask(it)) }
        now += PaymentWatches.QUIET_MS - 1
        assertNull(ask(100))
        assertEquals((0 until PaymentWatches.MAX_WATCHES).map { EXIT + it }, watches.due().map { it.sender })
    }

    /** The exit's watcher alone, on [watches]; what it sends goes where [exitRadio] says. */
    private fun TestScope.startWatcher(watches: PaymentWatches) =
        backgroundScope.launch { PaymentWatcher(exitRadio, server, watches, RadioLog({ 0 })) { testScheduler.currentTime }.run() }

    private fun askOf(script: ByteArray) = OffgridMessage.WatchAsk(0, REGTEST.code, scriptHashOf(script))

    @Test
    fun `a radio that never confirms does not hold up the news for others`() = runTest {
        val told = mutableListOf<RadioId>()
        exitRadio.onSend = { to, _ ->
            if (to == RECEIVER) {
                told += to
                SendResult.Delivered
            } else {
                kotlinx.coroutines.delay(70_000)
                SendResult.Failed(SendFailureReason.NO_ACK)
            }
        }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 0)
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        repeat(PaymentWatches.MAX_WATCHES - 1) { watches.add(EXIT + 1 + it, REGTEST, askOf(SCRIPT)) }
        advanceTimeBy(HOURS_3 / 6)
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(RECEIVER), told)
    }

    @Test
    fun `however many use up the hour, each radio still hears its own news`() = runTest {
        val told = mutableListOf<RadioId>()
        exitRadio.onSend = { to, _ -> SendResult.Delivered.also { told += to } }
        repeat(30) { server.payments += Server.Payment(TestChain.pay(OTHER_SCRIPT, 1_000L, seed = it), 2, OTHER_SCRIPT) }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        repeat(5) { watches.add(EXIT + 1 + it, REGTEST, askOf(OTHER_SCRIPT)) }
        advanceTimeBy(MINUTES_5)
        assertTrue("${told.size}", told.size in PaymentWatcher.MAX_AN_HOUR..PaymentWatcher.MAX_AN_HOUR + 5 * PaymentWatcher.KEPT_FOR_EACH)
        // As large as they get, so it takes nearly all a radio may have in an hour.
        val large = Server.Payment(TestChain.pay(THIRD_SCRIPT, *LongArray(120) { 1_000 }), 2, THIRD_SCRIPT).also { server.payments += it }
        watches.add(RECEIVER, REGTEST, askOf(THIRD_SCRIPT))
        advanceTimeBy(MINUTES_5)
        assertEquals(TxChunker.split(server.proof(large), TxChunker.MESH_MESSAGE_BYTES).size, told.count { it == RECEIVER })
    }

    @Test
    fun `news that never left the exit is not counted against the hour`() = runTest {
        var isOff = true
        val told = mutableListOf<RadioId>()
        exitRadio.onSend = { to, _ -> if (isOff) SendResult.Failed(SendFailureReason.NOT_CONNECTED) else SendResult.Delivered.also { told += to } }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(HOURS_3 / 3)
        isOff = false
        advanceTimeBy(MINUTES_5)
        assertTrue(told.isNotEmpty())
    }

    @Test
    fun `the longer a server's answer, the longer until the next look`() = runTest {
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(HOURS_3 / 3)
        assertTrue("${server.asked}", server.asked in 25..31)
        server.bytes = 1024 * 1024
        advanceTimeBy(MINUTES_5)
        server.asked = 0
        advanceTimeBy(HOURS_3 / 3)
        assertTrue("${server.asked}", server.asked in 1..2)
        server.isTooLong = true
        // The receiver asks again, else the exit would let the address go meanwhile.
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        server.asked = 0
        advanceTimeBy(HOURS_3 / 2)
        assertTrue("${server.asked}", server.asked in 1..3)
    }

    @Test
    fun `a payment in a transaction too large for the radio is said to be`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.isTooLarge = true
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(PaymentStage.TOO_LARGE, watch.payments().single().stage)
        advanceTimeBy(HOURS_3)
        assertEquals("it is fetched once", 1, server.proofs)
        assertTrue("the exit's word is no reason to give out another address", watch.state.value.told.isEmpty())
        assertTrue(watch.buzzes().isEmpty())
    }

    @Test
    fun `that a payment is too large is said once, however often the receiver asks`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.isTooLarge = true
        watch.want()
        advanceTimeBy(HOURS_3)
        assertTrue("it asked again", asks().size > 3)
        val words = exitRadio.sent.mapNotNull { OffgridCodec.decode(it.second) as? OffgridMessage.WatchNews }
        assertEquals(1, words.count { it.note == WatchNote.TOO_LARGE })
        // One that fits the radio is still told beside it.
        server.isTooLarge = false
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 20_000), blocks = 2)
        advanceTimeBy(HOURS_3)
        assertEquals(20_000L, watch.buzzes().single().sats)
    }

    @Test
    fun `an address given out again is not the one a full list lets go`() = runTest {
        val watch = receiver()
        watch.setWanted(true)
        suspend fun show(name: String, first: Byte) {
            watch.watch("wallet $name", network, name, ByteArray(22) { first })
            advanceTimeBy(MINUTES_5)
        }
        show("a", 1)
        show("b", 2)
        show("c", 3)
        show("a", 1)
        show("d", 4)
        assertEquals(setOf("a", "c", "d"), watch.state.value.addresses.map { it.address }.toSet())
    }

    @Test
    fun `a full list read late lets go of the one shown longest ago`() {
        fun shown(name: String, sinceMs: Long) = WatchedAddress("wallet $name", network, name, name.repeat(64), sinceMs)
        val kept = PaymentWatchState(isWanted = true, addresses = listOf(shown("a", 40), shown("b", 20), shown("c", 30)))
        val now = PaymentWatchState(addresses = listOf(shown("d", 50))).over(kept, PaymentWatch.MAX_ADDRESSES)
        assertEquals(setOf("a", "c", "d"), now.addresses.map { it.address }.toSet())
    }

    @Test
    fun `a payment told once never buzzes again, also after stop and start`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(1, watch.buzzes().size)

        watch.setWanted(false)
        watch.want()
        advanceTimeBy(HOURS_3)
        assertTrue(watch.buzzes().isEmpty())

        // Pushed out by later addresses, then shown again after a restart.
        repeat(PaymentWatch.MAX_ADDRESSES) { watch.watch("wallet", network, "other $it", ByteArray(22) { b -> (b + it).toByte() }) }
        assertTrue(watch.state.value.addresses.none { it.address == "address" })
        val restarted = receiver()
        backgroundScope.launch { restarted.run() }
        restarted.watch("wallet", network, "address", SCRIPT)
        advanceTimeBy(HOURS_3)
        assertTrue(restarted.buzzes().isEmpty())
        assertEquals(listOf("address"), restarted.state.value.told.map { it.address })
    }

    @Test
    fun `what a phone could not read once is not written over`() = runTest {
        receiver().want()
        val kept = preferences.strings.toMap()
        preferences.failReads = true
        val unlucky = receiver()
        unlucky.setWanted(true)
        unlucky.watch("wallet", network, "another", OTHER_SCRIPT)
        assertEquals("it still waits until the app ends", listOf("another"), unlucky.state.value.addresses.map { it.address })
        assertEquals(kept, preferences.strings.toMap())
        preferences.failReads = false
        val restarted = receiver()
        restarted.load()
        assertEquals(listOf("address"), restarted.state.value.addresses.map { it.address })
    }

    @Test
    fun `a phone that dies before it tells a payment tells it at the next start`() = runTest {
        val dying = receiver(isTelling = false)
        val running = backgroundScope.launch { dying.run() }
        dying.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        proofFromExit(encode(tx, TestChain.over(tx, 2)))
        runCurrent()
        assertEquals(PaymentStage.PROVED, dying.payments().single().stage)
        running.cancel()

        val restarted = receiver()
        restarted.load()
        runCurrent()
        assertEquals(listOf(10_000L to "address"), restarted.buzzes().map { it.sats to it.address })
        val third = receiver()
        third.load()
        runCurrent()
        assertTrue("told once it was shown", third.buzzes().isEmpty())
    }

    @Test
    fun `a first read that fails is tried again by itself`() = runTest {
        join()
        startExit()
        receiver().want()
        preferences.failReads = true
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        runCurrent()
        assertFalse(watch.state.value.isBusy)
        preferences.failReads = false
        advanceTimeBy(PaymentWatch.READ_AGAIN_MS + 1)
        runCurrent()
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
    }

    @Test
    fun `a proof or a word for another test network counts nothing`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        val proof = encode(tx, TestChain.over(tx, 2))
        proofFromExit(proof, of = OffgridNetwork.TESTNET4)
        fromExit(OffgridMessage.WatchNews(ByteBuffer.wrap(scriptHashOf(SCRIPT)).int, WatchNote.SEEN, ByteArray(32) { 1 }, 5, network = 1))
        runCurrent()
        assertTrue(watch.payments().isEmpty() && watch.buzzes().isEmpty())
        proofFromExit(proof)
        runCurrent()
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `an address of another network is said not to be watched`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.setWanted(true)
        watch.watch("other", OffgridNetwork.SIGNET, "signet address", SCRIPT)
        runCurrent()
        val address = watch.state.value.addresses.single()
        assertEquals(WatchContact.OTHER_NETWORK, watch.state.value.contactFor(address))
        assertEquals(WatchContact.OTHER_NETWORK, watch.state.value.contact)
        assertTrue(asks().isEmpty())
        // Beside one that is watched it still is not.
        watch.watch("wallet", network, "address", OTHER_SCRIPT)
        runCurrent()
        assertEquals(WatchContact.OTHER_NETWORK, watch.state.value.contactFor(address))
        assertEquals(WatchContact.WATCHING, watch.state.value.contactFor(watch.state.value.addresses.last()))
    }

    @Test
    fun `another exit hears no address without a new yes`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val other = EXIT + 5
        picked.value = other
        advanceTimeBy(HOURS_3)
        assertEquals(WatchContact.NEW_EXIT, watch.state.value.contact)
        assertTrue(receiverRadio.sent.none { it.first == other })

        val restarted = receiver()
        backgroundScope.launch { restarted.run() }
        advanceTimeBy(HOURS_3)
        assertTrue("also after a restart", receiverRadio.sent.none { it.first == other })

        watch.setWanted(true)
        runCurrent()
        assertTrue(receiverRadio.sent.any { it.first == other })
        assertEquals("the address is kept over the question", 1, watch.state.value.addresses.size)
    }

    @Test
    fun `the ninth payment is told though its proof was lost`() = runTest {
        join()
        startExit()
        val watch = receiver()
        val running = backgroundScope.launch { watch.run() }
        repeat(8) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 1_000L + it, seed = it), blocks = 2) }
        watch.want()
        advanceTimeBy(HOURS_3)
        assertEquals(8, watch.buzzes().size)

        // The radio still confirms, but the phone behind it is off.
        running.cancel()
        runCurrent()
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 9_000, seed = 99), blocks = 2)
        advanceTimeBy(MINUTES_5)

        val restarted = receiver()
        backgroundScope.launch { restarted.run() }
        advanceTimeBy(HOURS_3)
        assertEquals(listOf(9_000L), restarted.buzzes().map { it.sats })
        val sent = exitRadio.sent.size
        advanceTimeBy(HOURS_3)
        val again = exitRadio.sent.drop(sent).count { OffgridCodec.decode(it.second) is OffgridMessage.ProofPart }
        assertEquals("and then it is quiet", 0, again)
    }

    @Test
    fun `three addresses paid at once are all told`() = runTest {
        join()
        // Each message takes a while on the air, so long that three proofs would overlap.
        val straight = exitRadio.onSend
        exitRadio.onSend = { to, bytes ->
            kotlinx.coroutines.delay(15_000)
            straight(to, bytes)
        }
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.setWanted(true)
        for ((at, script) in listOf(SCRIPT, OTHER_SCRIPT, THIRD_SCRIPT).withIndex()) {
            watch.watch("wallet", network, "address $at", script)
            server.payments += Server.Payment(TestChain.pay(script, *LongArray(30) { 1_000L + at }), 2, script)
        }
        // Before the next ask, which would bring one that was lost once more.
        advanceTimeBy(MINUTES_5 * 4)
        assertEquals(setOf(30_000L, 30_030L, 30_060L), watch.buzzes().map { it.sats }.toSet())
    }

    @Test
    fun `a proof that takes long to arrive is told`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, *LongArray(100) { 1_000 })
        val parts = TxChunker.split(encode(tx, TestChain.over(tx, 2)), TxChunker.MESH_MESSAGE_BYTES, 0, network.code)
        assertTrue("${parts.size}", parts.size > 15)
        for (part in parts) {
            advanceTimeBy(130_000)
            fromExit(OffgridMessage.ProofPart(part))
        }
        runCurrent()
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `the receiver hears when the exit's server is away, and when it is back`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        for (breaks in listOf<(Boolean) -> Unit>({ server.isDown = it }, { server.isUnread = it })) {
            watch.want()
            advanceTimeBy(MINUTES_5)
            assertEquals(WatchContact.WATCHING, watch.state.value.contact)
            breaks(true)
            advanceTimeBy(HOURS_3 / 9)
            assertEquals(WatchContact.SERVER_AWAY, watch.state.value.contact)
            watch.wake()
            advanceTimeBy(1_000)
            assertEquals("also when it asks again", WatchContact.SERVER_AWAY, watch.state.value.contact)
            breaks(false)
            // Shorter than until the next ask: the exit says it by itself.
            advanceTimeBy(HOURS_3 / 7)
            assertEquals(WatchContact.WATCHING, watch.state.value.contact)
        }
    }

    @Test
    fun `each address shows its own answer`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(OTHER_SCRIPT, 10_000), 2, OTHER_SCRIPT)
        server.proof = { encode(it.tx, TestChain.over(ByteArray(3), 2)) }
        watch.want()
        watch.watch("wallet", network, "another", OTHER_SCRIPT)
        advanceTimeBy(HOURS_3 / 3)
        val (address, another) = watch.state.value.addresses
        assertEquals(WatchContact.WATCHING, watch.state.value.contactFor(address))
        assertEquals(WatchContact.UNABLE, watch.state.value.contactFor(another))
        assertEquals(WatchContact.NOT_WATCHED, watch.state.value.contactFor(null))
        assertEquals("right after the yes", WatchContact.ASKING, watch.state.value.copy(contact = WatchContact.ASKING).contactFor(null))
    }

    @Test
    fun `an exit whose key changed is not said to be silent`() = runTest {
        receiverRadio.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_CHANGED) }
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        assertEquals(WatchContact.NO_KEY, watch.state.value.contact)

        // Said by the other side of a message that did go out: this phone's key is not at fault.
        receiverRadio.onSend = { _, _ -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN, mayHaveLeft = true) }
        watch.wake()
        runCurrent()
        assertEquals(WatchContact.NO_ANSWER, watch.state.value.contact)
    }

    @Test
    fun `once the radio is back the page says it asks`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
        receiverRadio.state.value = RadioState.Disconnected
        runCurrent()
        val address = watch.state.value.addresses.single()
        assertEquals(WatchContact.NO_RADIO, watch.state.value.contactFor(address))
        // The exit is out of reach by now, so nothing comes back for long.
        receiverRadio.onSend = { _, _ -> kotlinx.coroutines.awaitCancellation() }
        receiverRadio.state.value = RadioState.Connected
        runCurrent()
        assertEquals(WatchContact.ASKING, watch.state.value.contact)
        assertEquals(WatchContact.ASKING, watch.state.value.contactFor(address))
    }

    @Test
    fun `two wallets of one key tell a payment once`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        val proof = encode(tx, TestChain.over(tx, 2))
        proofFromExit(proof)
        runCurrent()
        assertEquals(1, watch.buzzes().size)
        watch.watch("the same key", network, "address", SCRIPT)
        // The first ask waits for its answer first.
        watch.wake()
        advanceTimeBy(MINUTES_5)
        assertEquals("the exit reads that it is known", 1, asks().last().known.size)
        proofFromExit(proof)
        runCurrent()
        assertTrue(watch.buzzes().isEmpty())
        assertEquals(listOf("the same key"), watch.state.value.told.map { it.wallet })
    }

    @Test
    fun `an exit whose internet comes and goes still tells a payment`() = runTest {
        val sent = mutableListOf<OffgridMessage?>()
        exitRadio.onSend = { _, bytes -> SendResult.Delivered.also { sent += OffgridCodec.decode(bytes) } }
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        listOf(SCRIPT, OTHER_SCRIPT, THIRD_SCRIPT).forEach { watches.add(RECEIVER, REGTEST, askOf(it)) }
        repeat(4) {
            server.isDown = true
            advanceTimeBy(MINUTES_5 * 8 / 5)
            server.isDown = false
            advanceTimeBy(MINUTES_5 * 4 / 5)
        }
        assertTrue("it did say so", sent.any { it is OffgridMessage.WatchNews && it.note == WatchNote.SERVER_AWAY })
        assertTrue(sent.none { it is OffgridMessage.ProofPart })
        val words = sent.size
        assertTrue("$words", words <= PaymentWatcher.STATE_WORDS_FOR_EACH)
        // As large as they get: it needs nearly all that payments may take in an hour.
        val large = Server.Payment(TestChain.pay(SCRIPT, *LongArray(120) { 1_000 }), blocks = 2).also { server.payments += it }
        advanceTimeBy(MINUTES_5)
        val parts = TxChunker.split(server.proof(large), TxChunker.MESH_MESSAGE_BYTES).size
        assertTrue("$parts", parts + words > PaymentWatcher.MAX_PER_SENDER_AN_HOUR)
        assertEquals(parts, sent.count { it is OffgridMessage.ProofPart })
    }

    @Test
    fun `a payment replaced while the exit had forgotten it is said to be gone`() = runTest {
        join()
        val first = startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val payment = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 0).also { server.payments += it }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(PaymentStage.SEEN, watch.payments().single().stage)

        first.cancel()
        server.payments.clear()
        val higherFee = Server.Payment(TestChain.pay(SCRIPT, 9_900), blocks = 0).also { server.payments += it }
        startExit()
        losesAnswer = { true }
        watch.wake()
        advanceTimeBy(MINUTES_5)
        assertEquals("nothing arrived", PaymentStage.SEEN, watch.payments().single().stage)
        losesAnswer = { false }
        advanceTimeBy(HOURS_3 / 3)
        assertEquals(
            setOf(WatchedPayment(payment.txid, 10_000, PaymentStage.GONE), WatchedPayment(higherFee.txid, 9_900, PaymentStage.SEEN)),
            watch.payments().toSet(),
        )
    }

    @Test
    fun `a replacement made to begin with the same bytes hides nothing`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val byMark = HashMap<String, Server.Payment>()
        var first: Server.Payment? = null
        var second: Server.Payment? = null
        for (seed in generateSequence(0) { it + 1 }) {
            val made = TestChain.pay(SCRIPT, 1_000L + seed)
            val txid = TestChain.doubleSha(made).reversedArray().toHexString()
            val before = byMark.put(PaymentWatches.markOf(txid), Server.Payment(made, 0, chain = emptyList())) ?: continue
            first = before
            second = Server.Payment(made, 0, chain = emptyList())
            break
        }
        server.payments += first!!
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(first.txid), watch.payments().map { it.txid })
        // An ask that names it by its first bytes takes nothing from what the exit knows.
        watch.wake()
        advanceTimeBy(MINUTES_5)
        server.payments.clear()
        server.payments += second!!
        advanceTimeBy(MINUTES_5)
        assertEquals(
            listOf(first.txid to PaymentStage.GONE, second.txid to PaymentStage.SEEN),
            watch.payments().map { it.txid to it.stage },
        )
        // The word for the first says nothing about the second, also when it comes last.
        val address = PaymentWatches.markOf(scriptHashOf(SCRIPT).toHexString()).hexToInt()
        fromExit(OffgridMessage.WatchNews(address, WatchNote.GONE, first.txid.hexToByteArray(), 0, 0, network.code))
        runCurrent()
        assertEquals(PaymentStage.SEEN, watch.payments().single { it.txid == second.txid }.stage)
    }

    @Test
    fun `many small payments that are final never hold back a larger one`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        repeat(60) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 546, seed = it), blocks = 3) }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertTrue(10_000L in watch.buzzes().map { it.sats })
    }

    @Test
    fun `one failed fetch does not put a payment behind many small ones`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        repeat(60) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 546, seed = it), blocks = 3) }
        val real = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2).also { server.payments += it }
        val right = server.proof
        var fails = 1
        server.proof = { if (it === real && fails-- > 0) ByteArray(1) else right(it) }
        watch.want()
        advanceTimeBy(MINUTES_5 * 3)
        assertEquals(10_000L, watch.buzzes().first().sats)
    }

    @Test
    fun `a payment without a proof does not hold back the others`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val broken = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2).also { server.payments += it }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 546), blocks = 2)
        val right = server.proof
        server.proof = { if (it === broken) ByteArray(1) else right(it) }
        watch.want()
        advanceTimeBy(HOURS_3 / 3)
        assertEquals(listOf(546L), watch.buzzes().map { it.sats })
    }

    @Test
    fun `words about the server take no room of the words about payments`() = runTest {
        val notes = mutableListOf<WatchNote>()
        exitRadio.onSend = { _, bytes -> SendResult.Delivered.also { (OffgridCodec.decode(bytes) as? OffgridMessage.WatchNews)?.let { notes += it.note } } }
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        val scripts = listOf(SCRIPT, OTHER_SCRIPT, THIRD_SCRIPT)
        scripts.forEach { watches.add(RECEIVER, REGTEST, askOf(it)) }
        repeat(2) {
            server.isDown = true
            advanceTimeBy(MINUTES_5 * 8 / 5)
            server.isDown = false
            advanceTimeBy(MINUTES_5 * 4 / 5)
        }
        assertEquals(PaymentWatcher.STATE_WORDS_FOR_EACH, notes.size)
        for (raised in 0..2) {
            server.payments.clear()
            scripts.forEach { server.payments += Server.Payment(TestChain.pay(it, 10_000L - raised), 0, it) }
            advanceTimeBy(MINUTES_5)
        }
        assertEquals(9 to 6, notes.count { it == WatchNote.SEEN } to notes.count { it == WatchNote.GONE })
    }

    @Test
    fun `fees raised twice on three addresses hold back no proof`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.setWanted(true)
        val scripts = listOf(SCRIPT, OTHER_SCRIPT, THIRD_SCRIPT)
        scripts.forEachIndexed { at, script -> watch.watch("wallet", network, "address $at", script) }
        for (raised in 0..2) {
            server.payments.clear()
            scripts.forEach { server.payments += Server.Payment(TestChain.pay(it, 10_000L - raised, *LongArray(20) { 1_000 }), 0, it) }
            advanceTimeBy(MINUTES_5)
        }
        val words = exitRadio.sent.mapNotNull { (OffgridCodec.decode(it.second) as? OffgridMessage.WatchNews)?.note }
        assertEquals(9 to 6, words.count { it == WatchNote.SEEN } to words.count { it == WatchNote.GONE })
        server.payments.forEach { it.blocks = 2 }
        advanceTimeBy(MINUTES_5)
        assertEquals(List(3) { 29_998L }, watch.buzzes().map { it.sats })
        val parts = exitRadio.sent.count { OffgridCodec.decode(it.second) is OffgridMessage.ProofPart }
        assertTrue("$parts", parts + words.size > PaymentWatcher.MAX_PER_SENDER_AN_HOUR)
    }

    @Test
    fun `an answer noted late still counts for the next ask`() = runTest {
        join()
        startExit()
        // Its listener needs a while for each message, so the one who asked is done first.
        val slow: suspend () -> OffgridNetwork = {
            kotlinx.coroutines.delay(1_000)
            network
        }
        val watch = PaymentWatch(receiverRadio, picked, slow, preferences, RadioLog({ 0 })) { WALL_MS + testScheduler.currentTime }
        losesAnswer = { true }
        backgroundScope.launch { watch.run() }
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(WatchContact.NO_ANSWER, watch.state.value.contact)
        losesAnswer = { false }
        advanceTimeBy(MINUTES_5)
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
        advanceTimeBy(MINUTES_5 * 3)
        assertEquals("the one that was lost, and the one that was answered", 2, asks().size)
    }

    @Test
    fun `the end of an older answer does not let the exit look early`() = runTest {
        val watches = PaymentWatches { testScheduler.currentTime }
        val older = OffgridMessage.WatchAsk(1, REGTEST.code, ByteArray(32))
        val newer = OffgridMessage.WatchAsk(2, REGTEST.code, ByteArray(32))
        watches.answer(RECEIVER, older, hasServer = true)
        watches.answer(RECEIVER, newer, hasServer = true)
        watches.answered(RECEIVER, older)
        assertTrue(watches.due().isEmpty())
        watches.answered(RECEIVER, newer)
        assertEquals(1, watches.due().size)
    }

    @Test
    fun `many payments that wait never hold back one that is final`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        // Larger ones, so that it is not its amount that puts it first.
        repeat(40) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 20_000, seed = it), blocks = 0) }
        watch.want()
        advanceTimeBy(HOURS_3 / 2)
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        advanceTimeBy(MINUTES_5)
        assertEquals(listOf(10_000L), watch.buzzes().map { it.sats })
        advanceTimeBy(HOURS_3)
        val seen = exitRadio.sent.mapNotNull { OffgridCodec.decode(it.second) as? OffgridMessage.WatchNews }
            .filter { it.note == WatchNote.SEEN }.map { it.txid.toHexString() }
        assertEquals(OffgridMessage.WatchAsk.MAX_WAITING, seen.toSet().size)
        // One can cross with an ask that does not name it yet, and is then told once more.
        assertTrue("${seen.size}", seen.size <= OffgridMessage.WatchAsk.MAX_WAITING + 1)
    }

    @Test
    fun `a word of trouble never comes before a slow answer`() = runTest {
        join()
        val straight = exitRadio.onSend
        var slowMs = 60_000L
        exitRadio.onSend = { to, bytes ->
            val news = OffgridCodec.decode(bytes) as? OffgridMessage.WatchNews
            if (news?.note == WatchNote.WATCHING) kotlinx.coroutines.delay(slowMs)
            straight(to, bytes)
        }
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.isUsedUp = true
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(WatchContact.SERVER_AWAY, watch.state.value.contact)

        // An answer that never ends holds up the looks for a few minutes only.
        slowMs = HOURS_3
        server.asked = 0
        watch.watch("wallet", network, "another", OTHER_SCRIPT)
        advanceTimeBy(60_000)
        assertEquals(0, server.asked)
        advanceTimeBy(MINUTES_5)
        assertTrue(server.asked > 0)
    }

    @Test
    fun `a proof that waits for the hour's data is not said to be watched for`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.isUsedUp = true
        watch.want()
        advanceTimeBy(MINUTES_5)
        assertEquals(WatchContact.SERVER_AWAY, watch.state.value.contact)
        server.isUsedUp = false
        advanceTimeBy(HOURS_3 / 3)
        assertEquals(1, watch.buzzes().size)
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
    }

    @Test
    fun `a proof cut off by switching the exit off leaves its room`() = runTest {
        var told = 0
        exitRadio.onSend = { _, _ -> if (++told == 2) kotlinx.coroutines.awaitCancellation() else SendResult.Delivered }
        val large = Server.Payment(TestChain.pay(SCRIPT, *LongArray(120) { 1_000 }), blocks = 2).also { server.payments += it }
        val watches = PaymentWatches { testScheduler.currentTime }
        val watcher = PaymentWatcher(exitRadio, server, watches, RadioLog({ 0 })) { testScheduler.currentTime }
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        val first = backgroundScope.launch { watcher.run() }
        advanceTimeBy(MINUTES_5)
        assertEquals(2, told)
        first.cancel()
        runCurrent()
        backgroundScope.launch { watcher.run() }
        advanceTimeBy(MINUTES_5)
        assertEquals(2 + TxChunker.split(server.proof(large), TxChunker.MESH_MESSAGE_BYTES).size, told)
    }

    @Test
    fun `a received payment stays on the Wallet tab after its address is let go`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        proofFromExit(encode(tx, TestChain.over(tx, 2)))
        runCurrent()
        assertTrue("it shows with its address", watch.state.value.earlier.isEmpty())
        watch.setWanted(false)
        assertEquals(listOf(10_000L), watch.state.value.earlier.map { it.sats })
        val restarted = receiver().apply { load() }
        assertEquals(listOf(PaymentStage.PROVED), restarted.state.value.earlier.map { it.stage })
    }

    @Test
    fun `a clock that was behind for a while ends no waiting`() = runTest {
        receiver().want()
        PaymentWatch(receiverRadio, picked, { network }, preferences, RadioLog({ 0 })) { 1_000L }.tidy()
        val right = receiver().apply { load() }
        right.tidy()
        assertEquals(1, right.state.value.addresses.size)

        // The same for one shown while the clock was behind.
        val behind = PaymentWatch(receiverRadio, picked, { network }, preferences, RadioLog({ 0 })) { 1_000L }
        behind.watch("wallet", network, "another", OTHER_SCRIPT)
        val again = receiver().apply { load() }
        again.tidy()
        assertEquals(listOf("address", "another"), again.state.value.addresses.map { it.address })
        advanceTimeBy(HOURS_3 * 8 * 7 + 1)
        again.tidy()
        assertTrue("a week from then", again.state.value.addresses.isEmpty())
    }

    @Test
    fun `one block alone is not enough`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        val payment = Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 1).also { server.payments += it }
        watch.want()
        advanceTimeBy(MINUTES_5)
        proofFromExit(encode(payment.tx, payment.chain.take(1)))
        runCurrent()
        assertEquals(PaymentStage.SEEN, watch.payments().single().stage)
        assertTrue(watch.buzzes().isEmpty())
    }

    @Test
    fun `a long proof waits until the hour has room for all of it`() = runTest {
        val at = mutableListOf<Long>()
        exitRadio.onSend = { _, _ -> SendResult.Delivered.also { at += testScheduler.currentTime } }
        // Five small ones first, then one of nearly the largest size.
        repeat(5) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 1_000L, seed = it), blocks = 2) }
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(MINUTES_5)
        val before = at.size
        assertTrue(before > 0)
        server.payments += Server.Payment(TestChain.pay(SCRIPT, *LongArray(120) { 1_000 }), blocks = 2)
        advanceTimeBy(HOURS_3)
        assertTrue("it went out", at.size > before + 15)
        for (start in at) {
            val inAnHour = at.count { it >= start && it < start + HOURS_3 / 3 }
            assertTrue("$inAnHour", inAnHour <= PaymentWatcher.MAX_PER_SENDER_AN_HOUR)
        }
    }

    @Test
    fun `asking again does not make the exit fetch a long list again`() = runTest {
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        server.isTooLong = true
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(MINUTES_5)
        assertEquals(1, server.asked)
        repeat(5) {
            assertEquals(WatchNote.UNABLE, watches.answer(RECEIVER, askOf(SCRIPT), hasServer = true)?.note)
            advanceTimeBy(60_000)
        }
        assertEquals(1, server.asked)
    }

    @Test
    fun `a list that can't be read is asked for less and less, and at once again when it can`() = runTest {
        val watches = PaymentWatches { testScheduler.currentTime }
        startWatcher(watches)
        server.isUnread = true
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        advanceTimeBy(HOURS_3 / 2)
        assertTrue("${server.asked}", server.asked in 4..7)
        // The receiver asks again, else the exit would let the address go meanwhile.
        watches.add(RECEIVER, REGTEST, askOf(SCRIPT))
        server.isUnread = false
        advanceTimeBy(PaymentWatcher.LONGEST_MS)
        server.asked = 0
        advanceTimeBy(HOURS_3 / 3)
        assertTrue("${server.asked}", server.asked > 20)
    }

    @Test
    fun `a receiver hears when the exit can't get a proof`() = runTest {
        join()
        startExit()
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        server.payments += Server.Payment(TestChain.pay(SCRIPT, 10_000), blocks = 2)
        server.proof = { encode(it.tx, TestChain.over(ByteArray(3), 2)) }
        watch.want()
        advanceTimeBy(HOURS_3 / 3)
        assertEquals(WatchContact.UNABLE, watch.state.value.contact)
        server.proof = { encode(it.tx, it.chain.take(2)) }
        advanceTimeBy(HOURS_3 / 3)
        assertEquals(WatchContact.WATCHING, watch.state.value.contact)
        assertEquals(1, watch.buzzes().size)
    }

    @Test
    fun `a sleeping receiver asks again before a full exit lets it go`() {
        // Android may hold an inexact alarm back for three quarters of its time.
        val asleep = PaymentWatch.AGAIN_MS * 7 / 4
        val radioBack = 60_000L
        val stampAndSend = 2 * 60_000L
        assertTrue(PaymentWatches.QUIET_MS > asleep + radioBack + stampAndSend)
    }

    @Test
    fun `an unpaid address is not let go while a paid one is still listed`() = runTest {
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.setWanted(true)
        watch.watch("wallet", network, "unpaid", OTHER_SCRIPT)
        watch.watch("wallet", network, "address", SCRIPT)
        runCurrent()
        val tx = TestChain.pay(SCRIPT, 10_000)
        proofFromExit(encode(tx, TestChain.over(tx, 2)))
        runCurrent()
        repeat(2) { watch.watch("wallet", network, "other $it", ByteArray(22) { b -> (b + it).toByte() }) }
        assertEquals(listOf("unpaid", "other 0", "other 1"), watch.state.value.addresses.map { it.address })
    }

    @Test
    fun `a busy address cannot keep the exit sending`() = runTest {
        join()
        startExit()
        backgroundScope.launch {
            while (true) {
                repeat(5) { server.payments += Server.Payment(TestChain.pay(SCRIPT, 1_000L + server.payments.size, seed = server.payments.size), 2) }
                kotlinx.coroutines.delay(PaymentWatcher.EVERY_MS)
            }
        }
        val watch = receiver()
        backgroundScope.launch { watch.run() }
        watch.want()
        advanceTimeBy(HOURS_3 / 3 - 1)
        // One proof that was started is finished, and the few answers to asks are counted apart.
        val pushed = exitRadio.sent.count { (OffgridCodec.decode(it.second) as? OffgridMessage.WatchNews)?.note != WatchNote.WATCHING }
        assertTrue("$pushed", pushed in 10..PaymentWatcher.MAX_PER_SENDER_AN_HOUR + 5)
    }

    private companion object {
        val EXIT = mesh(0x0000_00E1L)
        val RECEIVER = mesh(0x0000_00A1L)
        val REGTEST = OffgridNetwork.REGTEST
        const val BITS = 4
        const val WALL_MS = 1_798_000_000_000L
        const val BLOCK_TIME = 1_800_000_000L
        const val MINUTES_5 = 5 * 60 * 1000L
        val THIRD_SCRIPT = "0014".hexToByteArray() + ByteArray(20) { 3 }
        const val HOURS_3 = 3 * 60 * 60 * 1000L
        val SCRIPT = "0014".hexToByteArray() + ByteArray(20) { 1 }
        val OTHER_SCRIPT = "0014".hexToByteArray() + ByteArray(20) { 2 }

        fun encode(tx: ByteArray, headers: List<ByteArray>): ByteArray =
            PaymentProof.encode(PaymentProof.Parts(tx, 0, emptyList(), headers))!!

        fun satsOf(tx: ByteArray): Long =
            com.github.jvsena42.mandacaru.domain.offgrid.StrippedTx.outputs(tx)!!.sumOf { it.sats }
    }
}
