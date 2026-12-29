package com.github.jvsena42.mandacaru.domain.floresta

import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.settings.getSelectedNetwork
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.florestad.Network as FlorestaNetwork

/** The year the wallets' coins are looked for from: the one picked, or the default. */
suspend fun PreferencesDataSource.walletYear(): Int =
    getString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, "").toIntOrNull() ?: WalletBirthday.DEFAULT_YEAR

/** Whether a search from [walletYear] is still to be done. The year is mainnet's alone. */
suspend fun PreferencesDataSource.isWalletSearchOwed(): Boolean =
    getBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, false) && getSelectedNetwork() == FlorestaNetwork.BITCOIN

/**
 * The search for older coins the user asked for by picking a year, kept until it is done. A node
 * searches from the year it was started with, so one that runs with an earlier choice neither does
 * the search nor marks it done. One per app: its lock is what keeps an ask and an end apart.
 */
class WalletSearch(private val preferences: PreferencesDataSource) {

    private val lock = Mutex()

    /** Asks for a search from [year]. */
    suspend fun askFrom(year: Int) = lock.withLock { save(year) }

    /**
     * Asks for a search from [year] when that is earlier than the year in use, and says whether it
     * was. Compared with what is on the phone: another screen can have picked a year meanwhile.
     */
    suspend fun askFromEarlier(year: Int): Boolean = lock.withLock {
        (year < preferences.walletYear()).also { isEarlier -> if (isEarlier) save(year) }
    }

    // One write: the year without the note is never searched, the note without the year searches in vain.
    private suspend fun save(year: Int) = preferences.setAll(
        strings = mapOf(PreferenceKeys.WALLET_BIRTHDAY_YEAR to year.toString()),
        booleans = mapOf(PreferenceKeys.WALLET_NEEDS_RESCAN to true),
    )

    /** Whether the node started with [nodeYear], null for one with no year, is the one to do the search. */
    suspend fun isFor(nodeYear: Int?): Boolean = lock.withLock {
        preferences.isWalletSearchOwed() && preferences.walletYear() == nodeYear
    }

    /**
     * The node refused to start the search from [nodeYear]. It stays owed, unless the node has no
     * wallet: there is nothing to look for then, and it searches a wallet loaded later by itself.
     */
    suspend fun refused(nodeYear: Int?, reason: Throwable?) {
        if (reason is NodeRejectedException && NO_WALLET in reason.message.orEmpty()) ended(nodeYear)
    }

    /** A search from [nodeYear] is over. One asked for since then, from another year, is still owed. */
    suspend fun ended(nodeYear: Int?) = lock.withLock {
        if (preferences.walletYear() == nodeYear) preferences.setBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, false)
    }

    private companion object {
        /** What the node answers to a rescan with no wallet loaded. */
        const val NO_WALLET = "No addresses to rescan"
    }
}
