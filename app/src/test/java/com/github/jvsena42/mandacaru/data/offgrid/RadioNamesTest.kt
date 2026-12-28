package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.github.jvsena42.mandacaru.fakes.mesh
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioNamesTest {

    private val prefs = MapPreferences()
    private val names = RadioNames(prefs)

    @Test
    fun `a kept name is read back for its radio only, also by a new start of the app`() = runTest {
        assertTrue(names.save(mesh(0xA1L), "Hilltop station number one"))
        assertTrue(names.save(mesh(0xB2L), "Valley"))

        assertEquals("Hilltop station number one", RadioNames(prefs).saved(mesh(0xA1L)))
        assertEquals("Valley", names.saved(mesh(0xB2L)))
        assertNull(names.saved(mesh(0xC3L)))
    }

    @Test
    fun `a newer name for the same radio takes the older one's place`() = runTest {
        assertTrue(names.save(mesh(0xA1L), "First"))
        assertTrue(names.save(mesh(0xA1L), "Second name"))

        assertEquals("Second name", names.saved(mesh(0xA1L)))
    }

    @Test
    fun `a tagged, blank or two line name is not kept, and the one kept before stays`() = runTest {
        assertTrue(names.save(mesh(0xA1L), "Hilltop"))

        assertFalse(names.save(mesh(0xA1L), "Hilltop btc exit"))
        assertFalse(names.save(mesh(0xA1L), " "))
        assertFalse(names.save(mesh(0xA1L), "Hill\ntop"))

        assertEquals("Hilltop", names.saved(mesh(0xA1L)))
    }

    @Test
    fun `storage that cannot be read keeps nothing and says so`() = runTest {
        prefs.failReads = true

        assertFalse(names.save(mesh(0xA1L), "Hilltop"))
        // Not "none kept": the caller must not take a failed read for a radio with no kept name.
        assertTrue(runCatching { names.saved(mesh(0xA1L)) }.isFailure)
        assertNull(prefs.strings[PreferenceKeys.OFFGRID_RADIO_NAMES])
    }

    @Test
    fun `a write that does not read back as written says the name was not kept`() = runTest {
        val dropsWrites = object : PreferencesDataSource by prefs {
            override suspend fun setString(key: PreferenceKeys, value: String) = Unit
        }

        assertFalse(RadioNames(dropsWrites).save(mesh(0xA1L), "Hilltop"))
    }
}
