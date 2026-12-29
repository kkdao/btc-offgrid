package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.offgrid.EXIT_RATES_MAX_AGE_MS
import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.ExitRateOffer
import com.github.jvsena42.mandacaru.data.offgrid.exitRateOffer
import com.github.jvsena42.mandacaru.data.offgrid.feeRateText
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import com.github.jvsena42.mandacaru.presentation.utils.clockText
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

/** One line of what a send by radio needs, and whether it is there now. */
internal enum class ReadyLine(val text: Int, val isOk: Boolean) {
    RADIO_ON(R.string.ready_radio_on, true),
    RADIO_OFF(R.string.ready_radio_off, false),
    RADIO_NO_REGION(R.string.ready_radio_no_region, false),
    EXIT_ANSWERED(R.string.ready_exit_answered, true),
    EXIT_NONE(R.string.ready_exit_none, false),
    EXIT_NEEDS_RADIO(R.string.ready_exit_needs_radio, false),
    EXIT_NEW_KEY(R.string.ready_exit_new_key, false),
    EXIT_NO_KEY(R.string.ready_exit_no_key, false),
    EXIT_ASKING(R.string.ready_exit_asking, false),
    EXIT_SILENT(R.string.ready_exit_silent, false),
    NETWORK_SAME(R.string.ready_network_same, true),
    NETWORK_UNKNOWN(R.string.ready_network_unknown, false),
    NETWORK_WRONG(R.string.ready_network_wrong, false),
    RATES_HERE(R.string.ready_rates_here, true),
    RATES_NONE(R.string.ready_rates_none, false),
}

/**
 * What a send by radio needs, as things stand at [nowMs]. It only informs: a transaction can be
 * built and signed with none of it, and the exit's answer to the send itself still decides.
 * The exit's answer and network count only while the radio is connected with a region set, and
 * while the radio knows the exit's key and it is the one kept for it: nothing goes out otherwise.
 */
internal fun readiness(uiState: SendUiState, nowMs: Long): List<ReadyLine> {
    val isRadioReady = uiState.isRadioConnected && !uiState.radioHolds.isRegionMissing
    val isKeyRight = uiState.radioHolds.run { !isExitKeyChanged && !isExitKeyMissing }
    val check = uiState.exitCheck?.takeIf { isRadioReady && isKeyRight && it.isAnswered }
    return listOf(
        when {
            !uiState.isRadioConnected -> ReadyLine.RADIO_OFF
            isRadioReady -> ReadyLine.RADIO_ON
            else -> ReadyLine.RADIO_NO_REGION
        },
        exitLine(uiState, isRadioReady, isAnswered = check != null),
        when {
            check == null || uiState.isAskingExit -> ReadyLine.NETWORK_UNKNOWN
            check.canSendForThisPhone -> ReadyLine.NETWORK_SAME
            else -> ReadyLine.NETWORK_WRONG
        },
        if (exitRateOffer(uiState.exitRates, nowMs)?.halfHourTenths != null) ReadyLine.RATES_HERE else ReadyLine.RATES_NONE,
    )
}

private fun exitLine(uiState: SendUiState, isRadioReady: Boolean, isAnswered: Boolean): ReadyLine = when {
    !uiState.isExitPicked -> ReadyLine.EXIT_NONE
    !isRadioReady -> ReadyLine.EXIT_NEEDS_RADIO
    uiState.radioHolds.isExitKeyChanged -> ReadyLine.EXIT_NEW_KEY
    uiState.radioHolds.isExitKeyMissing -> ReadyLine.EXIT_NO_KEY
    uiState.isAskingExit -> ReadyLine.EXIT_ASKING
    isAnswered -> ReadyLine.EXIT_ANSWERED
    else -> ReadyLine.EXIT_SILENT
}

/** The list above the send form. Not on an exit, which sends through its own node. */
@Composable
internal fun ReadinessList(uiState: SendUiState, nowMs: Long) {
    if (uiState.isExit) return
    Column(modifier = Modifier.fillMaxWidth().testTag("send_ready"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ready_title), style = MaterialTheme.typography.bodyMedium)
        readiness(uiState, nowMs).forEach { line ->
            val color = if (line.isOk) TerminalColors.Phosphor else TerminalColors.TextDim
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (line.isOk) "[x]" else "[ ]",
                    color = color,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
                val time = uiState.exitCheck?.let { clockText(it.atMs) }.orEmpty()
                Text(
                    // Only the exit's line has a place for the time; the others ignore it.
                    stringResource(line.text, time),
                    color = color,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("send_ready_${line.name.lowercase()}"),
                )
            }
        }
        Text(
            stringResource(R.string.ready_optional),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * The phone's running clock, read again every half minute while [heard] is young enough to show,
 * and right when it gets too old, so an old rate never stays on screen.
 */
@Composable
internal fun rememberRatesClock(heard: ExitFeeRates.Heard?): Long {
    var nowMs by remember(heard) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(heard) {
        while (heard != null) {
            nowMs = SystemClock.elapsedRealtime()
            val untilOld = heard.fetchedAtMs + EXIT_RATES_MAX_AGE_MS - nowMs
            if (untilOld <= 0) break
            delay(untilOld.coerceAtMost(EXIT_RATE_TICK_MS))
        }
    }
    return nowMs
}

/** How a send's rate stands against the exit's rate for about half an hour. */
internal enum class RateAgainstExit { BELOW, ENOUGH }

/** Null when there is nothing to compare. A rate is compared as shown, to a tenth of a sat/vB. */
internal fun rateAgainstExit(rateTenths: Long?, offer: ExitRateOffer?): RateAgainstExit? {
    val exit = offer?.halfHourTenths ?: return null
    val mine = rateTenths ?: return null
    return if (mine < exit) RateAgainstExit.BELOW else RateAgainstExit.ENOUGH
}

/** A rate in sat/vB in tenths, rounded the way it is shown. */
internal fun tenthsOf(satPerVb: Double): Long = (satPerVb * RATE_TENTHS).roundToLong()

/**
 * The rate of a built or signed transaction beside the exit's, before it is signed or sent. With
 * [isRateChecked] false the rate is only what a file says, and then it is never called enough.
 */
@Composable
internal fun ExitRateCompare(satPerVb: Double, heard: ExitFeeRates.Heard?, isRateChecked: Boolean = true) {
    val offer = exitRateOffer(heard, rememberRatesClock(heard))
    val mine = tenthsOf(satPerVb)
    val against = rateAgainstExit(mine, offer) ?: return
    val exit = offer?.halfHourTenths ?: return
    if (against == RateAgainstExit.ENOUGH) {
        if (!isRateChecked) return
        Text(
            stringResource(R.string.send_rate_enough, feeRateText(exit)),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_rate_enough"),
        )
        return
    }
    Text(
        stringResource(R.string.send_rate_below, feeRateText(mine.toInt()), feeRateText(exit)),
        color = TerminalColors.Amber,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag("send_rate_below"),
    )
    // Never pushed to a high fee on the exit's word alone.
    if (offer.isHigh) {
        Text(
            stringResource(R.string.send_exit_rate_high),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("send_rate_below_high"),
        )
    }
}

private const val EXIT_RATE_TICK_MS = 30_000L
private const val RATE_TENTHS = 10
