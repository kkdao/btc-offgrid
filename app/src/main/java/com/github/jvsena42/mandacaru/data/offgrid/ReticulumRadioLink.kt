package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.domain.offgrid.EXIT_NAME_TAG
import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.OwnRadio
import com.github.jvsena42.mandacaru.domain.offgrid.Pairing
import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.domain.offgrid.RadioMessage
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import com.github.jvsena42.mandacaru.domain.offgrid.RadioSettingResult
import com.github.jvsena42.mandacaru.domain.offgrid.RadioState
import com.github.jvsena42.mandacaru.domain.offgrid.SendFailureReason
import com.github.jvsena42.mandacaru.domain.offgrid.SendResult
import com.github.jvsena42.mandacaru.domain.offgrid.Stamper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * [RadioLink] over Reticulum, through a radio with the RNode firmware. The radio only carries
 * packets: the id, the keys and the links are this phone's own, in [library].
 *
 * The phone is a sender or an exit, never both, and changes when [isExit] does. A sender takes
 * no links from others. An exit announces itself, once it found the proof of work that takes,
 * and answers whoever wrote to it.
 *
 * Every message is encrypted and signed for by the other side, and an id is the hash of the
 * keys, so there is no key to compare with an earlier one.
 *
 * Not tried on a real radio yet.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LongParameterList")
