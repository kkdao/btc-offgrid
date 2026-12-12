package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What [ExitKeys.check] found about the key a message is about to be encrypted to. */
enum class KeyCheck { OK, CHANGED, UNREADABLE }

/**
 * The public key of each radio picked as the exit, kept from the first time it was used. A radio
 * id is only a number another radio can also claim, and the sender's radio can come to hold
 * another key for it, so a message to the exit goes only to the key it had before, until the
 * user says the new one is right.
 */
class ExitKeys(private val preferences: PreferencesDataSource, private val settings: OffgridSettings) {

    private val lock = Mutex()
    private val _known = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** The keys as last read or kept, by radio id, for the screen. */
    val known: StateFlow<Map<Long, String>> = _known.asStateFlow()

    /**
     * Whether [key], as hex, is the one to encrypt to for radio [id]. The first key seen for the
     * picked exit is kept. Only the exit a sender picked is checked: an exit answers whoever wrote.
     */
    suspend fun check(id: Long, key: String): KeyCheck = lock.withLock {
        if (settings.exitMode.value || id != settings.exitId.value) return@withLock KeyCheck.OK
        val saved = runSuspendCatching { read() }.getOrElse { return@withLock KeyCheck.UNREADABLE }
        when (saved[id]) {
            key -> KeyCheck.OK
            null -> if (runSuspendCatching { write(saved, id, key) }.isSuccess) KeyCheck.OK else KeyCheck.UNREADABLE
            else -> KeyCheck.CHANGED
        }
    }

    /** The user says [key], the one shown to them, is radio [id]'s own. */
    suspend fun trust(id: Long, key: String) = lock.withLock { write(read(), id, key) }

    /** Reads the kept keys for the screen. */
    suspend fun load() {
        lock.withLock { read() }
    }

    private suspend fun read(): Map<Long, String> =
        preferences.getString(PreferenceKeys.OFFGRID_EXIT_KEYS, "").lines().mapNotNull { line ->
            val (id, key) = line.split(' ').takeIf { it.size == 2 } ?: return@mapNotNull null
            id.toLongOrNull()?.let { it to key }
        }.toMap().also { _known.value = it }

    // The newest last; the oldest goes once there are more than anyone picks.
    private suspend fun write(saved: Map<Long, String>, id: Long, key: String) {
        val all = (saved - id).entries.map { it.key to it.value }.takeLast(MAX_KEPT - 1) + (id to key)
        preferences.setString(PreferenceKeys.OFFGRID_EXIT_KEYS, all.joinToString("\n") { "${it.first} ${it.second}" })
        _known.value = all.toMap()
    }

    private companion object {
        const val MAX_KEPT = 16
    }
}
