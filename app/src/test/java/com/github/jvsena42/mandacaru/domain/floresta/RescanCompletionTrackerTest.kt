package com.github.jvsena42.mandacaru.domain.floresta

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RescanCompletionTrackerTest {

    private val tracker = RescanCompletionTracker()

    @Test
    fun `polls before a trigger say nothing`() {
        assertNull(tracker.onPoll(rescanInProgress = false, rescanError = null))
        assertNull(tracker.onPoll(rescanInProgress = true, rescanError = null))
    }

    @Test
    fun `a rescan is completed once the node stops reporting it without an error`() {
        tracker.onTriggered()
        assertNull(tracker.onPoll(rescanInProgress = true, rescanError = null))
        assertNull(tracker.onPoll(rescanInProgress = true, rescanError = null))
        assertEquals(RescanOutcome.Completed, tracker.onPoll(rescanInProgress = false, rescanError = null))
        assertNull(tracker.onPoll(rescanInProgress = false, rescanError = null))
    }

    @Test
    fun `a rescan that ended with an error is reported as failed once`() {
        tracker.onTriggered()
        assertNull(tracker.onPoll(rescanInProgress = true, rescanError = null))
        assertEquals(
            RescanOutcome.Failed("rescan ticket was not found"),
            tracker.onPoll(rescanInProgress = false, rescanError = "rescan ticket was not found"),
        )
        assertNull(tracker.onPoll(rescanInProgress = false, rescanError = "rescan ticket was not found"))
    }

    @Test
    fun `a completed rescan that could not be noted is said again until it is, with no new trigger`() = runTest {
        tracker.onTriggered()
        assertEquals(RescanOutcome.Completed, tracker.onPoll(rescanInProgress = false, rescanError = null))
        val failed = runCatching { tracker.noteCompleted { throw IOException("no space left") } }
        assertTrue("the poll ends there", failed.exceptionOrNull() is IOException)

        assertEquals(RescanOutcome.Completed, tracker.onPoll(rescanInProgress = false, rescanError = null))
        var saved = 0
        tracker.noteCompleted { saved++ }
        assertEquals(1, saved)
        assertNull(tracker.onPoll(rescanInProgress = false, rescanError = null))
    }

    @Test
    fun `a note cut off by a new poll is said again too`() = runTest {
        tracker.onTriggered()
        tracker.onPoll(rescanInProgress = false, rescanError = null)
        val poll = launch { tracker.noteCompleted { awaitCancellation() } }
        runCurrent()
        poll.cancelAndJoin()
        assertEquals(RescanOutcome.Completed, tracker.onPoll(rescanInProgress = false, rescanError = null))
    }

    @Test
    fun `a short rescan that finished before the first poll still completes`() {
        tracker.onTriggered()
        assertEquals(RescanOutcome.Completed, tracker.onPoll(rescanInProgress = false, rescanError = null))
    }
}
