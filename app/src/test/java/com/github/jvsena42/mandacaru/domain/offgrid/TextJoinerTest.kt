package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextJoinerTest {
    private var now = 0L

    /** "Whole" once it holds 6 bytes, so a transaction can be sent in pieces. */
    private val joiner = TextJoiner({ now }) { it.size == 6 }

    @Test
    fun `a transaction in pieces is joined once it is whole, with its network`() {
        assertEquals(TextJoiner.Outcome.Started(OffgridNetwork.SIGNET), joiner.accept(mesh(1), "Signet 0102"))
        assertEquals(TextJoiner.Outcome.Waiting, joiner.accept(mesh(1), "03 04"))
        val done = joiner.accept(mesh(1), "0506") as TextJoiner.Outcome.Complete
        assertEquals(OffgridNetwork.SIGNET, done.network)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), done.rawTx)
        // Done: the next piece starts nothing.
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.START_WITH_NETWORK), joiner.accept(mesh(1), "0102"))
    }

    @Test
    fun `hex with no network word is never taken`() {
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.START_WITH_NETWORK), joiner.accept(mesh(1), "010203040506"))
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.START_WITH_NETWORK), joiner.accept(mesh(1), "hello"))
    }

    @Test
    fun `senders are joined apart, and an old start expires`() {
        joiner.accept(mesh(1), "bitcoin 0102")
        joiner.accept(mesh(2), "signet 0a0b")
        val done = joiner.accept(mesh(1), "03040506") as TextJoiner.Outcome.Complete
        assertEquals(OffgridNetwork.BITCOIN, done.network)
        now += TextJoiner.KEEP_MS
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.START_WITH_NETWORK), joiner.accept(mesh(2), "0c0d0e0f"))
    }

    @Test
    fun `text that is not hex, or too long, drops the transaction`() {
        joiner.accept(mesh(1), "signet 0102")
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.START_WITH_NETWORK), joiner.accept(mesh(1), "thanks!"))
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.ONLY_HEX), joiner.accept(mesh(1), "signet zz"))
        val never = TextJoiner({ now }) { false }
        never.accept(mesh(1), "signet " + "00".repeat(TxChunker.MAX_TX_BYTES))
        assertEquals(TextJoiner.Outcome.Refused(TextJoiner.TOO_LONG), never.accept(mesh(1), "00"))
    }
}
