package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What this phone does on the radio link, kept across restarts.
 *
 * - Exit: the phone broadcasts transactions other phones send it by radio.
 * - Sender only: the phone does not start its own bitcoin node. Read once at app start.
 * - The exit a sender sends to, as a radio id.
 *
 * An exit needs its node, so exit and sender only are never on together.
 *
 * The stored values are read and written by one worker, in the order the calls were made, and
 * the first read never undoes a choice made before it finished.
 */
class OffgridSettings(
    private val preferences: PreferencesDataSource,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _exitMode = MutableStateFlow(false)
    val exitMode: StateFlow<Boolean> = _exitMode.asStateFlow()

    private val _senderOnly = MutableStateFlow(false)
    val senderOnly: StateFlow<Boolean> = _senderOnly.asStateFlow()

    private val _exitId = MutableStateFlow<Long?>(null)
    val exitId: StateFlow<Long?> = _exitId.asStateFlow()

    private val lock = Any()
    private var isRoleChosen = false
    private var isExitIdChosen = false
    private val work = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        work.trySend(::load)
        scope.launch {
            // A failed read or write must not stop the ones queued behind it.
            for (job in work) runSuspendCatching { job() }
        }
    }

    private suspend fun load() {
        val senderOnly = isSenderOnly()
        val exitMode = !senderOnly && preferences.getBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, false)
        val exitId = preferences.getString(PreferenceKeys.OFFGRID_EXIT_ID, "").toLongOrNull()
        synchronized(lock) {
            if (!isRoleChosen) {
                _senderOnly.value = senderOnly
                _exitMode.value = exitMode
            }
            if (!isExitIdChosen) _exitId.value = exitId
        }
    }

    suspend fun isSenderOnly(): Boolean = preferences.getBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, false)

    fun setExitMode(on: Boolean) {
        synchronized(lock) {
            isRoleChosen = true
            _exitMode.value = on
            if (on) _senderOnly.value = false
        }
        work.trySend {
            // The other role goes off first: stopped half way, the phone is stored as neither, never both.
            if (on) preferences.setBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, false)
            preferences.setBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, on)
        }
    }

    fun setSenderOnly(on: Boolean) {
        synchronized(lock) {
            isRoleChosen = true
            _senderOnly.value = on
            if (on) _exitMode.value = false
        }
        work.trySend {
            if (on) preferences.setBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, false)
            preferences.setBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, on)
        }
    }

    fun setExitId(id: Long?) {
        synchronized(lock) {
            isExitIdChosen = true
            _exitId.value = id
        }
        work.trySend { preferences.setString(PreferenceKeys.OFFGRID_EXIT_ID, id?.toString().orEmpty()) }
    }
}
