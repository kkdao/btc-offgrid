package com.github.jvsena42.mandacaru.presentation.utils

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The settings of [store], each write of which a restart or Stop waits for, whoever makes it. */
class AwaitedPreferences(
    private val store: PreferencesDataSource,
    private val restarts: RestartRequests,
) : PreferencesDataSource by store {
    override suspend fun setString(key: PreferenceKeys, value: String) = restarts.saving { store.setString(key, value) }

    override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) = restarts.saving { store.setBoolean(key, value) }

    override suspend fun setAll(strings: Map<PreferenceKeys, String>, booleans: Map<PreferenceKeys, Boolean>) =
        restarts.saving { store.setAll(strings, booleans) }
}

/**
 * Restarts of the app that a saved setting needs, and the saves a restart has to wait for. One per
 * app and read by the activity, not by the page that asks: a page the user has left reads nothing,
 * and the node would run on without the setting.
 */
class RestartRequests {
    private val _isAsked = MutableStateFlow(false)

    /** Stays true until the process ends, so an activity that goes before it restarts loses nothing. */
    val isAsked: StateFlow<Boolean> = _isAsked.asStateFlow()

    private val saves = MutableStateFlow(0)

    /** Asks once the screen had time to show what was saved. Not stopped half way when that screen goes. */
    suspend fun askSoon() = withContext(NonCancellable) {
        delay(PAUSE)
        _isAsked.value = true
    }

    /** Runs [save] to its end, also when the screen goes meanwhile. The process waits for it before it ends, a minute at most. */
    suspend fun <T> saving(save: suspend () -> T): T {
        saves.update { it + 1 }
        return try {
            withContext(NonCancellable) { save() }
        } finally {
            saves.update { it - 1 }
        }
    }

    /**
     * Counts a save that is queued, from this call until the returned one, which is made when it is
     * over: with its start alone counted, a restart asked for right after would not wait for it.
     */
    fun saveQueued(): () -> Unit {
        saves.update { it + 1 }
        return { saves.update { it - 1 } }
    }

    private val installs = MutableStateFlow(0)
    private val installLock = Any()

    /** A restart or an end of the app has begun, and nothing takes it back. */
    private var isEnding = false

    /** The wait for the installs is over, for whoever else waits for them too: there is one wait in all. */
    private val isInstallWaitOver = MutableStateFlow(false)

    /**
     * Counts an install on a radio from this call until the returned one. The radio has no
     * firmware half way, so the app waits longer for it than for a save. Null when the app is
     * about to end: that wait could be over, so none may begin.
     */
    fun installBegins(): (() -> Unit)? = synchronized(installLock) {
        if (isEnding) return null
        installs.update { it + 1 }
        return { installs.update { it - 1 } }
    }

    /** Runs [save], then asks for the restart that uses what it saved, or runs [onNotSaved] when it fails, as with no space left. */
    suspend fun saveAndAsk(onNotSaved: () -> Unit, save: suspend () -> Unit) = withContext(NonCancellable) {
        if (runSuspendCatching { saving(save) }.isSuccess) askSoon() else onNotSaved()
    }

    /**
     * Runs [stopNode] with nothing being saved, for a restart or an end of the app that comes next. The
     * node is up until then, so a wallet it is taking gets its answer and its year is saved. Each wait
     * has an end: a node that hangs must not keep the app from restarting.
     */
    suspend fun stopNodeOnceSaved(stopNode: suspend () -> Unit) {
        synchronized(installLock) { isEnding = true }
        withTimeoutOrNull(INSTALL_WAIT) { combine(installs, isInstallWaitOver) { count, isOver -> count == 0 || isOver }.first { it } }
        isInstallWaitOver.value = true
        awaitSaved()
        stopNode()
        // One that began while the node stopped.
        awaitSaved()
    }

    /** Stops the node and then runs [reopen], unless the user pressed Stop: the service ends the app then. */
    suspend fun restart(stopNode: suspend () -> Unit, reopen: () -> Unit) {
        stopNodeOnceSaved(stopNode)
        if (!isStopping) reopen()
    }

    private suspend fun awaitSaved() {
        withTimeoutOrNull(SAVE_WAIT) { saves.first { it == 0 } }
    }

    /** The user has pressed Stop: the app ends, and a restart asked for before or after that must not open it again. */
    @Volatile private var isStopping = false

    fun stopping() {
        isStopping = true
    }

    private companion object {
        /** Only for the eye: the setting is on disk when it starts. */
        val PAUSE = 1.seconds

        /** Longer than the longest save: a wallet the node is asked to load, 50 s, and [PAUSE]. */
        val SAVE_WAIT = 60.seconds

        /** An install takes a few minutes, and ends by itself when the radio goes silent. */
        val INSTALL_WAIT = 15.minutes
    }
}
