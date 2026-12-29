package com.github.jvsena42.mandacaru.domain.floresta

import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class WalletSearchTest {

    private val preferences = MapPreferences()
    private val search = WalletSearch(preferences)

    @Test
    fun `only a node started with the new year does the search and ends it`() = runTest {
        search.askFrom(2019)
        assertFalse(search.isFor(2024))
        search.ended(2024)
        assertTrue(preferences.isWalletSearchOwed())

        assertTrue(search.isFor(2019))
        search.ended(2019)
        assertFalse(preferences.isWalletSearchOwed())
        assertFalse(search.isFor(2019))
    }

    @Test
    fun `an earlier search that ends while a new year is being saved leaves the new one owed`() = runTest {
        search.askFrom(2024)
        val saving = CompletableDeferred<Unit>()
        var isSaving = false
        preferences.beforeWrite = {
            isSaving = true
            saving.await()
        }
        launch { search.askFrom(2019) }
        runCurrent()
        assertTrue(isSaving)
        // The year on the phone is still the earlier one here.
        assertEquals(2024, preferences.walletYear())
        launch { search.ended(2024) }
        runCurrent()
        saving.complete(Unit)
        runCurrent()

        assertEquals(2019, preferences.walletYear())
        assertTrue(preferences.isWalletSearchOwed())
    }

    @Test
    fun `a search the node refuses stays owed, unless it has no wallet to search for`() = runTest {
        search.askFrom(2019)
        for (reason in listOf(NodeRejectedException("Wallet error"), IOException("No addresses to rescan"), null)) {
            search.refused(2019, reason)
            assertTrue("given up on after $reason", preferences.isWalletSearchOwed())
        }
        search.refused(2024, NodeRejectedException("No addresses to rescan"))
        assertTrue("a node of another year ends it", preferences.isWalletSearchOwed())
        search.refused(2019, NodeRejectedException("No addresses to rescan"))
        assertFalse(preferences.isWalletSearchOwed())
    }

    @Test
    fun `the year of a load is saved only when it is earlier than the one on the phone`() = runTest {
        assertFalse(search.askFromEarlier(WalletBirthday.DEFAULT_YEAR))
        assertFalse(preferences.isWalletSearchOwed())
        assertTrue(search.askFromEarlier(2019))
        assertEquals(2019, preferences.walletYear())
        assertTrue(preferences.isWalletSearchOwed())
        search.askFrom(2012)
        assertFalse(search.askFromEarlier(2019))
        assertEquals(2012, preferences.walletYear())
    }

    @Test
    fun `with no year picked a node on the default year does the search`() = runTest {
        preferences.setBoolean(PreferenceKeys.WALLET_NEEDS_RESCAN, true)
        assertTrue(search.isFor(WalletBirthday.DEFAULT_YEAR))
    }

    @Test
    fun `a signet node neither does the search of mainnet nor ends it`() = runTest {
        search.askFrom(2019)
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "SIGNET")
        assertFalse(preferences.isWalletSearchOwed())
        assertFalse(search.isFor(null))
        search.ended(null)
        preferences.setString(PreferenceKeys.CURRENT_NETWORK, "BITCOIN")
        assertTrue(search.isFor(2019))
    }
}
