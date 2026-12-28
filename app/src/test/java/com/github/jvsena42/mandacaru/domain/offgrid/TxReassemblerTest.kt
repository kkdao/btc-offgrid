package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.TxReassembler.DropReason
import com.github.jvsena42.mandacaru.domain.offgrid.TxReassembler.Outcome
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TxReassemblerTest {

    private var now = 0L
    private val reassembler = TxReassembler { now }

    private val rawTx = ByteArray(500) { (it * 7).toByte() }
    private val parts = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES)
    private val alice = mesh(0xA11CEL)
    private val bob = mesh(0xB0BL)

    private fun part(sessionId: Int, index: Int, count: Int, data: ByteArray) =
        OffgridMessage.TxPart(sessionId, index, count, data)

    private fun assertComplete(expected: ByteArray, outcome: Outcome) {
        assertTrue("expected Complete, got $outcome", outcome is Outcome.Complete)
        assertArrayEquals(expected, (outcome as Outcome.Complete).rawTx)
        assertEquals(TxChunker.sessionIdOf(expected), outcome.sessionId)
    }

    @Test
    fun `parts in order complete the transaction`() {
        assertEquals(3, parts.size)
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[0]))
        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(alice, parts[1]))
        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `a part naming another network drops the transaction, and the network comes out`() {
        val signet = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, network = OffgridNetwork.SIGNET.code)
        reassembler.accept(alice, signet[0])
        reassembler.accept(alice, signet[1])

        assertEquals(Outcome.Dropped(DropReason.MISMATCH), reassembler.accept(alice, parts[2]))

        signet.dropLast(1).forEach { reassembler.accept(bob, it) }
        val complete = reassembler.accept(bob, signet.last())
        assertComplete(rawTx, complete)
        assertEquals(OffgridNetwork.SIGNET.code, (complete as Outcome.Complete).network)
    }

    @Test
    fun `a completed transaction is let go`() {
        parts.forEach { reassembler.accept(alice, it) }

        // A repeat of its last part starts a new joining instead of completing again.
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `parts in any order complete the transaction`() {
        reassembler.accept(alice, parts[2])
        reassembler.accept(alice, parts[0])

        assertComplete(rawTx, reassembler.accept(alice, parts[1]))
    }

    @Test
    fun `a repeated part is ignored`() {
        reassembler.accept(alice, parts[0])

        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[0]))
        reassembler.accept(alice, parts[1])
        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `a different copy of a part already held drops the transaction`() {
        reassembler.accept(alice, parts[0])
        val forged = part(parts[0].sessionId, 0, 3, ByteArray(parts[0].data.size))

        assertEquals(Outcome.Dropped(DropReason.MISMATCH), reassembler.accept(alice, forged))
        // The session is gone: the remaining real parts no longer complete anything.
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[1]))
        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `a part claiming another part count drops the transaction`() {
        reassembler.accept(alice, parts[0])
        val other = part(parts[0].sessionId, 1, 4, parts[1].data)

        assertEquals(Outcome.Dropped(DropReason.MISMATCH), reassembler.accept(alice, other))
    }

    @Test
    fun `bytes that do not hash to the session id never come out`() {
        val damaged = parts[1].data.copyOf().also { it[10] = (it[10] + 1).toByte() }
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, part(parts[1].sessionId, 1, 3, damaged))

        assertEquals(Outcome.Dropped(DropReason.DAMAGED), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `a single part under a made up session id never comes out`() {
        val forged = part(sessionId = 12345, index = 0, count = 1, data = byteArrayOf(1, 2, 3))

        assertEquals(Outcome.Dropped(DropReason.DAMAGED), reassembler.accept(alice, forged))
    }

    @Test
    fun `malformed parts are refused and leave the session alone`() {
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])
        val id = parts[0].sessionId
        val bad = listOf(
            part(id, index = 0, count = 0, data = byteArrayOf(1)),
            part(id, index = 3, count = 3, data = byteArrayOf(1)),
            part(id, index = -1, count = 3, data = byteArrayOf(1)),
            part(id, index = 0, count = 33, data = byteArrayOf(1)),
            part(id, index = 2, count = 3, data = ByteArray(0)),
            part(id, index = 2, count = 3, data = ByteArray(224)),
        )

        bad.forEach { assertEquals(Outcome.Dropped(DropReason.BAD_PART), reassembler.accept(alice, it)) }
        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `more than 4096 bytes drops the transaction`() {
        // 19 parts of 223 bytes are 4237 bytes: the 19th crosses the limit.
        val outcomes = (0 until 19).map { index ->
            reassembler.accept(alice, part(sessionId = 7, index = index, count = 32, data = ByteArray(223) { index.toByte() }))
        }

        assertEquals(Outcome.Waiting(18, 32), outcomes[17])
        assertEquals(Outcome.Dropped(DropReason.TOO_LARGE), outcomes[18])
    }

    @Test
    fun `exactly 4096 bytes is accepted`() {
        val big = ByteArray(4096) { (it % 251).toByte() }
        val outcomes = TxChunker.split(big, OffgridCodec.MAX_MESSAGE_BYTES).map { reassembler.accept(alice, it) }

        assertComplete(big, outcomes.last())
    }

    @Test
    fun `a late part of one press does not end the next press being joined`() {
        val next = TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt = 1)
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, next[0])
        reassembler.accept(alice, next[1])

        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(alice, parts[1]))
        val complete = reassembler.accept(alice, next[2])
        assertComplete(rawTx, complete)
        assertEquals(1, (complete as Outcome.Complete).attempt)
    }

    @Test
    fun `a sender has two unfinished presses at a time and the oldest goes first`() {
        val second = ByteArray(300) { 3 }
        val secondParts = TxChunker.split(second, TxChunker.MESH_MESSAGE_BYTES)
        val third = TxChunker.split(ByteArray(300) { 4 }, TxChunker.MESH_MESSAGE_BYTES)
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])
        reassembler.accept(alice, secondParts[0])

        // Two held: the first is still there.
        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(alice, parts[1]))

        reassembler.accept(alice, third[0])

        // A third press left the second alone and pushed out the first.
        assertComplete(second, reassembler.accept(alice, secondParts[1]))
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `senders do not mix`() {
        val other = ByteArray(300) { 5 }
        val otherParts = TxChunker.split(other, TxChunker.MESH_MESSAGE_BYTES)
        reassembler.accept(alice, parts[0])
        reassembler.accept(bob, otherParts[0])
        reassembler.accept(alice, parts[1])

        assertComplete(other, reassembler.accept(bob, otherParts[1]))
        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `the same parts from another sender do not complete the first sender's transaction`() {
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])

        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(bob, parts[2]))
    }

    @Test
    fun `an unfinished transaction is dropped after five minutes`() {
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])
        now = TxReassembler.TIMEOUT_MS

        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `an unfinished transaction completes just inside five minutes`() {
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])
        now = TxReassembler.TIMEOUT_MS - 1

        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `only sixteen senders are held and the oldest goes first`() {
        reassembler.accept(alice, parts[0])
        reassembler.accept(alice, parts[1])
        (1..15).forEach { reassembler.accept(mesh(1000L) + it, parts[0]) }

        // Sixteen held: alice is still there.
        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(alice, parts[1]))

        reassembler.accept(mesh(2000L), parts[0])

        // A seventeenth sender pushed alice out.
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(alice, parts[2]))
    }

    @Test
    fun `sixteen joinings are held in all, two from each of eight senders, and the oldest goes first`() {
        val pressOf = { attempt: Int -> TxChunker.split(rawTx, TxChunker.MESH_MESSAGE_BYTES, attempt) }
        val first = pressOf(0)
        val second = pressOf(1)
        (1..8).forEach { sender ->
            reassembler.accept(mesh(sender.toLong()), first[0])
            reassembler.accept(mesh(sender.toLong()), second[0])
        }

        // A ninth sender pushes out the oldest joining of all: sender 1's first press.
        reassembler.accept(mesh(9L), first[0])

        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(mesh(1L), second[1]))
        assertEquals(Outcome.Waiting(1, 3), reassembler.accept(mesh(1L), first[1]))
        assertEquals(Outcome.Waiting(2, 3), reassembler.accept(mesh(2L), first[1]))
    }

    @Test
    fun `the caller's array is copied`() {
        val data = parts[0].data.copyOf()
        reassembler.accept(alice, part(parts[0].sessionId, 0, 3, data))
        data.fill(0)
        reassembler.accept(alice, parts[1])

        assertComplete(rawTx, reassembler.accept(alice, parts[2]))
    }
}
