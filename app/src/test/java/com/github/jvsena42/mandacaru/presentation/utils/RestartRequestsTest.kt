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
            restarts.saveAndAsk(onNotSaved = {}) {
                writing.await()
                isSaved = true
            }
        }
        runCurrent()
        screen.cancel()
        var savedAtStop: Boolean? = null
        launch { restarts.stopNodeOnceSaved { savedAtStop = isSaved } }
        runCurrent()
        assertEquals(null, savedAtStop)
        writing.complete(Unit)
        runCurrent()
        assertEquals(true, savedAtStop)
        advanceTimeBy(1_001)
        assertTrue(restarts.isAsked.value)
    }

    @Test
    fun `a save that hangs holds the restart up for a minute and no longer`() = runTest {
        val hanging = CompletableDeferred<Unit>()
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch { restarts.saving { hanging.await() } }
        runCurrent()
        var isThrough = false
        launch { restarts.stopNodeOnceSaved { isThrough = true } }
        advanceTimeBy(60_000)
        assertFalse(isThrough)
        advanceTimeBy(1)
        assertTrue(isThrough)
    }

    @Test
    fun `a save that begins while the node stops is waited for before the app ends`() = runTest {
        val writing = CompletableDeferred<Unit>()
        val screen = CoroutineScope(StandardTestDispatcher(testScheduler))
        var isEnding = false
        launch {
            restarts.stopNodeOnceSaved { screen.launch { restarts.saving { writing.await() } }.also { yield() } }
            isEnding = true
        }
        runCurrent()
        assertFalse(isEnding)
        writing.complete(Unit)
        runCurrent()
        assertTrue(isEnding)
    }

    @Test
    fun `Stop pressed before or during a restart ends the app and does not open it again`() = runTest {
        var opened = 0
        restarts.restart(stopNode = {}, reopen = { opened++ })
        assertEquals(1, opened)
        restarts.restart(stopNode = { restarts.stopping() }, reopen = { opened++ })
        restarts.restart(stopNode = {}, reopen = { opened++ })
        assertEquals(1, opened)
    }

    @Test
    fun `a save that fails says so, asks for no restart and is not waited for`() = runTest {
        var isSaid = false
        restarts.saveAndAsk(onNotSaved = { isSaid = true }) { error("no space left") }
        assertTrue(isSaid)
        assertFalse(restarts.isAsked.value)
        restarts.stopNodeOnceSaved {}
        assertEquals(0L, testScheduler.currentTime)
    }
}
