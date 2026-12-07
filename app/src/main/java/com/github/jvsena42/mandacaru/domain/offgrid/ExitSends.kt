package com.github.jvsena42.mandacaru.domain.offgrid

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The transactions this exit's node took from other phones, newest first. Kept in memory only:
 * which transactions an exit sent says who it helped, so nothing is written to the phone.
 */
class ExitSends(private val nowMs: () -> Long = System::currentTimeMillis) {

    /** [txid] in the usual hex form, [from] the radio that sent it, [atMs] when the node took it. */
    data class Sent(val txid: String, val from: Long, val atMs: Long)

    private val _list = MutableStateFlow<List<Sent>>(emptyList())
    val list: StateFlow<List<Sent>> = _list.asStateFlow()

    private val _new = MutableSharedFlow<Sent>(extraBufferCapacity = MAX_SENDS)

    /**
     * Each send once, as it happens, for the notification. Nothing is replayed, so whoever
     * shows them subscribes before the exit starts.
     */
    val new: SharedFlow<Sent> = _new.asSharedFlow()

    /** Waits for room rather than drop a send its notification has not shown yet. */
    suspend fun add(txid: String, from: Long) {
        val sent = Sent(txid, from, nowMs())
        _list.update { (listOf(sent) + it).take(MAX_SENDS) }
        _new.emit(sent)
    }

    companion object {
        const val MAX_SENDS = 20
    }
}
