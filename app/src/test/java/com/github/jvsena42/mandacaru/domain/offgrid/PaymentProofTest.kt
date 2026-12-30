package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.RealPayment
import com.github.jvsena42.mandacaru.fakes.TestChain
import com.github.jvsena42.mandacaru.fakes.TestChain.doubleSha
import com.github.jvsena42.mandacaru.fakes.TestChain.pay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalStdlibApi::class)
class PaymentProofTest {

    private val script = RealPayment.SCRIPT.hexToByteArray()
    private val hash = scriptHashOf(script)
    private val stripped = StrippedTx.strip(RealPayment.RAW.hexToByteArray())!!
    private val path = RealPayment.MERKLE.map { it.hexToByteArray().reversedArray() }
    private val headers = RealPayment.HEADERS.map { it.hexToByteArray() }

    private fun proof(
        tx: ByteArray = stripped,
        position: Int = RealPayment.POSITION,
        path: List<ByteArray> = this.path,
        headers: List<ByteArray> = this.headers.take(1),
    ) = PaymentProof.encode(PaymentProof.Parts(tx, position, path, headers))!!

    /** A proof for [tx] as the only transaction of its block. */
    private fun alone(tx: ByteArray, headers: List<ByteArray>) = proof(tx, 0, emptyList(), headers)

    private fun check(bytes: ByteArray, scriptHash: ByteArray = hash, network: OffgridNetwork = OffgridNetwork.BITCOIN) =
        PaymentProof.check(bytes, scriptHash, network)

    // --- a real payment ---

    @Test
    fun `a real mainnet payment is proved with its id, amount and time`() {
        assertEquals(PaymentProof.Proved(RealPayment.TXID, RealPayment.SATS, 1, RealPayment.TIME), check(proof()))
        assertEquals(6, check(proof(headers = headers))!!.blocks)
    }

    @Test
    fun `a real proof fits four radio messages`() {
        assertTrue(TxChunker.split(proof(), TxChunker.MESH_MESSAGE_BYTES).size <= 4)
    }

    // --- what a liar can change ---

    @Test
    fun `no proof survives a change of any one byte`() {
        val good = proof(headers = headers.take(2))
        for (at in good.indices) {
            val bad = good.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertNull("byte $at", check(bad))
        }
    }

    @Test
    fun `no proof survives being cut short or made longer`() {
        val good = proof()
        for (size in good.indices) assertNull("size $size", check(good.copyOf(size)))
        assertNull(check(good + 0))
    }

    @Test
    fun `a payment to someone else proves nothing here`() {
        assertNull(check(proof(), scriptHash = scriptHashOf("0014".hexToByteArray() + ByteArray(20))))
    }

    @Test
    fun `a payment with a changed amount or address proves nothing`() {
        val at = stripped.toHexString().indexOf(RealPayment.SCRIPT) / 2
        val moreSats = stripped.copyOf().also { it[at - 5] = 1 }
        assertTrue(StrippedTx.outputs(moreSats)!!.any { it.sats > RealPayment.SATS && it.script.contentEquals(script) })
        assertNull(check(proof(tx = moreSats, headers = headers)))
        val mine = "0014".hexToByteArray() + ByteArray(20) { 7 }
        val toMe = stripped.copyOf().also { mine.copyInto(it, at) }
        assertNull(check(proof(tx = toMe), scriptHash = scriptHashOf(mine)))
    }

    @Test
    fun `a transaction in no block proves nothing, however the path is made up`() {
        val made = pay(script, 1_000)
        assertNull(check(proof(tx = made)))
        assertNull(check(alone(made, headers.take(1))))
    }

    @Test
    fun `a made up block with too little work is refused on mainnet`() {
        val made = pay(script, 1_000)
        val bytes = alone(made, TestChain.over(made, 1))

        assertNull(check(bytes))
        assertNull(check(bytes, network = OffgridNetwork.SIGNET))
        // The same bytes pass where such work is enough, so the work is what refused them above.
        assertEquals(1_000L, check(bytes, network = OffgridNetwork.REGTEST)!!.sats)
    }

    @Test
    fun `a header that names real work it does not have is refused`() {
        val made = pay(script, 1_000)
        assertNull(check(alone(made, listOf(TestChain.header(doubleSha(made), ByteArray(32), 0x170238da, nonce = 1)))))
    }

