package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.RadioBattery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The bytes to and from a radio, in pieces of any size. */
interface RNodePort {
    val incoming: Flow<ByteArray>

    /** Returns once the radio has all of [bytes]. Throws [IOException] when it may not have. */
    suspend fun write(bytes: ByteArray)
}

/** What a radio said about itself; null for what it has not said. */
data class RNodeAbout(val board: Int? = null, val firmware: String? = null, val battery: RadioBattery? = null) {
    /** The board by name, null for one not in the list of the firmware's Boards.h kept here. */
    val model: String? get() = BOARDS[board]

    private companion object {
        val BOARDS = mapOf(
            0x33 to "T-Beam",
            0x36 to "LoRa32 v2.0",
            0x37 to "LoRa32 v2.1",
            0x3A to "Heltec V3",
            0x3B to "T-Deck",
            0x3C to "Heltec T114",
            0x3D to "T-Beam Supreme",
            0x3F to "Heltec V4",
            0x42 to "T3-S3",
            0x44 to "T-Echo",
            0x51 to "RAK4631",
        )
    }
}

/** How setting up a radio ended. */
sealed interface RNodeSetup {
    data class Ready(val firmware: String) : RNodeSetup

    /** The radio does not send. [reason] says what it did not do. */
    data class Failed(val reason: String) : RNodeSetup
}

/**
 * A radio with the RNode firmware, which sends and receives whole Reticulum packets. [run] has
 * to be running for anything else here to get an answer.
 */
