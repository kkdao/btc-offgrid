package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedWalletsTest {

    private val preferences = MapPreferences()
    private val wallets = SavedWallets(preferences)

    @Test
    fun `the wallet added last is in use, and the others are kept`() = runTest {
        wallets.add(Network.SIGNET, "old")
        wallets.add(Network.SIGNET, "new")
        wallets.add(Network.BITCOIN, "main")

        assertEquals(listOf("new", "old"), wallets.list(Network.SIGNET))
        assertEquals("new", wallets.inUse(Network.SIGNET))
        assertEquals("main", wallets.inUse(Network.BITCOIN))
    }

    @Test
    fun `adding a kept wallet again puts it in use without a second copy`() = runTest {
        wallets.add(Network.SIGNET, "a")
        wallets.add(Network.SIGNET, "b")
        wallets.add(Network.SIGNET, "a")

        assertEquals(listOf("a", "b"), wallets.list(Network.SIGNET))
    }

    @Test
    fun `another kept wallet can be put in use, an unknown one can't`() = runTest {
        wallets.add(Network.SIGNET, "a")
        wallets.add(Network.SIGNET, "b")

        assertTrue(wallets.use(Network.SIGNET, "a"))
        assertEquals("a", wallets.inUse(Network.SIGNET))
        assertFalse(wallets.use(Network.SIGNET, "c"))
        assertFalse(wallets.use(Network.BITCOIN, "b"))
        assertEquals(listOf("a", "b"), wallets.list(Network.SIGNET))
    }

    @Test
    fun `removing the wallet in use puts the next one in use`() = runTest {
        wallets.add(Network.SIGNET, "a")
        wallets.add(Network.SIGNET, "b")

        assertTrue(wallets.remove(Network.SIGNET, "b"))

        assertEquals(listOf("a"), wallets.list(Network.SIGNET))
    }

    @Test
    fun `the one line saved before the list existed is the wallet in use`() = runTest {
        preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS] = "SIGNET old"

        assertEquals("old", wallets.inUse(Network.SIGNET))
    }

    @Test
    fun `the node's wallets are copied in once, after the kept ones, and a removed one stays removed`() = runTest {
        wallets.add(Network.SIGNET, "kept")

        assertTrue(wallets.importOnce(Network.SIGNET, listOf("node1", "kept")))
        assertEquals(listOf("kept", "node1"), wallets.list(Network.SIGNET))

        wallets.remove(Network.SIGNET, "node1")
        assertFalse(wallets.importOnce(Network.SIGNET, listOf("node1")))
        assertEquals(listOf("kept"), wallets.list(Network.SIGNET))
        assertEquals(false, wallets.imported(Network.BITCOIN))
    }

    @Test
    fun `the last read time is kept for each wallet file`() = runTest {
        assertNull(wallets.readAt("signet-a"))

        wallets.markRead("signet-a", 100)
        wallets.markRead("signet-b", 200)
        wallets.markRead("signet-a", 300)

        assertEquals(300L, wallets.readAt("signet-a"))
        assertEquals(200L, wallets.readAt("signet-b"))
    }

    @Test
    fun `lines that can't be read are never written over`() = runTest {
        val broken = object : PreferencesDataSource by preferences {
            override suspend fun getString(key: PreferenceKeys, defaultValue: String): String = error("unreadable")
        }
        preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS] = "SIGNET old"
        val unreadable = SavedWallets(broken)

        assertNull(unreadable.list(Network.SIGNET))
        assertFalse(unreadable.add(Network.SIGNET, "new"))
        assertFalse(unreadable.remove(Network.SIGNET, "old"))
        assertFalse(unreadable.importOnce(Network.SIGNET, listOf("node")))
        assertEquals("SIGNET old", preferences.strings[PreferenceKeys.OFFLINE_WALLET_DESCRIPTORS])
    }

    @Test
    fun `a node with no wallet yet doesn't stop one it lists later from being copied in`() = runTest {
        val wallets = SavedWallets(com.github.jvsena42.mandacaru.fakes.MapPreferences())

        assertFalse(wallets.importOnce(Network.SIGNET, emptyList()))
        assertTrue(wallets.importOnce(Network.SIGNET, listOf("node1")))
        assertEquals(listOf("node1"), wallets.list(Network.SIGNET))
    }

    @Test
    fun `a wallet removed before the node's were copied in doesn't come back from the node`() = runTest {
        val wallets = SavedWallets(com.github.jvsena42.mandacaru.fakes.MapPreferences())
        wallets.add(Network.SIGNET, "mine")

        wallets.remove(Network.SIGNET, "mine")

        assertFalse(wallets.importOnce(Network.SIGNET, listOf("mine")))
        assertEquals(emptyList<String>(), wallets.list(Network.SIGNET))
    }
}
