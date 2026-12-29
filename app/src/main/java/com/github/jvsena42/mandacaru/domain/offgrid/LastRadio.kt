package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Connects [link] to the radio last picked on the Radio tab, so an exit whose app restarted is
 * back on the radio without anyone opening the tab. Run once, when the app starts; a radio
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
 * radio is connected, or when someone connects or disconnects one on the tab.
 */
suspend fun keepTryingLastRadio(link: RadioLink, every: Duration = 1.minutes, address: suspend () -> String?) {
    do {
        reconnectLastRadio(link, address())
        if (link.state.value is RadioState.Failed) delay(every)
    } while (link.state.value is RadioState.Failed)
}
