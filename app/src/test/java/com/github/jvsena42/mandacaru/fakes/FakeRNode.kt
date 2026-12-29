package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.data.offgrid.Kiss
import com.github.jvsena42.mandacaru.data.offgrid.KissFrame
import com.github.jvsena42.mandacaru.data.offgrid.RNodeConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.IOException

/**
 * A radio with the RNode firmware that keeps each setting and answers with it, as the firmware
 * does, unless [answers] says otherwise. With [isThere] false no connection to it opens.
 */
class FakeRNode(var answers: Map<Int, ByteArray?> = emptyMap(), private val isThere: Boolean = true) : RNodeConnection {
    val asked = mutableListOf<KissFrame>()
    private val out = Channel<ByteArray>(Channel.UNLIMITED)
    private val decoder = Kiss.Decoder()
    private val lost = CompletableDeferred<Unit>()

    /** Whether a write gets no answer any more. */
    var isStuck = false
    var isClosed = false
        private set

    override val incoming: Flow<ByteArray> = out.receiveAsFlow()

    /** The packets it was given to send. */
    val packets: List<ByteArray> get() = asked.filter { it.command == DATA }.map { it.payload }

    /** Whether it was last told to be on. */
    val isOn: Boolean get() = asked.lastOrNull { it.command == STATE }?.payload?.single() == ON

    fun say(command: Int, vararg payload: Byte) {
        out.trySend(Kiss.encode(command, payload))
    }

    fun hangUp() {
        out.close()
        lost.complete(Unit)
    }

    override suspend fun open() {
        if (!isThere) throw IOException("the radio did not connect")
    }

    override suspend fun awaitLost() = lost.await()

    override suspend fun close() {
        isClosed = true
    }

    override suspend fun write(bytes: ByteArray) {
        if (isStuck) awaitCancellation()
        for (frame in decoder.feed(bytes)) {
            asked += frame
            val key = if (frame.command == STATE && frame.payload[0] == ON) TURN_ON else frame.command
            val answer = if (key in answers) answers[key] else usual(frame)
            if (answer != null) say(frame.command, *answer)
        }
    }

    private fun usual(frame: KissFrame): ByteArray? = when (frame.command) {
        DATA -> null
        0x08 -> byteArrayOf(0x46)
        0x50 -> byteArrayOf(1, 85)
        else -> frame.payload
    }

    companion object {
        /** Stands for the radio state command with "on" in it. */
        const val TURN_ON = 0x106
        private const val DATA = 0x00
        private const val STATE = 0x06
        private const val ON: Byte = 1
    }
}
