package com.github.jvsena42.mandacaru.data.wallet

import kotlinx.coroutines.test.runTest
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Network
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Transaction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * The checks between a built or saved transaction and the signer's QR: what speed it up may
 * replace, and what a draft read back from the phone may ask the signer to sign.
 */
@OptIn(ExperimentalStdlibApi::class)
class SendChecksTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val spendable = WalletFixtures.spendable()

    private suspend fun funded(store: OfflineWalletStore, vararg coins: Pair<Long, Int>) {
        store.withWallet(spendable) { wallet, persister ->
            val script = wallet.peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
            coins.forEach { (sats, prev) -> WalletFixtures.receive(wallet, WalletFixtures.payment(script, sats, prevByte = prev)) }
            wallet.persist(persister)
        }.getOrThrow()
    }

    private fun hexOf(built: BuiltSend): String = WalletFixtures.signed(built.psbtBase64)

    private fun txidOf(hex: String): String = Transaction(hex.hexToByteArray()).use { tx -> tx.computeTxid().use { it.toString() } }

    @Test
    fun `a saved draft naming a send it doesn't replace is not taken as its replacement`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11, 40_000L to 0x22)
        val first = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        store.applySent(spendable, hexOf(first), 2).getOrThrow()
        val waiting = txidOf(hexOf(first))
        // The same payment again from the other coin, at a higher fee: it spends none of the
        // waiting send's coins, so both could be mined.
        val unrelated = store.build(spendable, SendRequest(PAYEE, 30_000, 90)).getOrThrow()
        val faster = store.bump(spendable, waiting, 60).getOrThrow()

        store.withWallet(spendable) { wallet, _ ->
            Psbt(unrelated.psbtBase64).use { assertFalse(OfflineSend.replacesFaithfully(it, wallet, waiting)) }
            Psbt(faster.psbtBase64).use { assertTrue(OfflineSend.replacesFaithfully(it, wallet, waiting)) }
        }.getOrThrow()
    }

    @Test
    fun `a saved speed up that adds a payment out of the change is not taken as a replacement`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)
        val first = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        store.applySent(spendable, hexOf(first), 2).getOrThrow()
        val waiting = txidOf(hexOf(first))
        val faster = store.bump(spendable, waiting, 60).getOrThrow()
        // Same coins, same payment, same higher fee, and 5,000 sats of the change paid elsewhere.
        val other = org.bitcoindevkit.Address(OTHER_PAYEE, Network.SIGNET).use { it.scriptPubkey().toBytes() }
        val extra = store.withWallet(spendable) { wallet, _ ->
            PsbtEdit.withOutputs(faster.psbtBase64) { outs ->
                outs.map { (script, sats) ->
                    val isChange = wallet.derivationOfSpk(org.bitcoindevkit.Script(script))?.keychain == KeychainKind.INTERNAL
                    script to if (isChange) sats - 5_000 else sats
                } + (other to 5_000L)
            }
        }.getOrThrow()

        store.withWallet(spendable) { wallet, _ ->
            Psbt(faster.psbtBase64).use { assertTrue(OfflineSend.replacesFaithfully(it, wallet, waiting)) }
            Psbt(extra).use { assertFalse(OfflineSend.replacesFaithfully(it, wallet, waiting)) }
        }.getOrThrow()
    }

    @Test
    fun `a draft asking a segwit v0 key for a taproot only signature type is not the wallet's`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()

        store.withWallet(spendable) { wallet, _ ->
            Psbt(PsbtEdit.withSighash(built.psbtBase64, 0x00)).use { assertFalse(OfflineSend.spendsOnlyOwnCoins(it, wallet)) }
        }.getOrThrow()
    }

    @Test
    fun `a send that spent a coin of someone else is not sped up`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)
        store.withWallet(spendable) { wallet, persister ->
            val own = wallet.listUnspent().single().outpoint
            val change = wallet.peekAddress(KeychainKind.INTERNAL, 0u).address.scriptPubkey().toBytes()
            val payee = org.bitcoindevkit.Address(PAYEE, Network.SIGNET).use { it.scriptPubkey().toBytes() }
            // Spends this wallet's coin and one it never held, both allowing a higher fee.
            val joint = tx(
                inputs = listOf(own.txid.serialize() to own.vout.toLong(), ByteArray(32) { 0x33 } to 0L),
                outputs = listOf(payee to 60_000L, change to 9_000L),
            )
            WalletFixtures.receive(wallet, joint)
            wallet.persist(persister)
        }.getOrThrow()
        val sent = store.history(spendable).getOrThrow().single { it.sentSats > 0 }

        assertFalse(sent.canSpeedUp)
        assertTrue(store.bump(spendable, sent.txid, 90).exceptionOrNull() is SendRefusal.NotReplaceable)
    }

    @Test
    fun `a send with one input allowing a higher fee can be sped up`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11, 40_000L to 0x22)
        store.withWallet(spendable) { wallet, persister ->
            val (a, b) = wallet.listUnspent().map { it.outpoint }
            val change = wallet.peekAddress(KeychainKind.INTERNAL, 0u).address.scriptPubkey().toBytes()
            val payee = org.bitcoindevkit.Address(PAYEE, Network.SIGNET).use { it.scriptPubkey().toBytes() }
            val send = tx(
                inputs = listOf(a.txid.serialize() to a.vout.toLong(), b.txid.serialize() to b.vout.toLong()),
                outputs = listOf(payee to 60_000L, change to 29_000L),
                sequences = listOf(0xfffffffdL, 0xffffffffL),
            )
            WalletFixtures.receive(wallet, WalletFixtures.signed(wallet, send))
            wallet.persist(persister)
        }.getOrThrow()

        assertTrue(store.history(spendable).getOrThrow().single { it.sentSats > 0 }.canSpeedUp)
    }

    @Test
    fun `a send paying one of the wallet's change addresses besides its change is not sped up`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)
        val hex = store.withWallet(spendable) { wallet, persister ->
            val own = wallet.listUnspent().single().outpoint
            val payee = org.bitcoindevkit.Address(PAYEE, Network.SIGNET).use { it.scriptPubkey().toBytes() }
            val paid = wallet.peekAddress(KeychainKind.INTERNAL, 5u).address.scriptPubkey().toBytes()
            val change = wallet.peekAddress(KeychainKind.INTERNAL, 0u).address.scriptPubkey().toBytes()
            wallet.persist(persister)
            tx(
                inputs = listOf(own.txid.serialize() to own.vout.toLong()),
                outputs = listOf(payee to 10_000L, paid to 20_000L, change to 19_000L),
            ).use { send -> WalletFixtures.signed(wallet, send).use { it.serialize().toHexString() } }
        }.getOrThrow()
        store.applySent(spendable, hex, 2).getOrThrow()

        assertTrue(store.bump(spendable, txidOf(hex), 90).exceptionOrNull() is SendRefusal.ChangeUnclear)
    }

    @Test
    fun `a wallet is not built from for another network`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)

        val refusal = store.withWallet(spendable) { wallet, _ ->
            runCatching { OfflineSend.build(wallet, Network.BITCOIN, SendRequest(PAYEE, 10_000, 20)) }.exceptionOrNull()
        }.getOrThrow()

        assertTrue(refusal.toString(), refusal is SendRefusal.OtherWalletNetwork)
    }

    @Test
    fun `a draft spending one coin twice, or asking for a signature over part of it, is not the wallet's`() = runTest {
        val store = OfflineWalletStore(folder.root)
        funded(store, 50_000L to 0x11)
        val built = store.build(spendable, SendRequest(PAYEE, 30_000, 20)).getOrThrow()
        val twice = PsbtEdit.duplicateFirstInput(built.psbtBase64)
        // SIGHASH_ALL|ANYONECANPAY: the signature would leave the other inputs open to change.
        val partial = PsbtEdit.withSighash(built.psbtBase64, 0x81)
        val whole = PsbtEdit.withSighash(built.psbtBase64, 0x01)

        store.withWallet(spendable) { wallet, _ ->
            Psbt(built.psbtBase64).use { assertTrue(OfflineSend.spendsOnlyOwnCoins(it, wallet)) }
            Psbt(twice).use { assertFalse(OfflineSend.spendsOnlyOwnCoins(it, wallet)) }
            Psbt(partial).use { assertFalse(OfflineSend.spendsOnlyOwnCoins(it, wallet)) }
            Psbt(whole).use { assertTrue(OfflineSend.spendsOnlyOwnCoins(it, wallet)) }
        }.getOrThrow()
    }

    private fun tx(
        inputs: List<Pair<ByteArray, Long>>,
        outputs: List<Pair<ByteArray, Long>>,
        sequences: List<Long> = inputs.map { 0xfffffffdL },
    ): Transaction {
        val out = ByteArrayOutputStream()
        out.write(le(2, 4))
        out.write(inputs.size)
        inputs.forEachIndexed { i, (txid, vout) ->
            out.write(txid)
            out.write(le(vout, 4))
            out.write(0)
            out.write(le(sequences[i], 4))
        }
        out.write(outputs.size)
        outputs.forEach { (script, sats) ->
            out.write(le(sats, 8))
            out.write(script.size)
            out.write(script)
        }
        out.write(le(0, 4))
        return Transaction(out.toByteArray())
    }

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }

    private companion object {
        const val PAYEE = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"

        // BIP173's P2WSH example for testnets: not this wallet's either.
        const val OTHER_PAYEE = "tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7"
    }
}