class ReticulumRadioLink(
    private val log: RadioLog,
    private val kept: ReticulumState,
    private val library: ReticulumLibrary,
    private val isExit: StateFlow<Boolean>,
    /** The exit picked on this phone: it is never dropped from the list of exits heard. */
    private val pickedExit: StateFlow<RadioId?>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** For the library's calls that block their thread. */
    private val blocking: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val scanner: () -> Flow<FoundRadio> = RNodeBluetooth::scan,
    private val connectionTo: (String, CoroutineScope) -> RNodeConnection = ::RNodeBluetooth,
) : RadioLink {

    private val _state = MutableStateFlow<RadioState>(RadioState.Disconnected)
    override val state: StateFlow<RadioState> = _state.asStateFlow()

    private val _ownRadio = MutableStateFlow<OwnRadio?>(null)
    override val ownRadio: StateFlow<OwnRadio?> = _ownRadio.asStateFlow()

    private val _nodes = MutableStateFlow<List<RadioNode>>(emptyList())
    override val nodes: StateFlow<List<RadioNode>> = _nodes.asStateFlow()

    private val _incoming = MutableSharedFlow<RadioMessage>(
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incoming: Flow<RadioMessage> = _incoming.asSharedFlow()

    override val stamper: Stamper = Stamper()
    override val mayHaveOldExits: Boolean = false
    override val feeRatesWaitMs: Long = TURN_TIMEOUT.inWholeMilliseconds + LATE_ANSWER_TIMEOUT_MS
    override val regions: List<String> = RNodeSettings.BY_REGION.keys.toList()

    /** A radio that is connected. It is off while [region] is null. */
    private class Up(val rnode: RNode, val name: String, val region: String?)

    private val up = MutableStateFlow<Up?>(null)
    private val node = MutableStateFlow<ReticulumNode?>(null)
    private val requests = LatestRequest(scope)
    private var session: Job? = null

    /** What the library wants sent, for the radio connected now. */
    private val outbox = Channel<ByteArray>(OUTBOX)

    /** One set up of the radio at a time, together with the reading of its region. */
    private val settingUp = Mutex()

    /** One send at a time, so that ending one never ends another. */
    private val sending = Mutex()

    private val hour = HourOfSending(kept, nowMs)

    /** One answer of an exit to the phone [to]. */
    private class Turn(val to: RadioId)

    /** The answers an exit is sending or has waiting, oldest first. The first one to each phone is on its way. */
    private val turns = MutableStateFlow<List<Turn>>(emptyList())

    override fun scan(): Flow<FoundRadio> = scanner()

    override suspend fun connect(radio: FoundRadio) = requests.run {
        close()
        log.add("Radio: connecting to ${radio.name ?: radio.address}")
        _state.value = RadioState.Connecting
        // Null once connected, else why not. Only a radio that did connect is connected to again from here.
        val first = CompletableDeferred<String?>()
        session = scope.launch {
            val failure = runSuspendCatching { hold(radio, first) }.exceptionOrNull()
            if (failure != null && !first.complete(failure.message.orEmpty())) fail(failure.message.orEmpty())
        }
        first.await()?.let {
            close()
            fail(it)
        }
    }

    override suspend fun disconnect() = requests.run {
        close()
        _state.value = RadioState.Disconnected
        log.add("Radio: disconnected")
    }

    private suspend fun close() = withContext(NonCancellable) {
        session?.cancelAndJoin()
        session = null
        _ownRadio.value = null
        _nodes.value = emptyList()
    }

    private fun fail(reason: String) {
        _ownRadio.value = null
        _state.value = RadioState.Failed(reason)
        log.add("Radio: $reason")
    }

    /** Keeps this phone on the network through [radio] until cancelled, or until the first connection fails. */
    private suspend fun hold(radio: FoundRadio, first: CompletableDeferred<String?>) = coroutineScope {
        launch { isExit.collectLatest(::runNode) }
        launch { showState(first) }
        while (true) {
            val reason = use(radio)
            if (first.complete(reason)) break
            log.add("Radio: $reason, trying again")
            delay(RECONNECT_AFTER)
        }
        coroutineContext.cancelChildren()
    }

    private suspend fun showState(first: CompletableDeferred<String?>) {
        // The battery changes now and then, so the line is logged only when it reads differently.
        var logged: String? = null
        val about = up.flatMapLatest { it?.rnode?.about ?: flowOf(RNodeAbout()) }
        combine(up, node, about) { up, node, about -> ownRadioOf(up, node, about) }.distinctUntilChanged().collect { own ->
            _ownRadio.value = own
            _state.value = if (own == null) RadioState.Connecting else RadioState.Connected
            val line = own?.let { "Radio: connected to ${it.name}, this phone is ${it.id}, region ${it.region}" }
            if (line != null && line != logged) log.add(line)
            logged = line
            if (own != null) first.complete(null)
        }
    }

    private fun ownRadioOf(up: Up?, node: ReticulumNode?, about: RNodeAbout): OwnRadio? {
        val id = node?.let { RadioId.reticulum(it.id) }
        if (up == null || id == null) return null
        return OwnRadio(
            id = id,
            name = up.name,
            region = up.region ?: REGION_UNSET,
            pairing = Pairing.RANDOM_CODE,
            battery = about.battery,
            model = about.model,
            firmware = about.firmware?.let { "RNode $it" },
            frequencyHz = up.region?.let { RNodeSettings.BY_REGION[it]?.frequencyHz },
        )
    }

    // --- the radio ---

    /** Connects to [radio] and uses it until it is gone. Returns why it ended. */
    private suspend fun use(radio: FoundRadio): String {
        val connection = connectionTo(radio.address, scope)
        val rnode = RNode(connection, onPacket = { node.value?.receive(it) }, onError = { log.add("Radio: it reports error $it") })
        return try {
            runSuspendCatching {
                connection.open()
                coroutineScope {
                    launch { rnode.run() }
                    val lost = launch { connection.awaitLost() }
                    val problem = settingUp.withLock { start(rnode, radio.name ?: radio.address) }
                    if (problem == null) {
                        launch { sendOutbox(rnode) }
                        launch { keepOn(rnode) }
                        // Only for the screen. A write the radio does not take ends the connection below.
                        launch { runSuspendCatching { rnode.askAbout() } }
                        // Ends this connection, and with it "connected" on the screen. The next one starts over.
                        launch { throw IOException(rnode.awaitStuck()) }
                        lost.join()
                    }
                    coroutineContext.cancelChildren()
                    problem ?: "the connection was lost"
                }
            }.getOrElse { it.message ?: "the connection failed" }
        } finally {
            up.value = null
            withContext(NonCancellable) {
                // Left on, it would go on listening for nobody and use up its battery.
                withTimeoutOrNull(TURN_OFF_TIMEOUT) { runSuspendCatching { rnode.turnOff() } }
                runSuspendCatching { connection.close() }
            }
        }
    }

    /** Sets a radio up that was just connected. Returns what is wrong with it, null when it can be used. */
    private suspend fun start(rnode: RNode, name: String): String? {
        val region = kept.region()
        // With no region picked it must not send, whatever it was doing before.
        if (region == null) rnode.turnOff() else (setUp(rnode, region) as? RNodeSetup.Failed)?.let { return it.reason }
        // What waited for an earlier connection is too late now: the library sends it again if needed.
        // Dropped before this one can be sent to, so nothing meant for it goes with it.
        do {
            val late = outbox.tryReceive()
        } while (late.isSuccess)
        up.value = Up(rnode, name, region)
        return null
    }

    private suspend fun setUp(rnode: RNode, region: String): RNodeSetup = rnode.setUp(RNodeSettings.BY_REGION.getValue(region))

    /** A radio that restarted by itself has lost its settings and is set up again. */
    private suspend fun keepOn(rnode: RNode) =
        combine(up, rnode.isOn) { up, isOn -> up?.region != null && !isOn }.distinctUntilChanged().collectLatest { isOff ->
            if (!isOff) return@collectLatest
            delay(SET_UP_AGAIN_AFTER)
            settingUp.withLock {
                val region = up.value?.region
                val result = if (region != null && !rnode.isOn.value) setUp(rnode, region) else null
                // Ends this connection, and with it "connected" on the screen. The next one starts over.
                if (result is RNodeSetup.Failed) throw IOException(result.reason)
            }
        }

    private suspend fun sendOutbox(rnode: RNode) {
        var isHeld = false
        for (packet in outbox) {
            // A packet the radio did not take, or must not send now, is one that was lost on the way.
            runSuspendCatching {
                val isAllowed = hour.take(packet.size, settingsNow())
                if (isAllowed) rnode.send(packet)
                if (!isAllowed && !isHeld) log.add("Radio: it sent for as long as this region allows in an hour, and sends no more for now")
                isHeld = !isAllowed
            }.onFailure { log.add("Radio: ${it.message}") }
        }
    }

    /** What the radio is set to. Throws while its region is not set or changes. */
    private fun settingsNow(): RNodeSettings =
        up.value?.region?.let(RNodeSettings.BY_REGION::getValue) ?: throw IOException("the radio is not on")

    /** Whether the radio sends, with a region the user picked. */
    private fun isRadioOn(): Boolean = up.value?.let { it.region != null && it.rnode.isOn.value } == true

    /** Called by the library, from its own thread. */
    private fun transmit(packet: ByteArray) {
        if (!isRadioOn()) throw IOException("the radio is not on")
        if (!outbox.trySend(packet).isSuccess) throw IOException("the radio is busy")
    }

    /**
     * Sets the radio up for [region] and keeps the choice for the next connections. While that
     * runs, and when the radio does not take it, no region is set and the radio is off.
     */
    override suspend fun setRegion(radioId: RadioId, region: String): RadioSettingResult = settingUp.withLock {
        val current = up.value
        if (current == null || _ownRadio.value?.id != radioId || region !in RNodeSettings.BY_REGION) return RadioSettingResult.NOT_SENT
        up.value = Up(current.rnode, current.name, null)
        val result = setUp(current.rnode, region)
        if (result is RNodeSetup.Failed) {
            log.add("Radio: ${result.reason}")
            return RadioSettingResult.NOT_CONFIRMED
        }
        if (runSuspendCatching { kept.setRegion(region) }.isFailure) {
            log.add("Radio: this phone could not keep the region")
            runSuspendCatching { current.rnode.turnOff() }
            return RadioSettingResult.NOT_CONFIRMED
        }
        // Not when the connection was lost meanwhile: the next one uses it.
        up.update { if (it?.rnode === current.rnode) Up(current.rnode, current.name, region) else it }
        RadioSettingResult.SENT
    }

    // --- the network ---

    /** This phone on the network in one role, until cancelled. */
    private suspend fun runNode(isExit: Boolean) = coroutineScope {
        val heard = Channel<KnownExit>(INCOMING_BUFFER, BufferOverflow.DROP_OLDEST)
        val events = Events(isExit, heard)
        val key = kept.key {
            log.add("Radio: making this phone's own Reticulum key. A phone that had picked this one as its exit must pick it again")
            library.newKey()
        }
        val stamp = if (isExit) kept.stamp() else ByteArray(0)
        var known = if (isExit) emptyList() else kept.exits()
        var made: ReticulumNode? = null
        try {
            withContext(blocking) {
                made = if (isExit) library.exit(key, stamp, events, ::transmit) else library.sender(key, events, ::transmit)
            }
            val running = checkNotNull(made)
            // One that does not read is not known to the library, which then says so when it is sent to.
            if (running is ReticulumSender) known.forEach { runCatching { running.remember(it) } }
            _nodes.value = known.mapNotNull { nodeOf(it, isExit) }
            node.value = running
            if (running is ReticulumExit) launch { announce(running, hasStamp = stamp.isNotEmpty()) }
            for (one in heard) {
                known = withNewest(known, one)
                _nodes.value = known.mapNotNull { nodeOf(it, isExit) }
                if (!isExit && runSuspendCatching { kept.setExits(known) }.isFailure) {
                    log.add("Radio: this phone could not keep the exits it heard, so after a restart it must hear them again")
                }
            }
        } finally {
            node.value = null
            // Who wrote to an exit is nobody a sender may pick as its own.
            _nodes.value = emptyList()
            // Also one that was made while this was being ended.
            made?.stop()
        }
    }

    /** [known] with [one] first. A full list lets go of the one heard longest ago that is not the picked exit. */
    private fun withNewest(known: List<KnownExit>, one: KnownExit): List<KnownExit> {
        val all = listOf(one) + known.filter { it.id != one.id }
        if (all.size <= MAX_KNOWN) return all
        val picked = pickedExit.value?.stored()
        val oldest = all.last { it.id != picked }
        return all - oldest
    }

    /** As the tab lists it. The name is made from the id: an exit gives none, and anyone could give any. */
    private fun nodeOf(one: KnownExit, isExit: Boolean): RadioNode? = RadioId.reticulum(one.id)?.let {
        val name = one.id.take(SHORT_ID) + if (isExit) "" else EXIT_NAME_TAG
        RadioNode(it, name, hasKey = true, lastHeard = one.lastHeard, key = one.key)
    }

    /** What the library reports, on its own thread. */
    private inner class Events(private val isExit: Boolean, private val heard: Channel<KnownExit>) : ReticulumEvents {
        private var lastLogMs = 0L

        override fun onExit(id: String, key: String, linkCost: Double) {
            if (!isExit) heard.trySend(KnownExit(id, key, linkCost, nowMs() / MS_PER_SECOND))
        }

        override fun onMessage(from: String, key: String, bytes: ByteArray) {
            val sender = RadioId.reticulum(from) ?: return
            _incoming.tryEmit(RadioMessage(sender, bytes, encrypted = true, key = key))
            // An exit lists who wrote to it, a sender the exits that announced themselves.
            if (isExit) heard.trySend(KnownExit(from, key, 0.0, nowMs() / MS_PER_SECOND))
        }

        override fun onLog(line: String) {
            // Bad packets from strangers give lines too, and must not push everything else out of the log.
            val now = nowMs()
            if (now - lastLogMs in 0 until LOG_EVERY_MS) return
            lastLogMs = now
            log.add("Reticulum: ${line.take(MAX_LOG_LINE)}")
        }
    }

    private suspend fun announce(exit: ReticulumExit, hasStamp: Boolean) {
        if (!hasStamp) log.add("Exit: finding the proof of work its announces need. The first time this can take long")
        var stamp = withContext(blocking) { exit.stamp(STAMP_WAIT_MS) }
        while (stamp == null) {
            delay(STAMP_PAUSE)
            stamp = withContext(blocking) { exit.stamp(STAMP_WAIT_MS) }
        }
        if (!hasStamp) {
            val isKept = runSuspendCatching { kept.setStamp(stamp) }.isSuccess
            log.add(if (isKept) "Exit: found the proof of work" else "Exit: found the proof of work, but could not keep it")
        }
        up.flatMapLatest { if (it?.region == null) flowOf(false) else it.rnode.isOn }.distinctUntilChanged().collectLatest { isOn ->
            var said: String? = null
            while (isOn) {
                val result = runSuspendCatching {
                    // With room for all that can wait in front of it, it is not held back later. The rest is for answers.
                    if (!hour.hasRoomFor(OUTBOX, settingsNow())) throw IOException("it used most of what this region allows in an hour")
                    withContext(blocking) { exit.announce() }
                }
                val line = if (result.isSuccess) "Exit: announced itself" else "Exit: could not announce itself, ${result.exceptionOrNull()?.message}"
                // Tried again every minute, the same reason is said once.
                if (result.isSuccess || line != said) log.add(line)
                said = line
                delay(if (result.isSuccess) ANNOUNCE_EVERY else ANNOUNCE_AGAIN_AFTER)
            }
        }
    }

    override suspend fun send(to: RadioId, bytes: ByteArray): SendResult = when (val running = node.value) {
        is ReticulumSender -> onRadio(to) {
            sending.withLock {
                val sent = scope.async(blocking) { sendWith(running, to, bytes, SEND_TIMEOUT_MS) }
                try {
                    sent.await()
                } finally {
                    withContext(NonCancellable) {
                        // The caller has gone. The library may only just have started on it, so it is told until it stops.
                        while (!sent.isCompleted) {
                            running.cancelSend()
                            withTimeoutOrNull(CANCEL_AGAIN_AFTER) { sent.join() }
                        }
                    }
                }
            }
        }
        null -> SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        else -> SendResult.Failed(SendFailureReason.OTHER, "this phone is an exit and sends through its own node", mayHaveLeft = false)
    }

    override suspend fun answer(to: RadioId, bytes: ByteArray): SendResult = when (val running = node.value) {
        is ReticulumExit -> onRadio(to) {
            inTurn(to) { timeoutMs -> withContext(blocking) { sendWith(running, to, bytes, timeoutMs) } }
        }
        null -> SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        else -> SendResult.Failed(SendFailureReason.OTHER, "this phone is not an exit", mayHaveLeft = false)
    }

    /**
     * Runs [send] once every earlier answer to that phone has ended: who came first goes first. The
     * wait has an end, so a phone that asks often and never confirms holds its places for answers
     * for a short time only.
     */
    private suspend fun inTurn(to: RadioId, send: suspend (Long) -> ReticulumSend): ReticulumSend {
        val mine = Turn(to)
        val isFree = turns.getAndUpdate { it + mine }.none { it.to == to }
        try {
            val isMine = isFree || withTimeoutOrNull(TURN_TIMEOUT) { turns.first { all -> all.first { it.to == to } === mine } } != null
            if (!isMine) return ReticulumSend.NO_LINK
            return send(if (isFree) ANSWER_TIMEOUT_MS else LATE_ANSWER_TIMEOUT_MS)
        } finally {
            turns.update { it - mine }
        }
    }

    /** Runs [send] when there is a radio to send with and an id of this network to send to. */
    private suspend fun onRadio(to: RadioId, send: suspend () -> ReticulumSend): SendResult = when {
        // An exit picked while the other kind of radio was in use is not on this network.
        to.isMeshtastic -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN)
        !isRadioOn() -> SendResult.Failed(SendFailureReason.NOT_CONNECTED)
        else -> resultOf(send())
    }

    /** Blocks until the send has ended. One that broke off half way may have left the phone. */
    private fun sendWith(running: ReticulumNode, to: RadioId, bytes: ByteArray, timeoutMs: Long): ReticulumSend =
        runCatching { running.send(to.stored(), bytes, timeoutMs) }.getOrDefault(ReticulumSend.NOT_CONFIRMED)

    companion object {
        private const val INCOMING_BUFFER = 64
        private const val OUTBOX = 16

        /** How many exits a sender keeps, and how many senders an exit lists. */
        const val MAX_KNOWN = 64
        private const val SHORT_ID = 8
        private const val MS_PER_SECOND = 1000L
        private const val LOG_EVERY_MS = 10_000L
        private const val MAX_LOG_LINE = 160

        /** Opening a link and the message itself, each with room to go out more than once. */
        private const val SEND_TIMEOUT_MS = 60_000L

        /** Three tries: a phone that never confirms must not fill the air. One that missed its answer asks again. */
        const val ANSWER_TIMEOUT_MS = 30_000L

        /** One try, for an answer that waited because the one before it was not confirmed at once. */
        const val LATE_ANSWER_TIMEOUT_MS = 10_000L

        /** A little longer than two answers before it can take: one with three tries, 30 s, and one with one, 10 s. */
        val TURN_TIMEOUT = 45.seconds
        private val CANCEL_AGAIN_AFTER = 1.seconds

        /** Short, since nothing can end this wait early when the phone stops being an exit. */
        private const val STAMP_WAIT_MS = 1_000L
        private val STAMP_PAUSE = 1.seconds

        /** An announce takes about two seconds in the air. */
        val ANNOUNCE_EVERY = 15.minutes

        /** After one that could not go out at all. */
        val ANNOUNCE_AGAIN_AFTER = 1.minutes
        private val RECONNECT_AFTER = 5.seconds
        private val SET_UP_AGAIN_AFTER = 2.seconds
        private val TURN_OFF_TIMEOUT = 2.seconds

        /** Only what the library names as not sent is reported as not sent. */
        fun resultOf(sent: ReticulumSend): SendResult = when (sent) {
            ReticulumSend.DELIVERED -> SendResult.Delivered
            ReticulumSend.NO_LINK -> SendResult.Failed(SendFailureReason.NO_ROUTE, "the exit did not answer", mayHaveLeft = false)
            ReticulumSend.UNKNOWN -> SendResult.Failed(SendFailureReason.KEY_UNKNOWN)
            ReticulumSend.TOO_LARGE -> SendResult.Failed(SendFailureReason.TOO_LARGE)
            ReticulumSend.NOT_CONFIRMED -> SendResult.Failed(SendFailureReason.NO_ACK)
        }
    }
}
