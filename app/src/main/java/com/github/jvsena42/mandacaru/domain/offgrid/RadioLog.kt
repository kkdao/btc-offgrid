package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The last [MAX_LINES] things that happened on the radio link, in plain words, for the screen.
 *
 * Users copy and share this log, so no line keeps a txid, a transaction or an address: any long
 * run of hex, clipped or whole, and any address, wherever the text came from, is cut to its
 * first characters.
 */
class RadioLog(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun add(text: String) {
        val time = TIME_FORMAT.format(Instant.ofEpochMilli(nowMs()).atZone(zone))
        val safe = PRIVATE.replace(text) { it.value.take(SHOWN_CHARS) + "…" }
        _lines.update { (it + "$time $safe").takeLast(MAX_LINES) }
    }

    companion object {
        const val MAX_LINES = 50
        private const val SHOWN_CHARS = 8

        // Hex longer than a radio id's eight characters, then SegWit and older addresses.
        private val PRIVATE = Regex(
            "[0-9a-fA-F]{16,}" +
                "|(?i:\\b(?:bc|tb|bcrt)1[0-9a-z]{8,})" +
                "|\\b[123mn][1-9A-HJ-NP-Za-km-z]{25,34}\\b",
        )
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
