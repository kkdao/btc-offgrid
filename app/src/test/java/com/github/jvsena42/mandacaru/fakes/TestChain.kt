package com.github.jvsena42.mandacaru.fakes

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Payments and blocks made up for a test, with as little work as regtest asks for. */
object TestChain {
    private const val REGTEST_BITS = 0x207fffff

    /** A transaction with no witness that pays each of [sats] to [script]. [seed] makes it another one. */
    fun pay(script: ByteArray, vararg sats: Long, inputScript: ByteArray = ByteArray(0), seed: Int = 9): ByteArray {
        val size = 4 + 1 + 36 + 1 + inputScript.size + 4 + 1 + sats.size * (8 + 1 + script.size) + 4
        val out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(2).put(1).put(ByteArray(36) { seed.toByte() })
        out.put(inputScript.size.toByte()).put(inputScript).putInt(-1).put(sats.size.toByte())
        sats.forEach { out.putLong(it).put(script.size.toByte()).put(script) }
        return out.putInt(0).array()
    }

    /** The header of a block with only [tx] in it, and of the blocks after it, [count] in all. */
    fun over(tx: ByteArray, count: Int): List<ByteArray> {
        val blocks = mutableListOf(mine(doubleSha(tx), ByteArray(32)))
        while (blocks.size < count) blocks += mine(ByteArray(32), doubleSha(blocks.last()))
        return blocks
    }

    private fun mine(root: ByteArray, previous: ByteArray): ByteArray =
        generateSequence(0) { it + 1 }.map { header(root, previous, REGTEST_BITS, it) }.first { doubleSha(it)[31] in 0..0x7e }

    fun header(root: ByteArray, previous: ByteArray, bits: Int, nonce: Int): ByteArray =
        ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4).put(previous).put(root).putInt(1_800_000_000).putInt(bits).putInt(nonce).array()

    fun doubleSha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").let { it.digest(it.digest(bytes)) }
}
