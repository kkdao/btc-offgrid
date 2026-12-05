package com.github.jvsena42.mandacaru.domain.offgrid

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
