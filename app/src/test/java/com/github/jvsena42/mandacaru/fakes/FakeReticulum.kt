package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.data.offgrid.KnownExit
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumEvents
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumExit
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumLibrary
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumNode
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumSend
import com.github.jvsena42.mandacaru.data.offgrid.ReticulumSender
import com.github.jvsena42.mandacaru.data.offgrid.SecretBox

/** The Reticulum library without a network: it records what it was asked, and [onSend] says how a send ends. */
class FakeReticulum : ReticulumLibrary {
    val senders = mutableListOf<Sender>()
    val exits = mutableListOf<Exit>()
    var keysMade = 0
    var onSend: () -> ReticulumSend = { ReticulumSend.DELIVERED }
    var onCancel: () -> Unit = {}

    var onAnnounce: () -> Unit = {}

    /** Called while a node is being made. */
    var onMake: () -> Unit = {}

    /** The time the last send was given. */
    var timeoutMs = 0L

    /** What an exit finds when it is asked for its proof of work, null while it searches. */
    var found: ByteArray? = null

    override fun newKey(): ByteArray = ByteArray(64) { (it + keysMade).toByte() }.also { keysMade++ }

    override fun sender(key: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit) = Sender(key, events, send).also { senders += it; onMake() }

    override fun exit(key: ByteArray, stamp: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit) =
        Exit(key, stamp, events, send).also { exits += it; onMake() }

    abstract inner class Node(val key: ByteArray, val events: ReticulumEvents, val transmit: (ByteArray) -> Unit) : ReticulumNode {
        val received = mutableListOf<ByteArray>()
        val sent = mutableListOf<Pair<String, ByteArray>>()
        var isStopped = false
            private set

        override fun receive(packet: ByteArray) {
            received += packet
        }

        override fun send(to: String, bytes: ByteArray, timeoutMs: Long): ReticulumSend {
            sent += to to bytes
            this@FakeReticulum.timeoutMs = timeoutMs
            return onSend()
        }

        override fun stop() {
            isStopped = true
        }
    }

    inner class Sender(key: ByteArray, events: ReticulumEvents, transmit: (ByteArray) -> Unit) : Node(key, events, transmit), ReticulumSender {
        override val id = SENDER_ID
        val remembered = mutableListOf<KnownExit>()

        override fun remember(exit: KnownExit) {
            remembered += exit
        }

        override fun cancelSend() = onCancel()
    }

    inner class Exit(key: ByteArray, val keptStamp: ByteArray, events: ReticulumEvents, transmit: (ByteArray) -> Unit) :
        Node(key, events, transmit), ReticulumExit {
        override val id = EXIT_ID
        var announces = 0

        override fun stamp(timeoutMs: Long): ByteArray? = keptStamp.takeIf { it.isNotEmpty() } ?: found

        override fun announce() {
            announces++
            onAnnounce()
            transmit(byteArrayOf(ANNOUNCE))
        }
    }

    companion object {
        const val SENDER_ID = "5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e"
        const val EXIT_ID = "e817e817e817e817e817e817e817e817"
        const val ANNOUNCE: Byte = 0x51
    }
}

/** Turns every byte over, and forgets how when [isLost]. */
class FakeSecretBox : SecretBox {
    var isLost = false

    override fun lock(secret: ByteArray): ByteArray {
        isLost = false
        return turned(secret)
    }

    override fun open(locked: ByteArray): ByteArray? = if (isLost) null else turned(locked)

    private fun turned(bytes: ByteArray) = ByteArray(bytes.size) { (bytes[it].toInt() xor 0xFF).toByte() }
}