class RNode(
    private val port: RNodePort,
    /** Gets every packet the radio heard. Called one at a time, it must return at once. */
    private val onPacket: (ByteArray) -> Unit,
    /** Gets the number of every error the radio reports. */
    private val onError: (Int) -> Unit = {},
    private val replyTimeout: Duration = 5.seconds,
) {
    private val writing = Mutex()
    private val settingUp = Mutex()
    private val replies = Channel<KissFrame>(REPLY_BUFFER, BufferOverflow.DROP_OLDEST)

    /** How often the radio restarted or hung up, so that one during a set up is not missed. */
    @Volatile
    private var losses = 0

    private val stuck = CompletableDeferred<Unit>()

    private val _isOn = MutableStateFlow(false)

    /** Whether the radio sends and receives with the settings of the last [setUp]. */
    val isOn: StateFlow<Boolean> = _isOn.asStateFlow()

    private val _about = MutableStateFlow(RNodeAbout())

    /** What the radio said about itself so far. Only shown, nothing is decided by it. */
    val about: StateFlow<RNodeAbout> = _about.asStateFlow()

    /** Asks the radio for its board and firmware. The answers show in [about] when they come. */
    suspend fun askAbout() {
        write(Kiss.encode(FIRMWARE, byteArrayOf(0)))
        write(Kiss.encode(BOARD, byteArrayOf(0)))
    }

    /** Reads what the radio says, for as long as the port gives anything. */
    suspend fun run() {
        val decoder = Kiss.Decoder()
        try {
            port.incoming.collect { bytes -> decoder.feed(bytes).forEach(::take) }
        } finally {
            lose()
        }
    }

    private fun take(frame: KissFrame) {
        when (frame.command) {
            DATA -> if (_isOn.value && frame.payload.isNotEmpty()) onPacket(frame.payload)
            ERROR -> onError(frame.payload.firstOrNull()?.toInt() ?: 0)
            // The radio restarted: it has no settings until the next set up.
            RESET -> lose()
            RADIO_STATE -> {
                if (frame.payload.firstOrNull() != ON) _isOn.value = false
                replies.trySend(frame)
            }
            // Said by the radio itself every now and then, never as an answer.
            BATTERY -> _about.update { it.copy(battery = batteryIn(frame.payload)) }
            BOARD -> _about.update { it.copy(board = frame.payload.firstOrNull()?.let { b -> b.toInt() and BYTE }) }
            else -> {
                if (frame.command == FIRMWARE) _about.update { it.copy(firmware = versionIn(frame.payload)) }
                replies.trySend(frame)
            }
        }
    }

    private fun lose() {
        losses++
        _isOn.value = false
    }

    /**
     * Sets the radio up with [settings] and turns it on. Every setting is read back from the
     * radio's own answer, and with any other value than the one asked for the radio stays off:
     * it would send on a channel nobody listens to, or one it must not use.
     */
    suspend fun setUp(settings: RNodeSettings): RNodeSetup = settingUp.withLock {
        _isOn.value = false
        val lossesBefore = losses
        try {
            if (ask(DETECT, byteArrayOf(DETECT_REQUEST))?.firstOrNull() != DETECT_ANSWER) {
                return RNodeSetup.Failed("no RNode answered")
            }
            val firmware = ask(FIRMWARE, byteArrayOf(0))?.let(::versionIn)
            val wrong = apply(settings)
            if (wrong != null) return RNodeSetup.Failed(wrong)
            _isOn.value = true
            if (losses != lossesBefore) {
                _isOn.value = false
                return RNodeSetup.Failed("the radio restarted")
            }
            RNodeSetup.Ready(firmware.orEmpty())
        } catch (e: IOException) {
            RNodeSetup.Failed(e.message ?: "the connection failed")
        }
    }

    /** What the radio did not do, or null when it is on with [settings]. */
    private suspend fun apply(settings: RNodeSettings): String? {
        if (ask(RADIO_STATE, byteArrayOf(OFF))?.firstOrNull() != OFF) return "the radio did not turn off"
        val exact = listOf(
            Triple("frequency", FREQUENCY, number(settings.frequencyHz)),
            Triple("bandwidth", BANDWIDTH, number(settings.bandwidthHz)),
            Triple("spreading factor", SPREADING_FACTOR, byteArrayOf(settings.spreadingFactor.toByte())),
            Triple("coding rate", CODING_RATE, byteArrayOf(settings.codingRate.toByte())),
            // Only a second guard, HourOfSending keeps to the limit: the radio counts from its last
            // start, on ESP32 boards from when it was last turned on, and sends all that waits in it
            // at once. Also said where there is no limit: it may still hold the one of the region before.
            Triple("limit on how much it sends", HOUR_LIMIT, hourLimit(settings.hourPercent)),
        )
        for ((name, command, value) in exact) {
            if (ask(command, value)?.contentEquals(value) != true) return "the radio did not take the $name"
        }
        // A radio that cannot give the power asked for says the most it gives, which is fine.
        val power = ask(POWER, byteArrayOf(settings.powerDbm.toByte()))?.singleOrNull()?.toInt()
        if (power == null || power !in 0..settings.powerDbm) return "the radio did not take the power"
        if (ask(RADIO_STATE, byteArrayOf(ON))?.firstOrNull() != ON) return "the radio did not turn on"
        return null
    }

    /** Sends [command] and returns the radio's answer to it, null when none came in time. */
    private suspend fun ask(command: Int, payload: ByteArray): ByteArray? {
        do {
            val late = replies.tryReceive()
        } while (late.isSuccess)
        write(Kiss.encode(command, payload))
        return withTimeoutOrNull(replyTimeout) {
            var reply = replies.receive()
            while (reply.command != command) reply = replies.receive()
            reply.payload
        }
    }

    /** Hands one packet to the radio, which sends it as soon as the channel is free. */
    suspend fun send(packet: ByteArray) {
        if (packet.isEmpty() || packet.size > MAX_PACKET) throw IOException("a packet of ${packet.size} bytes does not fit")
        if (!_isOn.value) throw IOException("the radio is not on")
        write(Kiss.encode(DATA, packet))
    }

    /** Turns the radio's sending and receiving off, so it does nothing more for this phone. */
    suspend fun turnOff() {
        _isOn.value = false
        write(Kiss.encode(RADIO_STATE, byteArrayOf(OFF)))
    }

    /** Android can leave a write unanswered, and nothing may wait on it for good. */
    private suspend fun write(bytes: ByteArray) = writing.withLock {
        val isTaken = withTimeoutOrNull(WRITE_TIMEOUT) { port.write(bytes) } != null
        if (!isTaken) {
            stuck.complete(Unit)
            throw IOException(NOT_TAKEN)
        }
    }

    /**
     * Returns once a write got no answer, with what to say about it. The writes after it may get
     * none either, so the connection is of no more use.
     */
    suspend fun awaitStuck(): String {
        stuck.await()
        return NOT_TAKEN
    }

    companion object {
        /** The largest packet an RNode sends, as two radio frames. */
        const val MAX_PACKET = 508

        private val WRITE_TIMEOUT = 10.seconds
        private const val NOT_TAKEN = "the radio did not take what was sent to it"

        private const val DATA = 0x00
        private const val FREQUENCY = 0x01
        private const val BANDWIDTH = 0x02
        private const val POWER = 0x03
        private const val SPREADING_FACTOR = 0x04
        private const val CODING_RATE = 0x05
        private const val RADIO_STATE = 0x06
        private const val DETECT = 0x08
        private const val HOUR_LIMIT = 0x0C
        private const val BATTERY = 0x27
        private const val BOARD = 0x47
        private const val FIRMWARE = 0x50
        private const val RESET = 0x55
        private const val ERROR = 0x90

        private const val DETECT_REQUEST: Byte = 0x73
        private const val DETECT_ANSWER: Byte = 0x46
        private const val OFF: Byte = 0
        private const val ON: Byte = 1

        private const val BYTE = 0xFF
        private const val REPLY_BUFFER = 64

        // The battery states of the firmware: unknown is 0 and says nothing of the percent.
        private const val DISCHARGING = 1
        private const val CHARGING = 2
        private const val CHARGED = 3
        private const val ON_POWER = 101
        private val PERCENT = 0..100
        private const val HUNDREDTHS = 100

        private fun versionIn(payload: ByteArray): String? =
            payload.takeIf { it.isNotEmpty() }?.joinToString(".") { (it.toInt() and BYTE).toString() }

        /** The state and the percent. On power the percent says little, so it is told as on power. */
        private fun batteryIn(payload: ByteArray): RadioBattery? {
            val percent = payload.getOrNull(1)?.toInt()?.takeIf { it in PERCENT } ?: return null
            return when (payload[0].toInt()) {
                DISCHARGING -> RadioBattery(percent, volts = null)
                CHARGING, CHARGED -> RadioBattery(ON_POWER, volts = null)
                else -> null
            }
        }

        /** In hundredths of a percent, in two bytes. The firmware takes 0 for no limit. */
        private fun hourLimit(percent: Int): ByteArray {
            val hundredths = if (percent >= RNodeSettings.NO_LIMIT) 0 else percent * HUNDREDTHS
            return ByteBuffer.allocate(Short.SIZE_BYTES).putShort(hundredths.toShort()).array()
        }

        private fun number(value: Int): ByteArray = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value).array()
    }
}
