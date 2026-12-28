package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    /** The ask that runs now and the exit it asks. */
    private class Running(val exit: Long, val job: Job)

    private val gate = Mutex()
    private var running: Running? = null

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _last = MutableStateFlow<ExitCheck?>(null)

    /** The last check, for the exit it names. */
    val last: StateFlow<ExitCheck?> = _last.asStateFlow()

    /**
     * Asks the picked exit and returns when the ask has ended. Does nothing with no exit picked,
     * or while an ask to that same exit runs. An ask still running for another exit, one picked
     * before, is stopped first and has ended before the new one starts: the user tries exits one
     * after another, and each pick gets its own answer.
     */
    suspend fun check() {
        start(settings.exitId.value ?: return, isNewKey = false)
    }

    /**
     * The user accepted a new key for [exit]. An ask to it that still runs is stopped and has
     * ended first, and what it said before, its last check and its fee rates, is dropped: all
     * of that was heard under the earlier key. When it is the picked exit it is then asked
     * again, and this returns when that ask has ended.
     */
    suspend fun keyAccepted(exit: Long) = start(exit, isNewKey = true)

    private suspend fun start(exit: Long, isNewKey: Boolean) {
        coroutineScope {
            val mine = gate.withLock {
                val old = running?.takeIf { it.job.isActive }
                if (!isNewKey && old?.exit == exit) return@withLock null
                // Only the picked exit is asked. A plain check is always for the picked one.
                val isPicked = !isNewKey || settings.exitId.value == exit
                if (old != null && (old.exit == exit || isPicked)) old.job.cancelAndJoin()
                if (isNewKey) {
                    // After the stopped ask has ended: it can no longer put back what is dropped here.
                    exitRates?.clear(exit)
                    if (_last.value?.exitId == exit) _last.value = null
                }
                if (!isPicked) return@withLock null
                launch(start = CoroutineStart.LAZY) { ask(exit) }.also { running = Running(exit, it) }
            }
            mine?.start()
        }
    }

    private suspend fun ask(exit: Long) {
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
        }
    }
}
