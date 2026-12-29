package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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
    fun `the radio picked is read back after a restart, and a disconnect forgets it`() = runTest {
        settings().setRadioAddress(ADDRESS)

        assertEquals(ADDRESS, settings().radioAddress())

        settings().setRadioAddress(null)

        assertNull(settings().radioAddress())
    }

    @Test
    fun `each kind of radio has its own exit and radio, and finds them again`() = runTest {
        fun reticulum() = OffgridSettings(prefs, CoroutineScope(UnconfinedTestDispatcher(testScheduler)), RadioKind.RETICULUM)
        settings().apply {
            setExitId(EXIT)
            setRadioAddress(ADDRESS)
        }
        assertNull(reticulum().exitId.value)
        assertNull(reticulum().radioAddress())

        val phone = RadioId.reticulum("ab".repeat(16))
        reticulum().apply {
            setExitId(phone)
            setRadioAddress("AA:BB:CC:DD:EE:02")
        }

        assertEquals(phone, reticulum().exitId.value)
        assertEquals("AA:BB:CC:DD:EE:02", reticulum().radioAddress())
        assertEquals(EXIT, settings().exitId.value)
        assertEquals(ADDRESS, settings().radioAddress())
    }

    @Test
    fun `the node stays as it started until the next restart`() = runTest {
        val settings = settings()
        assertEquals(false, settings.nodeOff.value)

        settings.setSenderOnly(true)

        assertEquals(false, settings.nodeOff.value)
        assertEquals(true, settings().nodeOff.value)
    }

    @Test
    fun `whether the node is off is unknown until the setting is read`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        assertNull(settings.nodeOff.value)

        testScheduler.advanceUntilIdle()
        assertEquals(true, settings.nodeOff.value)
    }

    @Test
    fun `a sender only setting that cannot be read leaves the node on`() = runTest {
        val failingRead = object : PreferencesDataSource by prefs {
            override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean): Boolean =
                throw IOException("unreadable")
        }

        val settings = OffgridSettings(failingRead, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        assertEquals(false, settings.nodeOff.value)
        assertFalse(settings.isSenderOnly())
    }

    @Test
    fun `the node off line is set even when the exit settings cannot be read`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        val failingExitRead = object : PreferencesDataSource by prefs {
            override suspend fun getString(key: PreferenceKeys, defaultValue: String): String =
                throw IOException("unreadable")
        }

        val settings = OffgridSettings(failingExitRead, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        assertEquals(true, settings.nodeOff.value)
        assertTrue(settings.isSenderOnly())
    }

    @Test
    fun `whether the node starts is answered from the start value for the whole run`() = runTest {
        val settings = settings()
        settings.setSenderOnly(true)

        assertFalse(settings.isSenderOnly())

        val restarted = settings()
        restarted.setSenderOnly(false)

        assertTrue(restarted.isSenderOnly())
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

    @Test
    fun `a choice made before the first read finishes is kept`() = runTest {
        prefs.strings[PreferenceKeys.OFFGRID_EXIT_ID] = "7"
        // Nothing runs until the test says so: the first read is still waiting.
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setExitMode(true)
        settings.setExitId(EXIT)
        testScheduler.advanceUntilIdle()

        assertTrue(settings.exitMode.value)
        assertEquals(EXIT, settings.exitId.value)
        assertEquals(true, prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE])
    }

    @Test
    fun `a stored sender only is not forgotten when exit mode is switched off before the first read`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY] = true
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setExitMode(false)
        testScheduler.advanceUntilIdle()

        assertTrue(settings.senderOnly.value)
        assertFalse(settings.exitMode.value)
    }

    @Test
    fun `a stored exit mode is not forgotten when sender only is switched off before the first read`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE] = true
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setSenderOnly(false)
        testScheduler.advanceUntilIdle()

        assertTrue(settings.exitMode.value)
        assertFalse(settings.senderOnly.value)
    }

    @Test
    fun `sender only chosen before the first read keeps a stored exit mode off`() = runTest {
        prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE] = true
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setSenderOnly(true)
        testScheduler.advanceUntilIdle()

        assertTrue(settings.senderOnly.value)
        assertFalse(settings.exitMode.value)
    }

    @Test
    fun `quick switches are stored in the order they were made`() = runTest {
        val settings = OffgridSettings(prefs, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setExitMode(true)
        settings.setSenderOnly(true)
        settings.setExitMode(true)
        testScheduler.advanceUntilIdle()

        assertEquals(true, prefs.booleans[PreferenceKeys.OFFGRID_EXIT_MODE])
        assertEquals(false, prefs.booleans[PreferenceKeys.OFFGRID_SENDER_ONLY])
        assertTrue(settings.exitMode.value)
    }

    @Test
    fun `a slow write is not overtaken by the ones made after it`() = runTest {
        val slowFirst = SlowFirstWritePreferences()
        val settings = OffgridSettings(slowFirst, CoroutineScope(StandardTestDispatcher(testScheduler)))

        settings.setExitId(mesh(1))
        settings.setExitId(mesh(2))
        settings.setExitId(mesh(3))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("1", "2", "3"), slowFirst.written)
    }

    @Test
    fun `a choice that could not be saved is told, each on its own, until it is saved`() = runTest {
        val settings = settings()
        prefs.isFull = true
        settings.setSenderOnly(true)
        assertEquals(setOf(OffgridSettings.Choice.ROLE), settings.notKept.value)
        settings.setExitId(EXIT)
        settings.setRadioAddress(ADDRESS)
        assertEquals(OffgridSettings.Choice.entries.toSet(), settings.notKept.value)
        assertFalse("the one before is back after a restart", settings().senderOnly.value)

        prefs.isFull = false
        settings.setRadioAddress(ADDRESS)
        assertEquals(setOf(OffgridSettings.Choice.ROLE, OffgridSettings.Choice.EXIT), settings.notKept.value)
        settings.setExitMode(true)
        settings.setExitId(EXIT)
        assertTrue(settings.notKept.value.isEmpty())
    }

    @Test
    fun `a role undone after a write that failed is stored as it is shown`() = runTest {
        settings().setExitMode(true)
        val settings = settings()
        prefs.isFull = true
        settings.setSenderOnly(true)
        prefs.isFull = false
        settings.setSenderOnly(false)
        assertTrue(settings.notKept.value.isEmpty())
        assertFalse(settings.exitMode.value)
        assertFalse("the exit is off after a restart too", settings().exitMode.value)

        settings().setSenderOnly(true)
        val other = settings()
        prefs.isFull = true
        other.setExitMode(true)
        prefs.isFull = false
        other.setExitMode(false)
        assertFalse("and so is sender only", settings().senderOnly.value)
    }

    @Test
    fun `a failed write does not stop the next one`() = runTest {
        val failing = FailingOncePreferences()
        val settings = OffgridSettings(failing, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        settings.setExitId(EXIT)
        settings.setExitMode(true)

        assertEquals("the failing write was tried", 1, failing.failedWrites)
        assertEquals(true, failing.booleans[PreferenceKeys.OFFGRID_EXIT_MODE])
    }

    /** The first write takes a second; with one job per write the later ones would finish before it. */
    private class SlowFirstWritePreferences : PreferencesDataSource {
        val written = mutableListOf<String>()
        override suspend fun setString(key: PreferenceKeys, value: String) {
            if (written.isEmpty() && value == "1") delay(1_000)
            written += value
        }
        override suspend fun getString(key: PreferenceKeys, defaultValue: String) = defaultValue
        override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) = Unit
        override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean) = defaultValue
    }

    private class FailingOncePreferences : PreferencesDataSource {
        val booleans = mutableMapOf<PreferenceKeys, Boolean>()
        var failedWrites = 0
        override suspend fun setString(key: PreferenceKeys, value: String) {
            failedWrites++
            error("disk full")
        }
        override suspend fun getString(key: PreferenceKeys, defaultValue: String) = defaultValue
        override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) { booleans[key] = value }
        override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean) = booleans[key] ?: defaultValue
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:01"
        val EXIT = mesh(0xA1B2_C3D4L)
    }
}
