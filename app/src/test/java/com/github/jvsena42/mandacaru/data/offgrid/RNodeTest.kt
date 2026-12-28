package com.github.jvsena42.mandacaru.data.offgrid

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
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

    /** A radio that keeps each setting and answers with it, as the firmware does, unless [answers] says otherwise. */
    private class FakeRadio(val answers: Map<Int, ByteArray?> = emptyMap()) : RNodePort {
        val asked = mutableListOf<KissFrame>()
        private val out = Channel<ByteArray>(Channel.UNLIMITED)
        private val decoder = Kiss.Decoder()
        override val incoming: Flow<ByteArray> = out.receiveAsFlow()

        fun say(command: Int, vararg payload: Byte) {
            out.trySend(Kiss.encode(command, payload))
        }

        fun hangUp() {
            out.close()
        }

        override suspend fun write(bytes: ByteArray) {
            for (frame in decoder.feed(bytes)) {
                asked += frame
                val key = if (frame.command == 0x06 && frame.payload[0] == 1.toByte()) TURN_ON else frame.command
                val answer = if (key in answers) answers[key] else usual(frame)
                if (answer != null) say(frame.command, *answer)
            }
        }

        private fun usual(frame: KissFrame): ByteArray? = when (frame.command) {
            0x00 -> null
            0x08 -> byteArrayOf(0x46)
            0x50 -> byteArrayOf(1, 85)
            else -> frame.payload
        }
    }

    private val heard = mutableListOf<ByteArray>()

    private fun TestScope.start(radio: FakeRadio): RNode {
        val node = RNode(radio, onPacket = { heard += it })
        backgroundScope.launch { node.run() }
        return node
    }

    @Test
    fun `a radio is turned off, set and turned on in that order`() = runTest {
        val radio = FakeRadio()
        val node = start(radio)
        assertEquals(RNodeSetup.Ready("1.85"), node.setUp(settings))
        assertTrue(node.isOn.value)
        assertEquals(listOf(0x08, 0x50, 0x06, 0x01, 0x02, 0x04, 0x05, 0x03, 0x06), radio.asked.map { it.command })
        assertEquals(916_500_000, ByteBuffer.wrap(radio.asked[3].payload).int)
        assertEquals(250_000, ByteBuffer.wrap(radio.asked[4].payload).int)
        assertEquals(listOf<Byte>(0, 11, 5, 22, 1), listOf(2, 5, 6, 7, 8).map { radio.asked[it].payload.single() })
    }

    @Test
    fun `a setting the radio did not take leaves it off`() = runTest {
        val wrong = mapOf(
            0x08 to byteArrayOf(1),
            0x01 to byteArrayOf(1, 2, 3, 4),
            0x02 to byteArrayOf(0, 0, 0, 1),
            0x04 to byteArrayOf(12),
            0x05 to byteArrayOf(8),
            0x03 to byteArrayOf(23),
            TURN_ON to byteArrayOf(0),
        )
        for ((command, answer) in wrong.toList() + wrong.map { it.key to null }) {
            val radio = FakeRadio(mapOf(command to answer))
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
            val inner = FakeRadio()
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
    fun `less power than asked for is fine`() = runTest {
        assertTrue(start(FakeRadio(mapOf(0x03 to byteArrayOf(17)))).setUp(settings) is RNodeSetup.Ready)
    }

    @Test
    fun `packets go both ways only while the radio is on`() = runTest {
        val radio = FakeRadio()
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
        val ends = listOf<(FakeRadio) -> Unit>(
            { it.say(0x55, 0xF8.toByte()) },
            { it.say(0x06, 0) },
            { it.hangUp() },
        )
        for (end in ends) {
            val radio = FakeRadio()
            val node = start(radio)
            node.setUp(settings)
            assertTrue(node.isOn.value)
            end(radio)
            runCurrent()
            assertFalse(node.isOn.value)
        }
    }

    private companion object {
        /** Stands for the radio state command with "on" in it. */
        const val TURN_ON = 0x106
    }
}
