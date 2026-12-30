package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.TxLookup
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.FoundPayment
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentProof
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentsLookup
import com.github.jvsena42.mandacaru.domain.offgrid.ProofLookup
import com.github.jvsena42.mandacaru.domain.offgrid.TestAnswer
import com.github.jvsena42.mandacaru.domain.offgrid.scriptHashOf
import com.github.jvsena42.mandacaru.domain.settings.TorMode
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.RealPayment
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy

@OptIn(ExperimentalStdlibApi::class)
class MempoolCheckTest {

    private val preferences = MapPreferences()
    private val genesis = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
    private val calls = mutableListOf<Pair<Request, Proxy?>>()
    private var body: String? = """[{"txid":"aa","allowed":true,"vsize":110}]"""
    private var onCall: () -> Unit = {}
    private val check = MempoolCheck(preferences, { 1_000L }) { request, proxy ->
        calls += request to proxy
        onCall()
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
        assertTrue("before the switch was read", check.isSwitchedOn)
        check.setUseServer(false)

        assertEquals(false, check.isSwitchedOn)
        assertNull(check.test(OffgridNetwork.SIGNET, "00"))
        check.refreshRates(OffgridNetwork.SIGNET)

        assertTrue(calls.isEmpty())
        assertNull(check.lastRates)
    }

    // --- payments to a watched address ---

    /** Answers as a server does that knows the real payment, with [tip] as its newest block. */
    private fun knowsRealPayment(tip: Int, status: String = """{"confirmed":true,"block_height":${RealPayment.HEIGHT}}""") {
        val list = """[{"txid":"${RealPayment.TXID}","vout":[{"scriptpubkey":"${RealPayment.SCRIPT}","value":${RealPayment.SATS}},""" +
            """{"scriptpubkey":"6a00","value":5}],"status":$status}]"""
        onCall = {
            val path = calls.last().first.url.encodedPath
            body = when {
                path.endsWith("/txs") -> list
                path.endsWith("/blocks/tip/height") -> "$tip"
                path.endsWith("/hex") -> RealPayment.RAW
                path.endsWith("/merkle-proof") ->
                    """{"block_height":${RealPayment.HEIGHT},"merkle":[${RealPayment.MERKLE.joinToString { "\"$it\"" }}],"pos":${RealPayment.POSITION}}"""
                "/block-height/" in path -> "%064x".format(path.substringAfterLast('/').toInt() - RealPayment.HEIGHT)
                path.endsWith("/header") -> RealPayment.HEADERS[path.substringBeforeLast('/').takeLast(4).toInt(16)]
                else -> null
            }
        }
    }

    private val realHash = scriptHashOf(RealPayment.SCRIPT.hexToByteArray())

    @Test
    fun `a real payment is found, and the proof made of the server's answers holds`() = runTest {
        knowsRealPayment(tip = RealPayment.HEIGHT + 2)
        val found = check.payments(OffgridNetwork.BITCOIN, realHash) as PaymentsLookup.Found
        assertEquals("https://mempool.space/api/scripthash/${realHash.toHexString()}/txs", calls.first().first.url.toString())
        val payment = found.payments.single()
        assertEquals(FoundPayment(RealPayment.TXID, RealPayment.SATS, blocks = 3, height = RealPayment.HEIGHT), payment)

        val proof = check.proof(OffgridNetwork.BITCOIN, payment) as ProofLookup.Ready
        val proved = PaymentProof.check(proof.bytes, realHash, OffgridNetwork.BITCOIN)!!
        assertEquals(listOf<Any>(RealPayment.TXID, RealPayment.SATS), listOf(proved.txid, proved.sats))
    }

    @Test
    fun `a waiting payment has no blocks, and a list that can't be read is no answer`() = runTest {
        knowsRealPayment(tip = 0, status = """{"confirmed":false}""")
        val waiting = check.payments(OffgridNetwork.BITCOIN, realHash) as PaymentsLookup.Found
        assertEquals(0, waiting.payments.single().blocks)
        assertFalse(waiting.payments.single().isFinal)

        onCall = {}
        for (bad in listOf(null, "", "Too many history entries", "{}", "[1]", """[{"txid":"xx"}]""", """[{"txid":"${"ab".repeat(32)}"}]""")) {
            body = bad
            assertNull(bad, check.payments(OffgridNetwork.BITCOIN, realHash))
        }
        body = "[]"
        assertEquals(PaymentsLookup.Found(emptyList(), bytes = 2), check.payments(OffgridNetwork.BITCOIN, realHash))
        body = "[" + " ".repeat(MempoolCheck.LARGE_BODY_BYTES.toInt())
        assertEquals(PaymentsLookup.TooLong, check.payments(OffgridNetwork.BITCOIN, realHash))
    }

