package com.github.jvsena42.mandacaru.domain.offgrid

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.SecureRandom

class PairingCodeTest {

    /** Hands out [values] in turn as the random numbers. */
    private class Scripted(vararg values: Int) : SecureRandom() {
        private val next = values.iterator()
        override fun nextInt(bound: Int): Int = next.next().also { check(it in 0 until bound) }
    }

    @Test
    fun `a new pairing code always has six digits`() {
        assertEquals(100_000, randomPairingCode(Scripted(0)))
        assertEquals(999_999, randomPairingCode(Scripted(899_999)))
    }

    @Test
    fun `a new pairing code is never the default one`() {
        val code = randomPairingCode(Scripted(DEFAULT_PAIRING_CODE - 100_000, 382_913))

        assertEquals(482_913, code)
    }
}
