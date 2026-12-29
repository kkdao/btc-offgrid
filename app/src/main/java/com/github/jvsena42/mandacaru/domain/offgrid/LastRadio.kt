package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Connects [link] to the radio last picked on the Radio tab, so an exit whose app restarted is
 * back on the radio without anyone opening the tab. Run when the app starts; a radio
 * that is already connected or being connected is left alone.
 */
suspend fun reconnectLastRadio(link: RadioLink, address: String?) {
    val state = link.state.value
    if (address == null || state is RadioState.Connected || state is RadioState.Connecting) return
    link.connect(FoundRadio(name = null, address = address, rssi = null))
}

/**
 * [reconnectLastRadio], and again after [every] for as long as it fails: Android can restart an
 * exit's app while its radio is off or out of reach, with nobody there to tap it. Ends once the
 * radio is connected, or when someone connects or disconnects one on the tab, however that goes.
 */
suspend fun keepTryingLastRadio(link: RadioLink, every: Duration = 1.minutes, address: suspend () -> String?) {
    reconnectLastRadio(link, address())
    while (link.state.value is RadioState.Failed) {
        if (withTimeoutOrNull(every) { link.state.first { it !is RadioState.Failed } } != null) return
        val saved = address()
        // Reading it took time, in which someone may have used the tab.
        if (link.state.value is RadioState.Failed) reconnectLastRadio(link, saved)
    }
}
