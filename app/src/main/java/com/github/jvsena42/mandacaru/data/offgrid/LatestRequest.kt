package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin

/**
 * Runs requests one at a time, in the order they were made, in [scope]. A newer request first
 * ends the one before it, so "disconnect" does not wait behind a connection that is still
 * being tried. A caller that goes away ends nothing: its request runs on.
 *
 * Every request must leave things so the next one can start from them, also when it is ended
 * half way.
 */
class LatestRequest(private val scope: CoroutineScope) {
    private val lock = Any()
    private var last: Job? = null

    /** Returns once [block] has finished or a newer request has ended it. */
    suspend fun run(block: suspend () -> Unit) {
        val request = synchronized(lock) {
            val previous = last
            scope.async {
                previous?.cancelAndJoin()
                // A failure is carried to the caller; it must not take the scope down with it.
                runSuspendCatching { block() }
            }.also { last = it }
        }
        request.join()
        if (!request.isCancelled) request.await().getOrThrow()
    }
}
