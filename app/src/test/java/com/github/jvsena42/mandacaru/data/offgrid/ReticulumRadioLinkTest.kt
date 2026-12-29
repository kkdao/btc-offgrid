package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.fakes.FakeRNode
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.FakeReticulum
import com.github.jvsena42.mandacaru.fakes.FakeSecretBox
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ReticulumRadioLinkTest {
    private val preferences = MapPreferences().apply { strings[PreferenceKeys.OFFGRID_RETICULUM_REGION] = "PH_915" }
    private val kept = ReticulumState(preferences, FakeSecretBox())
    private val library = FakeReticulum()
    private val isExit = MutableStateFlow(false)
    private val picked = MutableStateFlow<RadioId?>(null)
    private val log = RadioLog()
    private var now = 1_700_000_000_000L

    /** What each connection finds, in turn; the last one is found again. */
    private var radios = listOf(FakeRNode())
    private var connections = 0
    private val sender get() = library.senders.last()
    private val exit get() = library.exits.last()

    private fun link(scope: CoroutineScope, blocking: CoroutineDispatcher) = ReticulumRadioLink(
        log, kept, library, isExit, picked, scope, blocking, { now },
        connectionTo = { _, _ -> radios[minOf(connections++, radios.lastIndex)] },
    )

    private fun TestScope.link() = link(backgroundScope, StandardTestDispatcher(testScheduler))

    private suspend fun TestScope.connected(): ReticulumRadioLink = link().also {
        it.connect(RADIO)
        runCurrent()
    }

    @Test
    fun `a radio is set up for the kept region, and this phone's own id is the one shown`() = runTest {
        val link = connected()
        assertEquals(RadioState.Connected, link.state.value)
        val own = link.ownRadio.value!!
        assertEquals(id(FakeReticulum.SENDER_ID), own.id)
        assertEquals("PH_915", own.region)
        assertEquals(Pairing.RANDOM_CODE, own.pairing)
        assertTrue(radios[0].isOn)
    }

    @Test
    fun `what the radio says about itself is shown, and its battery does not fill the log`() = runTest {
        val link = connected()
        radios[0].say(0x47, 0x44)
        radios[0].say(0x27, 1, 62)
        testScheduler.runCurrent()
        val own = link.ownRadio.value!!
        assertEquals("T-Echo", own.model)
        assertEquals("RNode 1.85", own.firmware)
        assertEquals("62%", own.battery?.text())
        assertEquals(916_500_000, own.frequencyHz)
        assertEquals(1, log.lines.value.count { "connected to" in it })
    }

    @Test
    fun `with no region picked the radio stays off and nothing is sent`() = runTest {
        preferences.strings.clear()
        val link = connected()
        assertEquals(RadioState.Connected, link.state.value)
        assertEquals(REGION_UNSET, link.ownRadio.value!!.region)
        val result = link.send(EXIT, byteArrayOf(1))
        assertEquals(SendResult.Failed(SendFailureReason.NOT_CONNECTED), result)
        assertTrue(runCatching { sender.transmit(byteArrayOf(1)) }.isFailure)
        advanceTimeBy(60_000)
        assertFalse(radios[0].isOn)
        assertEquals(0, sender.sent.size)
        assertEquals(0, radios[0].packets.size)
    }

    @Test
    fun `picking a region turns the radio on and keeps it for the next start`() = runTest {
        preferences.strings.clear()
        val link = connected()
        val own = link.ownRadio.value!!.id
        assertEquals(RadioSettingResult.NOT_SENT, link.setRegion(EXIT, "JP"))
        assertEquals(RadioSettingResult.NOT_SENT, link.setRegion(own, "UNSET"))
        assertFalse(radios[0].isOn)

        assertEquals(RadioSettingResult.SENT, link.setRegion(own, "JP"))
        runCurrent()
        assertTrue(radios[0].isOn)
        assertEquals("JP", link.ownRadio.value!!.region)
        assertEquals("JP", kept.region())
    }

    @Test
    fun `a region the radio does not take is not kept, and nothing is sent any more`() = runTest {
        val link = connected()
        radios[0].answers = mapOf(FREQUENCY to byteArrayOf(0, 0, 0, 1))
        assertEquals(RadioSettingResult.NOT_CONFIRMED, link.setRegion(link.ownRadio.value!!.id, "JP"))
        runCurrent()
        assertEquals(REGION_UNSET, link.ownRadio.value!!.region)
        assertEquals("PH_915", kept.region())
        assertEquals(SendResult.Failed(SendFailureReason.NOT_CONNECTED), link.send(EXIT, byteArrayOf(1)))
    }

    @Test
    fun `a radio that cannot be used the first time is not tried again`() = runTest {
        for (radio in listOf(FakeRNode(isThere = false), FakeRNode(mapOf(DETECT to null)))) {
            radios = listOf(radio)
            connections = 0
            val link = connected()
            assertTrue("${link.state.value}", link.state.value is RadioState.Failed)
            assertNull(link.ownRadio.value)
            advanceTimeBy(60_000)
            assertEquals(1, connections)
            assertTrue(radio.isClosed)
        }
    }

    @Test
    fun `a radio that was lost is connected to again by itself`() = runTest {
        radios = listOf(FakeRNode(), FakeRNode(isThere = false), FakeRNode())
        val link = connected()
        radios[0].hangUp()
        runCurrent()
        assertEquals(RadioState.Connecting, link.state.value)
        assertEquals(SendResult.Failed(SendFailureReason.NOT_CONNECTED), link.send(EXIT, byteArrayOf(1)))
        advanceTimeBy(20_000)
        assertEquals(3, connections)
        assertEquals(RadioState.Connected, link.state.value)
        assertTrue(radios[2].isOn)

        link.disconnect()
        assertEquals(RadioState.Disconnected, link.state.value)
        assertFalse(radios[2].isOn)
        assertTrue(radios[2].isClosed)
        assertTrue(sender.isStopped)
    }

    @Test
    fun `a radio that restarted is set up again`() = runTest {
        connected()
        val before = radios[0].asked.size
        radios[0].say(RESET, 0xF8.toByte())
        runCurrent()
        assertTrue(runCatching { sender.transmit(byteArrayOf(1)) }.isFailure)
        advanceTimeBy(5_000)
        assertTrue(radios[0].asked.size > before)
        sender.transmit(byteArrayOf(1))
        runCurrent()
        assertEquals(1, radios[0].packets.size)
    }

    @Test
    fun `a radio in use that takes nothing more is connected to anew`() = runTest {
        radios = listOf(FakeRNode(), FakeRNode())
        val link = connected()
        radios[0].isStuck = true
        sender.transmit(byteArrayOf(1))
        advanceTimeBy(60_000)
        assertTrue(radios[0].isClosed)
        assertEquals(2, connections)
        assertEquals(RadioState.Connected, link.state.value)
        sender.transmit(byteArrayOf(2))
        runCurrent()
        assertArrayEquals(byteArrayOf(2), radios[1].packets.single())
    }

    @Test
    fun `what still waited when a radio was lost is too late for the next one`() = runTest {
        radios = listOf(FakeRNode(), FakeRNode())
        val link = connected()
        radios[0].isStuck = true
        sender.transmit(byteArrayOf(1))
        runCurrent()
        sender.transmit(byteArrayOf(9))
        radios[0].hangUp()
        advanceTimeBy(10_000)
        assertEquals(2, connections)
        assertEquals(RadioState.Connected, link.state.value)
        assertEquals(0, radios[1].packets.size)
    }

    @Test
    fun `a radio that was lost and found again gets no more than the hour allows`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_REGION] = "EU_868"
        radios = listOf(FakeRNode(), FakeRNode())
        connected()
        suspend fun sendMany() = repeat(100) {
            sender.transmit(ByteArray(RNode.MAX_PACKET))
            runCurrent()
        }
        sendMany()
        val sent = radios[0].packets.size
        assertTrue(sent * HourOfSending.airtimeMs(RNode.MAX_PACKET, RNodeSettings.BY_REGION.getValue("EU_868")) in 350_000..360_000)
        assertEquals(1, log.lines.value.count { "allows in an hour" in it })

        radios[0].hangUp()
        advanceTimeBy(10_000)
        assertEquals(2, connections)
        assertTrue(radios[1].isOn)
        sendMany()
        assertEquals(0, radios[1].packets.size)
        now += 70 * 60_000L
        sendMany()
        assertEquals(sent, radios[1].packets.size)
    }

    @Test
    fun `what is sent the moment a radio is ready goes out`() = runTest {
        var isTaken = false
        backgroundScope.launch {
            repeat(MANY) {
                isTaken = runCatching { sender.transmit(byteArrayOf(7)) }.isSuccess
                if (isTaken) return@launch
                yield()
            }
        }
        connected()
        assertTrue(isTaken)
        assertArrayEquals(byteArrayOf(7), radios[0].packets.single())
    }

    @Test
    fun `a radio that gets stuck while its region changes is connected to anew`() = runTest {
        radios = listOf(FakeRNode(), FakeRNode())
        val link = connected()
        radios[0].isStuck = true
        assertEquals(RadioSettingResult.NOT_CONFIRMED, link.setRegion(link.ownRadio.value!!.id, "JP"))
        advanceTimeBy(60_000)
        assertEquals(2, connections)
        assertEquals("the region picked before", "PH_915", link.ownRadio.value!!.region)
    }

    @Test
    fun `a radio that does not take its settings again is connected to anew`() = runTest {
        radios = listOf(FakeRNode(), FakeRNode())
        val link = connected()
        radios[0].answers = mapOf(DETECT to null)
        radios[0].say(RESET, 0xF8.toByte())
        advanceTimeBy(8_000)
        assertEquals(RadioState.Connecting, link.state.value)
        assertTrue(radios[0].isClosed)
        advanceTimeBy(10_000)
        assertEquals(RadioState.Connected, link.state.value)
        assertTrue(radios[1].isOn)
    }

    @Test
    fun `exits that could not be kept are said`() = runTest {
        connected()
        preferences.failAfterWrite = true
        sender.events.onExit(EXIT.stored(), "aa", 15.0)
        runCurrent()
        assertTrue(log.lines.value.last().contains("could not keep the exits"))
    }

    @Test
    fun `a new key is said`() = runTest {
        connected()
        assertEquals(1, log.lines.value.count { it.contains("must pick it again") })
        connected()
        assertEquals("only when it is made", 1, log.lines.value.count { it.contains("must pick it again") })
    }

    @Test
    fun `an announce that could not go out is tried again soon`() = runTest {
        isExit.value = true
        library.found = byteArrayOf(1)
        library.onAnnounce = { error("the radio is busy") }
        connected()
        advanceTimeBy(1_000)
        assertEquals(1, exit.announces)
        library.onAnnounce = {}
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds)
        assertEquals(2, exit.announces)
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds * 5)
        assertEquals(2, exit.announces)
    }

    @Test
    fun `packets go both ways between the radio and the library`() = runTest {
        connected()
        sender.transmit(byteArrayOf(1, 2, 3))
        radios[0].say(DATA, 4, 5)
        runCurrent()
        assertArrayEquals(byteArrayOf(1, 2, 3), radios[0].packets.single())
        assertArrayEquals(byteArrayOf(4, 5), sender.received.single())
    }

    @Test
    fun `only what the library says was not sent is reported as not sent`() = runTest {
        val link = connected()
        val mayHaveLeft = mapOf(
            ReticulumSend.NO_LINK to false,
            ReticulumSend.UNKNOWN to false,
            ReticulumSend.TOO_LARGE to false,
            ReticulumSend.NOT_CONFIRMED to true,
        )
        for ((answer, expected) in mayHaveLeft) {
            library.onSend = { answer }
            assertEquals("$answer", expected, (link.send(EXIT, byteArrayOf(1)) as SendResult.Failed).mayHaveLeft)
        }
        library.onSend = { error("broken") }
        assertTrue((link.send(EXIT, byteArrayOf(1)) as SendResult.Failed).mayHaveLeft)
        library.onSend = { ReticulumSend.DELIVERED }
        assertEquals(SendResult.Delivered, link.send(EXIT, byteArrayOf(9)))
        assertEquals(EXIT.stored(), sender.sent.last().first)
    }

    @Test
    fun `an exit picked on Meshtastic gets nothing`() = runTest {
        val link = connected()
        assertEquals(SendResult.Failed(SendFailureReason.KEY_UNKNOWN), link.send(mesh(7), byteArrayOf(1)))
        assertEquals(0, sender.sent.size)
    }

    @Test
    fun `an exit answers and sends nothing of its own, a sender the other way around`() = runTest {
        val link = connected()
        assertFalse((link.answer(EXIT, byteArrayOf(1)) as SendResult.Failed).mayHaveLeft)
        assertEquals(0, sender.sent.size)

        isExit.value = true
        runCurrent()
        assertTrue(sender.isStopped)
        assertEquals(id(FakeReticulum.EXIT_ID), link.ownRadio.value!!.id)
        assertArrayEquals("the same key in both roles", sender.key, exit.key)
        assertFalse((link.send(PHONE, byteArrayOf(1)) as SendResult.Failed).mayHaveLeft)
        assertEquals(0, exit.sent.size)
        assertEquals(SendResult.Delivered, link.answer(PHONE, byteArrayOf(2)))
        assertEquals(PHONE.stored(), exit.sent.single().first)
        assertEquals("a phone that never confirms is not tried for long", ReticulumRadioLink.ANSWER_TIMEOUT_MS, library.timeoutMs)
    }

    @Test
    fun `answers to a phone that never confirms are given up in time, and others do not wait for it`() = runTest {
        whileCallsAreHeld { link, calls ->
            val silent = List(3) { async { link.answer(PHONE, byteArrayOf(1)) } }
            val toOther = async { link.answer(id("0".repeat(32)), byteArrayOf(2)) }
            runCurrent()
            assertEquals("one answer to each phone is on its way", 2, calls.held.size)

            advanceTimeBy(ReticulumRadioLink.TURN_TIMEOUT)
            runCurrent()
            val ended = silent.filter { it.isCompleted }
            assertEquals("the two that waited have ended", 2, ended.size)
            assertTrue(ended.none { (it.await() as SendResult.Failed).mayHaveLeft })
            assertEquals("and never reached the radio", 2, calls.held.size)

            calls.letGo()
            assertEquals(SendResult.Delivered, toOther.await())
            assertEquals("the phone can be answered again", SendResult.Delivered, link.answer(PHONE, byteArrayOf(3)))
            assertEquals(ReticulumRadioLink.ANSWER_TIMEOUT_MS, library.timeoutMs)
        }
    }

    @Test
    fun `an answer that waited for the one before it goes out with less time`() = runTest {
        whileCallsAreHeld { link, calls ->
            val answers = List(2) { async { link.answer(PHONE, byteArrayOf(it.toByte())) } }
            advanceTimeBy(ReticulumRadioLink.ANSWER_TIMEOUT_MS)
            calls.letGo()
            runCurrent()
            assertTrue(answers.all { it.isCompleted && it.await() == SendResult.Delivered })
            assertEquals(2, exit.sent.size)
            assertEquals(ReticulumRadioLink.LATE_ANSWER_TIMEOUT_MS, library.timeoutMs)
        }
    }

    @Test
    fun `fee rates go out behind two answers that are not confirmed, while the sender still waits for them`() =
        ratesBehind(ReticulumRadioLink.LATE_ANSWER_TIMEOUT_MS)

    @Test
    fun `fee rates that go out as late as they can still reach a sender that waits for them`() =
        ratesBehind(ReticulumRadioLink.TURN_TIMEOUT.inWholeMilliseconds - ReticulumRadioLink.ANSWER_TIMEOUT_MS - 1)

    @Test
    fun `an answer that waits goes before one that comes the moment the turn is free`() = runTest {
        whileCallsAreHeld { link, calls ->
            val status = launch { link.answer(PHONE, byteArrayOf(1)) }
            runCurrent()
            launch { link.answer(PHONE, byteArrayOf(2)) }
            runCurrent()
            // Runs right where the first one ends, before the one that waits for it hears of it.
            status.invokeOnCompletion { launch(start = CoroutineStart.UNDISPATCHED) { link.answer(PHONE, byteArrayOf(3)) } }
            calls.letGo()
            runCurrent()
            assertEquals(listOf<Byte>(1, 2, 3), exit.sent.map { it.second.single() })
        }
    }

    /** A status takes all its time, then the answer to another ask takes [betweenMs], then the fee rates go. */
    private fun ratesBehind(betweenMs: Long) = runTest {
        whileCallsAreHeld { link, calls ->
            val start = testScheduler.currentTime
            var latest = 0L
            library.onSend = {
                latest = testScheduler.currentTime + library.timeoutMs - start
                ReticulumSend.DELIVERED
            }
            repeat(3) { launch { link.answer(PHONE, byteArrayOf(it.toByte())) } }
            advanceTimeBy(ReticulumRadioLink.ANSWER_TIMEOUT_MS)
            calls.letGo()
            calls.isHeld = true
            advanceTimeBy(betweenMs)
            assertEquals(1, exit.sent.size)
            calls.letGo()
            runCurrent()
            assertEquals(3, exit.sent.size)
            assertTrue("rates heard $latest ms after the status", areRatesTaken(link.feeRatesWaitMs, latest))
        }
    }

    /** Whether a sender that waits for [waitMs] takes fee rates that come [afterMs] after the status. */
    private suspend fun TestScope.areRatesTaken(waitMs: Long, afterMs: Long): Boolean {
        val radio = FakeRadioLink()
        val slow = object : RadioLink by radio {
            override val feeRatesWaitMs = waitMs
        }
        val network = OffgridNetwork.BITCOIN
        val asked = async { OffgridSender(slow, network, newAttempt = { 1 }).askStatus(PHONE) }
        runCurrent()
        radio.receive(PHONE, OffgridCodec.encode(OffgridMessage.Status(1, network.code)))
        advanceTimeBy(afterMs)
        radio.receive(PHONE, OffgridCodec.encode(OffgridMessage.FeeRates(1, network.code, 25, 9, 3, 1, 60)))
        return (asked.await() as OffgridSender.ExitStatus.Answered).feeRates != null
    }

    /** Runs [test] on an exit that is ready, with every call to the library waiting until it is let go. */
    private suspend fun TestScope.whileCallsAreHeld(test: suspend (ReticulumRadioLink, HeldDispatcher) -> Unit) {
        val calls = HeldDispatcher(StandardTestDispatcher(testScheduler))
        isExit.value = true
        library.found = byteArrayOf(1)
        val link = link(backgroundScope, calls)
        link.connect(RADIO)
        runCurrent()
        assertEquals(1, exit.announces)
        calls.isHeld = true
        // Let go also when a check fails: what is held could not even be cancelled.
        try {
            test(link, calls)
        } finally {
            calls.letGo()
        }
    }

    /** Stands for calls that block their thread: while [isHeld], what is handed to it waits. */
    private class HeldDispatcher(private val runs: CoroutineDispatcher) : CoroutineDispatcher() {
        var isHeld = false
        val held = mutableListOf<() -> Unit>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isHeld) held += { runs.dispatch(context, block) } else runs.dispatch(context, block)
        }

        fun letGo() {
            isHeld = false
            held.forEach { it() }
            held.clear()
        }
    }

    @Test
    fun `a role changed while the library starts leaves nothing running`() = runTest {
        connected()
        library.onMake = {
            library.onMake = {}
            isExit.value = false
        }
        isExit.value = true
        runCurrent()
        assertEquals(2, library.senders.size)
        assertTrue("the exit that was not wanted any more", exit.isStopped)
        assertFalse(sender.isStopped)
    }

    @Test
    fun `who wrote to an exit is gone from the list before the phone is a sender`() = runTest {
        isExit.value = true
        val link = connected()
        exit.events.onMessage(PHONE.stored(), "aa", byteArrayOf(1))
        runCurrent()
        assertEquals(PHONE, link.nodes.value.single().id)

        var listed: Int? = null
        library.onMake = { listed = link.nodes.value.size }
        isExit.value = false
        runCurrent()
        assertEquals(0, listed)
    }

    @Test
    fun `a message says who sent it and with which key`() = runTest {
        val link = connected()
        val heard = mutableListOf<RadioMessage>()
        backgroundScope.launch { link.incoming.collect { heard += it } }
        runCurrent()
        sender.events.onMessage("not an id", "aa", byteArrayOf(1))
        sender.events.onMessage(EXIT.stored(), "aa", byteArrayOf(2))
        runCurrent()
        val one = heard.single()
        assertEquals(EXIT, one.from)
        assertEquals("aa", one.key)
        assertTrue(one.encrypted)
        assertArrayEquals(byteArrayOf(2), one.bytes)
    }

    @Test
    fun `the exits heard are listed as exits and known again after a restart`() = runTest {
        val link = connected()
        sender.events.onExit(EXIT.stored(), "aa", 15.0)
        runCurrent()
        val node = link.nodes.value.single()
        assertEquals(EXIT, node.id)
        assertTrue(node.isNamedExit && node.hasKey)
        assertEquals(now / 1000, node.lastHeard)

        link.disconnect()
        val next = connected()
        assertEquals(listOf(KnownExit(EXIT.stored(), "aa", 15.0, now / 1000)), sender.remembered)
        assertEquals(EXIT, next.nodes.value.single().id)
    }

    @Test
    fun `however many exits are heard, the picked one stays`() = runTest {
        val link = connected()
        picked.value = EXIT
        sender.events.onExit(EXIT.stored(), "aa", 15.0)
        runCurrent()
        repeat(ReticulumRadioLink.MAX_KNOWN + 5) {
            sender.events.onExit("%032x".format(it), "bb", 15.0)
            runCurrent()
        }
        val ids = link.nodes.value.map { it.id }
        assertEquals(ReticulumRadioLink.MAX_KNOWN, ids.size)
        assertTrue(EXIT in ids)
        assertEquals(ids.size, kept.exits().size)
    }

    @Test
    fun `an exit announces itself once it has its proof of work, and every quarter of an hour`() = runTest {
        isExit.value = true
        connected()
        advanceTimeBy(60_000)
        assertEquals(0, exit.announces)

        library.found = byteArrayOf(1, 2, 3)
        advanceTimeBy(2_000)
        assertEquals(1, exit.announces)
        assertArrayEquals(byteArrayOf(1, 2, 3), kept.stamp())
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_EVERY.inWholeMilliseconds)
        assertEquals(2, exit.announces)
        runCurrent()
        assertEquals(2, radios[0].packets.size)
    }

    @Test
    fun `an exit with little left of its hour says that it could not announce itself`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_REGION] = "EU_868"
        kept.setSentMinutes(mapOf(now / 60_000 to 350_000L))
        isExit.value = true
        library.found = byteArrayOf(1)
        connected()
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds * 5)
        assertEquals(0, exit.announces)
        assertEquals(1, log.lines.value.count { "could not announce itself" in it })
        now += 70 * 60_000L
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds)
        runCurrent()
        assertEquals(1, exit.announces)
        assertEquals("it went out", 1, radios[0].packets.size)
    }

    @Test
    fun `an announce waits while the count can't be read`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_REGION] = "EU_868"
        isExit.value = true
        connected()
        preferences.failReads = true
        library.found = byteArrayOf(1)
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds * 3)
        assertEquals(0, exit.announces)
        assertEquals(1, log.lines.value.count { "could not announce itself, storage can't be read" in it })
        preferences.failReads = false
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_AGAIN_AFTER.inWholeMilliseconds)
        assertEquals(1, exit.announces)
    }

    @Test
    fun `an exit whose radio is off does not announce itself until it is on`() = runTest {
        preferences.strings.clear()
        isExit.value = true
        library.found = byteArrayOf(1)
        val link = connected()
        advanceTimeBy(ReticulumRadioLink.ANNOUNCE_EVERY.inWholeMilliseconds * 3)
        assertEquals(0, exit.announces)
        // The radio is on before the region is kept, and nothing goes out in between.
        preferences.beforeWrite = { delay(1_000) }
        link.setRegion(link.ownRadio.value!!.id, "PH_915")
        runCurrent()
        assertEquals(1, exit.announces)
        assertEquals("it went out", 1, radios[0].packets.size)
    }

    @Test
    fun `an exit starts with the proof of work it kept`() = runTest {
        kept.setStamp(byteArrayOf(7))
        isExit.value = true
        // Kept for the key made at the first start, not for a key that was never there.
        kept.key(library::newKey)
        kept.setStamp(byteArrayOf(7))
        connected()
        assertArrayEquals(byteArrayOf(7), exit.keptStamp)
        assertEquals(1, exit.announces)
    }

    @Test
    fun `a send that nobody waits for any more is ended`() = runBlocking {
        val started = CountDownLatch(1)
        val ended = CountDownLatch(1)
        library.onSend = {
            started.countDown()
            if (ended.await(10, TimeUnit.SECONDS)) ReticulumSend.NOT_CONFIRMED else error("never ended")
        }
        library.onCancel = { ended.countDown() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val link = link(scope, Dispatchers.IO)
            withTimeout(5_000) { link.connect(RADIO) }
            val sending: Job = scope.launch { link.send(EXIT, byteArrayOf(1)) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { sending.cancelAndJoin() }
            assertEquals(0, ended.count)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        val RADIO = FoundRadio("RNode 1234", "AA:BB", -60)
        fun id(hex: String) = RadioId.reticulum(hex)!!
        val EXIT = id("ab".repeat(16))
        val PHONE = id("cd".repeat(16))
        const val DATA = 0x00
        const val FREQUENCY = 0x01
        const val DETECT = 0x08
        const val RESET = 0x55
        const val MANY = 10_000
    }
}
