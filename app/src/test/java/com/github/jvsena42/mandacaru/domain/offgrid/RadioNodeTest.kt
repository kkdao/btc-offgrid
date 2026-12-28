package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioNodeTest {

    private fun heardAgo(seconds: Long) = RadioNode(mesh(1), "Radio", hasKey = true, lastHeard = NOW - seconds).heardText(NOW)

    @Test
    fun `the time since a radio was heard is shown in the largest whole unit`() {
        assertEquals("heard just now", heardAgo(59))
        assertEquals("heard 1 min ago", heardAgo(60))
        assertEquals("heard 59 min ago", heardAgo(3_599))
        assertEquals("heard 1 h ago", heardAgo(3_600))
        assertEquals("heard 23 h ago", heardAgo(86_399))
        assertEquals("heard 1 d ago", heardAgo(86_400))
        assertEquals("heard 3 d ago", heardAgo(3 * 86_400))
    }

    private fun node(number: Long, ago: Long?) = RadioNode(mesh(number), "Radio $number", hasKey = true, lastHeard = ago?.let { NOW - it })

    @Test
    fun `radios are listed newest first and those older than a day are left out`() {
        val nodes = listOf(node(1, 3_600), node(2, 60), node(3, 60 * 86_400), node(4, 86_400))

        assertEquals(listOf(2L, 1L, 4L).map(::mesh), nodes.recentFirst(NOW, keepId = null).map { it.id })
    }

    @Test
    fun `the picked exit stays even when it was heard long ago`() {
        val nodes = listOf(node(1, 60), node(3, 60 * 86_400))

        assertEquals(listOf(1L, 3L).map(::mesh), nodes.recentFirst(NOW, keepId = mesh(3)).map { it.id })
    }

    @Test
    fun `a radio with no known time stays, listed last`() {
        val nodes = listOf(node(1, null), node(2, 60))

        assertEquals(listOf(2L, 1L).map(::mesh), nodes.recentFirst(NOW, keepId = null).map { it.id })
    }

    @Test
    fun `a radio dated far ahead is listed with the unknown times, not at the top`() {
        val nodes = listOf(node(1, 60), node(2, -10 * 365 * 86_400L), node(3, null))

        assertEquals(listOf(1L, 2L, 3L).map(::mesh), nodes.recentFirst(NOW, keepId = null).map { it.id })
    }

    @Test
    fun `a radio clock a little ahead still reads as just now`() {
        assertEquals("heard just now", heardAgo(-300))
    }

    @Test
    fun `no time is shown when it is unknown or well ahead of the phone`() {
        assertNull(RadioNode(mesh(1), "Radio", hasKey = true).heardText(NOW))
        assertNull(heardAgo(-301))
    }

    private companion object {
        const val NOW = 1_800_000_000L
    }

    @Test
    fun `a name that ends in the tag says exit, and nothing else does`() {
        fun named(name: String) = RadioNode(id = mesh(1), name = name, hasKey = true).isNamedExit
        assertTrue(named("Meshtastic fdd0 btc exit"))
        assertTrue(named("Meshtastic fdd0 btc exit  "))
        // The tag alone, with no name before it, is not a tagged name: the tag starts with a space.
        assertFalse(named("btc exit"))
        assertFalse(named("Meshtastic fdd0"))
        assertFalse(named("Meshtastic fdd0 BTC EXIT"))
        assertFalse(named("btc exit Meshtastic fdd0"))
        assertFalse(named("Meshtastic fdd0 btc exits"))
        assertFalse(named("!0000fdd0"))
    }

    @Test
    fun `a radio's own name loses what could draw a second line or turn the text around`() {
        assertEquals("Exit !0000beef key known", cleanRadioName("Exit\n!0000beef\tkey known"))
        assertEquals("abc", cleanRadioName("a\u202Eb\u2066c\u0000"))
        assertEquals("Hilltop", cleanRadioName("  Hilltop \r\n"))
        // Nothing left: the caller shows the id in its place.
        assertNull(cleanRadioName("\n\u0007\u2028"))
        assertNull(cleanRadioName("   "))
        assertNull(cleanRadioName(null))
        // A cleaned name can still end in the tag.
        assertTrue(RadioNode(mesh(1), cleanRadioName("Hill\ntop btc exit")!!, true).isNamedExit)
    }

    @Test
    fun `a line break of any kind becomes a space, and a name that draws nothing counts as no name`() {
        assertEquals("Hill top", cleanRadioName("Hill\u2028top"))
        assertEquals("Hill top", cleanRadioName("Hill\u2029top"))
        // Characters with no width of their own, alone or with spaces: nothing to show.
        assertEquals(null, cleanRadioName("\u200B"))
        assertEquals(null, cleanRadioName(" \u200B\uFEFF \u2060"))
        // The blank letters, and a format character from above U+FFFF.
        assertEquals(null, cleanRadioName("\u3164\u115F\u1160\uFFA0\u2800"))
        assertEquals(null, cleanRadioName("\uDB40\uDC01 \u00A0"))
        // Marks with no character to sit on: a variation selector, an accent, one from above U+FFFF.
        assertEquals(null, cleanRadioName("\uFE0F"))
        assertEquals(null, cleanRadioName("\u0301 \u20DD"))
        assertEquals(null, cleanRadioName("\uDB40\uDD00"))
        // On a character they stay.
        assertEquals("e\u0301", cleanRadioName("e\u0301"))
        assertEquals("\u2764\uFE0F", cleanRadioName("\u2764\uFE0F"))
        // Inside a name they stay, as in a joined sign.
        assertEquals("a\u200Db", cleanRadioName("a\u200Db"))
    }
}
