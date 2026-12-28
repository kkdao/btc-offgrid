package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class StampsTest {

    private val exit = mesh(0xE817L)
    private val alice = mesh(0xA11CEL)
    private val ask = OffgridMessage.StatusAsk(7)

    /** Both phones' clock, in milliseconds. */
    private var now = NOW_MS
    private val stamper = Stamper(BITS, { now }, EmptyCoroutineContext)

    private fun gate(own: RadioId? = exit, maxUsed: Int = StampGate.MAX_USED) = StampGate({ own }, { now }, BITS, maxUsed)

    @Test
    fun `zero bits are counted from the first bit of the hash`() {
        fun hash(vararg first: Int) = ByteArray(Stamps.HASH_BYTES).also { bytes -> first.forEachIndexed { i, v -> bytes[i] = v.toByte() } }

        assertEquals(0, Stamps.zeroBits(hash(0x80)))
        assertEquals(1, Stamps.zeroBits(hash(0x7F)))
        assertEquals(7, Stamps.zeroBits(hash(0x01)))
        assertEquals(8, Stamps.zeroBits(hash(0x00, 0xFF)))
        assertEquals(20, Stamps.zeroBits(hash(0x00, 0x00, 0x0F)))
        assertEquals(19, Stamps.zeroBits(hash(0x00, 0x00, 0x10)))
        assertEquals(256, Stamps.zeroBits(hash()))
    }

    @Test
    fun `a stamp made for an ask is taken`() = runTest {
        val message = stamper.stamp(exit, alice, ask)

        assertEquals(NOW_MS / 1000, message.stamp.time)
        assertTrue(Stamps.zeroBits(Stamps.work(exit, alice, message)) >= BITS)
        assertTrue(gate().admits(alice, message))
    }

    @Test
    fun `the app's own stamp has twenty zero bits and is taken by the app's own gate`() = runTest {
        val message = Stamper(nowMs = { now }).stamp(exit, alice, ask)

        assertEquals(20, Stamps.BITS)
        assertTrue(Stamps.zeroBits(Stamps.work(exit, alice, message)) >= 20)
        assertTrue(StampGate({ exit }, { now }).admits(alice, message))
    }

    /** The numbers were worked out apart from the app, so phones that already make stamps keep agreeing. */
    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun `a stamp covers the ids of both radios as whole bytes, the same on every version`() = runTest {
        val time = NOW_MS / 1000
        val phone = checkNotNull(RadioId.reticulum("0123456789abcdef0123456789abcdef"))
        val exitPhone = checkNotNull(RadioId.reticulum("00112233445566778899aabbccddeeff"))

        assertEquals("f84c812f6c85fa464bc2d57309c59f36105b3d1517fcdf76a84373caaaaef4fa", Stamps.seed(exit, alice, ask, time).toHexString())
        assertEquals(952128, Stamper(nowMs = { now }).stamp(exit, alice, ask).stamp.nonce)
        assertEquals("045f706a1584bc574e7cf09cb53ef2bef9babcafbb293a1be5a9993f8206c886", Stamps.seed(exitPhone, phone, ask, time).toHexString())
    }

    @Test
    fun `a stamp with too little work is not taken`() = runTest {
        val easy = Stamper(bits = 0, nowMs = { now }, context = EmptyCoroutineContext).stamp(exit, alice, ask)

        assertTrue("the first number tried is no stamp at $BITS bits", Stamps.zeroBits(Stamps.work(exit, alice, easy)) < BITS)
        assertFalse(gate().admits(alice, easy))
    }

    @Test
    fun `a stamp for another exit is not taken`() = runTest {
        val message = stamper.stamp(exit + 1, alice, ask)

        assertFalse(gate().admits(alice, message))
        assertTrue("it is a good stamp for the exit it was made for", gate(own = exit + 1).admits(alice, message))
    }

    @Test
    fun `a stamp made by another radio is not taken`() = runTest {
        val message = stamper.stamp(exit, alice + 1, ask)

        assertFalse(gate().admits(alice, message))
        assertTrue("it is a good stamp from the radio that made it", gate().admits(alice + 1, message))
    }

    @Test
    fun `a stamp moved to another ask is not taken`() = runTest {
        val stamp = stamper.stamp(exit, alice, ask).stamp
        val txid = ByteArray(OffgridCodec.TXID_BYTES) { 1 }
        val others = listOf(
            OffgridMessage.StatusAsk(ask.attempt + 1),
            OffgridMessage.Ask(0, ask.attempt, OffgridNetwork.BITCOIN.code),
            OffgridMessage.Open(0, 1, ask.attempt, OffgridNetwork.BITCOIN.code),
            OffgridMessage.ConfirmAsk(ask.attempt, OffgridNetwork.BITCOIN.code, txid),
        )

        val gate = gate()
        others.forEach { assertFalse("$it", gate.admits(alice, OffgridMessage.Stamped(it, stamp))) }
        assertTrue("and it still counts for its own ask", gate.admits(alice, OffgridMessage.Stamped(ask, stamp)))
    }

    @Test
    fun `every field of an opening is under its stamp`() = runTest {
        val opening = OffgridMessage.Open(sessionId = 5, count = 2, attempt = 9, network = OffgridNetwork.BITCOIN.code)
        val stamp = stamper.stamp(exit, alice, opening).stamp
        val changed = listOf(
            OffgridMessage.Open(6, 2, 9, OffgridNetwork.BITCOIN.code),
            OffgridMessage.Open(5, 3, 9, OffgridNetwork.BITCOIN.code),
            OffgridMessage.Open(5, 2, 10, OffgridNetwork.BITCOIN.code),
            OffgridMessage.Open(5, 2, 9, OffgridNetwork.SIGNET.code),
        )

        val gate = gate()
        changed.forEach { assertFalse(gate.admits(alice, OffgridMessage.Stamped(it, stamp))) }
        assertTrue(gate.admits(alice, OffgridMessage.Stamped(opening, stamp)))
    }

    @Test
    fun `a stamp with its time or number changed is not taken`() = runTest {
        val message = stamper.stamp(exit, alice, ask)
        val later = OffgridMessage.Stamped(ask, OffgridMessage.Stamp(message.stamp.time + 1, message.stamp.nonce))
        val other = OffgridMessage.Stamped(ask, OffgridMessage.Stamp(message.stamp.time, message.stamp.nonce + 1))

        val gate = gate()
        assertFalse(gate.admits(alice, later))
        assertFalse(gate.admits(alice, other))
        assertTrue(gate.admits(alice, message))
    }

    @Test
    fun `a stamp is taken once`() = runTest {
        val message = stamper.stamp(exit, alice, ask)
        val gate = gate()

        assertTrue(gate.admits(alice, message))
        repeat(5) { assertFalse(gate.admits(alice, message)) }
    }

    @Test
    fun `a stamp counts for a day either side of the exit's clock, and no longer`() = runTest {
        val message = stamper.stamp(exit, alice, ask)

        now = NOW_MS + DAY_MS
        assertTrue("a day old", gate().admits(alice, message))
        now = NOW_MS + DAY_MS + 1000
        assertFalse("a day and a second old", gate().admits(alice, message))
        now = NOW_MS - DAY_MS
        assertTrue("a day ahead", gate().admits(alice, message))
        now = NOW_MS - DAY_MS - 1000
        assertFalse("a day and a second ahead", gate().admits(alice, message))
    }

    @Test
    fun `a stamp refused for its time was not used up`() = runTest {
        val message = stamper.stamp(exit, alice, ask)
        val gate = gate()

        now = NOW_MS + 2 * DAY_MS
        assertFalse(gate.admits(alice, message))
        now = NOW_MS
        assertTrue(gate.admits(alice, message))
    }

    @Test
    fun `while no radio is connected nothing is taken`() = runTest {
        assertFalse(gate(own = null).admits(alice, stamper.stamp(exit, alice, ask)))
    }

    @Test
    fun `the exit's log says why a stamp was not taken`() = runTest {
        val log = RadioLog(nowMs = { 0L })
        val message = stamper.stamp(exit, alice, ask)
        fun logging(own: RadioId? = exit) = StampGate({ own }, { now }, BITS, log = log)

        logging(own = null).admits(alice, message)
        logging().admits(alice, OffgridMessage.Stamped(ask, OffgridMessage.Stamp(message.stamp.time, message.stamp.nonce + 1)))
        logging().also { it.admits(alice, message) }.admits(alice, message)
        now += 2 * DAY_MS
        logging().admits(alice, message)

        assertEquals(
            listOf(
                "Exit: ignored an ask from !000a11ce, this radio's own number is not known yet",
                "Exit: ignored an ask from !000a11ce, its stamp is not valid",
                "Exit: ignored an ask from !000a11ce, its stamp was used before",
                "Exit: ignored an ask from !000a11ce, its stamp is more than a day from this phone's clock. " +
                    "Check the date and time on both phones",
            ),
            log.lines.value.map { it.substringAfter(" ") },
        )
    }

    @Test
    fun `a full used list forgets its oldest stamp only`() = runTest {
        val stamps = List(3) { stamper.stamp(exit, alice, OffgridMessage.StatusAsk(it)) }
        val gate = gate(maxUsed = 2)

        stamps.forEach { assertTrue(gate.admits(alice, it)) }

        assertFalse("the newest is remembered", gate.admits(alice, stamps[2]))
        assertFalse("and the one before", gate.admits(alice, stamps[1]))
        assertTrue("the oldest was dropped to make room", gate.admits(alice, stamps[0]))
    }

    @Test
    fun `a used stamp whose day has passed leaves the list, so it never pushes out one that still counts`() = runTest {
        val hour = DAY_MS / 24
        // Taken first, with a time 23 hours ahead: it counts for a long while yet.
        now = NOW_MS + 23 * hour
        val lasting = stamper.stamp(exit, alice, OffgridMessage.StatusAsk(1))
        // Taken second, with a time 23 hours back: it stops counting in an hour.
        now = NOW_MS - 23 * hour
        val ending = stamper.stamp(exit, alice, OffgridMessage.StatusAsk(2))
        now = NOW_MS
        val gate = gate(maxUsed = 2)
        assertTrue(gate.admits(alice, lasting))
        assertTrue(gate.admits(alice, ending))

        now = NOW_MS + 2 * hour
        assertTrue(gate.admits(alice, stamper.stamp(exit, alice, OffgridMessage.StatusAsk(3))))

        assertFalse("its time refuses the one that ended", gate.admits(alice, ending))
        assertFalse("the one that still counts is still remembered", gate.admits(alice, lasting))
    }

    @Test
    fun `the search for a stamp stops when its caller is cancelled`() = runBlocking {
        // No hash has 256 zero bits, so this search never ends by itself.
        val endless = Stamper(bits = 256, context = Dispatchers.Default)
        val job = launch { endless.stamp(exit, alice, ask) }
        delay(50)

        withTimeout(5_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
    }

    private companion object {
        /** Easy enough for a test, hard enough that a wrong stamp does not pass by luck. */
        const val BITS = 12
        const val NOW_MS = 1_800_000_000_000L
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
