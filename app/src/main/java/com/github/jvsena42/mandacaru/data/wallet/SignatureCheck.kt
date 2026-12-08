package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.DescriptorType
import org.bitcoindevkit.Psbt
import org.bitcoindevkit.Transaction
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Whether the signatures of a signed transaction are valid for the coins of the PSBT it was
 * built from. Each input's signature and key are put back into that PSBT, which is then
 * finalized: finalizing checks every signature against the coin it spends (its script and
 * amount, from the PSBT this phone built), so a signature that is only well shaped fails.
 * The finalized transaction must then be byte for byte the signed one.
 */
internal object SignatureCheck {

    @OptIn(ExperimentalStdlibApi::class)
    fun isValid(signed: Transaction, psbtBase64: String, type: DescriptorType?): Boolean = runCatching {
        val sigs = signed.input().map { input ->
            signatureFields(input.witness, input.scriptSig.toBytes(), type) ?: return false
        }
        val withSigs = Base64.getEncoder().encodeToString(addToInputs(Base64.getDecoder().decode(psbtBase64), sigs))
        Psbt(withSigs).use { psbt ->
            val result = psbt.finalize()
            result.psbt.use { finalized ->
                result.couldFinalize && result.errors.isNullOrEmpty() &&
                    finalized.extractTxUncheckedFeeRate().use { it.serialize().contentEquals(signed.serialize()) }
            }
        }
    }.getOrDefault(false)

    /** The PSBT key and value pairs that carry this input's signature, or null when it has none. */
    private fun signatureFields(witness: List<ByteArray>, scriptSig: ByteArray, type: DescriptorType?): List<Pair<ByteArray, ByteArray>>? =
        when (type) {
            DescriptorType.WPKH, DescriptorType.SH_WPKH ->
                if (witness.size == 2) listOf(byteArrayOf(PARTIAL_SIG) + witness[1] to witness[0]) else null
            DescriptorType.PKH -> pushes(scriptSig)?.takeIf { it.size == 2 }
                ?.let { (sig, key) -> listOf(byteArrayOf(PARTIAL_SIG) + key to sig) }
            DescriptorType.TR -> if (witness.size == 1) listOf(byteArrayOf(TAP_KEY_SIG) to witness[0]) else null
            else -> null
        }

    // Direct pushes only, as a signer writes <signature> <key>.
    private fun pushes(script: ByteArray): List<ByteArray>? {
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i < script.size) {
            val n = script[i].toInt() and BYTE_MASK
            if (n !in 1..MAX_DIRECT_PUSH || i + 1 + n > script.size) return null
            out += script.copyOfRange(i + 1, i + 1 + n)
            i += 1 + n
        }
        return out
    }

    /** [psbt] with [fields] added to each input's map, in order; everything else is copied as it is. */
    private fun addToInputs(psbt: ByteArray, fields: List<List<Pair<ByteArray, ByteArray>>>): ByteArray {
        val input = ByteArrayInputStream(psbt)
        val out = ByteArrayOutputStream()
        val magic = readExactly(input, MAGIC.size.toLong())
        require(magic.contentEquals(MAGIC)) { "not a PSBT" }
        out.write(magic)
        copyMap(input, out)
        fields.forEach { extra -> copyMap(input, out, extra) }
        out.write(readExactly(input, input.available().toLong()))
        return out.toByteArray()
    }

    // Copies one key and value map up to its end, writing [extra] just before the end.
    private fun copyMap(input: ByteArrayInputStream, out: ByteArrayOutputStream, extra: List<Pair<ByteArray, ByteArray>> = emptyList()) {
        while (true) {
            val keyLength = readCompactSize(input)
            if (keyLength == 0L) break
            val key = readExactly(input, keyLength)
            val value = readExactly(input, readCompactSize(input))
            require(extra.none { it.first.contentEquals(key) }) { "the PSBT already has this field" }
            // Finalizing skips an input that is final already, so its signature would go unchecked.
            require(extra.isEmpty() || key[0] !in FINAL_FIELDS) { "the PSBT input is final already" }
            writeField(out, key, value)
        }
        extra.forEach { (key, value) -> writeField(out, key, value) }
        out.write(0)
    }

    private fun writeField(out: ByteArrayOutputStream, key: ByteArray, value: ByteArray) {
        writeCompactSize(out, key.size.toLong())
        out.write(key)
        writeCompactSize(out, value.size.toLong())
        out.write(value)
    }

    private fun readExactly(input: ByteArrayInputStream, n: Long): ByteArray {
        require(n in 0..input.available()) { "PSBT ends early" }
        val bytes = ByteArray(n.toInt())
        input.read(bytes, 0, bytes.size)
        return bytes
    }

    private fun readCompactSize(input: ByteArrayInputStream): Long {
        val first = input.read()
        require(first >= 0) { "PSBT ends early" }
        val bytes = when (first) {
            SIZE_2 -> 2
            SIZE_4 -> Int.SIZE_BYTES
            SIZE_8 -> Long.SIZE_BYTES
            else -> return first.toLong()
        }
        val raw = readExactly(input, bytes.toLong())
        return raw.foldIndexed(0L) { i, acc, b -> acc or ((b.toLong() and BYTE_MASK.toLong()) shl (Byte.SIZE_BITS * i)) }
    }

    private fun writeCompactSize(out: ByteArrayOutputStream, n: Long) {
        val (marker, bytes) = when {
            n < SIZE_2 -> return out.write(n.toInt())
            n <= MAX_2_BYTES -> SIZE_2 to 2
            else -> SIZE_4 to Int.SIZE_BYTES
        }
        out.write(marker)
        repeat(bytes) { out.write((n shr (Byte.SIZE_BITS * it)).toInt()) }
    }

    private val MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())
    private const val PARTIAL_SIG: Byte = 0x02
    private const val TAP_KEY_SIG: Byte = 0x13
    private val FINAL_FIELDS = setOf<Byte>(0x07, 0x08)
    private const val MAX_DIRECT_PUSH = 75
    private const val BYTE_MASK = 0xff

    // Compact size markers: the size follows in 2, 4 or 8 bytes.
    private const val SIZE_2 = 0xfd
    private const val SIZE_4 = 0xfe
    private const val SIZE_8 = 0xff
    private const val MAX_2_BYTES = 0xffffL
}
