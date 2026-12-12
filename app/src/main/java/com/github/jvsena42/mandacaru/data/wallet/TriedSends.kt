package com.github.jvsena42.mandacaru.data.wallet

import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

/**
 * Sends built here that left this phone, or may have, with no word that they went. Whoever got
 * one can pass it on at any time, so it stays here after Start over, and
 * [OfflineWalletStore.build] makes every later build spend one of its coins: the network then
 * takes only one of the two, and nobody is paid twice. Saved in [file] before a send leaves,
 * so it is there if the app stops midway. Null [file] keeps it in memory.
 */
class TriedSends(private val file: File? = null) {

    /** The draft [id], the [txids] it went out as (a signer may sign it again) and the [coins] it spends. */
    data class Tried(val id: String, val txids: List<String>, val coins: List<String>)

    private val lock = Any()
    private val _all = MutableStateFlow(file?.takeIf { it.exists() }?.let(::read).orEmpty())
    val all: StateFlow<List<Tried>> = _all.asStateFlow()

    /**
     * Keeps [draft], about to leave as [txid]. True when it wasn't here yet. Fails when it can't
     * be saved: the send must not go then, as nothing would remember it after a restart.
     */
    fun add(draft: PendingSend.Draft, txid: String): Result<Boolean> = synchronized(lock) {
        val old = _all.value.firstOrNull { it.id == draft.id }
        if (old != null && txid in old.txids) return Result.success(false)
        val now = Tried(draft.id, old?.txids.orEmpty() + txid, draft.built.inputs.map { it.outpoint })
        runCatching {
            keep(_all.value.filterNot { it.id == draft.id } + now)
            old == null
        }
    }

    /** One send of [draft], null for a transaction not built here, which isn't kept. */
    inner class Attempt(private val draft: PendingSend.Draft?, private val isFirst: Boolean) {
        /** Nothing left this phone this time: forgotten, unless an earlier try may have gone. */
        fun neverLeft() {
            if (draft != null && isFirst) remove(draft.id)
        }
    }

    /** Keeps [draft] as [add] does, at the start of a send; null when it can't be, and then nothing may be sent. */
    fun start(draft: PendingSend.Draft?, txid: String): Attempt? =
        if (draft == null) Attempt(null, false) else add(draft, txid).getOrNull()?.let { Attempt(draft, it) }

    /** Forgets [id]: it never left, or the wallet has recorded it as sent. */
    fun remove(id: String): Unit = synchronized(lock) {
        if (_all.value.none { it.id == id }) return
        // One that can't be taken out of the file only makes a later build spend the same coin.
        runCatching { keep(_all.value.filterNot { it.id == id }) }
        Unit
    }

    private fun keep(now: List<Tried>) {
        if (file != null) {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(gson.toJson(now))
            if (!tmp.renameTo(file)) {
                tmp.delete()
                throw IOException("couldn't save it in the app's folder")
            }
        }
        _all.value = now
    }

    private fun read(f: File): List<Tried> =
        runCatching { gson.fromJson(f.readText(), Array<Tried>::class.java).toList() }.getOrNull().orEmpty()

    private companion object {
        val gson = Gson()
    }
}
