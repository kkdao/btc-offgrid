package com.github.jvsena42.mandacaru.domain.scan

import org.bitcoindevkit.Transaction
import org.bitcoindevkit.TxIn

/**
 * Whether a signature in [tx] leaves some or all of its outputs open (SIGHASH_NONE or
 * SIGHASH_SINGLE): whoever sees it can then change what it pays. Read from each signature's last
 * byte, without checking the signature. One that only leaves the coins open (ANYONECANPAY) still
 * fixes every output, so it doesn't count.
 */
internal fun leavesOutputsOpen(tx: Transaction): Boolean = tx.input().any { input ->
    signaturesIn(input).any { sig -> (sig.last().toInt() and BASE_TYPE) in OPEN_TYPES }
}

private fun signaturesIn(input: TxIn): List<ByteArray> {
    val witness = input.witness
    // The last element of a longer witness is a script, a key or a Taproot control block.
    val inWitness = witness.filterIndexed { i, e -> isEcdsa(e) || (isTyped(e) && (witness.size == 1 || i < witness.lastIndex)) }
    return inWitness + pushes(input.scriptSig.toBytes()).filter(::isEcdsa)
}

// 30 <length of the rest> ... <type>
private fun isEcdsa(e: ByteArray): Boolean =
    e.size in ECDSA_SIZES && e[0].toInt() == DER_START && e[1].toInt() == e.size - DER_EXTRA

// A Taproot signature that names its type; one of 64 bytes signs everything.
private fun isTyped(e: ByteArray): Boolean = e.size == TYPED_SCHNORR_SIZE

// The directly pushed data of a script, up to the first thing that isn't one. A multisig starts with an empty push.
private fun pushes(script: ByteArray): List<ByteArray> = buildList {
    var i = 0
    while (i < script.size) {
        val n = script[i].toInt() and BYTE_MASK
        if (n > MAX_DIRECT_PUSH || i + 1 + n > script.size) return@buildList
        add(script.copyOfRange(i + 1, i + 1 + n))
        i += 1 + n
    }
}

private const val BASE_TYPE = 0x1f
private val OPEN_TYPES = 2..3
private val ECDSA_SIZES = 9..73
private const val DER_START = 0x30
private const val DER_EXTRA = 3
private const val TYPED_SCHNORR_SIZE = 65
private const val MAX_DIRECT_PUSH = 75
private const val BYTE_MASK = 0xff
