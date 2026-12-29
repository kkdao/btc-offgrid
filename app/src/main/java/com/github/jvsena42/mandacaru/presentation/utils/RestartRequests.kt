package com.github.jvsena42.mandacaru.presentation.utils

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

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

    /** Runs [save] to its end, also when the screen goes meanwhile. The process waits for it before it ends. */
    suspend fun <T> saving(save: suspend () -> T): T {
        saves.update { it + 1 }
        return try {
            withContext(NonCancellable) { save() }
        } finally {
            saves.update { it - 1 }
        }
    }

    /** Runs [save], then asks for the restart that uses what it saved. */
    suspend fun saveAndAsk(save: suspend () -> Unit) = withContext(NonCancellable) {
        saving(save)
        askSoon()
    }

    /** Waits for every [saving] that runs, but not for ever: a node that hangs must not keep the app from restarting. */
    suspend fun awaitSaved() {
        withTimeoutOrNull(SAVE_WAIT) { saves.first { it == 0 } }
    }

    private companion object {
        /** Only for the eye: the setting is on disk when it starts. */
        val PAUSE = 1.seconds

        /** Longer than the longest save: a wallet the node is asked to load, 50 s, and [PAUSE]. */
        val SAVE_WAIT = 60.seconds
    }
}
