package com.github.jvsena42.mandacaru.domain.floresta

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

    /** Asks for a search from [year]. The note comes first: with the year alone no search would follow. */
    suspend fun askFrom(year: Int) = lock.withLock {
        preferences.setBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, true)
        preferences.setString(PreferenceKeys.WALLET_BIRTHDAY_YEAR, year.toString())
    }

    /** Whether the node started with [nodeYear], null for one with no year, is the one to do the search. */
    suspend fun isFor(nodeYear: Int?): Boolean = lock.withLock {
        preferences.isWalletSearchOwed() && preferences.walletYear() == nodeYear
    }

    /** A search from [nodeYear] is over. One asked for since then, from another year, is still owed. */
    suspend fun ended(nodeYear: Int?) = lock.withLock {
        if (preferences.walletYear() == nodeYear) preferences.setBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, false)
    }
}
