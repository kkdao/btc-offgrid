package com.github.jvsena42.mandacaru.data.offgrid

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LatestRequestTest {

    private fun TestScope.requests() = LatestRequest(CoroutineScope(StandardTestDispatcher(testScheduler)))

    @Test
    fun `requests run one at a time in the order they were made`() = runTest {
        val requests = requests()
        val seen = mutableListOf<String>()

        // Each is cut short by the next, but only after it has started, and never overlaps it.
        for (name in listOf("a", "b", "c")) {
            launch {
                requests.run {
                    seen += "$name starts"
                    try {
                        delay(1_000)
                    } finally {
                        seen += "$name ends"
                    }
                }
            }
            runCurrent()
        }
        advanceUntilIdle()

        assertEquals(listOf("a starts", "a ends", "b starts", "b ends", "c starts", "c ends"), seen)
    }

    @Test
    fun `a newer request ends the one before it and then runs`() = runTest {
        val requests = requests()
        var connectEnded = false
        var disconnected = false
        val connecting = launch {
            requests.run {
                try {
                    awaitCancellation()
                } finally {
                    connectEnded = true
                }
            }
        }
        runCurrent()

        requests.run { disconnected = true }

        assertTrue(connectEnded)
        assertTrue(disconnected)
        assertTrue("the first caller is told its request is over", connecting.isCompleted)
        assertFalse("and is not cancelled itself", connecting.isCancelled)
    }

    @Test
    fun `a newer request waits for the part of the older one that must not be cut short`() = runTest {
        val requests = requests()
        val seen = mutableListOf<String>()
        launch {
            requests.run {
                withContext(NonCancellable) {
                    delay(5_000)
                    seen += "close finished"
                }
            }
        }
        runCurrent()

        requests.run { seen += "next started" }

        assertEquals(listOf("close finished", "next started"), seen)
    }

    @Test
    fun `a third request does not start while the first is still closing`() = runTest {
        val requests = requests()
        val seen = mutableListOf<String>()
        launch {
            requests.run {
                withContext(NonCancellable) {
                    delay(5_000)
                    seen += "first closed"
                }
            }
        }
        runCurrent()
        // The second is ended by the third while it still waits for the first.
        launch { requests.run { seen += "second ran" } }
        runCurrent()

        requests.run { seen += "third ran" }

        assertEquals(listOf("first closed", "third ran"), seen)
    }

    @Test
    fun `a caller that goes away does not end its request`() = runTest {
        val requests = requests()
        var finished = false
        val caller = launch {
            requests.run {
                delay(1_000)
                finished = true
            }
        }
        runCurrent()

        caller.cancel()
        advanceUntilIdle()

        assertTrue(finished)
    }

    @Test
    fun `a request that fails tells its caller and does not stop the next`() = runTest {
        val requests = requests()

        val failure = runCatching { requests.run { error("no Bluetooth") } }.exceptionOrNull()
        var ran = false
        requests.run { ran = true }

        assertEquals("no Bluetooth", failure?.message)
        assertTrue(ran)
    }
}
