package com.github.jvsena42.mandacaru.data.offgrid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/** The Reticulum library as the app ships it: it speaks to the radio through this app only. */
class RadioLibraryFileTest {

    @Test
    fun `the library has no code that opens a connection`() {
        val libraries = ZipFile(File("libs/rnslink.aar")).use { aar ->
            aar.entries().toList().filter { it.name.endsWith(".so") }
                .associate { it.name to String(aar.getInputStream(it).readBytes(), Charsets.ISO_8859_1) }
        }
        assertEquals(setOf("jni/arm64-v8a/libgojni.so", "jni/x86_64/libgojni.so"), libraries.keys)
        for ((name, content) in libraries) {
            // Go keeps the name of every function in the file, so what is not named is not there.
            assertTrue(name, OWN_CODE.containsMatchIn(content))
            assertEquals(name, emptyList<String>(), CONNECTS.findAll(content).map { it.value.drop(1) }.toList())
        }
    }

    private companion object {
        val OWN_CODE = Regex("\u0000github\\.com/thatSFguy/reticulum-go/rns\\.")
        val CONNECTS = Regex(
            "\u0000(?:(?:net|net/[a-z/]+|os/exec)\\.[(\\w]+" +
                "|syscall\\.(?i:socket|connect|bind|sendto|forkexec)\\w*" +
                "|github\\.com/thatSFguy/reticulum-go/rns\\.(?:\\(\\*)?(?:New)?(?:TCP|Auto)\\w*)",
        )
    }
}
