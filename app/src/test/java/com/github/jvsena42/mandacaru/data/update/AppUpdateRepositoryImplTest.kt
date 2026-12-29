package com.github.jvsena42.mandacaru.data.update

import com.github.jvsena42.mandacaru.domain.model.github.GithubRelease
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import com.google.gson.Gson
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateRepositoryImplTest {

    @Test
    fun `a newer release is shown and put aside also when the phone can't save it`() = runTest {
        val preferences = MapPreferences()
        preferences.isFull = true
        val repository = AppUpdateRepositoryImpl(Gson(), preferences)
        repository.applyRelease(GithubRelease("v99.0.0", "https://example.org"))
        assertEquals("99.0.0", repository.updateStatus.value.latestVersion)
        assertTrue(repository.updateStatus.value.isBadgeVisible)
        repository.markUpdateSeen()
        assertFalse(repository.updateStatus.value.isBadgeVisible)
        assertTrue(preferences.strings.isEmpty())
    }
}
