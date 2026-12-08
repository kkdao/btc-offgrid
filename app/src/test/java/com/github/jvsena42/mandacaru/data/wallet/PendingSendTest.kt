package com.github.jvsena42.mandacaru.data.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PendingSendTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "pending-send.json")

    private val built = BuiltSend(
        psbtBase64 = "cHNidP8BAA==",
        inputs = listOf(BuiltInput("ab:0", 50_000)),
        outputs = listOf(
            BuiltOutput("tb1qpayee", 30_000, OutputKind.RECIPIENT),
            BuiltOutput("tb1qchange", 19_700, OutputKind.CHANGE),
        ),
        feeSats = 300,
        feeRateSatPerVb = 2,
    )

    @Test
    fun `a pending send and its wallet are there after a restart`() {
        val wallet = WalletFixtures.spendable()
        PendingSend(file).set(built, wallet)

        val again = PendingSend(file)

        assertEquals(built, again.built.value)
        assertEquals(wallet, again.descriptor)
    }

    @Test
    fun `clearing it removes it for good`() {
        val pending = PendingSend(file)
        pending.set(built, WalletFixtures.spendable())
        pending.clear()

        assertFalse(file.exists())
        assertNull(PendingSend(file).built.value)
    }

    @Test
    fun `an unreadable file counts as nothing pending`() {
        file.writeText("{not json")

        val pending = PendingSend(file)

        assertNull(pending.built.value)
        assertFalse(file.exists())
    }
}
