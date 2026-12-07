package com.github.jvsena42.mandacaru.data.floresta

import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.fakes.MapPreferences
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FlorestaDaemonLogFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val preferences = MapPreferences()

    private fun logFile(network: String?) = runTestResult {
        network?.let { preferences.strings[PreferenceKeys.CURRENT_NETWORK] = it }
        FlorestaDaemonImpl(folder.root.path, preferences).logFile()
    }

    private fun <T> runTestResult(block: suspend () -> T): T {
        var result: T? = null
        runTest { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    @Test
    fun `mainnet's log is in the base folder`() {
        assertEquals(File(folder.root, "debug.log"), logFile(null))
        assertEquals(File(folder.root, "debug.log"), logFile("BITCOIN"))
    }

    @Test
    fun `signet's log is in the signet folder`() {
        assertEquals(File(File(folder.root, "signet"), "debug.log"), logFile("SIGNET"))
    }
}
