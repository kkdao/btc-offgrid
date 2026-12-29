package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.data.offgrid.ExitFeeRates
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridSender
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLog
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** The ask that runs now and the exit it asks. */
    private class Running(val exit: RadioId, val job: Job)

    private val gate = Mutex()
    private var running: Running? = null

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _last = MutableStateFlow<ExitCheck?>(null)

    /** The last check, for the exit it names. */
    val last: StateFlow<ExitCheck?> = _last.asStateFlow()

    private val _radioChanges = MutableStateFlow(0)

    /** How many times a radio, the same one again included, or none was picked for this phone, so that other asks let go too. */
    val radioChanges: StateFlow<Int> = _radioChanges.asStateFlow()

    private val _keyAccepts = MutableStateFlow<Map<RadioId, Int>>(emptyMap())

    /** How many times a new key was accepted for each exit, so that others drop what they heard from it too. */
    val keyAccepts: StateFlow<Map<RadioId, Int>> = _keyAccepts.asStateFlow()

    /**
     * Asks the picked exit and returns when the ask has ended. Does nothing with no exit picked,
     * or while an ask to that same exit runs. An ask still running for another exit, one picked
     * before, is stopped first and has ended before the new one starts: the user tries exits one
     * after another, and each pick gets its own answer. An ask that was stopped and has not ended
     * yet is waited for as well.
     */
    suspend fun check() {
        val exit = settings.exitId.value ?: return
        coroutineScope {
            val mine = gate.withLock {
                val old = running?.takeIf { !it.job.isCompleted }
                if (old != null && old.exit == exit && old.job.isActive) return@withLock null
                old?.job?.cancelAndJoin()
                // Another exit picked during that wait: the check of that pick asks it.
                if (settings.exitId.value != exit) return@withLock null
                launch(start = CoroutineStart.LAZY) { ask(exit) }.also { running = Running(exit, it) }
            }
            mine?.start()
        }
    }

    /**
     * The user accepted a new key for [exit], and it is saved. What the exit said before, its
     * last check and its fee rates, was heard under the earlier key and is dropped at once, before
     * any wait. An ask to it that still runs is then stopped, and what it put back until it ended
     * is dropped too. None of this is stopped half way when the caller is. Nobody is asked here:
     * the caller checks the exit again.
     */
    suspend fun keyAccepted(exit: RadioId) {
        drop(exit)
        _keyAccepts.update { it + (exit to (it[exit] ?: 0) + 1) }
        withContext(NonCancellable) {
            gate.withLock {
                running?.takeIf { it.exit == exit }?.job?.cancelAndJoin()
                drop(exit)
            }
        }
    }

    private fun drop(exit: RadioId) {
        exitRates?.clear(exit)
        _last.update { check -> check?.takeUnless { it.exitId == exit } }
    }

    /**
     * Another radio was picked for this phone, or none. An ask that still runs left through the
     * radio before and gets no answer through this one, so it is stopped and has ended when this
     * returns: the exit can be checked again at once. The change itself counts at once, before
     * that wait, so nothing else that was asked through the radio before is taken meanwhile. What
     * an exit said before, its last check and its fee rates, is dropped too: through this radio it
     * can be out of reach.
     */
    suspend fun radioChanged() {
        _radioChanges.update { it + 1 }
        dropAll()
        withContext(NonCancellable) {
            gate.withLock {
                running?.job?.cancelAndJoin()
                dropAll()
            }
        }
    }

    private fun dropAll() {
        exitRates?.clearAll()
        _last.value = null
    }

    private suspend fun ask(exit: RadioId) {
        try {
            _isChecking.value = true
            _last.value = null
            val askedAt = _radioChanges.value
            val mine = runSuspendCatching { settings.network() }.getOrNull()
            val status = OffgridSender(link, mine ?: OffgridNetwork.BITCOIN).askStatus(exit)
            // Another radio was picked while the exit was asked: the answer came through the one before.
            if (_radioChanges.value != askedAt) return
            val answered = status as? OffgridSender.ExitStatus.Answered
            val rates = answered?.feeRates
            when {
                // Only when this phone's network is known and the exit said its node runs it.
                rates != null && mine != null && answered.network == mine -> exitRates?.put(exit, mine, rates)
                // An exit that now says it can't send for this phone keeps no earlier offer.
                answered != null && (answered.network != mine || !answered.hasNode) -> exitRates?.clear(exit)
            }
            val check = exitCheckOf(exit, status, mine).copy(atMs = nowMs(), radioChanges = askedAt)
            log.add("Sender: exit check, ${check.text}")
            _last.value = check
        } finally {
            _isChecking.value = false
        }
    }
}
