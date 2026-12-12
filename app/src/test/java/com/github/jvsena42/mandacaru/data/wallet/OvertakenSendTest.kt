package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Anchor
import org.bitcoindevkit.BlockHash
import org.bitcoindevkit.BlockId
import org.bitcoindevkit.ChainChange
import org.bitcoindevkit.ChangeSet
import org.bitcoindevkit.ConfirmationBlockTime
import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.LocalChainChangeSet
import org.bitcoindevkit.Network
import org.bitcoindevkit.Persistence
import org.bitcoindevkit.Persister
import org.bitcoindevkit.Transaction
import org.bitcoindevkit.TxGraphChangeSet
import org.bitcoindevkit.Wallet
import org.junit.Assert.assertEquals
import org.junit.Test

/** An earlier send is let go of only once a block has another transaction that spent its coin. */
@OptIn(ExperimentalStdlibApi::class)
class OvertakenSendTest {

    private val built = WalletFixtures.built()
    private val signed = WalletFixtures.signed(built.psbtBase64)

    // A wallet that has [signed], in a block or still waiting.
    private fun wallet(isInBlock: Boolean, tip: UInt = 6u): Wallet {
        val both = Descriptor(WalletFixtures.WPKH, Network.SIGNET.kind()).use { it.toSingleDescriptors() }
        val tx = Transaction(signed.hexToByteArray())
        val txid = tx.computeTxid()
        val blocks = listOf(
            ChainChange(0u, BlockHash.fromString("00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6")),
            ChainChange(1u, BlockHash.fromString("11".repeat(32))),
            ChainChange(tip, BlockHash.fromString("66".repeat(32))),
        )
        val anchor = Anchor(ConfirmationBlockTime(BlockId(1u, BlockHash.fromString("11".repeat(32))), 1uL), txid)
        val saved = ChangeSet.fromMerge(
            ChangeSet.fromMerge(
                ChangeSet.fromDescriptorAndNetwork(both[0], both[1], Network.SIGNET),
                ChangeSet.fromLocalChainChanges(LocalChainChangeSet(blocks)),
            ),
            ChangeSet.fromTxGraphChangeset(
                TxGraphChangeSet(
                    listOf(tx), emptyMap(), if (isInBlock) listOf(anchor) else emptyList(),
                    mapOf(txid to 1uL), mapOf(txid to 1uL), emptyMap(),
                ),
            ),
        )
        val persister = Persister.custom(object : Persistence {
            override fun initialize() = saved
            override fun persist(changeset: ChangeSet) = Unit
        })
        return Wallet.load(both[0], both[1], persister).also { it.revealAddressesTo(KeychainKind.INTERNAL, 0u) }
    }

    private fun tried(txid: String?): TriedSends =
        TriedSends().also { it.assume(PendingSend().set(built, WalletFixtures.spendable()).getOrThrow(), txid) }

    @Test
    fun `an earlier send is let go of only when a block that stays has the one in its place`() {
        val earlier = tried("aa".repeat(32))
        assertEquals(1, sendsOvertaken(wallet(isInBlock = true), earlier).size)
        assertEquals("that block can still be replaced", 0, sendsOvertaken(wallet(isInBlock = true, tip = 5u), earlier).size)
        assertEquals("a waiting one can still lose to it", 0, sendsOvertaken(wallet(isInBlock = false), earlier).size)
    }

    @Test
    fun `one that went itself isn't taken for overtaken`() {
        val own = Transaction(signed.hexToByteArray()).use { it.computeTxid().toString() }
        val tried = tried(own)
        assertEquals(0, sendsOvertaken(wallet(isInBlock = true), tried).size)
        assertEquals(1, sendsThatWent(wallet(isInBlock = true), tried).size)
    }

    @Test
    fun `one that may have left under an unknown id is never let go of, signed again or not`() {
        val draft = PendingSend().set(built, WalletFixtures.spendable()).getOrThrow()
        val tried = TriedSends().also { it.assume(draft, null) }
        assertEquals(0, sendsOvertaken(wallet(isInBlock = true), tried).size)
        tried.add(draft, "aa".repeat(32)).getOrThrow()
        assertEquals(0, sendsOvertaken(wallet(isInBlock = true), tried).size)
        assertEquals(0, sendsThatWent(wallet(isInBlock = true), tried).size)
    }
}
