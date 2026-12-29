package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.offgrid.OffgridNetwork
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What this phone does on the radio link, kept across restarts.
 *
 * - Exit: the phone broadcasts transactions other phones send it by radio.
 * - Sender only: the phone does not start its own bitcoin node. Read once at app start, so
 *   [nodeOff] keeps the value this run started with.
 * - The exit a sender sends to, as a radio id.
 * - The Bluetooth address of the radio last picked, connected to again when the app starts.
 *
 * The exit and the address are kept apart for each [RadioKind]; these are the ones of [kind].
 *
 * An exit needs its node, so exit and sender only are never on together.
 *
 * The stored values are read and written by one worker, in the order the calls were made, and
 * the first read never undoes a choice made before it finished.
 */
class OffgridSettings(
    private val preferences: PreferencesDataSource,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    kind: RadioKind = RadioKind.MESHTASTIC,
    /** Told of each write when it is queued; what it returns is called when that write is over. */
    private val saveQueued: () -> () -> Unit = { {} },
) {
    private val exitIdKey = when (kind) {
        RadioKind.MESHTASTIC -> PreferenceKeys.OFFGRID_EXIT_ID
        RadioKind.RETICULUM -> PreferenceKeys.OFFGRID_RETICULUM_EXIT_ID
    }
    private val addressKey = when (kind) {
        RadioKind.MESHTASTIC -> PreferenceKeys.OFFGRID_RADIO_ADDRESS
        RadioKind.RETICULUM -> PreferenceKeys.OFFGRID_RETICULUM_RADIO_ADDRESS
    }

    private val _exitMode = MutableStateFlow(false)
    val exitMode: StateFlow<Boolean> = _exitMode.asStateFlow()

    private val _senderOnly = MutableStateFlow(false)
    val senderOnly: StateFlow<Boolean> = _senderOnly.asStateFlow()

    /** What the user can choose here, as told apart by [notKept]. */
    enum class Choice(val inWords: String) {
        ROLE("this phone's role"),
        EXIT("the exit you picked"),
        RADIO("the radio you picked"),
    }

    private val _notKept = MutableStateFlow(emptySet<Choice>())

    /** The choices this phone could not save: they hold until the app ends, then the ones before are back. */
    val notKept: StateFlow<Set<Choice>> = _notKept.asStateFlow()

    private val _nodeOff = MutableStateFlow<Boolean?>(null)

    /**
     * True when this run started with sender only on: no bitcoin node runs on this phone. Null until
     * the setting is read, so nothing that needs the node is built before the answer is known.
     */
    val nodeOff: StateFlow<Boolean?> = _nodeOff.asStateFlow()

    private val _exitId = MutableStateFlow<RadioId?>(null)
    val exitId: StateFlow<RadioId?> = _exitId.asStateFlow()

    /**
     * Sender only as stored when this run started. Read once, by the first job in the queue, so
     * every caller gets the same answer and no later choice is taken for it.
     */
    private val startedSenderOnly = CompletableDeferred<Boolean>()

    private val lock = Any()
    private var isExitModeChosen = false
    private var isSenderOnlyChosen = false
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
        val read = runSuspendCatching { preferences.getBoolean(PreferenceKeys.OFFGRID_SENDER_ONLY, false) }
        // One answer for the screen and for starting the node, set before the reads below and
        // whatever they do. A setting that cannot be read counts as off: the node runs.
        val startedOff = read.getOrDefault(false)
        _nodeOff.value = startedOff
        startedSenderOnly.complete(startedOff)
        val senderOnly = read.getOrThrow()
        val exitMode = preferences.getBoolean(PreferenceKeys.OFFGRID_EXIT_MODE, false)
        val exitId = RadioId.fromStored(preferences.getString(exitIdKey, ""))
        synchronized(lock) {
            // Each stored value is taken unless that same value was chosen meanwhile.
            if (!isSenderOnlyChosen) _senderOnly.value = senderOnly
            if (!isExitModeChosen) _exitMode.value = exitMode && !_senderOnly.value
            if (!isExitIdChosen) _exitId.value = exitId
        }
    }

    /** Whether this run started as sender only, so started no node; a later choice applies after a restart. */
    suspend fun isSenderOnly(): Boolean = startedSenderOnly.await()

    /** The network this phone's setting names, which its radio sends are meant for; null if unknown here. */
    suspend fun network(): OffgridNetwork? =
        OffgridNetwork.fromName(preferences.getString(PreferenceKeys.CURRENT_NETWORK, OffgridNetwork.BITCOIN.name))

    fun setExitMode(on: Boolean) {
        synchronized(lock) {
            isExitModeChosen = true
            _exitMode.value = on
            if (on) {
                isSenderOnlyChosen = true
                _senderOnly.value = false
            }
            storeRoles()
        }
    }

    fun setSenderOnly(on: Boolean) {
        synchronized(lock) {
            isSenderOnlyChosen = true
            _senderOnly.value = on
            if (on) {
                isExitModeChosen = true
                _exitMode.value = false
            }
            storeRoles()
        }
    }

    /** The Bluetooth address of the radio last picked on the Radio tab, null after a disconnect. */
    suspend fun radioAddress(): String? =
        preferences.getString(addressKey, "").ifEmpty { null }

    fun setRadioAddress(address: String?) {
        synchronized(lock) {
            store(Choice.RADIO) { preferences.setString(addressKey, address.orEmpty()) }
        }
    }

    fun setExitId(id: RadioId?) {
        synchronized(lock) {
            isExitIdChosen = true
            _exitId.value = id
            store(Choice.EXIT) { preferences.setString(exitIdKey, id?.stored().orEmpty()) }
        }
    }

    /**
     * Stores every role chosen in this run, as they are now and in one write: also one whose own
     * write failed before, and never both on. One that was not chosen may not be read yet, so it is left as it is.
     */
    private fun storeRoles() {
        val roles = buildMap {
            if (isExitModeChosen) put(PreferenceKeys.OFFGRID_EXIT_MODE, _exitMode.value)
            if (isSenderOnlyChosen) put(PreferenceKeys.OFFGRID_SENDER_ONLY, _senderOnly.value)
        }
        store(Choice.ROLE) { preferences.setAll(strings = emptyMap(), booleans = roles) }
    }

    /**
     * Queues a write. Always called while [lock] is held, together with the change in memory,
     * so two callers on different threads are stored in the order their changes were made.
     * One that fails puts [choice] in [notKept], until a later one for it goes through.
     */
    private fun store(choice: Choice, write: suspend () -> Unit) {
        val isOver = saveQueued()
        work.trySend {
            try {
                val isKept = runSuspendCatching { write() }.isSuccess
                _notKept.update { if (isKept) it - choice else it + choice }
            } finally {
                isOver()
            }
        }
    }
}
