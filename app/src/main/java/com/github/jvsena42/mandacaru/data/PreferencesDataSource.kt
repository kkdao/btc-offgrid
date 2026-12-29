package com.github.jvsena42.mandacaru.data

interface PreferencesDataSource {
    suspend fun setString(key: PreferenceKeys, value: String)
    suspend fun getString(key: PreferenceKeys, defaultValue: String): String
    suspend fun setBoolean(key: PreferenceKeys, value: Boolean)
    /** Several settings that only make sense together. The app's own store writes all of them or none. */
    suspend fun setAll(strings: Map<PreferenceKeys, String>, booleans: Map<PreferenceKeys, Boolean> = emptyMap()) {
        strings.forEach { (key, value) -> setString(key, value) }
        booleans.forEach { (key, value) -> setBoolean(key, value) }
    }
    suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean): Boolean
}
