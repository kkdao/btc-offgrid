package com.github.jvsena42.mandacaru.domain.offgrid

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads a bitcoin transaction just far enough to leave out its witness and to list what it pays. */
object StrippedTx {
    class Output(val sats: Long, val script: ByteArray)

    private const val OUTPOINT_BYTES = 36
    private const val SEQUENCE_BYTES = 4
    private const val VERSION_BYTES = 4
    private const val MAX_SATS = 21_000_000L * 100_000_000L
    private const val BYTE_MASK = 0xFF
    private const val SHORT_MASK = 0xFFFF
    private const val SHORT_FOLLOWS = 0xFD
    private const val INT_FOLLOWS = 0xFE
    private const val WITNESS_FLAG: Byte = 1

    /** The outputs of [tx], which has to be one whole transaction with no witness; null for anything else. */
    fun outputs(tx: ByteArray): List<Output>? = runCatching {
        val read = ByteBuffer.wrap(tx).order(ByteOrder.LITTLE_ENDIAN)
        skip(read, VERSION_BYTES)
        readInputs(read)
        readOutputs(read).also { require(read.remaining() == Int.SIZE_BYTES) }
    }.getOrNull()

    /** [raw] without its witness: the bytes its txid is made of. Null when it is not one whole transaction. */
    fun strip(raw: ByteArray): ByteArray? = runCatching {
        val hasWitness = raw[VERSION_BYTES] == 0.toByte() && raw[VERSION_BYTES + 1] == WITNESS_FLAG
        if (!hasWitness) return@runCatching raw.takeIf { outputs(it) != null }
        val read = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        skip(read, VERSION_BYTES + 2)
        val from = read.position()
        val inputs = readInputs(read)
        readOutputs(read)
        val to = read.position()
        repeat(inputs) { repeat(count(read)) { skip(read, count(read)) } }
        require(read.remaining() == Int.SIZE_BYTES)
        raw.copyOf(VERSION_BYTES) + raw.copyOfRange(from, to) + raw.copyOfRange(read.position(), raw.size)
    }.getOrNull()

    private fun readInputs(read: ByteBuffer): Int {
        val inputs = count(read)
        require(inputs > 0)
        repeat(inputs) {
            skip(read, OUTPOINT_BYTES)
            skip(read, count(read))
            skip(read, SEQUENCE_BYTES)
        }
        return inputs
    }

    private fun readOutputs(read: ByteBuffer): List<Output> {
        val outputs = ArrayList<Output>()
        repeat(count(read)) {
            val sats = read.long
            require(sats in 0..MAX_SATS)
            outputs += Output(sats, ByteArray(count(read)).also { read.get(it) })
        }
        return outputs
    }

    private fun skip(read: ByteBuffer, bytes: Int) {
        require(bytes in 0..read.remaining())
        read.position(read.position() + bytes)
    }

    /** A length as bitcoin writes it, never more than the bytes that are left. */
    private fun count(read: ByteBuffer): Int {
        val value = when (val first = read.get().toInt() and BYTE_MASK) {
            SHORT_FOLLOWS -> read.short.toInt() and SHORT_MASK
            INT_FOLLOWS -> read.int
            in 0 until SHORT_FOLLOWS -> first
            else -> -1
        }
        require(value in 0..read.remaining())
        return value
    }
}
