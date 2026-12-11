package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The fee rates the picked exit last sent with "check this exit", kept in memory for the send
 * form. Written by the Radio tab, read by the Wallet tab. What an exit sends is its claim, and
 * the claim of the server it asked, so the form only offers it and never fills it in alone.
 */
class ExitFeeRates(private val nowMs: () -> Long = System::currentTimeMillis) {

    /** Rates from [exitId] for [network], fetched by the exit at [fetchedAtMs] on this phone's clock. */
    data class Heard(
        val exitId: Long,
        val network: OffgridNetwork,
        val fastTenths: Int,
        val halfHourTenths: Int,
        val minimumTenths: Int,
        val fetchedAtMs: Long,
    )

    private val _last = MutableStateFlow<Heard?>(null)
    val last: StateFlow<Heard?> = _last.asStateFlow()

    fun put(exitId: Long, network: OffgridNetwork, rates: OffgridMessage.FeeRates) {
        _last.value = Heard(
            exitId = exitId,
            network = network,
            fastTenths = rates.fastTenths,
            halfHourTenths = rates.halfHourTenths,
            minimumTenths = rates.minimumTenths,
            fetchedAtMs = nowMs() - rates.ageSeconds * MS_PER_SECOND,
        )
    }

    private companion object {
        const val MS_PER_SECOND = 1000L
    }
}

/** What the send form offers from an exit's rates at [nowMs]: the half hour rate, and the minimum. */
data class ExitRateOffer(
    /** The half hour rate in tenths, or null when it is hidden. */
    val halfHourTenths: Int?,
    /** The exit's minimum in tenths when it can be trusted enough to warn below it, or null. */
    val minimumTenths: Int?,
    val fetchedAtMs: Long,
)

/** Rates older than this, counted from when the exit fetched them, are not offered. */
const val EXIT_RATES_MAX_AGE_MS = 30 * 60 * 1000L

/**
 * Above this, in tenths (200 sat/vB), an exit's rate is never offered: the exit or its server
 * could lie, and the app has no upper limit on a fee rate.
 */
const val EXIT_RATE_CAP_TENTHS = 2_000

/** Null when nothing is left to show: no rates, too old, or both values out of bounds. */
fun exitRateOffer(heard: ExitFeeRates.Heard?, nowMs: Long): ExitRateOffer? {
    if (heard == null || nowMs - heard.fetchedAtMs >= EXIT_RATES_MAX_AGE_MS) return null
    val halfHour = heard.halfHourTenths.takeIf { it <= EXIT_RATE_CAP_TENTHS }
    // A minimum above the fast rate makes no sense, and above the cap it would push a user
    // toward a huge fee: ignored either way.
    val minimum = heard.minimumTenths.takeIf { it <= heard.fastTenths && it <= EXIT_RATE_CAP_TENTHS }
    if (halfHour == null && minimum == null) return null
    return ExitRateOffer(halfHour, minimum, heard.fetchedAtMs)
}

/** A rate in tenths as the fee field takes it: 15 is "1.5", 20 is "2.0". */
fun feeRateText(tenths: Int): String = "${tenths / TENTHS}.${tenths % TENTHS}"

private const val TENTHS = 10
