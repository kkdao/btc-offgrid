package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExitKeysTest {

    private val prefs = MapPreferences()

    private fun TestScope.settings(exit: Long? = EXIT) =
        OffgridSettings(prefs, CoroutineScope(UnconfinedTestDispatcher(testScheduler))).apply { setExitId(exit) }

    @Test
    fun `the first key of the picked exit is kept, and another one later is refused, after a restart too`() = runTest {
        val keys = ExitKeys(prefs, settings())

        assertEquals(KeyCheck.OK, keys.check(EXIT, FIRST))
        assertEquals(KeyCheck.OK, keys.check(EXIT, FIRST))
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, OTHER))
        // Asking again doesn't make it the known one.
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, OTHER))
        assertEquals(KeyCheck.CHANGED, ExitKeys(prefs, settings()).check(EXIT, OTHER))
    }

    @Test
    fun `only the key the user trusts is taken in its place`() = runTest {
        val keys = ExitKeys(prefs, settings())
        keys.check(EXIT, FIRST)

        keys.trust(EXIT, OTHER)

        assertEquals(KeyCheck.OK, keys.check(EXIT, OTHER))
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, FIRST))
        assertEquals(OTHER, keys.known.value[EXIT])
    }

    @Test
    fun `picking another exit and coming back keeps the first one's key`() = runTest {
        val settings = settings()
        val keys = ExitKeys(prefs, settings)
        keys.check(EXIT, FIRST)
        settings.setExitId(SECOND)
        assertEquals(KeyCheck.OK, keys.check(SECOND, OTHER))
        settings.setExitId(EXIT)

        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, OTHER))
    }

    @Test
    fun `an exit answering other radios, and a radio not picked, are not held to a key`() = runTest {
        val settings = settings()
        val keys = ExitKeys(prefs, settings)
        keys.check(EXIT, FIRST)

        assertEquals(KeyCheck.OK, keys.check(SECOND, FIRST))
        assertEquals(KeyCheck.OK, keys.check(SECOND, OTHER))
        settings.setExitMode(true)
        assertEquals(KeyCheck.OK, keys.check(EXIT, OTHER))
    }

    @Test
    fun `a saved key that can't be read stops the message`() = runTest {
        val keys = ExitKeys(prefs, settings())
        keys.check(EXIT, FIRST)
        prefs.failReads = true

        assertEquals(KeyCheck.UNREADABLE, keys.check(EXIT, FIRST))
    }

    private companion object {
        const val EXIT = 0x0BADF00DL
        const val SECOND = 0x12345678L
        val FIRST = "07".repeat(32)
        val OTHER = "08".repeat(32)
    }
}
