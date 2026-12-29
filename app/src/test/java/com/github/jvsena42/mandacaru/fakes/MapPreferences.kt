package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import java.io.IOException

/** Preferences held in memory. */
class MapPreferences : PreferencesDataSource {
    val strings = mutableMapOf<PreferenceKeys, String>()
    val booleans = mutableMapOf<PreferenceKeys, Boolean>()

    /** Every string read throws, as storage that can't be read. */
    var failReads = false

    /** How many string reads were let through or refused by [failReadsFrom], and the count from which on a read throws. */
    var stringReads = 0
    var failReadsFrom = Int.MAX_VALUE

    /** Runs before every string read, for a read that takes its time. */
    var beforeRead: suspend () -> Unit = {}

    /** A string write stores its value and then throws, as storage that reports an error too late. */
    var failAfterWrite = false

    /** Every write throws and stores nothing, as with no space left. */
    var isFull = false

    /** Runs before every string write, for a write that takes its time. */
    var beforeWrite: suspend () -> Unit = {}

    override suspend fun setString(key: PreferenceKeys, value: String) {
        beforeWrite()
        if (isFull) throw IOException("no space left")
        strings[key] = value
        check(!failAfterWrite) { "storage reported an error" }
    }
    override suspend fun getString(key: PreferenceKeys, defaultValue: String): String {
        beforeRead()
        check(!failReads && stringReads++ < failReadsFrom) { "storage can't be read" }
        return strings[key] ?: defaultValue
    }
    override suspend fun setBoolean(key: PreferenceKeys, value: Boolean) {
        if (isFull) throw IOException("no space left")
        booleans[key] = value
    }
    override suspend fun getBoolean(key: PreferenceKeys, defaultValue: Boolean) = booleans[key] ?: defaultValue
}