    @Test
    fun `odd ways to write the work are refused`() {
        val made = pay(script, 1_000)
        listOf(0, 0x20800001, 0x21000001, -1, 0x01000000, 0x00ffffff).forEach { bits ->
            val odd = TestChain.header(doubleSha(made), ByteArray(32), bits, nonce = 1)
            assertNull(bits.toString(16), check(alone(made, listOf(odd)), network = OffgridNetwork.REGTEST))
        }
    }

    @Test
    fun `a place inside the tree is not taken for a transaction`() {
        // 64 bytes that read as a whole transaction, so only the rule about that size stops them.
        val to = "6a0102".hexToByteArray()
        val short = pay(to, 1_000, inputScript = ByteArray(1))
        assertEquals(64, short.size)
        assertNotNull(StrippedTx.outputs(short))
        assertNull(check(alone(short, TestChain.over(short, 1)), scriptHashOf(to), OffgridNetwork.REGTEST))
        val longer = pay(to, 1_000, inputScript = ByteArray(2))
        assertNotNull(check(alone(longer, TestChain.over(longer, 1)), scriptHashOf(to), OffgridNetwork.REGTEST))
    }

    @Test
    fun `a transaction is not taken for a place inside the tree`() {
        // The payment's id is the first half of a transaction of 64 bytes, and only that one is in the block.
        val payment = (1L..100_000L).map { pay(script, it) }.first { doubleSha(it)[4] == 1.toByte() }
        val rest = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .put(ByteArray(9)).put(0).putInt(-1).put(1).putLong(1_000).put(4).put(ByteArray(4)).putInt(0).array()
        val carrier = doubleSha(payment) + rest
        assertEquals(1, StrippedTx.outputs(carrier)?.size)
        fun beside(other: ByteArray) = proof(payment, 0, listOf(other), TestChain.over(doubleSha(payment) + other, 1))
        assertNull(check(beside(rest), network = OffgridNetwork.REGTEST))
        // The same with a neighbour that is only a hash.
        assertNotNull(check(beside(ByteArray(32) { 7 }), network = OffgridNetwork.REGTEST))
    }

    // --- enough blocks for the amount ---

    @Test
    fun `larger payments need more blocks`() {
        for ((sats, needed) in listOf(4_999_999L to 1, 5_000_000L to 3, 99_999_999L to 3, 100_000_000L to 6)) {
            val tx = pay(script, sats)
            val chain = TestChain.over(tx, 6)
            assertEquals(needed, blocksNeeded(sats))
            for (count in 1..6) {
                val isProved = check(alone(tx, chain.take(count)), network = OffgridNetwork.REGTEST) != null
                assertEquals("$sats sats, $count blocks", count >= needed, isProved)
            }
        }
    }

    @Test
    fun `blocks that do not follow each other don't count`() {
        val tx = pay(script, 5_000_000)
        val chain = TestChain.over(tx, 3)
        assertNull(check(alone(tx, listOf(chain[0], chain[1], chain[1])), network = OffgridNetwork.REGTEST))
        assertNull(check(proof(headers = listOf(headers[0], headers[2]))))
    }

    @Test
    fun `two outputs to the same address count together`() {
        val tx = pay(script, 1_000, 2_000)
        assertEquals(3_000L, check(alone(tx, TestChain.over(tx, 1)), network = OffgridNetwork.REGTEST)!!.sats)
    }

    // --- reading transactions ---

    @Test
    fun `leaving out the witness gives the bytes the txid is made of`() {
        val raw = RealPayment.WITNESS_RAW.hexToByteArray()
        val bare = StrippedTx.strip(raw)!!
        assertEquals(RealPayment.WITNESS_TXID, doubleSha(bare).reversedArray().toHexString())
        assertTrue(bare.size < raw.size)
        assertNull("a witness left in is refused", StrippedTx.outputs(raw))
        assertArrayEquals("nothing to leave out", bare, StrippedTx.strip(bare))
        assertEquals(RealPayment.TXID, doubleSha(stripped).reversedArray().toHexString())
    }

    @Test
    fun `broken transactions are refused and never throw`() {
        val raw = RealPayment.WITNESS_RAW.hexToByteArray()
        for (size in raw.indices) assertNull("size $size", StrippedTx.strip(raw.copyOf(size)))
        assertNull(StrippedTx.strip(raw + 0))
        assertNull(StrippedTx.outputs("0100000000010000000000000000".hexToByteArray()))
        assertNull("a length far past the end", StrippedTx.outputs("01000000feffffff7f".hexToByteArray()))
    }
}
