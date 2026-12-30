package com.github.jvsena42.mandacaru.data.offgrid

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.ExitWeb
import com.github.jvsena42.mandacaru.domain.offgrid.FetchedFeeRates
import com.github.jvsena42.mandacaru.domain.offgrid.FoundPayment
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.PaymentsLookup
import com.github.jvsena42.mandacaru.domain.offgrid.ProofLookup
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.ServerCheck
import com.github.jvsena42.mandacaru.domain.offgrid.TestAnswer
import com.github.jvsena42.mandacaru.domain.offgrid.TxChunker
import com.github.jvsena42.mandacaru.domain.offgrid.TxLookup
import com.github.jvsena42.mandacaru.domain.offgrid.blocksNeeded
import com.github.jvsena42.mandacaru.domain.settings.TorProxyAddress
import com.github.jvsena42.mandacaru.domain.settings.torRoute
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.InetSocketAddress
import java.net.Proxy
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import java.util.concurrent.TimeUnit

/**
 * The exit's bitcoin server, mempool.space: tests a transaction with Bitcoin Core's
 * testmempoolaccept before the exit's own node gets it, and fetches fee rates. It never
 * broadcasts. Every call goes through Tor when Tor is on, with no direct fallback, and none
 * is made while the "Use a bitcoin server" switch is off or on regtest.
 */