    @Test
    fun `a transaction too large for the radio is told apart from a server that says nothing`() = runTest {
        val payment = FoundPayment(RealPayment.TXID, RealPayment.SATS, blocks = 1, height = RealPayment.HEIGHT)
        // One input, then 3,000 outputs: far over what is sent by radio, and over what a proof can name.
        val large = "02000000" + "01" + "00".repeat(36) + "00" + "ffffffff" + "fdb80b" + ("e803000000000000" + "16" + RealPayment.SCRIPT).repeat(3_000) + "00000000"
        body = large
        assertEquals(ProofLookup.TooLarge, check.proof(OffgridNetwork.BITCOIN, payment))
        assertEquals("nothing more is fetched for it", 1, calls.size)
        body = null
        assertNull(check.proof(OffgridNetwork.BITCOIN, payment))
    }

    @Test
    fun `switched off, no address is told to a server`() = runTest {
        check.setUseServer(false)
        assertEquals(PaymentsLookup.NoServer, check.payments(OffgridNetwork.BITCOIN, realHash))
        assertEquals(PaymentsLookup.NoServer, check.payments(OffgridNetwork.REGTEST, realHash))
        assertTrue(calls.isEmpty())
    }

    // --- own server ---

    private val onion = "http://" + "a".repeat(56) + ".onion/api"

    @Test
    fun `an own server address is https to a named host, or http only to an onion`() {
        assertEquals("https://mempool.example.org/api", MempoolCheck.ownServerBase(" https://mempool.example.org/api/ "))
        assertEquals(onion, MempoolCheck.ownServerBase(onion))
        for (bad in listOf(
            "http://mempool.example.org/api",
            "https://umbrel.local/api",
            "http://umbrel.local/api",
            "https://192.168.1.5/api",
            "https://[::1]/api",
            "http://short.onion/api",
            "https://short.onion/api",
            "https://umbrel.local./api",
            "https://mempool.example.org./api",
            "https://server.home.arpa/api",
            "https://home.arpa/api",
            "https://server.localhost/api",
            "https://server.internal/api",
            "https://user:pw@mempool.example.org/api",
            "https://mempool.example.org/api?x=1",
            "ftp://mempool.example.org",
            "mempool.example.org",
        )) {
            assertNull(bad, MempoolCheck.ownServerBase(bad))
        }
    }

    @Test
    fun `a saved own server is used only for the network its block 0 shows`() = runTest {
        body = "00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6"
        val saved = check.setOwnServer("https://mempool.example.org/api")
        assertEquals(MempoolCheck.SaveResult.Saved(MempoolCheck.OwnServer("https://mempool.example.org/api", OffgridNetwork.SIGNET)), saved)
        assertEquals("https://mempool.example.org/api/block-height/0", calls.single().first.url.toString())

        calls.clear()
        body = """[{"txid":"aa","allowed":true}]"""
        check.test(OffgridNetwork.SIGNET, "00")
        assertEquals("https://mempool.example.org/api/txs/test?maxfeerate=0.10", calls.single().first.url.toString())
        // Another network never falls back to mempool.space: nothing goes out.
        calls.clear()
        assertNull(check.test(OffgridNetwork.BITCOIN, "00"))
        assertTrue(calls.isEmpty())

        // Cleared, it is mempool.space again.
        assertEquals(MempoolCheck.SaveResult.Saved(null), check.setOwnServer(""))
        check.test(OffgridNetwork.BITCOIN, "00")
        assertEquals("https://mempool.space/api/txs/test?maxfeerate=0.10", calls.single().first.url.toString())
    }

