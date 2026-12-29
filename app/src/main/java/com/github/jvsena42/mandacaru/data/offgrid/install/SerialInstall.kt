package com.github.jvsena42.mandacaru.data.offgrid.install

import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The serial line over a cable to a radio. */
interface SerialLine {
    suspend fun write(bytes: ByteArray)

    /** What came in, empty when nothing did within [timeout]. */
    suspend fun read(timeout: Duration): ByteArray
}

/**
 * Sends a [RadioImage] over a cable to a radio that waits in its bootloader, the way Nordic's
 * and Adafruit's own tool does. Each packet has a number and is sent again until the radio
 * asks for the next one.
 *
 * The first packet erases the firmware on the radio. The radio never says whether it took the
 * new one: it starts it, or stays in its bootloader.
 */
class SerialInstall(private val line: SerialLine, private val clock: TimeSource = TimeSource.Monotonic) {
    private var number = 0
    private val heard = ByteArrayOutputStream()

    /** [onErasing] runs right before the packet that erases the radio, [onPercent] as the firmware goes over. */
    suspend fun send(image: RadioImage, onErasing: () -> Unit, onPercent: (Int) -> Unit) {
        image.check()
        val size = image.firmware.size
        onErasing()
        send(words(START, FIRMWARE_ONLY, 0, 0, size))
        // The radio answers nothing while it erases.
        delay(PAGE_ERASE * (size / PAGE + 1))
        send(words(INIT) + image.init + ByteArray(INIT_PADDING))
        val packets = (size + PACKET - 1) / PACKET
        for (index in 0 until packets) {
            val from = index * PACKET
            send(words(DATA) + image.firmware.copyOfRange(from, minOf(from + PACKET, size)))
            onPercent((index + 1) * PERCENT / packets)
            // A page is full: the radio writes it and hears nothing meanwhile.
            if (index % PACKETS_IN_PAGE == 0) delay(PAGE_WRITE)
        }
        delay(PAGE_WRITE)
        send(words(STOP))
    }

    private suspend fun send(content: ByteArray) {
        number = (number + 1) % NUMBERS
        val next = (number + 1) % NUMBERS
        val packet = packet(number, content)
        repeat(TRIES) {
            line.write(packet)
            if (isAsking(next)) return
        }
        throw IOException("the radio stopped answering")
    }

    /** Waits for the radio to ask for packet [next]. An answer to an earlier packet is passed over. */
    private suspend fun isAsking(next: Int): Boolean {
        val start = clock.markNow()
        while (true) {
            val left = ANSWER_TIME - start.elapsedNow()
            if (!left.isPositive()) return false
            heard.write(line.read(left))
            if (takeAnswers().lastOrNull() == next) return true
        }
    }

    /** The numbers the radio asked for in what was heard so far; an answer still coming in is kept for later. */
    private fun takeAnswers(): List<Int> {
        val bytes = heard.toByteArray()
        val end = bytes.lastIndexOf(EDGE)
        if (end < 0) return emptyList()
        heard.reset()
        heard.write(bytes, end + 1, bytes.size - end - 1)
        return bytes.copyOfRange(0, end).split(EDGE).filter { it.size >= ANSWER_SIZE }.map { it[0].toInt() shr ASKED_AT and (NUMBERS - 1) }
    }

    companion object {
        private const val START = 3
        private const val INIT = 1
        private const val DATA = 4
        private const val STOP = 5
        private const val FIRMWARE_ONLY = 4
        private const val INIT_PADDING = 2
        private const val PACKET = 512
        private const val PAGE = 4096
        private const val PACKETS_IN_PAGE = PAGE / PACKET
        private const val PERCENT = 100
        private const val NUMBERS = 8
        private const val TRIES = 4
        private const val ANSWER_SIZE = 4
        private const val ASKED_AT = 3
        private const val WORD = 4
        private const val BYTE = 0xFF
        private const val BYTE_BITS = 8

        /** The packet carries a sum and wants an answer. */
        private const val FLAGS = 0xC0
        private const val KIND = 14
        private const val HALF_BYTE = 0x0F
        private const val HALF_BYTE_BITS = 4

        private const val EDGE = 0xC0.toByte()
        private const val ESCAPE = 0xDB.toByte()
        private const val ESCAPED_EDGE = 0xDC.toByte()
        private const val ESCAPED_ESCAPE = 0xDD.toByte()

        private val ANSWER_TIME = 2.seconds

        /** The longest a page of this chip takes. */
        private val PAGE_ERASE = 90.milliseconds
        private val PAGE_WRITE = 103.milliseconds

        internal fun words(vararg values: Int): ByteArray =
            ByteArray(values.size * WORD) { (values[it / WORD] ushr (it % WORD * BYTE_BITS)).toByte() }

        internal fun packet(number: Int, content: ByteArray): ByteArray {
            val first = number or ((number + 1) % NUMBERS shl ASKED_AT) or FLAGS
            val second = KIND or (content.size and HALF_BYTE shl HALF_BYTE_BITS)
            val third = content.size shr HALF_BYTE_BITS and BYTE
            val head = byteArrayOf(first.toByte(), second.toByte(), third.toByte(), (-(first + second + third)).toByte())
            val sum = RadioImage.crc16(head + content)
            val whole = head + content + byteArrayOf(sum.toByte(), (sum shr BYTE_BITS).toByte())
            val out = ByteArrayOutputStream(whole.size + 2)
            out.write(EDGE.toInt())
            whole.forEach {
                when (it) {
                    EDGE -> out.write(byteArrayOf(ESCAPE, ESCAPED_EDGE))
                    ESCAPE -> out.write(byteArrayOf(ESCAPE, ESCAPED_ESCAPE))
                    else -> out.write(it.toInt())
                }
            }
            out.write(EDGE.toInt())
            return out.toByteArray()
        }

        private fun ByteArray.split(edge: Byte): List<ByteArray> {
            val parts = mutableListOf<ByteArray>()
            var from = 0
            for (at in 0..size) {
                if (at == size || this[at] == edge) {
                    parts += copyOfRange(from, at)
                    from = at + 1
                }
            }
            return parts
        }
    }
}
