package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import kotlin.math.max

/**
 * Sends built here that left this phone, or may have, with no word that they went. Whoever got
 * one can pass it on at any time, so it stays here after Start over, and
 * [OfflineWalletStore.build] makes every later build spend one of its coins: the network then
 * takes only one of the two, and nobody is paid twice. Saved in [file] before a send leaves,
 * so it is there if the app stops midway. Null [file] keeps it in memory.
 */
class TriedSends(
    private val file: File? = null,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS },
) {

    /** The draft [id], the [txids] it went out as (a signer may sign it again) and the [coins] it spends. */
    data class Tried(val id: String, val txids: List<String>, val coins: List<String>)

    private val lock = Any()
    // Set when the file here can't be read and can't be moved away: it is never written over.
    private var isStuck = false
    private val _all = MutableStateFlow(file?.takeIf { it.exists() }?.let { read(it) ?: setAside(it) }.orEmpty())
    val all: StateFlow<List<Tried>> = _all.asStateFlow()

    /**
     * When a saved list that can't be read was found, in seconds; null if none ever was. It may
     * have named a send of any coin there was by then, so a build spends all of those
     * ([OfflineWalletStore.build]): whatever went before, only one of the two can go through.
     */
    val lostAt: Long? = listOfNotNull(asideTimes().maxOrNull(), nowSeconds().takeIf { isStuck }).maxOrNull()

    /**
     * Keeps [draft], about to leave as [txid]. True when it wasn't here yet. Fails when it can't
     * be saved: the send must not go then, as nothing would remember it after a restart.
     */
    fun add(draft: PendingSend.Draft, txid: String): Result<Boolean> = add(draft.id, txid, draft.built.inputs.map { it.outpoint })

    private fun add(id: String, txid: String, coins: List<String>): Result<Boolean> = synchronized(lock) {
        val old = _all.value.firstOrNull { it.id == id }
        if (old != null && txid in old.txids) return Result.success(false)
        val now = Tried(id, old?.txids.orEmpty() + txid, coins)
        runCatching {
            keep(_all.value.filterNot { it.id == id } + now)
            old == null
        }
    }

    /** Keeps [draft] as one that may have left as [txid] already; in memory at least when it can't be saved. */
    fun assume(draft: PendingSend.Draft, txid: String): Unit = synchronized(lock) {
        if (add(draft, txid).isFailure) {
            _all.value += Tried(draft.id, listOf(txid), draft.built.inputs.map { it.outpoint })
        }
    }

    /** One send kept as [id]. */
    inner class Attempt(private val id: String, private val isFirst: Boolean) {
        /** Nothing left this phone this time: forgotten, unless an earlier try may have gone. */
        fun neverLeft() {
            if (isFirst) remove(id)
        }
    }

    /**
     * Keeps [sent] at the start of a send; null when it can't be, and then nothing may be sent.
     * [draft] is the build it is, or null for one scanned or pasted with no build waiting. That
     * one may still spend coins of a wallet kept here, such as a build started over before it was
     * signed, so it is kept too, under its txid. It binds only a wallet that has all its coins.
     */
    fun start(draft: PendingSend.Draft?, sent: DecodedTransaction): Attempt? {
        val id = draft?.id ?: sent.txid
        val added = if (draft != null) add(draft, sent.txid) else add(id, sent.txid, sent.coins)
        return added.getOrNull()?.let { Attempt(id, it) }
    }

    /** Forgets [id]: it never left, or the wallet has recorded it as sent. */
    fun remove(id: String) = forget { it.id == id }

    /** Forgets every send kept as [txid], which went: one scanned again has a record of its own. */
    fun removeSent(txid: String) = forget { txid in it.txids }

    private fun forget(isGone: (Tried) -> Boolean): Unit = synchronized(lock) {
        if (_all.value.none(isGone)) return
        // One that can't be taken out of the file only makes a later build spend the same coin.
        runCatching { keep(_all.value.filterNot(isGone)) }
        Unit
    }

    private fun keep(now: List<Tried>) {
        if (isStuck) throw IOException("the saved list can't be read")
        file?.let { saveWhole(it, gson.toJson(now)) }
        _all.value = now
    }

    // Null when it can't be read whole: an empty, cut short or otherwise wrong file isn't "none".
    @Suppress("SENSELESS_COMPARISON") // Gson leaves a field that isn't in the file null.
    private fun read(f: File): List<Tried>? = runCatching {
        gson.fromJson(f.readText(), Array<Tried>::class.java).toList()
            .onEach { check(it.id != null && it.txids.all { t -> t != null } && it.coins.isNotEmpty() && it.coins.all { c -> c != null }) }
    }.getOrNull()

    // The unreadable list keeps its own name from now on, with the time it was found.
    private fun setAside(f: File): List<Tried> {
        isStuck = !f.renameTo(File(f.path + LOST_MARK + max(nowSeconds(), 1)))
        return emptyList()
    }

    private fun asideTimes(): List<Long> =
        file?.parentFile?.list { _, name -> name.startsWith(file.name + LOST_MARK) }
            ?.mapNotNull { it.removePrefix(file.name + LOST_MARK).toLongOrNull() }.orEmpty()

    private companion object {
        val gson = Gson()
        const val LOST_MARK = ".lost-"
        const val MILLIS = 1000L
    }
}
