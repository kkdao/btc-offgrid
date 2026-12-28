package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.domain.offgrid.CheckNote
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridCodec
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridMessage
import com.github.jvsena42.mandacaru.fakes.FakeRadioLink
import com.github.jvsena42.mandacaru.fakes.mesh
import com.github.jvsena42.mandacaru.fakes.plus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioCheckListenerTest {

    private val link = FakeRadioLink()
    private val heard = mutableListOf<CheckNote>()

    private fun note(note: CheckNote, sessionId: Int = SESSION, attempt: Int = ATTEMPT) =
        OffgridCodec.encode(OffgridMessage.Checked(sessionId, note, attempt))

    @Test
    fun `only a note about this press from this exit counts`() = runTest {
        RadioCheckListener(link).start(backgroundScope, StandardTestDispatcher(testScheduler), PRESS, Job(), heard::add)

        link.receive(EXIT, note(CheckNote.CHECKED, attempt = ATTEMPT - 1))
        link.receive(EXIT, note(CheckNote.CHECKED, sessionId = SESSION + 1))
        link.receive(EXIT + 1, note(CheckNote.CHECKED))
        link.receive(EXIT, note(CheckNote.CHECKED), encrypted = false)
        link.exitKey = "07"
        link.receive(EXIT, note(CheckNote.CHECKED), key = "08")
        runCurrent()
        assertEquals(emptyList<CheckNote>(), heard)

        link.receive(EXIT, note(CheckNote.CONFLICT), key = "07")
        runCurrent()
        assertEquals(listOf(CheckNote.CONFLICT), heard)
    }

    @Test
    fun `it listens as long as the send takes and a while after, then no more`() = runTest {
        val send = Job()
        RadioCheckListener(link).start(backgroundScope, StandardTestDispatcher(testScheduler), PRESS, send, heard::add)

        advanceTimeBy(60 * 60 * 1000L)
        link.receive(EXIT, note(CheckNote.CHECKED))
        runCurrent()
        assertEquals(1, heard.size)

        send.complete()
        advanceTimeBy(RadioCheckListener.LATE_NOTE_MS - 1)
        link.receive(EXIT, note(CheckNote.CHECKED))
        runCurrent()
        assertEquals(2, heard.size)

        advanceTimeBy(2)
        link.receive(EXIT, note(CheckNote.CHECKED))
        runCurrent()
        assertEquals(2, heard.size)
    }

    private companion object {
        val EXIT = mesh(0xE1L)
        const val SESSION = 77
        const val ATTEMPT = 5
        val PRESS = RadioPress(EXIT, SESSION, ATTEMPT)
    }
}