    @Test
    fun `an own server saved without a known network or rule stops every call instead of asking mempool dot space`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER] = "NOWHERE https://mempool.example.org/api"
        assertNull(check.test(OffgridNetwork.BITCOIN, "00"))
        assertTrue(calls.isEmpty())

        // As other rules than today's could have saved it: not called either.
        for (bad in listOf("http://mempool.example.org/api", "https://umbrel.local/api", "https://mempool.example.org/api/")) {
            preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER] = "BITCOIN $bad"
            assertNull(check.test(OffgridNetwork.BITCOIN, "00"))
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `a server saved by the beta is asked for its block 0 again, whatever network was saved beside it`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER] = "https://mempool.example.org/api"
        preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER_NETWORK] = "SIGNET"
        body = "no block hash"
        assertNull(check.test(OffgridNetwork.SIGNET, "00"))
        assertEquals("https://mempool.example.org/api/block-height/0", calls.single().first.url.toString())

        calls.clear()
        body = genesis
        assertNull("it runs bitcoin, not the signet saved beside it", check.test(OffgridNetwork.SIGNET, "00"))
        assertEquals("/api/block-height/0", calls.single().first.url.encodedPath)
        assertEquals("BITCOIN https://mempool.example.org/api", preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER])
    }

    @Test
    fun `a server saved while the beta's one is asked again stays, and the beta's shows until then`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER] = "https://old.example.org/api"
        check.loadOwn()
        assertEquals("https://old.example.org/api", check.own.value?.base)
        body = genesis
        onCall = {
            onCall = {}
            preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER] = "BITCOIN https://new.example.org/api"
        }
        check.test(OffgridNetwork.BITCOIN, "00")
        assertEquals("BITCOIN https://new.example.org/api", preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER])
        assertEquals("new.example.org", calls.last().first.url.host)
    }

    @Test
    fun `an address with onion only in its path needs no Tor`() = runTest {
        body = genesis
        val saved = check.setOwnServer("https://mempool.example.org/x.onion/api")
        assertTrue("$saved", saved is MempoolCheck.SaveResult.Saved)
    }

    @Test
    fun `an own server and its network are kept in one write`() = runTest {
        body = genesis
        check.setOwnServer("https://mempool.example.org/api")

        assertEquals("BITCOIN https://mempool.example.org/api", preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER])
        assertNull(preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER_NETWORK])
    }

    @Test
    fun `a Tor setting that can't be read means the server isn't asked when saving`() = runTest {
        body = genesis
        preferences.failReads = true

        assertEquals(MempoolCheck.SaveResult.TorUnknown, check.setOwnServer("https://mempool.example.org/api"))
        assertTrue(calls.isEmpty())
        assertNull(preferences.strings[PreferenceKeys.OFFGRID_OWN_SERVER])
    }

    @Test
    fun `an address that answers no known block 0 is not saved`() = runTest {
        body = "not a block hash"
        assertEquals(MempoolCheck.SaveResult.NoAnswer, check.setOwnServer("https://mempool.example.org/api"))
        calls.clear()
        body = """[{"txid":"aa","allowed":true}]"""
        check.test(OffgridNetwork.SIGNET, "00")
        assertEquals("https://mempool.space/signet/api/txs/test?maxfeerate=0.10", calls.single().first.url.toString())
    }

    @Test
    fun `an onion server is asked only through Tor`() = runTest {
        preferences.setString(PreferenceKeys.TOR_MODE, TorMode.OFF.name)
        assertEquals(MempoolCheck.SaveResult.NoAnswer, check.setOwnServer(onion))
        assertTrue(calls.isEmpty())

        preferences.setString(PreferenceKeys.TOR_MODE, TorMode.ONION_PEERS.name)
        body = "00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6"
        assertTrue(check.setOwnServer(onion) is MempoolCheck.SaveResult.Saved)
        assertEquals(Proxy.Type.SOCKS, calls.single().second!!.type())

        // Tor turned off later: no call at all, never a direct one.
        calls.clear()
        preferences.setString(PreferenceKeys.TOR_MODE, TorMode.OFF.name)
        assertNull(check.test(OffgridNetwork.SIGNET, "00"))
        assertTrue(calls.isEmpty())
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
    fun `a status lookup with no server for the network says so, and asks nothing`() = runTest {
        assertEquals(TxLookup.NoServer, check.txState(OffgridNetwork.REGTEST, "ab".repeat(32)))
        check.setUseServer(false)
        assertEquals(TxLookup.NoServer, check.txState(OffgridNetwork.SIGNET, "ab".repeat(32)))
        assertTrue(calls.isEmpty())
    }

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
