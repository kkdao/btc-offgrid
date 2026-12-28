package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.fakes.FakeSecretBox
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalStdlibApi::class)
class ReticulumStateTest {
    private val preferences = MapPreferences()
    private val box = FakeSecretBox()
    private val state = ReticulumState(preferences, box)
    private val first = ByteArray(64) { it.toByte() }
    private val second = ByteArray(64) { 7 }

    @Test
    fun `the key is made once and never stored as it is`() = runTest {
        assertArrayEquals(first, state.key { first })
        assertArrayEquals(first, ReticulumState(preferences, box).key { second })
        val stored = preferences.strings.getValue(PreferenceKeys.OFFGRID_RETICULUM_KEY)
        assertFalse(stored.contains(first.toHexString().take(16)))
    }

    @Test
    fun `a key that can never be read again is replaced, and its proof of work goes with it`() = runTest {
        state.key { first }
        state.setStamp(byteArrayOf(1, 2))
        box.isLost = true
        assertArrayEquals(second, state.key { second })
        assertEquals(0, state.stamp().size)
    }

    @Test
    fun `a key that cannot be read for now is not replaced`() = runTest {
        state.key { first }
        preferences.failReads = true
        assertTrue(runSuspendCatching { state.key { second } }.isFailure)
        preferences.failReads = false
        assertArrayEquals(first, state.key { second })
    }

    @Test
    fun `a key that was not kept is not used`() = runTest {
        val forgetful = object : PreferencesDataSource by preferences {
            override suspend fun setString(key: PreferenceKeys, value: String) = Unit
        }
        assertTrue(runSuspendCatching { ReticulumState(forgetful, box).key { first } }.isFailure)
    }

    @Test
    fun `the proof of work, the region and the exits read back`() = runTest {
        assertEquals(0, state.stamp().size)
        assertNull(state.region())
        assertEquals(emptyList<KnownExit>(), state.exits())

        state.setStamp(byteArrayOf(1, 2, 3))
        state.setRegion("PH_915")
        val exits = listOf(KnownExit("aa", "bb", 15.0, 1_700_000_000), KnownExit("cc", "dd", 9.5, 1))
        state.setExits(exits)

        assertArrayEquals(byteArrayOf(1, 2, 3), state.stamp())
        assertEquals("PH_915", state.region())
        assertEquals(exits, state.exits())
    }

    @Test
    fun `what does not read counts as nothing kept`() = runTest {
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_STAMP] = "not hex"
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_REGION] = "MARS"
        preferences.strings[PreferenceKeys.OFFGRID_RETICULUM_EXITS] = "a b\na b NaN 1\na b 1.0 x\na b 1.0 1 2\na b 15.0 9"
        assertEquals(0, state.stamp().size)
        assertNull(state.region())
        assertEquals(listOf(KnownExit("a", "b", 15.0, 9)), state.exits())
    }
}
