package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
 */
class OffgridSettings(
    private val preferences: PreferencesDataSource,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _exitMode = MutableStateFlow(false)
    val exitMode: StateFlow<Boolean> = _exitMode.asStateFlow()

    private val _senderOnly = MutableStateFlow(false)
    val senderOnly: StateFlow<Boolean> = _senderOnly.asStateFlow()

    private val _exitId = MutableStateFlow<Long?>(null)
    val exitId: StateFlow<Long?> = _exitId.asStateFlow()

    init {
        scope.launch {
            val senderOnly = isSenderOnly()
            _senderOnly.value = senderOnly
            _exitMode.value = !senderOnly && preferences.getBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, false)
            _exitId.value = preferences.getString(PreferenceKeys.OFFGRID_EXIT_ID, "").toLongOrNull()
        }
    }

    suspend fun isSenderOnly(): Boolean = preferences.getBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, false)

    fun setExitMode(on: Boolean) {
        _exitMode.value = on
        if (on) _senderOnly.value = false
        scope.launch {
            preferences.setBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, on)
            if (on) preferences.setBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, false)
        }
    }

    fun setSenderOnly(on: Boolean) {
        _senderOnly.value = on
        if (on) _exitMode.value = false
        scope.launch {
            preferences.setBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, on)
            if (on) preferences.setBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, false)
        }
    }

    fun setExitId(id: Long?) {
        _exitId.value = id
        scope.launch { preferences.setString(PreferenceKeys.OFFGRID_EXIT_ID, id?.toString().orEmpty()) }
    }
}
