package com.github.jvsena42.mandacaru.data.wallet

import com.github.jvsena42.mandacaru.domain.scan.DecodedOutput
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction
import com.github.jvsena42.mandacaru.domain.scan.PayloadType
import com.github.jvsena42.mandacaru.domain.scan.ScanTransport
import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.UnconfirmedTx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TriedSendsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "pending.json.tried") }
    private val spendable = WalletFixtures.spendable()

    private fun draft() = PendingSend().set(WalletFixtures.built(), spendable).getOrThrow()

    private suspend fun threeCoins(store: OfflineWalletStore, seenAt: Long = 1, firstByte: Int = 0x11) = store.withWallet(spendable) { wallet, persister ->
        listOf(50_000L, 40_000L, 60_000L).forEachIndexed { i, sats ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, i.toUInt()).address.scriptPubkey().toBytes()
            val coin = WalletFixtures.payment(script, sats, prevByte = firstByte + i)
            wallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(coin, seenAt.toULong())))
        }
        wallet.persist(persister)
    }.getOrThrow()

    @Test
    fun `a saved list that can't be read is never taken for an empty one, nor written over`() {
        val whole = TriedSends(file).let { it.add(draft(), "aa").getOrThrow(); file.readText() }
        listOf("", "null", "[null]", whole.dropLast(5), "[{}]", """[{"id":"a","txids":["aa"],"coins":[],"pays":[]}]""", """[{"id":"a","txids":["aa"],"coins":["b:0"]}]""").forEach { text ->
            folder.root.listFiles()!!.forEach { it.delete() }
            file.writeText(text)
            val tried = TriedSends(file, nowSeconds = { 1_000L })
            assertEquals("<$text>", 1_000L, tried.lostAt)
            // What was there is kept, and the next start still knows, with a send kept since.
            tried.add(draft(), "bb").getOrThrow()
            val later = TriedSends(file, nowSeconds = { 9_000L })
            assertEquals(1_000L, later.lostAt)
            assertEquals(listOf("bb"), later.all.value.single().txids)
            assertEquals(text, File(file.path + ".lost-1000").readText())
        }
    }

    @Test
    fun `a list that was never saved, or is empty, is none`() {
        val tried = TriedSends(file)
        assertNull(tried.lostAt)
        val draft = draft()
        tried.add(draft, "aa").getOrThrow()
        tried.remove(draft.id)
        assertNull(TriedSends(file).lostAt)
    }

    @Test
    fun `after a list that can't be read, a build spends every coin there was by then`() = runTest {
        file.writeText("")
        val tried = TriedSends(file, nowSeconds = { 4_000_000_000L })
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store)
        assertTrue(store.replacesTried(spendable))
        val built = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
        assertEquals(3, built.inputs.size)
    }

    @Test
    fun `a coin that came after the list was lost is spent as any other`() = runTest {
        file.writeText("")
        val tried = TriedSends(file, nowSeconds = { 1_000L })
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store, seenAt = 1_001)
        assertFalse(store.replacesTried(spendable))
        val built = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
        assertEquals(1, built.inputs.size)
    }

    @Test
    fun `an earlier send can still win over the one that took its coins, so its payee isn't paid again yet`() = runTest {
        val tried = TriedSends()
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
        tried.add(PendingSend().set(first, spendable).getOrThrow(), "aa".repeat(32)).getOrThrow()
        val other = store.build(spendable, SendRequest(OTHER, 10_000, 20)).getOrThrow()
        store.applySent(spendable, WalletFixtures.signed(other.psbtBase64), 2).getOrThrow()

        val again = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).exceptionOrNull()
        assertEquals("aa".repeat(32), (again as SendRefusal.MayPayTwice).earlierTxid)
        store.build(spendable, SendRequest(PAYEE, 10_000, 20, payAgain = true)).getOrThrow()
        // Anyone else can be paid.
        store.build(spendable, SendRequest(OTHER, 10_000, 20)).getOrThrow()
    }

    @Test
    fun `once another send took its coins, the same payee is asked about until a block has that one`() = runTest {
        val tried = TriedSends()
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
        tried.add(PendingSend().set(first, spendable).getOrThrow(), "aa".repeat(32)).getOrThrow()
        val again = store.build(spendable, SendRequest(PAYEE, 10_000, 30)).getOrThrow()
        store.applySent(spendable, WalletFixtures.signed(again.psbtBase64), 2).getOrThrow()

        // Whatever the amounts: the first, or the one in its place, goes through beside the next.
        val next = store.build(spendable, SendRequest(PAYEE, 5_000, 20)).exceptionOrNull()
        assertTrue("$next", next is SendRefusal.MayPayTwice)
        assertTrue("only waiting yet", store.overtaken(spendable).isEmpty())
        assertTrue("the other one went, not this", store.wentOut(spendable).isEmpty())
    }

    @Test
    fun `an earlier send to the same address is asked about whatever wallet pays it now`() = runTest {
        val tried = TriedSends()
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 10_000, 20)).getOrThrow()
        tried.add(PendingSend().set(first, spendable).getOrThrow(), "aa".repeat(32)).getOrThrow()

        // A wallet with other coins, as a phone that switched to it has.
        val otherWallet = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(otherWallet, firstByte = 0x31)
        val again = otherWallet.build(spendable, SendRequest(PAYEE.uppercase(), 9_000, 20)).exceptionOrNull()
        assertTrue("$again", again is SendRefusal.MayPayTwice)
        otherWallet.build(spendable, SendRequest(OTHER, 9_000, 20)).getOrThrow()
        otherWallet.build(spendable, SendRequest(PAYEE, 9_000, 20, payAgain = true)).getOrThrow()
    }

    @Test
    fun `a smaller payment to the same address isn't taken for an earlier send whose id isn't known`() = runTest {
        val tried = TriedSends()
        val store = OfflineWalletStore(folder.newFolder(), tried = tried)
        threeCoins(store)
        val first = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        tried.assume(PendingSend().set(first, spendable).getOrThrow(), null)
        val smaller = store.build(spendable, SendRequest(PAYEE, 3_000, 20)).getOrThrow()
        store.applySent(spendable, WalletFixtures.signed(smaller.psbtBase64), 2).getOrThrow()

        assertTrue(store.wentOut(spendable).isEmpty())
        val again = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).exceptionOrNull()
        assertTrue("$again", again is SendRefusal.MayPayTwice)
    }

    @Test
    fun `the same data output in two sends isn't the same payee`() {
        val tried = TriedSends()
        val data = "6a0461626364"
        tried.start(null, scanned(listOf("0014aa", data))).also { assertTrue(it != null) }
        assertEquals(null, tried.payingBeside(listOf("0014bb", data), listOf("cc:0")))
        assertTrue(tried.payingBeside(listOf("0014aa", data), listOf("cc:0")) != null)
    }

    private fun scanned(scripts: List<String>) = DecodedTransaction(
        rawHex = "00", txid = "aa".repeat(32), inputCount = 1, outputCount = scripts.size, totalOutSats = 0,
        feeSats = null, feeRateSatVb = null, vsize = 1, weight = 4,
        payloadType = PayloadType.TRANSACTION, transport = ScanTransport.SINGLE,
        outputs = scripts.map { DecodedOutput(it, 0) }, coins = listOf("bb:0"),
    )

    private companion object {
        const val OTHER = "tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c"
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
    }
}
