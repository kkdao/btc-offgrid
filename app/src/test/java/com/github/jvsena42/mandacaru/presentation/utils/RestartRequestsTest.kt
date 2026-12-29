package com.github.jvsena42.mandacaru.presentation.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestartRequestsTest {

    // What can hang runs outside the test's own scope, or a failing test would wait for it.
    private val restarts = RestartRequests()

    @Test
    fun `an activity that goes in the moment the restart is asked for leaves it to the next one`() = runTest {
        var restarted = ""
        // Reads that it is asked for and goes before it can act on it.
        val first = launch {
            restarts.isAsked.first { it }
            currentCoroutineContext().cancel()
            yield()
            restarted += "first"
        }
        launch { restarts.askSoon() }
        advanceTimeBy(1_001)
        assertTrue(first.isCancelled)
        launch {
            restarts.isAsked.first { it }
            restarted += "next"
        }
        runCurrent()
        assertEquals("next", restarted)
    }

    @Test
    fun `a save goes on when its screen goes, and the restart waits for it`() = runTest {
        val writing = CompletableDeferred<Unit>()
        var isSaved = false
        val screen = CoroutineScope(StandardTestDispatcher(testScheduler)).launch {
            restarts.saveAndAsk {
                writing.await()
                isSaved = true
            }
        }
        runCurrent()
        screen.cancel()
        var savedAtRestart: Boolean? = null
        launch {
            restarts.awaitSaved()
            savedAtRestart = isSaved
        }
        runCurrent()
        assertEquals(null, savedAtRestart)
        writing.complete(Unit)
        runCurrent()
        assertEquals(true, savedAtRestart)
        advanceTimeBy(1_001)
        assertTrue(restarts.isAsked.value)
    }

    @Test
    fun `a save that hangs holds the restart up for a minute and no longer`() = runTest {
        val hanging = CompletableDeferred<Unit>()
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch { restarts.saving { hanging.await() } }
        runCurrent()
        var isThrough = false
        launch {
            restarts.awaitSaved()
            isThrough = true
        }
        advanceTimeBy(60_000)
        assertFalse(isThrough)
        advanceTimeBy(1)
        assertTrue(isThrough)
    }

    @Test
    fun `a save that fails is not waited for`() = runTest {
        runCatching { restarts.saving { error("no space left") } }
        restarts.awaitSaved()
        assertEquals(0L, testScheduler.currentTime)
    }
}
