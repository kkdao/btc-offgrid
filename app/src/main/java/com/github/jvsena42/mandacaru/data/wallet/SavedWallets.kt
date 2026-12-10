package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import org.bitcoindevkit.Network

/**
 * The wallets this phone keeps for building sends, kept by the app so a phone with no node
 * (Sender only) can load one and the user can pick or remove one. Each is a "NETWORK descriptor"
 * line; the first line of a network is the wallet in use. Lines that can't be read are never
 * written over: every change answers false instead.
 */
class SavedWallets(private val preferences: PreferencesDataSource) {

    /** The descriptors kept for [network], the one in use first; null when they can't be read. */
    suspend fun list(network: Network): List<String>? = lines()?.filter { it.network == network.name }?.map { it.text }

    /** The descriptor in use on [network], or null when there is none or the list can't be read. */
    suspend fun inUse(network: Network): String? = list(network)?.firstOrNull()

    /** Keeps [descriptor] for [network] and puts it in use. */
    suspend fun add(network: Network, descriptor: String): Boolean = change { lines ->
        val line = network.name + " " + descriptor
        listOf(line) + lines.filter { it != line }
    }

    /** Keeps [descriptor] for [network] after the others, so the one in use stays in use. */
    suspend fun keep(network: Network, descriptor: String): Boolean = change { lines ->
        val line = network.name + " " + descriptor
        if (line in lines) lines else lines + line
    }

    /** Puts [descriptor], one already kept for [network], in use; false when it isn't kept. */
    suspend fun use(network: Network, descriptor: String): Boolean {
        val line = network.name + " " + descriptor
        if (lines()?.contains(line) != true) return false
        return change { lines -> listOf(line) + lines.filter { it != line } }
    }

    /** Forgets [descriptor] on [network]; the next one kept for that network is then in use. */
    suspend fun remove(network: Network, descriptor: String): Boolean =
        change { lines -> lines.filter { it != network.name + " " + descriptor } }

    /** Whether the node's wallets for [network] were copied in already; null when it can't be read. */
    suspend fun imported(network: Network): Boolean? =
        runSuspendCatching { preferences.getString(PreferenceKeys.OFFLINE_WALLET_IMPORTED, "") }
            .getOrNull()
            ?.lines()
            ?.contains(network.name)

    /**
     * Copies the node's [descriptors] for [network] into the list once, after any kept already,
     * so a wallet loaded before the app kept its own list is still there. Once only: a wallet
     * the user removed later doesn't come back from the node.
     */
    suspend fun importOnce(network: Network, descriptors: List<String>): Boolean {
        if (imported(network) != false) return false
        val kept = descriptors.all { keep(network, it) }
        if (!kept) return false
        return runSuspendCatching {
            val before = preferences.getString(PreferenceKeys.OFFLINE_WALLET_IMPORTED, "")
            val names = (before.lines() + network.name).filter { it.isNotBlank() }
            preferences.setString(PreferenceKeys.OFFLINE_WALLET_IMPORTED, names.joinToString("\n"))
        }.isSuccess
    }

    /** When the coins of the wallet file [fileKey] were last read, in seconds; null if never. */
    suspend fun readAt(fileKey: String): Long? =
        runSuspendCatching { preferences.getString(PreferenceKeys.OFFLINE_WALLET_READ_AT, "") }
            .getOrNull()
            ?.lines()
            ?.firstOrNull { it.substringBefore(' ') == fileKey }
            ?.substringAfter(' ')
            ?.toLongOrNull()

    /** Notes that the coins of the wallet file [fileKey] were read at [seconds]. */
    suspend fun markRead(fileKey: String, seconds: Long): Boolean = runSuspendCatching {
        val before = preferences.getString(PreferenceKeys.OFFLINE_WALLET_READ_AT, "").lines()
        val kept = before.filter { it.isNotBlank() && it.substringBefore(' ') != fileKey }
        preferences.setString(PreferenceKeys.OFFLINE_WALLET_READ_AT, (kept + "$fileKey $seconds").joinToString("\n"))
    }.isSuccess

    private suspend fun lines(): List<String>? =
        runSuspendCatching { preferences.getString(PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS, "") }
            .getOrNull()
            ?.lines()
            ?.filter { it.isNotBlank() }

    private suspend fun change(edit: (List<String>) -> List<String>): Boolean {
        val lines = lines() ?: return false
        return runSuspendCatching {
            preferences.setString(PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS, edit(lines).joinToString("\n"))
        }.isSuccess
    }

    private val String.network get() = substringBefore(' ')
    private val String.text get() = substringAfter(' ')
}