class MempoolCheck(
    private val preferences: PreferencesDataSource,
    private val nowMs: () -> Long,
    /** Does one HTTP call through [proxy] (null: direct) and returns its body, or null. */
    private val fetch: suspend (Request, Proxy?) -> String? = ::okHttpFetch,
) : ExitWeb {

    @Volatile
    var lastRates: FetchedFeeRates? = null
        private set

    /** Held across a switch change and across reading it, so no call reads a value being changed. */
    private val switchLock = Mutex()

    /** Guards [lastRates] with [switchChanges], so a refresh's commit and a switch-off never interleave. */
    private val cacheLock = Any()

    private val _isOn = MutableStateFlow<Boolean?>(null)

    /** The switch as last read or set, for the screen; null before the first read. */
    val isOn: StateFlow<Boolean?> = _isOn.asStateFlow()

    override val isSwitchedOn: Boolean get() = _isOn.value != false

    /** Read from storage before every call, so a call never goes out on a value not yet loaded. */
    suspend fun useServer(): Boolean =
        (preferences.getString(PreferenceKeys.OFFGRID_USE_SERVER, "") != OFF).also { _isOn.value = it }

    /** Bumped on every switch change, so a refresh that started before it keeps nothing. */
    private val switchChanges = AtomicInteger()

    suspend fun setUseServer(on: Boolean) = switchLock.withLock {
        synchronized(cacheLock) {
            switchChanges.incrementAndGet()
            if (!on) lastRates = null
        }
        preferences.setString(PreferenceKeys.OFFGRID_USE_SERVER, if (on) "" else OFF)
        _isOn.value = on
    }

    /**
     * What a call may do, read together under [switchLock]: on, the change count, the proxy,
     * and the user's own server with the network it was checked to run, if one is set.
     */
    private data class Switch(val on: Boolean, val changes: Int, val proxy: Proxy?, val own: OwnServer? = null) {
        /** Where calls for [network] go: the own server only for its own network, never elsewhere. */
        fun prefix(network: OffgridNetwork): String? = if (own != null) own.base.takeIf { own.network == network } else prefixFor(network)
    }

    /** A server address the user gave, and the network its block 0 showed when it was saved. */
    data class OwnServer(val base: String, val network: OffgridNetwork)

    /**
     * The saved own server, null for none. Throws when one is saved but can't be read whole, so
     * nothing is called then: mempool.space never gets what was meant for the user's own server.
     */
    private suspend fun readOwn(): OwnServer? {
        val saved = preferences.getString(PreferenceKeys.OFFGRID_OWN_SERVER, "")
        if (saved.isEmpty()) return null
        // "NETWORK address", in one write; one without a network is asked again first ([askOldAgain]).
        val network = checkNotNull(OffgridNetwork.fromName(saved.substringBefore(' '))) { "the saved server has no network" }
        val base = saved.substringAfter(' ')
        // Held to the rule for a typed address every time: it may be from another version or a copied setting.
        check(ownServerBase(base) == base) { "the saved server's address is not one this app calls" }
        return OwnServer(base, network)
    }

    /**
     * Version 0.1.0-beta kept the address and its network in two writes, so a stop between them
     * could leave one server with another's network. Such an address is asked for its block 0
     * again and saved with what that says; until it answers, nothing is called.
     */
    private suspend fun askOldAgain() {
        runSuspendCatching {
            val saved = preferences.getString(PreferenceKeys.OFFGRID_OWN_SERVER, "")
            if (saved.isBlank() || ' ' in saved || !useServer()) return
            // Another server saved while this one was asked stays.
            (checkServer(saved) as? SaveResult.Saved)?.let { saveOwn(it.server, ifStill = saved) }
        }
    }

    private val _own = MutableStateFlow<OwnServer?>(null)

    /** Reads the saved own server for the screen. */
    suspend fun loadOwn() {
        _own.value = readShown()
    }

    // One not yet asked again, or not called any more, still shows: an empty field would say there is none.
    private suspend fun readShown(): OwnServer? = runSuspendCatching { readOwn() }.getOrElse {
        val saved = preferences.getString(PreferenceKeys.OFFGRID_OWN_SERVER, "")
        OwnServer(saved.substringAfter(' '), OffgridNetwork.fromName(saved.substringBefore(' ')) ?: OffgridNetwork.BITCOIN)
    }

    /** The own server as last read or saved, for the screen. */
    val own: StateFlow<OwnServer?> = _own.asStateFlow()

    /** What saving an own server address came to. */
    sealed interface SaveResult {
        data class Saved(val server: OwnServer?) : SaveResult

        /** The address is not one this app calls: https, or http to an onion address. */
        data object BadAddress : SaveResult

        /** Nothing readable came back from its block 0: wrong address, server down, or Tor off. */
        data object NoAnswer : SaveResult

        /** Whether Tor is on couldn't be read, so the server was not asked. */
        data object TorUnknown : SaveResult
    }

    /**
     * Checks [text] by asking it for block 0, and keeps it with the network that block names.
     * An empty [text] goes back to mempool.space. The address is kept only once it answered.
     */
    suspend fun setOwnServer(text: String): SaveResult {
        if (text.isBlank()) {
            saveOwn(null)
            return SaveResult.Saved(null)
        }
        return checkServer(text).also { if (it is SaveResult.Saved) saveOwn(it.server) }
    }

    private suspend fun checkServer(text: String): SaveResult {
        val base = ownServerBase(text) ?: return SaveResult.BadAddress
        // Not known is not off: a direct call would show the server this phone's address.
        val route = runSuspendCatching { preferences.torRoute() }.getOrElse { return SaveResult.TorUnknown }
        val proxy = route?.proxy?.let(::socksProxy)
        // An onion address only through Tor: nothing goes out directly for it.
        if (isOnion(base) && proxy == null) return SaveResult.NoAnswer
        val body = call(Request.Builder().url("$base/block-height/0").build(), proxy)
        val network = body?.trim()?.let { GENESIS[it] } ?: return SaveResult.NoAnswer
        return SaveResult.Saved(OwnServer(base, network))
    }

    // With [ifStill], only while that is what is saved.
    private suspend fun saveOwn(server: OwnServer?, ifStill: String? = null) = switchLock.withLock {
        if (ifStill != null && preferences.getString(PreferenceKeys.OFFGRID_OWN_SERVER, "") != ifStill) return@withLock
        synchronized(cacheLock) {
            switchChanges.incrementAndGet()
            lastRates = null
        }
        preferences.setString(PreferenceKeys.OFFGRID_OWN_SERVER, server?.let { "${it.network.name} ${it.base}" }.orEmpty())
        _own.value = server
    }

    /**
     * The switch, its change count and the Tor route, all read before the lock is let go, so a
     * switch-off saved after this returns is the only kind a call can still go out past. The
     * call itself starts with no suspension in between.
     */
    private suspend fun readSwitch(): Switch {
        askOldAgain()
        return readSwitchNow()
    }

    private suspend fun readSwitchNow(): Switch = switchLock.withLock {
        val on = runSuspendCatching { useServer() }.getOrDefault(false)
        val route = if (on) runSuspendCatching { preferences.torRoute() } else null
        val own = if (on) runSuspendCatching { readOwn() } else null
        runSuspendCatching { readShown() }.onSuccess { _own.value = it }
        val proxy = route?.getOrNull()?.proxy?.let(::socksProxy)
        // A Tor setting or own server that can't be read means no call; an onion server only
        // through Tor. Nothing goes out directly in their place.
        val onionWithoutTor = own?.getOrNull()?.base?.let(::isOnion) == true && proxy == null
        Switch(on && route?.isSuccess == true && own?.isSuccess == true && !onionWithoutTor, switchChanges.get(), proxy, own?.getOrNull())
    }

    override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? {
        val switch = readSwitch()
        if (!switch.on) return null
        val prefix = switch.prefix(network) ?: return null
        val request = Request.Builder()
            .url("$prefix/txs/test?maxfeerate=${ServerCheck.MAX_FEE_RATE_BTC_PER_KVB}")
            .post("[\"$rawHex\"]".toRequestBody(JSON))
            .build()
        val body = call(request, switch.proxy) ?: return null
        return parseTestAnswer(body)
    }

    @OptIn(ExperimentalStdlibApi::class)
    override suspend fun txState(network: OffgridNetwork, txidHex: String): TxLookup? {
        // Only a txid as this app writes it goes into the address.
        if (!TXID_HEX.matches(txidHex)) return null
        val switch = readSwitch()
        if (!switch.on) return TxLookup.NoServer
        val prefix = switch.prefix(network) ?: return TxLookup.NoServer
        val body = call(Request.Builder().url("$prefix/tx/$txidHex/status").build(), switch.proxy) ?: return null
        return parseTxState(body)
    }

    @OptIn(ExperimentalStdlibApi::class)
    override suspend fun payments(network: OffgridNetwork, scriptHash: ByteArray, receiver: RadioId): PaymentsLookup? {
        val switch = readSwitch()
        val prefix = switch.prefix(network)
        if (!switch.on || prefix == null) return PaymentsLookup.NoServer
        // Before the list, which can be long: with no height it would be fetched for nothing.
        val tip = watchCall(switch, "$prefix/blocks/tip/height")?.trim()?.toIntOrNull() ?: return null
        val list = "$prefix/scripthash/${scriptHash.toHexString()}/txs"
        if (!allowance.hasRoom(receiver)) return PaymentsLookup.UsedUp
        val first = watchCall(switch, list, receiver) ?: return PaymentsLookup.Unread
        val page = PaymentLookups.parse(first, scriptHash)
            ?: return if (first.length >= LARGE_BODY_BYTES) PaymentsLookup.TooLong else PaymentsLookup.Unread
        val found = withLaterPages(page) { after ->
            watchCall(switch, "$list?after_txid=$after", receiver)?.let { PaymentLookups.parse(it, scriptHash) }
        }
        // A tip read from a server that is behind the block it named itself still counts that block.
        return found.copy(payments = found.payments.map { if (it.height > 0) it.copy(blocks = maxOf(tip - it.height + 1, 1)) else it })
    }

    /** What [first] and the pages after it hold. Not whole when one is missing, or there are more than [MAX_PAGES]. */
    private suspend fun withLaterPages(first: PaymentLookups.Page, fetch: suspend (String) -> PaymentLookups.Page?): PaymentsLookup.Found {
        val payments = first.payments.toMutableList()
        val txids = first.txids.toMutableSet()
        var bytes = first.bytes
        var last = first
        var pages = 1
        while (!last.isLast && pages++ < MAX_PAGES) {
            val page = fetch(last.txids.last())
            bytes += page?.bytes ?: 0
            // A server that knows no pages gives the first one again: then it is not known whether that is all.
            if (page == null || (page.txids.isNotEmpty() && page.txids.all { it in txids })) break
            payments += page.payments.filter { it.txid !in txids }
            txids += page.txids
            last = page
        }
        return PaymentsLookup.Found(payments, last.isLast, bytes)
    }

    override suspend fun proof(network: OffgridNetwork, payment: FoundPayment, receiver: RadioId): ProofLookup? {
        val switch = readSwitch()
        val prefix = switch.prefix(network)?.takeIf { switch.on && TXID_HEX.matches(payment.txid) } ?: return null
        if (!allowance.hasRoom(receiver)) return ProofLookup.UsedUp
        val raw = watchCall(switch, "$prefix/tx/${payment.txid}/hex", receiver)?.trim() ?: return null
        val stripped = if (raw.length >= LARGE_BODY_BYTES) null else PaymentLookups.strip(raw) ?: return null
        if (stripped == null || stripped.size > TxChunker.MAX_TX_BYTES) return ProofLookup.TooLarge
        val place = watchCall(switch, "$prefix/tx/${payment.txid}/merkle-proof")?.let(PaymentLookups::parsePlace) ?: return null
        return headers(switch, prefix, place.height, blocksNeeded(payment.sats))
            ?.let { PaymentLookups.proof(stripped, place, it) }?.let { ProofLookup.Ready(it) }
    }

    /** The headers of [count] blocks from the one at [first] on, or null when one is missing. */
    private suspend fun headers(switch: Switch, prefix: String, first: Int, count: Int): List<String>? {
        val headers = mutableListOf<String>()
        while (headers.size < count) headers += header(switch, prefix, first + headers.size) ?: return null
        return headers
    }

    /** The header in hex of the block at [height]. */
    private suspend fun header(switch: Switch, prefix: String, height: Int): String? {
        val hash = watchCall(switch, "$prefix/block-height/$height")?.trim().orEmpty()
        return if (TXID_HEX.matches(hash)) watchCall(switch, "$prefix/block/$hash/header")?.trim() else null
    }

    /**
     * One of the calls made for a receiver. None goes out once the switch or the server changed
     * since [switch] was read. One whose answer can be long names its [receiver], and none of
     * those goes out once the hour's [allowance] is used up.
     */
    private suspend fun watchCall(switch: Switch, url: String, receiver: RadioId? = null): String? {
        if (switchChanges.get() != switch.changes) return null
        val limit = if (receiver == null) MAX_BODY_BYTES else LARGE_BODY_BYTES
        val taken = receiver?.let { allowance.take(it) ?: return null }
        val answer = runSuspendCatching { fetch(Request.Builder().url(url).tag(ForReceiver::class.java, ForReceiver(limit)).build(), switch.proxy) }
        // One that broke off may have brought any part of it, so it counts as whole.
        if (taken != null && answer.isSuccess) allowance.giveBack(taken, answer.getOrNull()?.length ?: 0)
        return answer.getOrNull()
    }

    /** Marks a call made for a receiver. Up to [bytes] of its answer are read. */
    internal class ForReceiver(val bytes: Long)

    /** What long answers may bring in an hour: an exit can be on a paid connection. */
    private val allowance = HourAllowance(nowMs)

    /** Counts long answers over the last hour, for each receiver and for all, so that none uses up what the others need. */
    private class HourAllowance(private val nowMs: () -> Long) {
        private class Used(val atMs: Long, val by: RadioId, var bytes: Long)

        private val used = ArrayDeque<Used>()

        /** Room for the longest answer for [receiver], or null. [giveBack] what it did not take. */
        @Synchronized
        fun take(receiver: RadioId): Any? = if (hasRoom(receiver)) Used(nowMs(), receiver, LARGE_BODY_BYTES).also(used::addLast) else null

        @Synchronized
        fun hasRoom(receiver: RadioId): Boolean {
            // One from a clock that was set back since counts as old.
            used.removeAll { nowMs() - it.atMs !in 0 until HOUR_MS }
            val own = used.filter { it.by == receiver }.sumOf { it.bytes }
            // The last part of the hour is kept for those who used little.
            val most = if (own <= LITTLE_BYTES) LONG_BYTES_AN_HOUR else LONG_BYTES_AN_HOUR - KEPT_BYTES
            return own + LARGE_BODY_BYTES <= LONG_BYTES_FOR_EACH && used.sumOf { it.bytes } + LARGE_BODY_BYTES <= most
        }

        @Synchronized
        fun giveBack(taken: Any, length: Int) {
            (taken as Used).bytes = length.toLong()
        }
    }

    /**
     * Fetches the rates for [network] and keeps them in [lastRates]. A failed fetch keeps the
     * last good set, which ages out on its own; no network, regtest or the switch off (or
     * unreadable) keeps none. Never throws, so it can't stop the exit it runs beside.
     */
    suspend fun refreshRates(network: OffgridNetwork?) {
        val switch = readSwitch()
        val (on, started) = switch.on to switch.changes
        val prefix = network?.let(switch::prefix)
        if (prefix == null || !on) {
            synchronized(cacheLock) { if (switchChanges.get() == started) lastRates = null }
            return
        }
        val body = call(Request.Builder().url("$prefix/v1/fees/precise").build(), switch.proxy)
        val rates = body?.let { parseRates(it, network, nowMs()) }
        // The switch changed while this fetch ran: what it got is not kept.
        if (rates != null) synchronized(cacheLock) { if (switchChanges.get() == started) lastRates = rates }
    }

    private suspend fun call(request: Request, proxy: Proxy?): String? =
        runSuspendCatching { fetch(request, proxy) }.getOrNull()

    companion object {
        private const val OFF = "off"
        private val JSON = "application/json".toMediaType()
        private const val CALL_TIMEOUT_SECONDS = 20L
        private const val MAX_BODY_BYTES = 64 * 1024L

        private const val HOUR_MS = 60 * 60 * 1000L
        internal const val LONG_BYTES_AN_HOUR = 24 * 1024 * 1024L
        internal const val LONG_BYTES_FOR_EACH = 6 * 1024 * 1024L
        private const val KEPT_BYTES = 8 * 1024 * 1024L
        private const val LITTLE_BYTES = 256 * 1024L

        /** How many pages of a list are read at each look. */
        private const val MAX_PAGES = 5

        /** For the payments to an address and a whole transaction. */
        const val LARGE_BODY_BYTES = 1024 * 1024L
        private const val MAX_RATE_CHARS = 32
        private val MIN_RATE = BigDecimal("0.1")
        private val MAX_RATE = BigDecimal(OffgridMessage.FeeRates.MAX_RATE_TENTHS).divide(BigDecimal.TEN)

        /** mempool.space's API for each network the app runs; none for regtest. */
        fun prefixFor(network: OffgridNetwork): String? = when (network) {
            OffgridNetwork.BITCOIN -> "https://mempool.space/api"
            OffgridNetwork.TESTNET -> "https://mempool.space/testnet/api"
            OffgridNetwork.SIGNET -> "https://mempool.space/signet/api"
            OffgridNetwork.TESTNET4 -> "https://mempool.space/testnet4/api"
            OffgridNetwork.REGTEST -> null
        }

        fun socksProxy(address: TorProxyAddress): Proxy =
            Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(address.host, address.port))

        /** `[{"allowed":true,...}]` or `[{"allowed":false,"reject-reason":"..."}]`; null for anything else. */
        private val TXID_HEX = Regex("[0-9a-f]{64}")

        /** Block 0 of each network the app can check with a server: how a saved address proves its network. */
        private val GENESIS = mapOf(
            "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f" to OffgridNetwork.BITCOIN,
            "000000000933ea01ad0ee984209779baaec3ced90fa3f408719526f8d77f4943" to OffgridNetwork.TESTNET,
            "00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6" to OffgridNetwork.SIGNET,
            "00000000da84f2bafbbc53dee25a72ae507ff4914b867c565be350b0da8bf043" to OffgridNetwork.TESTNET4,
        )

        /**
         * The address a user typed, as calls use it, or null when this app won't call it: https
         * to a named host, or http only to an onion address. Home names like umbrel.local are
         * refused, since anyone on the Wi-Fi could answer for them, and so are bare IP addresses.
         */
        fun ownServerBase(text: String): String? {
            val url = text.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
            val isOnion = isOnionHost(url.host)
            val ok = when (url.scheme) {
                "http" -> isOnion
                "https" -> isOnion || isNamedHost(url.host)
                else -> false
            }
            val isPlain = url.username.isEmpty() && url.query == null && url.fragment == null
            return url.toString().trimEnd('/').takeIf { ok && isPlain }
        }

        // Its host, not a path that happens to say so.
        private fun isOnion(base: String): Boolean = base.toHttpUrlOrNull()?.host?.endsWith(".onion") == true

        /** A version 3 onion address: 56 base32 letters. */
        private fun isOnionHost(host: String): Boolean {
            val name = host.removeSuffix(".onion")
            return host.endsWith(".onion") && name.length == ONION_V3_CHARS && name.all { it in 'a'..'z' || it in '2'..'7' }
        }

        /** A public name: has a dot, is not a bare IP address, and no home name only the Wi-Fi answers. */
        private fun isNamedHost(host: String): Boolean {
            val isHomeName = HOME_ENDINGS.any { ".$host".endsWith(it) }
            val isAddress = ':' in host || host.all { it.isDigit() || it == '.' }
            // An end dot names the same host past the checks above, and a broken onion address is
            // never looked up as if it were a public name.
            return '.' in host && !host.endsWith(".") && !host.endsWith(".onion") && !isHomeName && !isAddress
        }

        private val HOME_ENDINGS = listOf(".local", ".lan", ".home.arpa", ".internal", ".localhost")
        private const val ONION_V3_CHARS = 56
        private const val MAX_HEIGHT_CHARS = 9

        /** mempool.space's tx status: confirmed as a JSON boolean, and its block when confirmed. */
        fun parseTxState(body: String): TxLookup? = runCatching {
            val json = JsonParser.parseString(body) as JsonObject
            val confirmed = (json.get("confirmed") as JsonPrimitive).takeIf { it.isBoolean }!!.asBoolean
            if (!confirmed) {
                TxLookup.Waiting
            } else {
                // A whole number only: no decimals, no exponent, no text.
                val raw = (json.get("block_height") as JsonPrimitive).takeIf { it.isNumber }!!.asString
                val height = raw.takeIf { it.length <= MAX_HEIGHT_CHARS && it.all(Char::isDigit) }!!.toInt()
                TxLookup.Confirmed(height).takeIf { height <= OffgridMessage.Confirmation.MAX_HEIGHT }
            }
        }.getOrNull()

        fun parseTestAnswer(body: String): TestAnswer? = runCatching {
            val first = (JsonParser.parseString(body) as JsonArray).single() as JsonObject
            // No coercing: "allowed" must be a JSON true or false, and a reason a JSON string.
            val allowed = (first.get("allowed") as JsonPrimitive).takeIf { it.isBoolean }!!.asBoolean
            if (allowed) {
                TestAnswer.Allowed
            } else {
                TestAnswer.Refused((first.get("reject-reason") as JsonPrimitive).takeIf { it.isString }!!.asString)
            }
        }.getOrNull()

        /**
         * `/v1/fees/precise`, rounded up to tenths of a sat/vB. Every rate must be at least 0.1
         * and at most 10,000 sat/vB, or the whole set is dropped: a bad answer never reaches the
         * radio message, whose encoder would refuse it.
         */
        fun parseRates(body: String, network: OffgridNetwork, nowMs: Long): FetchedFeeRates? = runCatching {
            val json = JsonParser.parseString(body) as JsonObject
            fun tenths(name: String): Int {
                val field = (json.get(name) as JsonPrimitive).takeIf { it.isNumber }!!.asString
                // Bounded before any arithmetic, so a number like 1e999999999 costs nothing.
                require(field.length <= MAX_RATE_CHARS) { "too long" }
                val value = BigDecimal(field)
                require(value >= MIN_RATE && value <= MAX_RATE) { "out of range" }
                return value.multiply(BigDecimal.TEN).setScale(0, RoundingMode.CEILING).intValueExact()
            }
            FetchedFeeRates(
                network = network,
                fastTenths = tenths("fastestFee"),
                halfHourTenths = tenths("halfHourFee"),
                hourTenths = tenths("hourFee"),
                minimumTenths = tenths("minimumFee"),
                fetchedAtMs = nowMs,
            )
        }.getOrNull()

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                // A redirect would hand the signed transaction to another host.
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        /** Calls for receivers wait in a line of their own: only a few run at once, and the test of a transaction never waits for them. */
        private val receiverCalls by lazy { Dispatcher() }

        /**
         * Cancelling the caller cancels the HTTP call itself, so a time limit around it frees the
         * exit at once. The body is read even for an error status: the parser decides, and reads
         * at most a little, so a server cannot make the exit hold a huge answer.
         */
        internal suspend fun okHttpFetch(request: Request, proxy: Proxy?): String? = suspendCancellableCoroutine { done ->
            val receiver = request.tag(ForReceiver::class.java)
            val builder = client.newBuilder().proxy(proxy ?: Proxy.NO_PROXY)
            if (receiver != null) builder.dispatcher(receiverCalls)
            val call = builder.build().newCall(request)
            done.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        // Nothing came at all. One that breaks off in its answer throws below.
                        if (done.isActive) done.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val body = runCatching { response.use { it.peekBody(receiver?.bytes ?: MAX_BODY_BYTES).string() } }
                        if (done.isActive) done.resumeWith(body)
                    }
                },
            )
        }
    }
}
