package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.ExitName
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The name each radio had before this app named it as an exit, by radio id, kept so that taking
 * the exit name off can put it back. A name is one line here: [ExitName] only handles names
 * cleaned of line breaks.
 */
class RadioNames(private val preferences: PreferencesDataSource) {

    private val lock = Mutex()

    /** The name kept for the radio [id], or null when none is kept. Throws when the kept names cannot be read. */
    suspend fun saved(id: RadioId): String? = lock.withLock { read()[id] }

    /**
     * Keeps [name] for the radio [id]. True only when it then reads back as written: the caller
     * renames the radio after this, and must not when the old name was not kept.
     */
    suspend fun save(id: RadioId, name: String): Boolean = lock.withLock {
        if (!ExitName.isWorthSaving(name) || name.lines().size != 1) return@withLock false
        runSuspendCatching {
            val all = read() - id + (id to name)
            preferences.setString(PreferenceKeys.OFFGRID_RADIO_NAMES, all.entries.joinToString("\n") { "${it.key.stored()} ${it.value}" })
            read()[id] == name
        }.getOrDefault(false)
    }

    private suspend fun read(): Map<RadioId, String> =
        preferences.getString(PreferenceKeys.OFFGRID_RADIO_NAMES, "").lines().mapNotNull { line ->
            val id = RadioId.fromStored(line.substringBefore(' ')) ?: return@mapNotNull null
            line.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap()
}
