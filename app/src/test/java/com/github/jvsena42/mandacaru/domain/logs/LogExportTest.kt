package com.github.jvsena42.mandacaru.domain.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogExportTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a later export never overwrites an earlier one`() {
        val mainnet = File(folder.root, "files").apply { mkdirs() }.resolve("debug.log").apply { writeText("mainnet\n") }
        val signet = File(folder.root, "signet").apply { mkdirs() }.resolve("debug.log").apply { writeText("signet\n") }
        val share = File(folder.root, "share")

        val first = LogExport.copyForSharing(mainnet, share, nowMs = 1)
        val second = LogExport.copyForSharing(signet, share, nowMs = 1)

        assertNotEquals(first, second)
        assertEquals("mainnet\n", first.readText())
        assertEquals("signet\n", second.readText())
    }
}
