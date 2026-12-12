package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitKeysTest {

    private val prefs = MapPreferences()

    @Test
    fun `the first key of the picked exit is kept, and another one later is refused, after a restart too`() = runTest {
        val keys = ExitKeys(prefs)

        assertEquals(KeyCheck.OK, keys.check(EXIT, FIRST))
        assertEquals(KeyCheck.OK, keys.check(EXIT, FIRST))
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, OTHER))
        // Asking again doesn't make it the known one.
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, OTHER))
        assertEquals(KeyCheck.CHANGED, ExitKeys(prefs).check(EXIT, OTHER))
    }

    @Test
    fun `only the key the user trusts is taken in its place`() = runTest {
        val keys = ExitKeys(prefs)
        keys.check(EXIT, FIRST)

        keys.trust(EXIT, OTHER)

        assertEquals(KeyCheck.OK, keys.check(EXIT, OTHER))
        assertEquals(KeyCheck.CHANGED, keys.check(EXIT, FIRST))
        assertEquals(OTHER, keys.known.value[EXIT])
    }

    @Test
    fun `every exit ever picked keeps its own key`() = runTest {
        val keys = ExitKeys(prefs)
        (1L..40L).forEach { assertEquals(KeyCheck.OK, keys.check(it, FIRST)) }

        (1L..40L).forEach { assertEquals("$it", KeyCheck.CHANGED, ExitKeys(prefs).check(it, OTHER)) }
    }

    @Test
    fun `a message counts as another radio's only when a key is kept and it isn't that one`() = runTest {
        val keys = ExitKeys(prefs)
        assertFalse(keys.isOther(EXIT, OTHER))
        keys.check(EXIT, FIRST)

        assertFalse(keys.isOther(EXIT, FIRST))
        assertTrue(keys.isOther(EXIT, OTHER))
        assertFalse(keys.isOther(SECOND, OTHER))
    }

    @Test
    fun `a saved key that isn't whole is never replaced without asking`() = runTest {
        listOf("$EXIT", "$EXIT ", "$EXIT ${FIRST.take(9)}", "$EXIT $FIRST more").forEach { line ->
            prefs.strings[PreferenceKeys.OFFGRID_EXIT_KEYS] = line
            val keys = ExitKeys(prefs)
            assertEquals("<$line>", KeyCheck.CHANGED, keys.check(EXIT, FIRST))
            keys.trust(EXIT, FIRST)
            assertEquals(KeyCheck.OK, keys.check(EXIT, FIRST))
        }
    }

    @Test
    fun `a saved key that can't be read stops the message`() = runTest {
        val keys = ExitKeys(prefs)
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
