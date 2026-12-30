package com.github.jvsena42.mandacaru.domain.offgrid

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** SHA-256 of an output's script: what names an address in an ask, and to the exit's server. */
fun scriptHashOf(script: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(script)

/**
 * How many blocks a payment needs before this app calls it final: the one it is in and those
 * after it. The exit sends its proof only then, and the receiver counts the blocks itself.
 */
fun blocksNeeded(sats: Long): Int = when {
    sats < SMALL_SATS -> FEWEST_BLOCKS
    sats < LARGE_SATS -> SOME_BLOCKS
    else -> PaymentProof.MAX_HEADERS
}

/** One block alone may lose against another of the same height. That it also got a block on top is very rare. */
private const val FEWEST_BLOCKS = 2

/** 0.05 bitcoin. Two made up blocks cost their miner far more than this. */
private const val SMALL_SATS = 5_000_000L

/** One bitcoin. */
private const val LARGE_SATS = 100_000_000L
private const val SOME_BLOCKS = 3

/**
 * Proof that a payment is in a block, small enough for the radio. It holds the transaction
 * without its witness, the hashes that lead from its id to the block's merkle root, that block's
 * header, and the headers of the blocks after it.
 *
 * It comes from a stranger, so nothing in it is believed: [check] works out every hash again.
 * What is left to an attacker is to mine the headers. On mainnet each has to show at least half
 * the work a block took when this version was made ([maxTarget]), which costs about half of what
 * a real block earns. On the test networks a header takes little work, so there a proof can be
 * made up, and the coins have no value.
 *
 * It does not say that the block is in the longest chain, nor its height: a block that lost has
 * the same proof. [blocksNeeded] is at least two for that, and the app says what is left of it.
 */
object PaymentProof {
    const val HEADER_BYTES = 80
    const val HASH_BYTES = 32

    /** The payment's own block and up to five after it. */
    const val MAX_HEADERS = 6

    /** A block holds far fewer than two to the 20th transactions. */
    const val MAX_PATH = 20

    private const val VERSION: Byte = 1
    private const val FIXED_BYTES = 1 + Short.SIZE_BYTES + Int.SIZE_BYTES + 1 + 1
    private const val ROOT_OFFSET = 36
    private const val PREVIOUS_OFFSET = 4
    private const val TIME_OFFSET = 68
    private const val BITS_OFFSET = 72
    private const val UINT_MASK = 0xFFFFFFFFL
    private const val BYTE_MASK = 0xFF
    private const val SHORT_MASK = 0xFFFF
    private const val BITS_PER_BYTE = 8
    private const val MANTISSA_BYTES = 3
    private const val MANTISSA_MASK = 0x007FFFFF
    private const val NEGATIVE_BIT = 0x00800000
    private const val EXPONENT_SHIFT = 24

    /** The work of bitcoin's block 982220, mined on 2026-12-30. */
    private const val MAINNET_BITS = 0x170238da
    private const val SIGNET_BITS = 0x1e0377ae
    private const val TESTNET_BITS = 0x1d00ffff
    private const val REGTEST_BITS = 0x207fffff

    /** What a proof shows. [txid] is in the usual hex form, [timeSeconds] is the block's own clock. */
    data class Proved(val txid: String, val sats: Long, val blocks: Int, val timeSeconds: Long)

    /** The parts of a proof. Hashes and headers are in the byte order blocks use. */
    class Parts(val strippedTx: ByteArray, val position: Int, val path: List<ByteArray>, val headers: List<ByteArray>)

    /** [parts] as the bytes that travel, or null when they don't fit the format. */
    fun encode(parts: Parts): ByteArray? {
        val fits = parts.strippedTx.size in 1..SHORT_MASK && parts.position >= 0 &&
            parts.path.size <= MAX_PATH && parts.path.all { it.size == HASH_BYTES } &&
            parts.headers.size in 1..MAX_HEADERS && parts.headers.all { it.size == HEADER_BYTES }
        if (!fits) return null
        val size = FIXED_BYTES + parts.strippedTx.size + parts.path.size * HASH_BYTES + parts.headers.size * HEADER_BYTES
        val out = ByteBuffer.allocate(size)
        out.put(VERSION).putShort(parts.strippedTx.size.toShort()).put(parts.strippedTx).putInt(parts.position)
        out.put(parts.path.size.toByte())
        parts.path.forEach { out.put(it) }
        out.put(parts.headers.size.toByte())
        parts.headers.forEach { out.put(it) }
        return out.array()
    }

    private fun decode(bytes: ByteArray): Parts? = runCatching {
        val read = ByteBuffer.wrap(bytes)
        require(read.get() == VERSION)
        val tx = ByteArray(read.short.toInt() and SHORT_MASK).also { read.get(it) }
        val position = read.int
        val pathSize = read.get().toInt() and BYTE_MASK
        require(position >= 0 && pathSize <= MAX_PATH)
        val path = List(pathSize) { ByteArray(HASH_BYTES).also { read.get(it) } }
        val headerCount = read.get().toInt() and BYTE_MASK
        require(headerCount in 1..MAX_HEADERS)
        val headers = List(headerCount) { ByteArray(HEADER_BYTES).also { read.get(it) } }
        require(!read.hasRemaining())
        Parts(tx, position, path, headers)
    }.getOrNull()

    /**
     * What [bytes] prove about the script with [scriptHash] on [network], or null when they prove
     * nothing: any hash, link or work that is off, a transaction that doesn't pay that script, or
     * fewer blocks than [blocksNeeded] for what it pays.
     */
    @OptIn(ExperimentalStdlibApi::class)
    fun check(bytes: ByteArray, scriptHash: ByteArray, network: OffgridNetwork): Proved? {
        val parts = decode(bytes) ?: return null
        // 64 bytes is also two hashes side by side: a place inside the tree could pass for a transaction.
        if (parts.strippedTx.size == 2 * HASH_BYTES) return null
        val paying = StrippedTx.outputs(parts.strippedTx).orEmpty().filter { scriptHashOf(it.script).contentEquals(scriptHash) }
        val sats = paying.sumOf { it.sats }
        if (sats <= 0) return null
        val txid = doubleSha(parts.strippedTx)
        val first = parts.headers.first()
        val root = rootOf(txid, parts.position, parts.path) ?: return null
        if (!root.contentEquals(first.copyOfRange(ROOT_OFFSET, ROOT_OFFSET + HASH_BYTES))) return null
        if (!isChain(parts.headers, maxTarget(network)) || parts.headers.size < blocksNeeded(sats)) return null
        val time = little(first).getInt(TIME_OFFSET).toLong() and UINT_MASK
        return Proved(txid.reversedArray().toHexString(), sats, parts.headers.size, time)
    }

    /**
     * The merkle root [path] leads to from [txid], or null when [position] is not inside that tree.
     * Null too when two hashes side by side read as a transaction: a real one of 64 bytes, made for
     * it, could otherwise carry a payment that is in no block. By chance that never happens.
     */
    private fun rootOf(txid: ByteArray, position: Int, path: List<ByteArray>): ByteArray? {
        var hash = txid
        var place = position
        for (other in path) {
            val pair = if (place and 1 == 1) other + hash else hash + other
            if (!StrippedTx.outputs(pair).isNullOrEmpty()) return null
            hash = doubleSha(pair)
            place = place ushr 1
        }
        return hash.takeIf { place == 0 }
    }

    /** Whether each header has the work it names, enough of it, and follows the one before it. */
    private fun isChain(headers: List<ByteArray>, maxTarget: BigInteger): Boolean {
        var previous: ByteArray? = null
        for (header in headers) {
            val follows = previous?.contentEquals(header.copyOfRange(PREVIOUS_OFFSET, PREVIOUS_OFFSET + HASH_BYTES)) ?: true
            val target = targetOf(little(header).getInt(BITS_OFFSET)) ?: return false
            val hash = doubleSha(header)
            if (!follows || target > maxTarget || BigInteger(1, hash.reversedArray()) > target) return false
            previous = hash
        }
        return true
    }

    /** The largest hash a block of [bits] may have; null for zero, negative or oversized. */
    private fun targetOf(bits: Int): BigInteger? {
        val exponent = bits ushr EXPONENT_SHIFT
        if (bits and NEGATIVE_BIT != 0 || exponent > HASH_BYTES) return null
        val mantissa = BigInteger.valueOf((bits and MANTISSA_MASK).toLong())
        return mantissa.shiftLeft(BITS_PER_BYTE * (exponent - MANTISSA_BYTES)).takeIf { it.signum() > 0 }
    }

    /**
     * The easiest work a header may show. Mainnet: half of what a block took when this version
     * was made. The others: their own limit.
     */
    private fun maxTarget(network: OffgridNetwork): BigInteger = when (network) {
        OffgridNetwork.BITCOIN -> checkNotNull(targetOf(MAINNET_BITS)).shiftLeft(1)
        OffgridNetwork.SIGNET -> checkNotNull(targetOf(SIGNET_BITS))
        OffgridNetwork.TESTNET, OffgridNetwork.TESTNET4 -> checkNotNull(targetOf(TESTNET_BITS))
        OffgridNetwork.REGTEST -> checkNotNull(targetOf(REGTEST_BITS))
    }

    private fun little(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun doubleSha(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").let { it.digest(it.digest(bytes)) }
}
