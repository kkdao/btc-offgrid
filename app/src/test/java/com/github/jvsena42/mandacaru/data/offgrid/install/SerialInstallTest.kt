package com.github.jvsena42.mandacaru.data.offgrid.install

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.time.Duration

/** A firmware of [size] bytes with the init packet that belongs to it. */
internal fun imageOf(size: Int = 10_000): RadioImage {
    val firmware = Random(1).nextBytes(size)
    // Both bytes that must be written another way inside a packet.
    firmware[0] = 0xC0.toByte()
    firmware[1] = 0xDB.toByte()
    val sum = RadioImage.crc16(firmware)
    return RadioImage(firmware, ByteArray(12) + byteArrayOf(sum.toByte(), (sum shr 8).toByte()))
}

/** A radio in its bootloader. It reads what the cable brings the way Nordic's code does, and asks for the next packet. */
internal class FakeBootloader : SerialLine {
    private val coming = ByteArrayOutputStream()
    private var asked = 1
    private val answers = ArrayDeque<ByteArray>()
    val firmware = ByteArrayOutputStream()
    var init: ByteArray? = null
    var size: Int? = null
    var isStopped = false
    var packets = 0

    /** Packets, counted from 1, that never arrive, and answers that never do. */
    var lostPackets = emptySet<Int>()
    var lostAnswers = emptySet<Int>()

    /** From this packet on nothing answers. */
    var silentFrom = Int.MAX_VALUE

    override suspend fun write(bytes: ByteArray) {
        packets++
        if (packets in lostPackets || packets >= silentFrom) return
        assertEquals(0xC0.toByte(), bytes.first())
        assertEquals(0xC0.toByte(), bytes.last())
        take(unescaped(bytes.copyOfRange(1, bytes.size - 1)))
        if (packets !in lostAnswers) answers.addLast(byteArrayOf(0xC0.toByte(), (asked shl 3).toByte(), 0, 0, 0, 0xC0.toByte()))
    }

    private fun unescaped(bytes: ByteArray): ByteArray {
        coming.reset()
        var at = 0
        while (at < bytes.size) {
            assertTrue("an edge inside a packet", bytes[at] != 0xC0.toByte())
            if (bytes[at] == 0xDB.toByte()) {
                at++
                coming.write(if (bytes[at] == 0xDC.toByte()) 0xC0 else 0xDB)
            } else {
                coming.write(bytes[at].toInt())
            }
            at++
        }
        return coming.toByteArray()
    }

    private fun take(packet: ByteArray) {
        val head = packet.take(4).map { it.toInt() and 0xFF }
        assertEquals("the head's own sum", 0, head.sum() and 0xFF)
        val content = packet.copyOfRange(4, packet.size - 2)
        assertEquals(content.size, (head[1] shr 4) or (head[2] shl 4))
        val sum = RadioImage.crc16(packet.copyOfRange(0, packet.size - 2))
        assertEquals(sum, (packet[packet.size - 2].toInt() and 0xFF) or ((packet.last().toInt() and 0xFF) shl 8))
        if (head[0] and 7 != asked) return
        asked = (asked + 1) % 8
        val rest = content.copyOfRange(4, content.size)
        when (content[0].toInt()) {
            3 -> size = (0..3).sumOf { (rest[12 + it].toInt() and 0xFF) shl (8 * it) }
            1 -> init = rest.copyOf(rest.size - 2)
            4 -> firmware.write(rest)
            5 -> isStopped = true
        }
    }

    override suspend fun read(timeout: Duration): ByteArray = answers.removeFirstOrNull() ?: ByteArray(0).also { delay(timeout) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SerialInstallTest {

    private fun assertTaken(image: RadioImage, radio: FakeBootloader) {
        assertEquals(image.firmware.size, radio.size)
        assertArrayEquals(image.init, radio.init)
        assertArrayEquals(image.firmware, radio.firmware.toByteArray())
        assertTrue(radio.isStopped)
    }

    @Test
    fun `the whole firmware arrives, and the user is told how far it is`() = runTest {
        val radio = FakeBootloader()
        val image = imageOf()
        val told = mutableListOf<Int>()
        SerialInstall(radio, testTimeSource).send(image, onErasing = { assertEquals(0, radio.packets) }, onPercent = told::add)
        assertTaken(image, radio)
        assertEquals(told.sorted(), told)
        assertEquals(100, told.last())
    }

    @Test
    fun `a lost packet and a lost answer are made up for`() = runTest {
        val radio = FakeBootloader().apply {
            lostPackets = setOf(1, 6)
            lostAnswers = setOf(4, 9)
        }
        val image = imageOf()
        SerialInstall(radio, testTimeSource).send(image, onErasing = {}, onPercent = {})
        assertTaken(image, radio)
    }

    @Test
    fun `a radio that stops answering ends the install with an error`() = runTest {
        val radio = FakeBootloader().apply { silentFrom = 5 }
        val error = runCatching { SerialInstall(radio, testTimeSource).send(imageOf(), onErasing = {}, onPercent = {}) }.exceptionOrNull()
        assertEquals("the radio stopped answering", error?.message)
        assertEquals("tried a few times", 8, radio.packets)
        assertEquals(false, radio.isStopped)
    }

    @Test
    fun `a damaged firmware is refused before the radio hears anything`() = runTest {
        val image = imageOf().let { RadioImage(it.firmware.also { bytes -> bytes[500] = (bytes[500] + 1).toByte() }, it.init) }
        val radio = FakeBootloader()
        var isErased = false
        val error = runCatching { SerialInstall(radio, testTimeSource).send(image, onErasing = { isErased = true }, onPercent = {}) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(0, radio.packets)
        assertEquals(false, isErased)
    }

    @Test
    fun `the packet is the one Nordic's tool makes`() {
        // Worked out apart from this code, with the formulas of adafruit-nrfutil: the first packet of an install.
        val packet = SerialInstall.packet(1, SerialInstall.words(3, 4, 0, 0, 253_648))
        assertEquals(NRFUTIL_START, packet.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `the sum is the one of the standard`() {
        assertEquals(0x29B1, RadioImage.crc16("123456789".toByteArray()))
    }

    @Test
    fun `the firmware in the app is whole and for a T-Echo only`() {
        val folder = File("src/main/assets")
        val image = RadioImage(File(folder, RadioImage.FIRMWARE_FILE).readBytes(), File(folder, RadioImage.INIT_FILE).readBytes())
        image.check()
        // Nordic's number for the chip, and the one version of its Bluetooth part that a T-Echo has.
        assertEquals(listOf<Byte>(0x52, 0), image.init.take(2))
        assertEquals(listOf<Byte>(1, 0, 0xB6.toByte(), 0), image.init.slice(8..11))
        assertThrows(IOException::class.java) { RadioImage(image.firmware.copyOf(1000), image.init).check() }
        assertThrows(IOException::class.java) { RadioImage(ByteArray(0), image.init).check() }
    }

    private companion object {
        const val NRFUTIL_START = "c0d14e01e003000000040000000000000000000000d0de0300ae2cc0"
    }
}
