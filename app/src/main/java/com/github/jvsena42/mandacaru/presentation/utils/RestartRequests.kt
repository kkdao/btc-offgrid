package com.github.jvsena42.mandacaru.presentation.utils

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/**
 * Restarts of the app that a saved setting needs. One per app and read by the activity, not by the
 * page that asks: a page the user has left reads nothing, and the node would run on without the
 * setting. An ask nobody reads yet waits.
 */
class RestartRequests {
    private val asks = Channel<Unit>(Channel.CONFLATED)
    val asked: Flow<Unit> = asks.receiveAsFlow()

    /**
     * Asks once the screen had time to show what was saved. Not stopped half way when that screen
     * goes: the setting is saved already.
     */
    suspend fun askSoon() = withContext(NonCancellable) {
        delay(PAUSE)
        asks.trySend(Unit)
        Unit
    }

    private companion object {
        /** Only for the eye: the setting is on disk when it starts. */
        val PAUSE = 1.seconds
    }
}
