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
class ExitKeys(private val preferences: PreferencesDataSource) {

    private val lock = Mutex()
    private val _known = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** The keys as last read or kept, by radio id, for the screen. */
    val known: StateFlow<Map<Long, String>> = _known.asStateFlow()

    /**
     * Whether [key], as hex, is the one to encrypt to for the exit [id]. The first key seen for it
     * is kept. Asked for every message a sender sends, whatever exit is picked by then and
     * whether this phone is an exit too.
     */
    suspend fun check(id: Long, key: String): KeyCheck = lock.withLock {
        val saved = runSuspendCatching { read() }.getOrElse { return@withLock KeyCheck.UNREADABLE }
        when (saved[id]) {
            key -> KeyCheck.OK
            null -> if (runSuspendCatching { write(saved, id, key) }.isSuccess) KeyCheck.OK else KeyCheck.UNREADABLE
            else -> KeyCheck.CHANGED
        }
    }

    /** Whether [key] is another than the one kept for radio [id]; false when none is kept. */
    fun isOther(id: Long, key: String): Boolean = _known.value[id].let { it != null && it != key }

    /** The user says [key], the one shown to them, is radio [id]'s own. */
    suspend fun trust(id: Long, key: String) = lock.withLock { write(read(), id, key) }

    /** Reads the kept keys for the screen. */
    suspend fun load() {
        lock.withLock { read() }
    }

    private suspend fun read(): Map<Long, String> =
        preferences.getString(PreferenceKeys.OFFGRID_EXIT_KEYS, "").lines().mapNotNull { line ->
            // A key that isn't whole stays as it is: no radio's key matches it, so the user is asked.
            line.substringBefore(' ').toLongOrNull()?.let { it to line.substringAfter(' ', "") }
        }.toMap().also { _known.value = it }

    // Every exit ever picked stays: one left out would be taken with any key the next time.
    private suspend fun write(saved: Map<Long, String>, id: Long, key: String) {
        val all = saved - id + (id to key)
        preferences.setString(PreferenceKeys.OFFGRID_EXIT_KEYS, all.entries.joinToString("\n") { "${it.key} ${it.value}" })
        _known.value = all
    }
}
