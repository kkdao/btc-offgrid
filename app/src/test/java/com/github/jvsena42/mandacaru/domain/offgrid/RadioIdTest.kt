package com.github.jvsena42.mandacaru.domain.offgrid

import com.github.jvsena42.mandacaru.fakes.mesh
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioIdTest {

    private val phone = checkNotNull(RadioId.reticulum(PHONE))

    @Test
    fun `a Meshtastic id is its number, read as 32 bits with no sign`() {
        val radio = mesh(0xFEEDFACEL)

        assertTrue(radio.isMeshtastic)
        assertEquals(0xFEEDFACEL.toInt(), radio.meshtasticNumber)
        assertEquals("!feedface", radio.toString())
        assertArrayEquals(byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFA.toByte(), 0xCE.toByte()), radio.bytes())
        assertEquals("a negative number is the same radio", radio, mesh(0xFEEDFACEL.toInt().toLong()))
    }

    @Test
    fun `a Reticulum id is its 16 bytes and has no Meshtastic number`() {
        assertFalse(phone.isMeshtastic)
        assertNull(phone.meshtasticNumber)
        assertEquals(PHONE, phone.toString())
        assertEquals(16, phone.bytes().size)
        assertEquals(1, phone.bytes()[0].toInt())
    }

    @Test
    fun `ids that differ in one place, or in kind, are not equal`() {
        assertNotEquals(phone, RadioId.reticulum(PHONE.dropLast(1) + "0"))
        assertNotEquals(phone, RadioId.reticulum("1" + PHONE.drop(1)))
        assertNotEquals(mesh(1), RadioId.reticulum("1".padStart(32, '0')))
    }

    @Test
    fun `only 32 lowercase hex digits are a Reticulum id`() {
        listOf("", PHONE.drop(1), PHONE + "0", PHONE.uppercase(), PHONE.drop(1) + "g", PHONE.drop(1) + " ").forEach {
            assertNull("<$it>", RadioId.reticulum(it))
        }
    }

    @Test
    fun `what is stored reads back, and a Meshtastic number is stored in decimals as before`() {
        assertEquals("4277009102", mesh(0xFEEDFACEL).stored())
        listOf(mesh(0), mesh(7), mesh(0xFEEDFACEL), mesh(0xFFFFFFFFL), phone, RadioId.reticulum("9".repeat(32))!!).forEach {
            assertEquals(it, RadioId.fromStored(it.stored()))
        }
        listOf("", "x", "-1", "4294967296", "!feedface", PHONE.drop(1)).forEach { assertNull("<$it>", RadioId.fromStored(it)) }
    }

    private companion object {
        const val PHONE = "0123456789abcdef0123456789abcdef"
    }
}
