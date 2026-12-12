package com.github.jvsena42.mandacaru.data.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalStdlibApi::class)
class PendingSendTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "pending-send.json")

    private val built = WalletFixtures.built()

    @Test
    fun `a pending send and its wallet are there after a restart`() {
        val wallet = WalletFixtures.spendable()
        assertTrue(PendingSend(file).set(built, wallet).isSuccess)

        val again = PendingSend(file)

        assertEquals(built, again.built.value)
        assertEquals(wallet, again.current()?.wallet)
        // Read back, it waits for a check against its wallet before it is used.
        assertEquals(PendingSend.Hold.UNCHECKED, again.current()?.hold)
    }

    @Test
    fun `a draft from a version that kept no send list counts as maybe sent`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        assertTrue(PendingSend(file).tried.all.value.isEmpty())
        val old = file.readText().replace(",\"keepsTried\":true", "")
        assertFalse(old == file.readText())
        file.writeText(old)

        val again = PendingSend(file)
        val tried = again.tried.all.value.single()
        assertEquals(draft.id, tried.id)
        assertEquals(built.inputs.map { it.outpoint }, tried.coins)
        // A SegWit transaction keeps its id once signed.
        val signed = org.bitcoindevkit.Transaction(WalletFixtures.signed(built.psbtBase64).hexToByteArray())
        assertEquals(listOf(signed.use { it.computeTxid().toString() }), tried.txids)
        // Start over keeps it, after a restart too.
        assertTrue(again.clear())
        assertEquals(draft.id, PendingSend(file).tried.all.value.single().id)
    }

    @Test
    fun `an old draft whose signatures change its id is kept with no id`() {
        val nested = WalletFixtures.spendable("sh(" + WalletFixtures.WPKH + ")")
        PendingSend(file).set(built, nested).getOrThrow()
        file.writeText(file.readText().replace(",\"keepsTried\":true", ""))

        val tried = PendingSend(file).tried.all.value.single()
        assertEquals(listOf(TriedSends.UNKNOWN_ID), tried.txids)
        assertEquals(built.inputs.map { it.outpoint }, tried.coins)
    }

    @Test
    fun `an old draft counts as maybe sent even when that can't be saved`() {
        PendingSend(file).set(built, WalletFixtures.spendable()).getOrThrow()
        file.writeText(file.readText().replace(",\"keepsTried\":true", ""))
        // A folder in the way of the list's own file.
        java.io.File(file.path + ".tried.tmp").mkdirs()

        assertEquals(1, PendingSend(file).tried.all.value.size)
    }

    @Test
    fun `while a draft is being sent nothing removes or holds it but its own recording`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        assertTrue(pending.reserve(draft))

        assertFalse(pending.reserve(draft))
        assertFalse(pending.clear())
        assertFalse(pending.clearUnsent(draft))
        assertFalse(pending.hold(draft, PendingSend.Hold.MISMATCH))
        assertTrue(pending.markSent(draft, "aa"))
        assertEquals("aa", pending.current()?.sentHex)

        pending.release(draft)
        assertTrue(pending.clear())
    }

    @Test
    fun `a check that failed while the draft was sent holds it once the send ends unsent`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.reserve(draft)
        assertFalse(pending.hold(draft, PendingSend.Hold.MISMATCH))
        assertNull(pending.current()?.hold)

        pending.release(draft)

        assertEquals(PendingSend.Hold.UNCHECKED, pending.current()?.hold)
        assertFalse(pending.reserve(draft))
    }

    @Test
    fun `a removal refused while the draft was sent holds it once the send ends unsent`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.reserve(draft)
        assertFalse(pending.clearUnsent(draft))

        pending.release(draft)

        assertEquals(PendingSend.Hold.UNCHECKED, pending.current()?.hold)
    }

    @Test
    fun `no hold after a send when its checks passed, or when it was sent`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.reserve(draft)
        pending.hold(draft, null)
        pending.release(draft)
        assertNull(pending.current()?.hold)

        pending.reserve(draft)
        pending.hold(draft, PendingSend.Hold.MISMATCH)
        pending.markSent(draft, "aa")
        pending.release(draft)
        assertNull(pending.current()?.hold)
        assertEquals("aa", pending.current()?.sentHex)
    }

    @Test
    fun `no new draft replaces one being sent`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.reserve(draft)

        assertTrue(pending.set(built, WalletFixtures.spendable()).isFailure)
        assertEquals(draft.id, pending.current()?.id)
    }

    @Test
    fun `a held or sent draft is not reserved for a send`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.hold(draft, PendingSend.Hold.UNCHECKED)
        assertFalse(pending.reserve(draft))
        pending.hold(draft, null)
        pending.markSent(draft, "aa")
        assertFalse(pending.reserve(draft))
    }

    @Test
    fun `clearing it removes it for good`() {
        val pending = PendingSend(file)
        pending.set(built, WalletFixtures.spendable())

        assertTrue(pending.clear())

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

    @Test
    fun `a saved summary that doesn't match its PSBT is not restored`() {
        PendingSend(file).set(built, WalletFixtures.spendable())
        val other = WalletFixtures.built(amount = 31_000)
        // The summary of one transaction with the PSBT of another.
        val saved = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject
        saved.getAsJsonObject("built").addProperty("psbtBase64", other.psbtBase64)
        file.writeText(saved.toString())

        assertNull(PendingSend(file).built.value)
    }

    @Test
    fun `one that can't be saved is not kept, and the one before stays`() {
        val wallet = WalletFixtures.spendable()
        val pending = PendingSend(file)
        pending.set(built, wallet)
        // A folder where the saved copy goes makes the save fail.
        file.delete()
        file.mkdirs()
        File(file, "x").writeText("x")

        val next = WalletFixtures.built(amount = 20_000)
        assertTrue(pending.set(next, wallet).isFailure)

        assertEquals(built, pending.built.value)
    }

    @Test
    fun `an unreadable PSBT kept with a readable sent transaction counts as nothing pending`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.markSent(draft, WalletFixtures.signed(built.psbtBase64))
        val saved = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject
        saved.getAsJsonObject("built").addProperty("psbtBase64", "not a PSBT")
        file.writeText(saved.toString())

        assertNull(PendingSend(file).current())
    }

    @Test
    fun `a kept sent transaction that can't be read holds the draft`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.markSent(draft, WalletFixtures.unsignedHex(built.psbtBase64))

        val again = PendingSend(file).current()!!

        assertNull(again.sentHex)
        assertEquals(PendingSend.Hold.RECEIPT_UNREADABLE, again.hold)
        // No check lifts it or removes it: the transaction it holds may have gone.
        assertFalse(PendingSend(file).let { it.hold(it.current()!!, null) })
        assertFalse(PendingSend(file).let { it.clearUnsent(it.current()!!) })
        assertTrue(file.exists())
    }

    @Test
    fun `sent, but not saved, it is still kept as sent in memory`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        file.delete()
        file.mkdirs()
        File(file, "x").writeText("x")

        assertFalse(pending.markSent(draft, "aa"))

        assertEquals("aa", pending.current()?.sentHex)
    }

    @Test
    fun `a check that ran while the draft was sent changes nothing`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        // The check read the draft unsent; the send went before its outcome.
        pending.markSent(draft, "aa")

        assertFalse(pending.clearUnsent(draft))
        assertFalse(pending.hold(draft, PendingSend.Hold.MISMATCH))
        assertTrue(pending.replaceBuilt(draft, built.copy(feeRateSatPerVb = 9.0)).isFailure)
        assertEquals("aa", pending.current()?.sentHex)
        assertEquals(built, pending.current()?.built)
    }

    @Test
    fun `a saved address that isn't the one the PSBT pays is not restored`() {
        PendingSend(file).set(built, WalletFixtures.spendable())
        val saved = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject
        saved.getAsJsonObject("built").getAsJsonArray("outputs")[0].asJsonObject
            .addProperty("address", WalletFixtures.FIRST_ADDRESS_84)
        file.writeText(saved.toString())

        assertNull(PendingSend(file).built.value)
    }

    @Test
    fun `a draft whose saved copy can't be removed stays`() {
        val pending = PendingSend(file)
        pending.set(built, WalletFixtures.spendable())
        // A folder with something in it can be neither deleted nor emptied.
        file.delete()
        file.mkdirs()
        File(file, "x").writeText("x")

        assertFalse(pending.clear())

        assertEquals(built, pending.built.value)
    }

    @Test
    fun `a sent transaction kept with its draft is there after a restart`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()

        val sent = WalletFixtures.signed(built.psbtBase64)
        assertTrue(pending.markSent(draft, sent))

        assertEquals(sent, PendingSend(file).current()?.sentHex)
    }

    @Test
    fun `a kept sent transaction that isn't this build is not restored with it`() {
        val pending = PendingSend(file)
        val draft = pending.set(built, WalletFixtures.spendable()).getOrThrow()
        pending.markSent(draft, WalletFixtures.signedLooking(built.psbtBase64).dropLast(10))

        val again = PendingSend(file).current()

        assertEquals(built, again?.built)
        assertNull(again?.sentHex)
    }

    @Test
    fun `an equal build made again is not cleared for the one before it`() {
        val wallet = WalletFixtures.spendable()
        val pending = PendingSend(file)
        val first = pending.set(built, wallet).getOrThrow()
        pending.set(built, wallet)

        assertFalse(pending.clear(first))

        assertEquals(built, pending.built.value)
    }

    @Test
    fun `a sent draft is cleared only while it is still the pending one`() {
        val wallet = WalletFixtures.spendable()
        val pending = PendingSend(file)
        pending.set(built, wallet)
        val sent = pending.current()!!
        val next = WalletFixtures.built(amount = 20_000)
        pending.set(next, wallet)

        assertFalse(pending.clear(sent))

        assertEquals(next, pending.built.value)
    }
}
