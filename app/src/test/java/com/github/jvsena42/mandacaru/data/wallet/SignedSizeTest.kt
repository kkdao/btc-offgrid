package com.github.jvsena42.mandacaru.data.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedSizeTest {

    @Test
    fun `the size told before signing is at least the signed one, and at most 2 bytes more per coin`() {
        val built = WalletFixtures.built()
        val draft = PendingSend().set(built, WalletFixtures.spendable()).getOrThrow()
        val signed = WalletFixtures.signed(built.psbtBase64).length / 2

        val told = signedBytesAtMost(draft)!!
        assertTrue("$told for $signed", told in signed..signed + 2)
        // More of the same coin adds the same each time.
        val twoCoins = draft.copy(built = built.copy(inputs = built.inputs + built.inputs))
        assertEquals(108, signedBytesAtMost(twoCoins)!! - told)
    }
}
