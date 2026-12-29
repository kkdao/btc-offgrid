package com.github.jvsena42.mandacaru.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencesDataSourceImplTest {

    private var writes = 0
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writes++
            return transform(data.value).also { data.value = it }
        }
    }

    @Test
    fun `settings that belong together are one write, read back like any other`() = runTest {
        val preferences = PreferencesDataSourceImpl(store)
        preferences.setAll(
            strings = mapOf(PreferenceKeys.WALLET_BIRTHDAY_YEAR to "2019", PreferenceKeys.CURRENT_NETWORK to "SIGNET"),
            booleans = mapOf(PreferenceKeys.WALLET_NEEDS_RESCAN to true),
        )
        assertEquals(1, writes)
        assertEquals("2019", preferences.getString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, ""))
        assertEquals("SIGNET", preferences.getString(PreferenceKeys.CURRENT_NETWORK, ""))
        assertEquals(true, preferences.getBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, false))
    }
}
