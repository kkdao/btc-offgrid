package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.FoundRadio
import com.github.jvsena42.mandacaru.domain.offgrid.cleanRadioName
import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import com.juul.kable.State
import com.juul.kable.WriteType
import com.juul.kable.characteristicOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The Bluetooth connection to an RNode radio, over the Nordic UART service its firmware offers.
 *
 * The radio lets only a paired phone read and write, and it pairs only for a short time after
 * its button was held, with the code on its screen. Android asks for that code by itself on the
 * first read. The radio then drops the connection once, so [open] tries again.
 *
 * Not tried on a real radio yet.
 */
@OptIn(ExperimentalUuidApi::class)
class RNodeBluetooth(address: String, private val scope: CoroutineScope) : RNodePort {

    private val peripheral = Peripheral(address) { mtu = MTU }
    private val received = Channel<ByteArray>(Channel.UNLIMITED)
    private var reading: Job? = null

    override val incoming: Flow<ByteArray> = received.receiveAsFlow()

    /** Connects and starts reading. Throws [IOException] when the radio could not be reached or paired. */
    suspend fun open() {
        repeat(TRIES) { last ->
            if (tryOpen()) return
            drop()
            if (last < TRIES - 1) delay(BETWEEN_TRIES)
        }
        throw IOException("the radio did not connect")
    }

    private suspend fun tryOpen(): Boolean = withTimeoutOrNull(PAIRING_TIME) {
        val isReading = CompletableDeferred<Boolean>()
        try {
            peripheral.connect()
            reading = scope.launch {
                try {
                    peripheral.observe(FROM_RADIO) { isReading.complete(true) }.collect { received.send(it) }
                } catch (_: IOException) {
                    // Losing the connection also shows in awaitLost.
                } finally {
                    isReading.complete(false)
                }
            }
            val losing = scope.launch {
                awaitLost()
                isReading.complete(false)
            }
            try {
                isReading.await()
            } finally {
                losing.cancel()
            }
        } catch (_: IOException) {
            false
        }
    } ?: false

    /** Returns when the connection is gone. */
    suspend fun awaitLost() {
        peripheral.state.first { it is State.Disconnected }
    }

    override suspend fun write(bytes: ByteArray) {
        val size = peripheral.maximumWriteValueLengthForType(WriteType.WithResponse).coerceIn(MIN_WRITE, MAX_WRITE)
        for (from in bytes.indices step size) {
            peripheral.write(TO_RADIO, bytes.copyOfRange(from, minOf(from + size, bytes.size)), WriteType.WithResponse)
        }
    }

    /** Ends the connection for good: a new one needs a new object. */
    suspend fun close() {
        drop()
        peripheral.close()
    }

    private suspend fun drop() {
        reading?.cancel()
        reading = null
        peripheral.disconnect()
    }

    companion object {
        private val SERVICE = Uuid.parse("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val TO_RADIO = characteristicOf(SERVICE, Uuid.parse("6e400002-b5a3-f393-e0a9-e50e24dcca9e"))
        private val FROM_RADIO = characteristicOf(SERVICE, Uuid.parse("6e400003-b5a3-f393-e0a9-e50e24dcca9e"))

        /** What the firmware asks for itself. */
        private const val MTU = 515
        private const val MIN_WRITE = 20
        private const val MAX_WRITE = 512

        private const val TRIES = 3
        private val BETWEEN_TRIES = 1.seconds

        /** The radio takes the code for 35 seconds. */
        private val PAIRING_TIME = 45.seconds

        /** The radios in reach that offer the same service. Other devices offer it too, so [RNode.setUp] asks which it is. */
        fun scan(): Flow<FoundRadio> =
            Scanner { filters { match { services = listOf(SERVICE) } } }
                .advertisements
                .map { FoundRadio(name = cleanRadioName(it.name), address = it.address, rssi = it.rssi) }
    }
}
