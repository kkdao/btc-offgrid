package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OffgridSettingsTest {

    private val prefs = MapPreferences()

    /** Runs every read and write at once, so a test sees the stored values straight away. */
    private fun TestScope.settings() = OffgridSettings(prefs, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

    @Test
    fun `nothing is on before anything is chosen`() = runTest {
        val settings = settings()

        assertFalse(settings.exitMode.value)
        assertFalse(settings.senderOnly.value)
        assertNull(settings.exitId.value)
        assertFalse(settings.isSenderOnly())
    }

    @Test
    fun `what was chosen is read back after a restart`() = runTest {
        settings().apply {
            setExitMode(true)
            setExitId(EXIT)
        }

        val restarted = settings()

        assertTrue(restarted.exitMode.value)
        assertEquals(EXIT, restarted.exitId.value)
    }

    @Test
    fun `sender only is read back after a restart`() = runTest {
        settings().setSenderOnly(true)

        val restarted = settings()

        assertTrue(restarted.senderOnly.value)
        assertTrue(restarted.isSenderOnly())
    }

    @Test
    fun `turning sender only on turns the exit off`() = runTest {
        val settings = settings()
        settings.setExitMode(true)
        settings.setSenderOnly(true)

        assertFalse(settings.exitMode.value)
        assertTrue(settings.senderOnly.value)
        assertEquals(false, prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE])
    }

    @Test
    fun `turning the exit on turns sender only off`() = runTest {
        val settings = settings()
        settings.setSenderOnly(true)
        settings.setExitMode(true)

        assertTrue(settings.exitMode.value)
        assertFalse(settings.senderOnly.value)
        assertEquals(false, prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY])
    }

    @Test
    fun `a phone stored as both starts as sender only with the exit off`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE] = true

        val settings = settings()

        assertTrue(settings.senderOnly.value)
        assertFalse(settings.exitMode.value)
    }

    @Test
    fun `clearing the exit is kept`() = runTest {
        val settings = settings()
        settings.setExitId(EXIT)
        settings.setExitId(null)

        assertNull(settings().exitId.value)
    }

    private companion object {
        const val EXIT = 0xA1B2_C3D4L
    }
}
