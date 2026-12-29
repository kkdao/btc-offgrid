package com.github.jvsena42.mandacaru.presentation.utils

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.data.offgrid.OffgridSettings
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
    fun `a radio choice still in its queue is saved before the app is opened again`() = runTest {
        val preferences = MapPreferences()
        preferences.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        val settings = OffgridSettings(preferences, CoroutineScope(StandardTestDispatcher(testScheduler)), saveQueued = restarts::saveQueued)
        runCurrent()
        settings.setSenderOnly(false)
        var savedAtReopen: Boolean? = null
        launch(UnconfinedTestDispatcher(testScheduler)) {
            restarts.restart(stopNode = {}, reopen = { savedAtReopen = preferences.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] == false })
        }
        assertEquals("opened again with the write still in the queue", null, savedAtReopen)
        runCurrent()
        assertEquals(true, savedAtReopen)

        // One that fails is waited for too, and holds nothing up after it.
        preferences.isFull = true
        settings.setSenderOnly(true)
        var opened = 0
        launch { restarts.restart(stopNode = {}, reopen = { opened++ }) }
        runCurrent()
        assertEquals(1, opened)
    }

    @Test
    fun `every write of a setting is waited for, whoever makes it`() = runTest {
        val key = PreferenceKeys.CURRENT_NETWORK
        val writes = listOf<suspend (PreferencesDataSource) -> Unit>(
            { it.setString(key, "") }, { it.setBoolean(key, true) }, { it.setAll(mapOf(key to "")) },
        )
        for (write in writes) {
            val written = CompletableDeferred<Unit>()
            val slow = object : PreferencesDataSource by MapPreferences() {
                override suspend fun setString(key: PreferenceKeys, value: String) = written.await()
                override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) = written.await()
                override suspend fun setAll(strings: Map<PreferenceKeys, String>, booleans: Map<PreferenceKeys, Boolean>) = written.await()
            }
            var opened = 0
            launch { write(AwaitedPreferences(slow, restarts)) }
            runCurrent()
            launch { restarts.restart(stopNode = {}, reopen = { opened++ }) }
            runCurrent()
            assertEquals(0, opened)
            written.complete(Unit)
            runCurrent()
            assertEquals(1, opened)
        }
    }

    @Test
    fun `an install on a radio is waited for longer than a save, but not for good`() = runTest {
        val isOver = restarts.installBegins()!!
        var isStopped = false
        launch { restarts.stopNodeOnceSaved { isStopped = true } }
        advanceTimeBy(5 * 60_000)
        assertFalse(isStopped)
        isOver()
        runCurrent()
        assertTrue(isStopped)

        // One that hangs: 15 minutes in all, for a restart and for a Stop pressed in between.
        val next = RestartRequests()
        next.installBegins()!!
        var opened = 0
        var isEnded = false
        launch { next.restart(stopNode = {}, reopen = { opened++ }) }
        advanceTimeBy(10 * 60_000)
        launch {
            next.stopNodeOnceSaved {}
            isEnded = true
        }
        advanceTimeBy(5 * 60_000 - 1)
        assertEquals(0, opened)
        assertFalse(isEnded)
        advanceTimeBy(2)
        assertEquals(1, opened)
        assertTrue(isEnded)
        launch { next.restart(stopNode = {}, reopen = { opened++ }) }
        runCurrent()
        assertEquals("a second one waits no more", 2, opened)
    }

    @Test
    fun `no install begins once a restart has`() = runTest {
        val writing = CompletableDeferred<Unit>()
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch { restarts.saving { writing.await() } }
        runCurrent()
        var opened = 0
        launch { restarts.restart(stopNode = {}, reopen = { opened++ }) }
        runCurrent()
        assertEquals("still waits for a setting", 0, opened)
        assertEquals(null, restarts.installBegins())
        writing.complete(Unit)
        runCurrent()
        assertEquals(1, opened)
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
