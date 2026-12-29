package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.fakes.FakeRNode
import com.github.jvsena42.mandacaru.fakes.FakeRNode.Companion.TURN_ON
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

@OptIn(ExperimentalCoroutinesApi::class)
class RNodeTest {

    private val settings = RNodeSettings.BY_REGION.getValue("PH_915")

    private val heard = mutableListOf<ByteArray>()

    private fun TestScope.start(radio: FakeRNode): RNode {
        val node = RNode(radio, onPacket = { heard += it })
        backgroundScope.launch { node.run() }
        return node
    }

    @Test
    fun `a radio says its board, firmware and battery`() = runTest {
        val radio = FakeRNode(mapOf(0x47 to byteArrayOf(0x44)))
        val node = start(radio)
        assertEquals(RNodeAbout(), node.about.value)
        node.askAbout()
        radio.say(0x27, 1, 62)
        testScheduler.runCurrent()
        assertEquals("T-Echo", node.about.value.model)
        assertEquals("1.85", node.about.value.firmware)
        assertEquals("62%", node.about.value.battery?.text())
        // Charging, then a state the firmware calls unknown, then a cut short message.
        radio.say(0x27, 2, 62)
        testScheduler.runCurrent()
        assertTrue(node.about.value.battery!!.isOnPower)
        for (said in listOf(byteArrayOf(0, 62), byteArrayOf(1), byteArrayOf(), byteArrayOf(1, 120))) {
            radio.say(0x27, 1, 50)
            testScheduler.runCurrent()
            assertEquals("50%", node.about.value.battery?.text())
            radio.say(0x27, *said)
            testScheduler.runCurrent()
            assertEquals(null, node.about.value.battery)
        }
    }

    @Test
    fun `a board that is not known, and no answer, show nothing`() = runTest {
        for (answer in listOf(byteArrayOf(0x7F), byteArrayOf(), null)) {
            val radio = FakeRNode(mapOf(0x47 to answer, 0x50 to null))
            val node = start(radio)
            node.askAbout()
            testScheduler.runCurrent()
            assertEquals(listOf(0x50, 0x47), radio.asked.map { it.command })
            assertEquals(null, node.about.value.model)
            assertEquals(null, node.about.value.firmware)
        }
    }

    @Test
    fun `a radio is turned off, set and turned on in that order`() = runTest {
        val radio = FakeRNode()
        val node = start(radio)
        assertEquals(RNodeSetup.Ready("1.85"), node.setUp(settings))
        assertTrue(node.isOn.value)
        assertEquals(listOf(0x08, 0x50, 0x06, 0x01, 0x02, 0x04, 0x05, 0x0C, 0x03, 0x06), radio.asked.map { it.command })
        assertEquals(916_500_000, ByteBuffer.wrap(radio.asked[3].payload).int)
        assertEquals(250_000, ByteBuffer.wrap(radio.asked[4].payload).int)
        assertEquals(listOf<Byte>(0, 11, 5, 22, 1), listOf(2, 5, 6, 8, 9).map { radio.asked[it].payload.single() })
    }

    @Test
    fun `the limit of a region goes to the radio, and is taken off again in one without`() = runTest {
        val radio = FakeRNode()
        val node = start(radio)
        assertTrue(node.setUp(RNodeSettings.BY_REGION.getValue("EU_868")) is RNodeSetup.Ready)
        assertTrue(node.setUp(settings) is RNodeSetup.Ready)
        // 10 percent in hundredths of a percent, then none.
        assertEquals(listOf(1000, 0), radio.asked.filter { it.command == 0x0C }.map { ByteBuffer.wrap(it.payload).short.toInt() })
    }

    @Test
    fun `a setting the radio did not take leaves it off`() = runTest {
        val wrong = mapOf(
            0x08 to byteArrayOf(1),
            0x01 to byteArrayOf(1, 2, 3, 4),
            0x02 to byteArrayOf(0, 0, 0, 1),
            0x04 to byteArrayOf(12),
            0x05 to byteArrayOf(8),
            0x0C to byteArrayOf(3, 1),
            0x03 to byteArrayOf(23),
            TURN_ON to byteArrayOf(0),
        )
        for ((command, answer) in wrong.toList() + wrong.map { it.key to null }) {
            val radio = FakeRNode(mapOf(command to answer))
            val node = start(radio)
            assertTrue("$command", node.setUp(settings) is RNodeSetup.Failed)
            assertFalse("$command", node.isOn.value)
            val turnedOn = radio.asked.any { it.command == 0x06 && it.payload[0] == 1.toByte() }
            assertEquals("$command", command == TURN_ON, turnedOn)
            assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { node.send(byteArrayOf(1)) } }
        }
    }

    @Test
    fun `a restart while it is being set up leaves it off`() = runTest {
        val radio = object : RNodePort {
            val inner = FakeRNode()
            override val incoming = inner.incoming
            override suspend fun write(bytes: ByteArray) {
                inner.write(bytes)
                if (inner.asked.last().command == 0x04) inner.say(0x55, 0xF8.toByte())
            }
        }
        val node = RNode(radio, onPacket = { heard += it })
        backgroundScope.launch { node.run() }
        assertEquals(RNodeSetup.Failed("the radio restarted"), node.setUp(settings))
        assertFalse(node.isOn.value)
    }

    @Test
    fun `a write Android never answers ends the set up`() = runTest {
        val stuck = FakeRNode().apply { isStuck = true }
        val result = RNode(stuck, onPacket = {}).setUp(RNodeSettings.BY_REGION.getValue("JP"))
        assertEquals(RNodeSetup.Failed("the radio did not take what was sent to it"), result)
    }

    @Test
    fun `less power than asked for is fine`() = runTest {
        assertTrue(start(FakeRNode(mapOf(0x03 to byteArrayOf(17)))).setUp(settings) is RNodeSetup.Ready)
    }

    @Test
    fun `packets go both ways only while the radio is on`() = runTest {
        val radio = FakeRNode()
        val node = start(radio)
        radio.say(0x00, 1)
        runCurrent()
        assertEquals(0, heard.size)

        node.setUp(settings)
        val packet = ByteArray(RNode.MAX_PACKET) { it.toByte() }
        node.send(packet)
        assertArrayEquals(packet, radio.asked.last().payload)
        radio.say(0x00, 1, 2, 3)
        runCurrent()
        assertArrayEquals(byteArrayOf(1, 2, 3), heard.single())
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { node.send(ByteArray(RNode.MAX_PACKET + 1)) } }
    }

    @Test
    fun `a radio that restarts, turns off or hangs up is off`() = runTest {
        val ends = listOf<(FakeRNode) -> Unit>(
            { it.say(0x55, 0xF8.toByte()) },
            { it.say(0x06, 0) },
            { it.hangUp() },
        )
        for (end in ends) {
            val radio = FakeRNode()
            val node = start(radio)
            node.setUp(settings)
            assertTrue(node.isOn.value)
            end(radio)
            runCurrent()
            assertFalse(node.isOn.value)
        }
    }
}
