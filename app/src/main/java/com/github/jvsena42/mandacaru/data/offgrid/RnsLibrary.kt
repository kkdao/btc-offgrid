package com.github.jvsena42.mandacaru.data.offgrid

import com.github.kkdao.btcoffgrid.rnslink.Exit
import com.github.kkdao.btcoffgrid.rnslink.Listener
import com.github.kkdao.btcoffgrid.rnslink.Port
import com.github.kkdao.btcoffgrid.rnslink.Rnslink
import com.github.kkdao.btcoffgrid.rnslink.Sender

/** The library built from the reticulum folder of this project, see its build.sh. */
class RnsLibrary : ReticulumLibrary {

    override fun newKey(): ByteArray = Rnslink.newIdentity()

    override fun sender(key: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit): ReticulumSender =
        RnsSender(Rnslink.newSender(key, Port { send(it) }, listener(events)).also { it.setResendMs(RESEND_MS) })

    override fun exit(key: ByteArray, stamp: ByteArray, events: ReticulumEvents, send: (ByteArray) -> Unit): ReticulumExit =
        RnsExit(Rnslink.newExit(key, stamp, Port { send(it) }, listener(events)).also { it.setResendMs(RESEND_MS) })

    private fun listener(events: ReticulumEvents) = object : Listener {
        override fun onExit(exit: String, key: String, info: ByteArray?, linkCost: Double, hops: Long) =
            events.onExit(exit, key, linkCost)

        override fun onMessage(from: String, key: String, data: ByteArray) = events.onMessage(from, key, data)

        override fun onLog(line: String) = events.onLog(line)
    }

    private class RnsSender(private val sender: Sender) : ReticulumSender {
        override val id: String = sender.id()

        override fun receive(packet: ByteArray) {
            sender.receive(packet)
        }

        override fun send(to: String, bytes: ByteArray, timeoutMs: Long) = resultOf(sender.send(to, bytes, timeoutMs))

        override fun remember(exit: KnownExit) {
            sender.remember(exit.key, exit.linkCost)
        }

        override fun cancelSend() = sender.cancelSend()

        override fun stop() = sender.stop()
    }

    private class RnsExit(private val exit: Exit) : ReticulumExit {
        override val id: String = exit.id()

        override fun receive(packet: ByteArray) {
            exit.receive(packet)
        }

        override fun send(to: String, bytes: ByteArray, timeoutMs: Long) = resultOf(exit.answer(to, bytes, timeoutMs))

        // The library says "not found yet" only by an error, and the caller asks again either way.
        override fun stamp(timeoutMs: Long): ByteArray? = runCatching { exit.stamp(timeoutMs) }.getOrNull()

        override fun announce() = exit.announce()

        override fun stop() = exit.stop()
    }

    companion object {
        /**
         * How long the library waits for the other side before a packet goes out again. The
         * largest message takes about 3.3 seconds in the air with the settings in
         * [RNodeSettings] and its confirmation about one more, and other radios take turns.
         */
        private const val RESEND_MS = 12_000L

        /** Anything the library adds later may have left: only what it names as not sent was not. */
        internal fun resultOf(code: Long): ReticulumSend = when (code) {
            Rnslink.Delivered -> ReticulumSend.DELIVERED
            Rnslink.NotSentNoLink -> ReticulumSend.NO_LINK
            Rnslink.NotSentUnknown -> ReticulumSend.UNKNOWN
            Rnslink.NotSentTooLarge -> ReticulumSend.TOO_LARGE
            else -> ReticulumSend.NOT_CONFIRMED
        }
    }
}
