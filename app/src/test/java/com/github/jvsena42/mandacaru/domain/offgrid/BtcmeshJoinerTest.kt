package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BtcmeshJoinerTest {
    private val joiner = BtcmeshJoiner { 0L }

    @Test
    fun `parts in any order are joined in their own order`() {
        assertEquals(BtcmeshJoiner.Outcome.Part("s1", 2, 3), joiner.accept(7, "BTC_TX|s1|2/3|0304"))
        assertEquals(BtcmeshJoiner.Outcome.Part("s1", 1, 3), joiner.accept(7, "BTC_TX|s1|1/3|0102"))
        val done = joiner.accept(7, "BTC_TX|s1|3/3|0506") as BtcmeshJoiner.Outcome.Complete
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), done.rawTx)
        assertEquals("s1", done.session)
    }

    @Test
    fun `answers use btcmesh's own words`() {
        assertEquals("BTC_CHUNK_ACK|s1|1|OK|REQUEST_CHUNK|2", BtcmeshJoiner.chunkAck("s1", 1, 3))
        assertEquals("BTC_CHUNK_ACK|s1|3|OK|ALL_CHUNKS_RECEIVED", BtcmeshJoiner.chunkAck("s1", 3, 3))
        assertEquals("BTC_ACK|s1|SUCCESS|TXID:ab", BtcmeshJoiner.ack("s1", "ab"))
        assertEquals("BTC_NACK|s1|ERROR|a b", BtcmeshJoiner.nack("s1", "a|b"))
    }

    @Test
    fun `malformed parts are refused`() {
        for (bad in listOf("BTC_TX|s1|0/3|00", "BTC_TX|s1|4/3|00", "BTC_TX|s1|1/3|0", "BTC_TX|s1|1/3|zz", "BTC_TX||1/1|00", "BTC_TX|s 1|1/1|00", "BTC_TX|s1|1/1")) {
            assertTrue(bad, joiner.accept(7, bad) is BtcmeshJoiner.Outcome.Refused)
        }
    }
}
