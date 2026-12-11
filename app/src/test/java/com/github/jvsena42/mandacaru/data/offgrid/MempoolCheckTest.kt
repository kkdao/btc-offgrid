package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.TxLookup
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.TestAnswer
import com.github.jvsena42.mandacaru.domain.settings.TorMode
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy

class MempoolCheckTest {

    private val preferences = MapPreferences()
    private val calls = mutableListOf<Pair<Request, Proxy?>>()
    private var body: String? = """[{"txid":"aa","allowed":true,"vsize":110}]"""
    private val check = MempoolCheck(preferences, { 1_000L }) { request, proxy ->
        calls += request to proxy
        body
    }

    // --- the test call ---

    @Test
    fun `a test posts the exact hex with the fee cap to the network's own path`() = runTest {
        check.test(OffgridNetwork.SIGNET, "0200ab")

        val (request, _) = calls.single()
        assertEquals("https://mempool.space/signet/api/txs/test?maxfeerate=0.10", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("[\"0200ab\"]", Buffer().also { request.body!!.writeTo(it) }.readUtf8())
    }

    @Test
    fun `each network has its own path and regtest uses no server`() = runTest {
        assertEquals("https://mempool.space/api", MempoolCheck.prefixFor(OffgridNetwork.BITCOIN))
        assertEquals("https://mempool.space/testnet/api", MempoolCheck.prefixFor(OffgridNetwork.TESTNET))
        assertEquals("https://mempool.space/testnet4/api", MempoolCheck.prefixFor(OffgridNetwork.TESTNET4))

        assertNull(check.test(OffgridNetwork.REGTEST, "00"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `answers recorded from mempool dot space read as allowed or refused`() {
        assertEquals(TestAnswer.Allowed, MempoolCheck.parseTestAnswer("""[{"txid":"aa","allowed":true}]"""))
        assertEquals(
            TestAnswer.Refused("txn-already-known"),
            MempoolCheck.parseTestAnswer(
                """[{"txid":"2fab","wtxid":"2fab","allowed":false,"vsize":null,"fees":null,"reject-reason":"txn-already-known"}]""",
            ),
        )
    }

    @Test
    fun `anything else from the server reads as no answer`() {
        listOf("", "not json", "[]", "[{}]", """{"allowed":true}""", """[{"allowed":true},{"allowed":true}]""", "sendrawtransaction RPC error")
            .forEach { assertNull(it, MempoolCheck.parseTestAnswer(it)) }
    }

    @Test
    fun `an answer of the wrong shape is no answer, so it never stops a send`() {
        listOf(
            """[{"allowed":"unknown","reject-reason":"max-fee-exceeded"}]""",
            """[{"allowed":"false","reject-reason":"max-fee-exceeded"}]""",
            """[{"allowed":0,"reject-reason":"max-fee-exceeded"}]""",
            """[{"allowed":false,"reject-reason":["max-fee-exceeded"]}]""",
            """[{"allowed":false,"reject-reason":12}]""",
            """[{"allowed":false}]""",
        ).forEach { assertNull(it, MempoolCheck.parseTestAnswer(it)) }
    }

    @Test
    fun `switched off, nothing is called`() = runTest {
        check.setUseServer(false)

        assertNull(check.test(OffgridNetwork.SIGNET, "00"))
        check.refreshRates(OffgridNetwork.SIGNET)

        assertTrue(calls.isEmpty())
        assertNull(check.lastRates)
    }

    // --- Tor ---

    @Test
    fun `with Tor in either mode every call goes through the Tor proxy, unresolved`() = runTest {
        for (mode in listOf(TorMode.ONION_PEERS, TorMode.ALL)) {
            calls.clear()
            preferences.setString(PreferenceKeys.TOR_MODE, mode.name)
            check.test(OffgridNetwork.SIGNET, "00")
            check.refreshRates(OffgridNetwork.SIGNET)

            assertEquals(2, calls.size)
            for ((_, proxy) in calls) {
                assertEquals(Proxy.Type.SOCKS, proxy!!.type())
                val address = proxy.address() as InetSocketAddress
                assertTrue(address.isUnresolved)
                assertEquals("127.0.0.1:9050", "${address.hostString}:${address.port}")
            }
        }
    }

    @Test
    fun `with Tor off calls go direct`() = runTest {
        check.test(OffgridNetwork.SIGNET, "00")

        assertNull(calls.single().second)
    }

    // --- fee rates ---

    @Test
    fun `rates are rounded up to tenths, never below the server's estimate`() {
        val rates = MempoolCheck.parseRates(
            """{"fastestFee":1.844,"halfHourFee":0.885,"hourFee":0.5,"economyFee":0.1,"minimumFee":0.1}""",
            OffgridNetwork.BITCOIN,
            5L,
        )!!

        assertEquals(listOf(19, 9, 5, 1), listOf(rates.fastTenths, rates.halfHourTenths, rates.hourTenths, rates.minimumTenths))
        assertEquals(5L, rates.fetchedAtMs)
        assertEquals(OffgridNetwork.BITCOIN, rates.network)
    }

    @Test
    fun `whole number answers parse too`() {
        val rates = MempoolCheck.parseRates("""{"fastestFee":1,"halfHourFee":1,"hourFee":1,"minimumFee":1}""", OffgridNetwork.SIGNET, 0L)!!

        assertEquals(10, rates.halfHourTenths)
    }

    @Test
    fun `an out of range or broken answer is dropped whole`() {
        listOf(
            """{"fastestFee":10000.01,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":-1,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":0.05,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":"NaN","halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":1e400,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":1e999999999,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":1e-999999999,"halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":"2","halfHourFee":1,"hourFee":1,"minimumFee":1}""",
            """{"fastestFee":1,"halfHourFee":1,"hourFee":1}""",
            "[]",
        ).forEach { assertNull(it, MempoolCheck.parseRates(it, OffgridNetwork.SIGNET, 0L)) }
    }

    @Test
    fun `a refresh keeps the rates with the time, and a failed one keeps nothing new`() = runTest {
        body = """{"fastestFee":2,"halfHourFee":1,"hourFee":1,"minimumFee":1}"""
        check.refreshRates(OffgridNetwork.SIGNET)
        assertEquals("https://mempool.space/signet/api/v1/fees/precise", calls.single().first.url.toString())
        assertEquals(1_000L, check.lastRates!!.fetchedAtMs)

        body = "garbage"
        check.refreshRates(OffgridNetwork.SIGNET)
        assertEquals(20, check.lastRates!!.fastTenths)
    }

    @Test
    fun `rates fetched while the switch was turned off are not kept`() = runTest {
        body = """{"fastestFee":2,"halfHourFee":1,"hourFee":1,"minimumFee":1}"""
        val racing = MempoolCheck(preferences, { 1_000L }) { _, _ ->
            setUseServerDuringFetch()
            body
        }
        turnOff = { racing.setUseServer(false) }

        racing.refreshRates(OffgridNetwork.SIGNET)

        assertNull(racing.lastRates)
    }

    @Test
    fun `a switch that can't be read means no rates and no throw`() = runTest {
        preferences.failReads = true

        check.refreshRates(OffgridNetwork.SIGNET)

        assertNull(check.lastRates)
        assertNull(check.test(OffgridNetwork.SIGNET, "00"))
        assertTrue(calls.isEmpty())
    }

    private var turnOff: suspend () -> Unit = {}

    private suspend fun setUseServerDuringFetch() = turnOff()
    @Test
    fun `a transaction status is read strictly`() {
        assertEquals(TxLookup.Waiting, MempoolCheck.parseTxState("""{"confirmed":false}"""))
        assertEquals(
            TxLookup.Confirmed(840000),
            MempoolCheck.parseTxState("""{"confirmed":true,"block_height":840000,"block_hash":"00"}"""),
        )
        for (bad in listOf(
            """{"confirmed":"true","block_height":1}""",
            """{"confirmed":true,"block_height":"1"}""",
            """{"confirmed":true,"block_height":1.5}""",
            """{"confirmed":true,"block_height":1e3}""",
            """{"confirmed":true,"block_height":-1}""",
            """{"confirmed":true}""",
            "Transaction not found",
        )) {
            assertEquals(bad, null, MempoolCheck.parseTxState(bad))
        }
    }

}
