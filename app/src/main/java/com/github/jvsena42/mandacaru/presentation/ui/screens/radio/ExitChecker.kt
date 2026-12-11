package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * Asks the picked exit which network its node runs, and for its fee rates. One per app, so
 * the Radio tab's "check this exit" and the send form's fee rate button share one ask at a time
 * and one result. What the exit says is its claim; the send's own answer still decides.
 */
class ExitChecker(
    private val link: RadioLink,
    private val settings: OffgridSettings,
    private val log: RadioLog,
    private val exitRates: ExitFeeRates? = null,
) {
    private val busy = Mutex()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _last = MutableStateFlow<ExitCheck?>(null)

    /** The last check, for the exit it names. */
    val last: StateFlow<ExitCheck?> = _last.asStateFlow()

    /** Asks the picked exit; does nothing with no exit picked or while an ask runs. */
    suspend fun check() {
        val exit = settings.exitId.value ?: return
        if (!busy.tryLock()) return
        try {
            _isChecking.value = true
            _last.value = null
            val mine = runSuspendCatching { settings.network() }.getOrNull()
            val status = OffgridSender(link, mine ?: OffgridNetwork.BITCOIN).askStatus(exit)
            val answered = status as? OffgridSender.ExitStatus.Answered
            val rates = answered?.feeRates
            when {
                // Only when this phone's network is known and the exit said its node runs it.
                rates != null && mine != null && answered.network == mine -> exitRates?.put(exit, mine, rates)
                // An exit that now says it can't send for this phone keeps no earlier offer.
                answered != null && (answered.network != mine || !answered.hasNode) -> exitRates?.clear(exit)
            }
            val check = exitCheckOf(exit, status, mine)
            log.add("Sender: exit check, ${check.text}")
            _last.value = check
        } finally {
            _isChecking.value = false
            busy.unlock()
        }
    }
}
