package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource

/** Preferences held in memory. */
class MapPreferences : PreferencesDataSource {
    val strings = mutableMapOf<PreferenceKeys, String>()
    val booleans = mutableMapOf<PreferenceKeys, Boolean>()
    override suspend fun setString(key: PreferenceKeys, value: String) { strings[key] = value }
    override suspend fun getString(key: PreferenceKeys, defaultValue: String) = strings[key] ?: defaultValue
    override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) { booleans[key] = value }
    override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean) = booleans[key] ?: defaultValue
}
