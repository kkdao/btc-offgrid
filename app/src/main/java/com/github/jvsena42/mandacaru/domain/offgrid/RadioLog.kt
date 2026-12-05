package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val LOG_TXID_CHARS = 8

/** [txid] cut short for the log, which users copy and share: enough to recognise, not to look up. */
fun logTxid(txid: String): String = txid.take(LOG_TXID_CHARS) + "…"

/** The last [MAX_LINES] things that happened on the radio link, in plain words, for the screen. */
class RadioLog(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun add(text: String) {
        val time = TIME_FORMAT.format(Instant.ofEpochMilli(nowMs()).atZone(zone))
        _lines.update { (it + "$time $text").takeLast(MAX_LINES) }
    }

    companion object {
        const val MAX_LINES = 50
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
