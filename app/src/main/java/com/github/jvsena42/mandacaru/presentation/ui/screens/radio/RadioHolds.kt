package com.github.jvsena42.mandacaru.presentation.ui.screens.radio

import com.github.jvsena42.mandacaru.domain.offgrid.REGION_UNSET
import com.github.jvsena42.mandacaru.domain.offgrid.RadioId
import com.github.jvsena42.mandacaru.domain.offgrid.RadioLink
import com.github.jvsena42.mandacaru.domain.offgrid.RadioNode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** What this phone already knows would keep a send from going out, also with the radio connected. */
data class RadioHolds(
    /** The radio has no region set, so it does not send. */
    val isRegionMissing: Boolean = false,
    /** The exit has another key than the one kept for it, and the user has not accepted it. */
    val isExitKeyChanged: Boolean = false,
    /** The radio does not know the exit's key, as after it forgot the exit, so nothing can be sent to it. */
    val isExitKeyMissing: Boolean = false,
)

fun radioHolds(link: RadioLink, knownKeys: Flow<Map<RadioId, String>>, exitId: Flow<RadioId?>): Flow<RadioHolds> =
    combine(link.ownRadio, link.nodes, knownKeys, exitId) { own, nodes, keys, exit ->
        RadioHolds(
            isRegionMissing = own?.region == REGION_UNSET,
            isExitKeyChanged = changedExitKey(nodes, keys, exit) != null,
            // A Reticulum exit is looked up by the library itself, the list is not what a send goes by.
            isExitKeyMissing = exit?.isMeshtastic == true && nodes.none { it.id == exit && it.hasKey },
        )
    }.distinctUntilChanged()

/** The key [exit] has now when it is not the one kept for it, or null. */
internal fun changedExitKey(nodes: List<RadioNode>, keys: Map<RadioId, String>, exit: RadioId?): String? {
    val seen = nodes.firstOrNull { it.id == exit }?.key?.ifEmpty { null }
    return seen?.takeIf { keys[exit] != null && keys[exit] != it }
}
