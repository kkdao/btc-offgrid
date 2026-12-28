package com.github.jvsena42.mandacaru.data.offgrid

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The Reticulum library itself on an Android phone, a sender and an exit with no radio in between. */
@RunWith(AndroidJUnit4::class)
class RnsLibraryTest {
    private class Heard(val from: String, val key: String, val bytes: ByteArray)

    private class Events : ReticulumEvents {
        val messages = LinkedBlockingQueue<Heard>()
        val exits = LinkedBlockingQueue<KnownExit>()
        override fun onExit(id: String, key: String, linkCost: Double) {
            exits.add(KnownExit(id, key, linkCost, 0))
        }
        override fun onMessage(from: String, key: String, bytes: ByteArray) {
            messages.add(Heard(from, key, bytes))
        }
        override fun onLog(line: String) = Unit
    }

    @Test
    fun anExitIsHeard_aMessageGoesToItAndItsAnswerComesBack() {
        val library = RnsLibrary()
        val air = Executors.newFixedThreadPool(2)
        val exitHeard = Events()
        val senderHeard = Events()
        lateinit var sender: ReticulumSender
        lateinit var exit: ReticulumExit
        exit = library.exit(library.newKey(), ByteArray(0), exitHeard) { packet -> air.execute { sender.receive(packet) } }
        sender = library.sender(library.newKey(), senderHeard) { packet -> air.execute { exit.receive(packet) } }
        try {
            assertEquals(ReticulumSend.UNKNOWN, sender.send(exit.id, byteArrayOf(1), SEND_MS))
            val started = System.nanoTime()
            assertNotNull(exit.stamp(STAMP_MS))
            Log.i("RnsLibraryTest", "proof of work after ${(System.nanoTime() - started) / 1_000_000_000} s")
            exit.announce()
            val known = senderHeard.exits.poll(WAIT_S, TimeUnit.SECONDS)
            assertEquals(exit.id, known!!.id)

            val question = ByteArray(233) { it.toByte() }
            assertEquals(ReticulumSend.DELIVERED, sender.send(known.id, question, SEND_MS))
            val first = exitHeard.messages.poll(WAIT_S, TimeUnit.SECONDS)
            assertNotNull(first)
            assertEquals(sender.id, first!!.from)
            assertArrayEquals(question, first.bytes)

            assertEquals(ReticulumSend.DELIVERED, exit.send(first.from, byteArrayOf(4, 2), SEND_MS))
            val answer = senderHeard.messages.poll(WAIT_S, TimeUnit.SECONDS)
            assertEquals(exit.id, answer!!.from)
            assertEquals(known.key, answer.key)
            assertArrayEquals(byteArrayOf(4, 2), answer.bytes)
        } finally {
            sender.stop()
            exit.stop()
            air.shutdownNow()
        }
    }

    @Test
    fun theKeyIsLockedWithAKeyOnlyThisPhoneHas() {
        val secret = ByteArray(64) { it.toByte() }
        val locked = PhoneSecretBox().lock(secret)
        assertFalse(String(locked, Charsets.ISO_8859_1).contains(String(secret.copyOf(8), Charsets.ISO_8859_1)))
        assertArrayEquals(secret, PhoneSecretBox().open(locked))
        assertNull(PhoneSecretBox().open(locked.also { it[20] = (it[20].toInt() xor 1).toByte() }))
    }

    private companion object {
        const val SEND_MS = 120_000L
        const val STAMP_MS = 600_000L
        const val WAIT_S = 10L
    }
}
