package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.ExitWeb
import com.github.jvsena42.mandacaru.domain.offgrid.FetchedFeeRates
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.ServerCheck
import com.github.jvsena42.mandacaru.domain.offgrid.TestAnswer
import com.github.jvsena42.mandacaru.domain.settings.TorProxyAddress
import com.github.jvsena42.mandacaru.domain.settings.torRoute
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.InetSocketAddress
import java.net.Proxy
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

    private val _isOn = MutableStateFlow<Boolean?>(null)

    /** The switch as last read or set, for the screen; null before the first read. */
    val isOn: StateFlow<Boolean?> = _isOn.asStateFlow()

    /** Read from storage before every call, so a call never goes out on a value not yet loaded. */
    suspend fun useServer(): Boolean =
        (preferences.getString(PreferenceKeys.OFFGRID_USE_SERVER, "") != OFF).also { _isOn.value = it }

    suspend fun setUseServer(on: Boolean) {
        if (!on) lastRates = null
        preferences.setString(PreferenceKeys.OFFGRID_USE_SERVER, if (on) "" else OFF)
        _isOn.value = on
    }

    override suspend fun test(network: OffgridNetwork, rawHex: String): TestAnswer? {
        val prefix = prefixFor(network) ?: return null
        if (!useServer()) return null
        val request = Request.Builder()
            .url("$prefix/txs/test?maxfeerate=${ServerCheck.MAX_FEE_RATE_BTC_PER_KVB}")
            .post("[\"$rawHex\"]".toRequestBody(JSON))
            .build()
        val body = call(request) ?: return null
        return parseTestAnswer(body)
    }

    /** Fetches the rates for [network] and keeps them in [lastRates]; keeps none on any failure. */
    suspend fun refreshRates(network: OffgridNetwork?) {
        val prefix = network?.let(::prefixFor)
        if (prefix == null || !useServer()) {
            lastRates = null
            return
        }
        val body = call(Request.Builder().url("$prefix/v1/fees/precise").build())
        val rates = body?.let { parseRates(it, network, nowMs()) }
        if (rates != null) lastRates = rates
    }

    private suspend fun call(request: Request): String? {
        val proxy = runSuspendCatching { preferences.torRoute() }.getOrElse { return null }?.proxy?.let(::socksProxy)
        return runSuspendCatching { fetch(request, proxy) }.getOrNull()
    }

    companion object {
        private const val OFF = "off"
        private val JSON = "application/json".toMediaType()
        private const val CALL_TIMEOUT_SECONDS = 20L
        private const val MAX_BODY_BYTES = 64 * 1024L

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
        fun parseTestAnswer(body: String): TestAnswer? = runCatching {
            val first = (JsonParser.parseString(body) as JsonArray).single() as JsonObject
            if (first.get("allowed").asBoolean) {
                TestAnswer.Allowed
            } else {
                TestAnswer.Refused(first.get("reject-reason").asString)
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
                val value = BigDecimal(json.get(name).asString)
                val rounded = value.multiply(BigDecimal.TEN).setScale(0, RoundingMode.CEILING)
                require(value >= BigDecimal("0.1")) { "too low" }
                require(rounded <= BigDecimal(OffgridMessage.FeeRates.MAX_RATE_TENTHS)) { "too high" }
                return rounded.intValueExact()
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
                .build()
        }

        private suspend fun okHttpFetch(request: Request, proxy: Proxy?): String? = withContext(Dispatchers.IO) {
            // The body is read even for an error status: the parser decides, and reads at most
            // a little, so a server cannot make the exit hold a huge answer.
            client.newBuilder().proxy(proxy ?: Proxy.NO_PROXY).build().newCall(request).execute().use { response ->
                response.peekBody(MAX_BODY_BYTES).string()
            }
        }
    }
}
