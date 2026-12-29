package com.github.jvsena42.mandacaru.data.offgrid

import com.github.jvsena42.mandacaru.domain.offgrid.RadioKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which kind of radio this phone uses. It is read once, when the app starts, and a new choice
 * applies after a restart: nothing that runs on one kind of radio is ever moved to the other.
 *
 * [read] and [write] keep the choice. [write] returns true only once it is on the disk.
 */
class RadioChoice(read: () -> String?, private val write: (String) -> Boolean) {

    /** The kind this run of the app uses. Meshtastic when none was chosen or it cannot be read. */
    val inUse: RadioKind = RadioKind.entries.firstOrNull { it.name == read() } ?: RadioKind.MESHTASTIC

    private val _chosen = MutableStateFlow(inUse)

    /** The kind the next start of the app uses. */
    val chosen: StateFlow<RadioKind> = _chosen.asStateFlow()

    /** Keeps [kind] for the next start. False, with the earlier choice standing, when it could not be kept. */
    fun choose(kind: RadioKind): Boolean {
        if (!write(kind.name)) {
            // Android would write what failed along with the next setting, so its copy is put back.
            write(_chosen.value.name)
            return false
        }
        _chosen.value = kind
        return true
    }
}
