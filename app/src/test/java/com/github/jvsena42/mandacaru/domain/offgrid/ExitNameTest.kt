package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitNameTest {

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8).size

    @Test
    fun `a radio's first name gets the tag and fills what a radio keeps`() {
        val named = ExitName.tagged("Meshtastic 3ae1")

        assertEquals("Meshtastic 3ae1 btc exit", named)
        assertEquals(RADIO_NAME_MAX_BYTES, bytes(named!!))
        assertTrue(ExitName.isTagged(named))
        assertTrue(RadioNode(mesh(1), named, hasKey = true).isNamedExit)
    }

    @Test
    fun `a name already tagged or with nothing in it gets no new name`() {
        assertNull(ExitName.tagged("Meshtastic 3ae1 btc exit"))
        assertNull(ExitName.tagged("Hill btc exit  "))
        assertNull(ExitName.tagged(""))
        assertNull(ExitName.tagged("   "))
    }

    @Test
    fun `a long name is cut so the tag still fits, never inside a character`() {
        val plain = ExitName.tagged("Hilltop station number one")!!
        assertEquals("Hilltop station btc exit", plain)

        // Each of these letters is two bytes: seven fit in the fifteen bytes before the tag, not eight.
        val twoBytes = ExitName.tagged("éééééééééé")!!
        assertEquals("ééééééé btc exit", twoBytes)

        // A four byte sign that would end past the room is left out whole.
        val sign = ExitName.tagged("Radio of mine \uD83D\uDCE1 here")!!
        assertEquals("Radio of mine btc exit", sign)

        listOf(plain, twoBytes, sign).forEach {
            assertTrue(it, bytes(it) <= RADIO_NAME_MAX_BYTES)
            assertTrue(it, ExitName.isTagged(it))
            // Whole characters only: the bytes read back as the same text.
            assertEquals(it, String(it.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        }
    }

    @Test
    fun `a cut that ends in a space leaves one space before the tag`() {
        assertEquals("Meshtastic node btc exit", ExitName.tagged("Meshtastic node 7"))
        assertEquals("My radio numbe btc exit", ExitName.tagged("My radio numbe r"))
    }

    @Test
    fun `taking the tag off puts the kept name back while the radio still has its tagged form`() {
        val full = "Hilltop station number one"
        val onRadio = ExitName.tagged(full)!!

        assertEquals(full, ExitName.untagged(onRadio, saved = full))
        // No name kept on this phone: what is on the radio, without the tag.
        assertEquals("Hilltop station", ExitName.untagged(onRadio, saved = null))
    }

    @Test
    fun `a radio renamed since only loses the tag`() {
        // Someone gave it another name and tagged it by hand: the name kept here is not its name any more.
        assertEquals("Valley", ExitName.untagged("Valley btc exit", saved = "Hilltop station number one"))
    }

    @Test
    fun `a name that draws nothing is neither tagged nor left behind when the tag comes off`() {
        // The Hangul filler is a letter that draws as a blank.
        assertNull(ExitName.tagged("\u3164"))
        assertNull(ExitName.untagged("\u3164 btc exit", saved = null))
        assertNull(ExitName.untagged(" btc exit", saved = null))
    }

    @Test
    fun `a name without the tag has nothing to take off`() {
        assertNull(ExitName.untagged("Meshtastic 3ae1", saved = "Meshtastic 3ae1"))
        assertNull(ExitName.untagged("btc exit", saved = null))
    }

    @Test
    fun `only a plain name of a length a radio can have is worth keeping`() {
        assertTrue(ExitName.isWorthSaving("Meshtastic 3ae1"))
        assertTrue(ExitName.isWorthSaving("a".repeat(39)))
        assertFalse(ExitName.isWorthSaving("a".repeat(40)))
        assertFalse(ExitName.isWorthSaving("Hill btc exit"))
        assertFalse(ExitName.isWorthSaving(" "))
    }
}