/** Edits a PSBT's bytes (BIP 174) the way a changed saved file could. */
internal object PsbtEdit {
    private val MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())

    private class Map(val pairs: MutableList<Pair<ByteArray, ByteArray>>)

    private class Parsed(val global: Map, val inputs: MutableList<Map>, val outputs: MutableList<Map>)

    fun withSighash(base64: String, type: Int): String {
        val p = parse(base64)
        p.inputs[0].pairs.removeAll { it.first.contentEquals(byteArrayOf(0x03)) }
        p.inputs[0].pairs += byteArrayOf(0x03) to byteArrayOf(type.toByte(), 0, 0, 0)
        return write(p)
    }

    /** [base64] with its outputs changed by [edit]; a new output gets an empty map. */
    fun withOutputs(base64: String, edit: (List<Pair<ByteArray, Long>>) -> List<Pair<ByteArray, Long>>): String {
        val p = parse(base64)
        val txPair = p.global.pairs.first { it.first.contentEquals(byteArrayOf(0x00)) }
        val newTx = Transaction(txPair.second).use { t ->
            val outs = edit(t.output().map { it.scriptPubkey.toBytes() to it.value.toSat().toLong() })
            val out = ByteArrayOutputStream()
            out.write(le(t.version().toLong(), 4))
            out.write(t.input().size)
            t.input().forEach {
                out.write(it.previousOutput.txid.serialize())
                out.write(le(it.previousOutput.vout.toLong(), 4))
                out.write(0)
                out.write(le(it.sequence.toLong(), 4))
            }
            out.write(outs.size)
            outs.forEach { (script, sats) -> out.write(le(sats, 8)); out.write(script.size); out.write(script) }
            out.write(le(t.lockTime().toLong(), 4))
            while (p.outputs.size < outs.size) p.outputs += Map(mutableListOf())
            out.toByteArray()
        }
        p.global.pairs[p.global.pairs.indexOf(txPair)] = txPair.first to newTx
        return write(p)
    }

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }

    fun duplicateFirstInput(base64: String): String {
        val p = parse(base64)
        val txPair = p.global.pairs.first { it.first.contentEquals(byteArrayOf(0x00)) }
        val tx = txPair.second
        // An unsigned transaction: version, input count (under 0xfd here), then 41 bytes an input.
        val count = tx[4].toInt()
        val first = tx.copyOfRange(5, 5 + 41)
        val newTx = tx.copyOfRange(0, 4) + byteArrayOf((count + 1).toByte()) + first + tx.copyOfRange(5, tx.size)
        p.global.pairs[p.global.pairs.indexOf(txPair)] = txPair.first to newTx
        p.inputs.add(0, Map(p.inputs[0].pairs.map { it.first.copyOf() to it.second.copyOf() }.toMutableList()))
        return write(p)
    }

    private fun parse(base64: String): Parsed {
        val b = Base64.getDecoder().decode(base64)
        require(b.copyOfRange(0, 5).contentEquals(MAGIC))
        var at = 5
        fun compact(): Long {
            val first = b[at++].toInt() and 0xff
            val n = when (first) { 0xfd -> 2; 0xfe -> 4; 0xff -> 8; else -> return first.toLong() }
            var v = 0L
            repeat(n) { v = v or ((b[at++].toLong() and 0xff) shl (8 * it)) }
            return v
        }
        fun map(): Map {
            val pairs = mutableListOf<Pair<ByteArray, ByteArray>>()
            while (true) {
                val keyLen = compact().toInt()
                if (keyLen == 0) return Map(pairs)
                val key = b.copyOfRange(at, at + keyLen).also { at += keyLen }
                val valueLen = compact().toInt()
                pairs += key to b.copyOfRange(at, at + valueLen).also { at += valueLen }
            }
        }
        val global = map()
        val tx = global.pairs.first { it.first.contentEquals(byteArrayOf(0x00)) }.second
        Transaction(tx).use { t ->
            val inputs = MutableList(t.input().size) { map() }
            val outputs = MutableList(t.output().size) { map() }
            return Parsed(global, inputs, outputs)
        }
    }

    private fun write(p: Parsed): String {
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
        fun compact(v: Int) {
            if (v < 0xfd) out.write(v) else { out.write(0xfd); out.write(v and 0xff); out.write(v shr 8) }
        }
        fun map(m: Map) {
            m.pairs.forEach { (k, v) -> compact(k.size); out.write(k); compact(v.size); out.write(v) }
            out.write(0)
        }
        map(p.global)
        p.inputs.forEach(::map)
        p.outputs.forEach(::map)
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }
}
