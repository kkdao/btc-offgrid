package com.github.jvsena42.mandacaru.domain.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

object DescriptorUtils {

    private const val VERSION_PREFIX_LENGTH = 4
    private const val CHECKSUM_LENGTH = 4
    private const val BASE58_RADIX = 58L

    // SLIP-132 also names the multisig versions with a capital: Yprv, Zprv, Uprv and Vprv.
    private val PRIVATE_KEY_PREFIXES =
        listOf("xprv", "yprv", "zprv", "tprv", "uprv", "vprv", "Yprv", "Zprv", "Uprv", "Vprv")
    private val PRIVATE_EXTENDED_KEY_INSIDE =
        Regex("""[(\],]\s*(${PRIVATE_KEY_PREFIXES.joinToString("|")})[1-9A-HJ-NP-Za-km-z]""")

    // A WIF single key where a key goes: 51 base58 characters from 5 or 9, 52 from K, L or c.
    private val WIF_KEY =
        Regex("""(^|[(\],])\s*([59][1-9A-HJ-NP-Za-km-z]{50}|[KLc][1-9A-HJ-NP-Za-km-z]{51})\s*($|[),/])""")

    private val SCRIPT_FUNCTIONS = listOf(
        "wpkh(", "wsh(", "sh(", "tr(", "pkh(", "combo(", "addr(", "raw(", "multi(", "sortedmulti(",
    )
    private val EXTENDED_KEY_PREFIXES = listOf(
        "xpub", "ypub", "zpub", "tpub", "upub", "vpub",
        "Ypub", "Zpub", "Upub", "Vpub",
    )
    // A public key as a signer shows it (BIP 380): "[fingerprint/path]key", nothing around it.
    private val KEY_EXPRESSION_REGEX =
        Regex("""\[([0-9a-fA-F]{8})((?:/[0-9]{1,10}[hH']?)+)]([xyztuv]pub[1-9A-HJ-NP-Za-km-z]{100,115})""")
    private const val HARDENED_MARKS = "hH'"

    // The script each single-key path's first step names: BIP 44, 49, 84 and 86.
    private val SCRIPT_BY_PURPOSE = mapOf(44L to "pkh(%s)", 49L to "sh(wpkh(%s))", 84L to "wpkh(%s)", 86L to "tr(%s)")
    private val JSON_DESCRIPTOR_KEYS = listOf("descriptor", "desc", "output_descriptor")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    // Base58 run of an extended key (xpub/tpub and SLIP-132 variants), origin/derivation excluded.
    private val EXTENDED_KEY_REGEX = Regex("""[xyztuvYZUV]pub[1-9A-HJ-NP-Za-km-z]{100,115}""")

    private val POLICY_REGEX = Regex("""(\d+)\s+of\s+\d+""", RegexOption.IGNORE_CASE)
    private val POLICY_LINE_REGEX = Regex("""(?im)^\s*Policy\s*:""")
    private val FORMAT_LINE_REGEX = Regex("""(?im)^\s*Format\s*:""")
    private val FINGERPRINT_REGEX = Regex("""[0-9a-fA-F]{8}""")
    private val KEY_ORIGIN_REGEX = Regex("""\[([0-9a-fA-F]{8})(/[^\]]*)?]""")
    private val MULTISIG_REGEX = Regex("""sortedmulti\((\d+),""")

    // SLIP-132 version bytes for public keys
    private val VERSION_MAGIC_XPUB = byteArrayOf(0x04, 0x88.toByte(), 0xB2.toByte(), 0x1E)
    private val VERSION_MAGIC_YPUB = byteArrayOf(0x04, 0x9D.toByte(), 0x7C, 0xB2.toByte())
    private val VERSION_MAGIC_ZPUB = byteArrayOf(0x04, 0xB2.toByte(), 0x47, 0x46)
    private val VERSION_MAGIC_TPUB = byteArrayOf(0x04, 0x35, 0x87.toByte(), 0xCF.toByte())
    private val VERSION_MAGIC_UPUB = byteArrayOf(0x04, 0x4A, 0x52, 0x62)
    private val VERSION_MAGIC_VPUB = byteArrayOf(0x04, 0x5F, 0x1C, 0xF6.toByte())

    // SLIP-132 multisig version bytes (capitalized Ypub/Zpub/Upub/Vpub, as exported by
    // BlueWallet's coordination setup and Coldcard multisig files).
    private val VERSION_MAGIC_YPUB_MULTI = byteArrayOf(0x02, 0x95.toByte(), 0xB4.toByte(), 0x3F)
    private val VERSION_MAGIC_ZPUB_MULTI = byteArrayOf(0x02, 0xAA.toByte(), 0x7E, 0xD3.toByte())
    private val VERSION_MAGIC_UPUB_MULTI = byteArrayOf(0x02, 0x42, 0x89.toByte(), 0xEF.toByte())
    private val VERSION_MAGIC_VPUB_MULTI = byteArrayOf(0x02, 0x57, 0x54, 0x83.toByte())

    private val SLIP132_TO_STANDARD = mapOf(
        VERSION_MAGIC_YPUB.toList() to VERSION_MAGIC_XPUB,
        VERSION_MAGIC_ZPUB.toList() to VERSION_MAGIC_XPUB,
        VERSION_MAGIC_UPUB.toList() to VERSION_MAGIC_TPUB,
        VERSION_MAGIC_VPUB.toList() to VERSION_MAGIC_TPUB,
        VERSION_MAGIC_YPUB_MULTI.toList() to VERSION_MAGIC_XPUB,
        VERSION_MAGIC_ZPUB_MULTI.toList() to VERSION_MAGIC_XPUB,
        VERSION_MAGIC_UPUB_MULTI.toList() to VERSION_MAGIC_TPUB,
        VERSION_MAGIC_VPUB_MULTI.toList() to VERSION_MAGIC_TPUB,
    )

    /**
     * Descriptors and extended keys never contain whitespace, so anything a paste or a
     * line-wrapped export brings along (trailing newline, tabs, spaces) is dropped.
     */
    fun sanitize(input: String): String = WHITESPACE_REGEX.replace(input, "")

    /**
     * Why a bare extended key cannot be loaded, or null when it decodes. Full descriptors
     * are left for the node to validate.
     */
    fun extendedKeyError(input: String): String? {
        val key = sanitize(input)
        if (key.contains("(") || EXTENDED_KEY_PREFIXES.none { key.startsWith(it) }) return null
        val bareKey = key.substringBefore("/")
        if (base58CheckDecode(bareKey) != null) return null
        return "This extended key is not valid (bad checksum). Check for missing or extra characters."
    }

    fun wrapDescriptorIfNeeded(rawInput: String): String {
        val input = sanitize(rawInput)
        if (input.contains("(")) return input
        keyExpressionDescriptor(input)?.getOrNull()?.let { return it }

        // The key alone is converted: a path after it ("zpub.../0/*") is not part of its checksum.
        val bareKey = input.substringBefore("/")
        val converted = convertSlip132ToStandard(bareKey) + input.removePrefix(bareKey)
        val keyWithPath = if (converted.contains("/")) converted else "$converted/<0;1>/*"

        return when {
            input.startsWith("zpub") || input.startsWith("vpub") -> "wpkh($keyWithPath)"
            input.startsWith("ypub") || input.startsWith("upub") -> "sh(wpkh($keyWithPath))"
            input.startsWith("xpub") || input.startsWith("tpub") -> "pkh($keyWithPath)"
            else -> input
        }
    }

    /**
     * The SLIP-132 extended public key Electrum expects for this descriptor, matching its script
     * type (`wpkh`→`zpub`/`vpub`, `sh(wpkh)`→`ypub`/`upub`, `pkh`→`xpub`/`tpub`). Electrum has no
     * descriptor support and infers the wallet type from the key's version-byte prefix, so a bare
     * standard `xpub` would be read as legacy. Returns null when there is no valid single-key
     * export: multisig, taproot, or no extractable extended key.
     */
    @Suppress("ReturnCount")
    fun electrumKeyFor(descriptor: String): String? {
        val trimmed = descriptor.trim()
        if (trimmed.startsWith("tr(") || trimmed.contains("multi(")) return null

        val rawKey = EXTENDED_KEY_REGEX.find(trimmed)?.value ?: return null
        val standardKey = convertSlip132ToStandard(rawKey)
        val testnet = standardKey.startsWith("tpub")
        if (!testnet && !standardKey.startsWith("xpub")) return null

        val target = when {
            trimmed.startsWith("wpkh(") -> if (testnet) VERSION_MAGIC_VPUB else VERSION_MAGIC_ZPUB
            trimmed.startsWith("sh(wpkh(") -> if (testnet) VERSION_MAGIC_UPUB else VERSION_MAGIC_YPUB
            trimmed.startsWith("pkh(") -> if (testnet) VERSION_MAGIC_TPUB else VERSION_MAGIC_XPUB
            else -> return null
        }
        return reencodeVersion(standardKey, target)
    }

    /**
     * The single-key descriptor for [text] when it is a public key as a signer shows it,
     * "[fingerprint/path]xpub" (BIP 380), receiving on path 0 and change on path 1. The script type
     * comes from the path's first step (BIP 44, 49, 84 or 86), which must be hardened, and a
     * SLIP-132 key (ypub, zpub and their testnet forms) must name the same type. The key's depth
     * and child number must be those of the path's length and last step. Null when [text] is not
     * of that shape; a failure saying why when it is but can't be used.
     */
    @Suppress("ReturnCount")
    fun keyExpressionDescriptor(text: String): Result<String>? {
        val match = KEY_EXPRESSION_REGEX.matchEntire(sanitize(text)) ?: return null
        val (fingerprint, path, key) = match.destructured
        val decoded = base58CheckDecode(key)?.takeIf { it.size == EXTENDED_KEY_LENGTH }
            ?: return refuse(BAD_KEY)
        val steps = path.trimStart('/').split('/')
        val purpose = steps.first()
        val script = SCRIPT_BY_PURPOSE[purpose.trimEnd { it in HARDENED_MARKS }.toLong()]
            ?.takeIf { purpose.last() in HARDENED_MARKS }
            ?: return refuse(NOT_SINGLE_KEY_PATH)
        val named = when (key.take(PREFIX_CHARS)) {
            "zpub", "vpub" -> "wpkh(%s)"
            "ypub", "upub" -> "sh(wpkh(%s))"
            else -> null
        }
        if (named != null && named != script) return refuse(TYPES_DIFFER)
        val last = steps.last()
        val child = last.trimEnd { it in HARDENED_MARKS }.toLong() or (if (last.last() in HARDENED_MARKS) HARDENED_BIT else 0L)
        val keyChild = decoded.sliceArray(CHILD_START until CHILD_START + Int.SIZE_BYTES)
            .fold(0L) { acc, b -> (acc shl Byte.SIZE_BITS) or (b.toLong() and BYTE_MASK) }
        if (decoded[DEPTH_INDEX].toInt() and BYTE_MASK.toInt() != steps.size || keyChild != child) {
            return refuse(PATH_NOT_KEY)
        }
        val standard = convertSlip132ToStandard(key)
        // BIP 380 allows H for hardened; the descriptor reader here takes only h or '.
        return Result.success(script.format("[${fingerprint.lowercase()}${path.replace('H', 'h')}]$standard/<0;1>/*"))
    }

    private fun refuse(reason: String): Result<String> = Result.failure(IllegalArgumentException(reason))

    private const val EXTENDED_KEY_LENGTH = 78
    private const val DEPTH_INDEX = 4
    private const val CHILD_START = 9
    private const val PREFIX_CHARS = 4
    private const val HARDENED_BIT = 0x80000000L
    private const val BYTE_MASK = 0xFFL
    private const val BAD_KEY =
        "This public key is not valid (bad checksum). Show it on your signer again and scan it."
    private const val NOT_SINGLE_KEY_PATH =
        "This public key's path is not one for a single-key wallet. Load the wallet's descriptor instead."
    private const val TYPES_DIFFER =
        "This public key's path and its first letters name different address types. Load the wallet's descriptor instead."
    private const val PATH_NOT_KEY =
        "This public key's path doesn't match the key. Show it on your signer again and scan it."

    /**
     * Whether [input] holds a private key anywhere a key goes: on its own, or inside a
     * descriptor, after "(", "]" or ",". Both extended keys (xprv and the like) and single
     * keys in WIF count.
     */
    fun isPrivateKey(input: String): Boolean {
        val text = input.trim()
        return PRIVATE_KEY_PREFIXES.any { text.startsWith(it) } ||
            PRIVATE_EXTENDED_KEY_INSIDE.containsMatchIn(text) ||
            WIF_KEY.containsMatchIn(text)
    }

    /** A human-readable summary of a descriptor, used by the scan confirmation dialog. */
    data class DescriptorSummary(
        val scriptType: String,
        val fingerprint: String? = null,
        val derivationPath: String? = null,
        val multisig: String? = null,
    )

    /**
     * Pulls a descriptor out of a scanned/pasted QR payload. Handles three shapes, in order:
     * a multisig "setup file" (BlueWallet/Coldcard/Krux), a JSON wallet export
     * (Sparrow/Specter), or a raw descriptor / extended key. Returns null when nothing
     * descriptor-like is found.
     */
    fun extractDescriptor(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (looksLikeMultisigSetupFile(trimmed)) return parseMultisigSetupFile(trimmed)
        extractDescriptorFromJson(trimmed)?.let { return it }
        keyExpressionDescriptor(trimmed)?.let { return it.getOrNull() }
        return if (isDescriptorLike(trimmed)) trimmed else null
    }

    /**
     * Assembles a `sortedmulti` descriptor from a BlueWallet / Coldcard multisig setup
     * file. The file is a list of `Key: value` lines plus one `<fingerprint>: <xpub>` line
     * per cosigner. SLIP-132 keys are normalized and BIP-67 ordering is delegated to the
     * `sortedmulti` descriptor function, so cosigner order is preserved as written.
     */
    @Suppress("ReturnCount")
    fun parseMultisigSetupFile(text: String): String? {
        var threshold: Int? = null
        var derivation = ""
        var format = "P2WSH"
        val keys = mutableListOf<String>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val colon = line.indexOf(':')
            if (line.isEmpty() || line.startsWith("#") || colon <= 0) continue
            val label = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()

            when {
                label.equals("Policy", ignoreCase = true) ->
                    threshold = POLICY_REGEX.find(value)?.groupValues?.get(1)?.toIntOrNull()
                label.equals("Derivation", ignoreCase = true) -> derivation = value
                label.equals("Format", ignoreCase = true) -> format = value
                label.equals("Name", ignoreCase = true) -> Unit
                FINGERPRINT_REGEX.matches(label) ->
                    keys += buildCosignerKey(label, derivation, value)
            }
        }

        val m = threshold ?: return null
        if (keys.isEmpty()) return null
        val inner = "sortedmulti($m,${keys.joinToString(",")})"
        return when (format.uppercase()) {
            "P2SH-P2WSH", "P2WSH-P2SH" -> "sh(wsh($inner))"
            "P2SH" -> "sh($inner)"
            else -> "wsh($inner)"
        }
    }

    fun summarize(descriptor: String): DescriptorSummary {
        val origin = KEY_ORIGIN_REGEX.find(descriptor)
        val fingerprint = origin?.groupValues?.get(1)
        val path = origin?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.removePrefix("/")
        val multi = MULTISIG_REGEX.find(descriptor)?.let { match ->
            val m = match.groupValues[1]
            val n = descriptor.split("]").size - 1
            if (n > 0) "$m-of-$n" else null
        }
        return DescriptorSummary(
            scriptType = scriptTypeOf(descriptor),
            fingerprint = fingerprint,
            derivationPath = path,
            multisig = multi,
        )
    }

    private fun scriptTypeOf(descriptor: String): String = when {
        descriptor.startsWith("sh(wsh(sortedmulti") || descriptor.startsWith("sh(wsh(multi") ->
            "Multisig Nested SegWit (P2SH-P2WSH)"
        descriptor.startsWith("wsh(sortedmulti") || descriptor.startsWith("wsh(multi") ->
            "Multisig Native SegWit (P2WSH)"
        descriptor.startsWith("sh(sortedmulti") || descriptor.startsWith("sh(multi") ->
            "Multisig Legacy (P2SH)"
        descriptor.startsWith("sh(wpkh(") -> "Nested SegWit (P2SH-P2WPKH)"
        descriptor.startsWith("wpkh(") -> "Native SegWit (P2WPKH)"
        descriptor.startsWith("tr(") -> "Taproot (P2TR)"
        descriptor.startsWith("wsh(") -> "Native SegWit (P2WSH)"
        descriptor.startsWith("pkh(") -> "Legacy (P2PKH)"
        else -> "Unknown"
    }

    private fun buildCosignerKey(fingerprint: String, derivation: String, key: String): String {
        val standardKey = convertSlip132ToStandard(key)
        val origin = derivation
            .removePrefix("m")
            .removePrefix("/")
            .replace("'", "h")
        val prefix = if (origin.isEmpty()) {
            "[${fingerprint.lowercase()}]"
        } else {
            "[${fingerprint.lowercase()}/$origin]"
        }
        return "$prefix$standardKey/<0;1>/*"
    }

    private fun looksLikeMultisigSetupFile(text: String): Boolean =
        text.contains("Multisig setup file", ignoreCase = true) ||
            (FORMAT_LINE_REGEX.containsMatchIn(text) && POLICY_LINE_REGEX.containsMatchIn(text))

    @Suppress("ReturnCount")
    private fun extractDescriptorFromJson(text: String): String? {
        if (!text.startsWith("{")) return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        for (key in JSON_DESCRIPTOR_KEYS) {
            val value = root.optString(key, "")
            if (value.isNotEmpty() && isDescriptorLike(value)) return value
        }
        return findDescriptorInJson(root)
    }

    private fun findDescriptorInJson(node: Any?): String? = when (node) {
        is String -> node.takeIf { isDescriptorLike(it) }
        is JSONObject -> node.keys().asSequence()
            .firstNotNullOfOrNull { findDescriptorInJson(node.get(it)) }
        is JSONArray -> (0 until node.length())
            .firstNotNullOfOrNull { findDescriptorInJson(node.get(it)) }
        else -> null
    }

    private fun isDescriptorLike(value: String): Boolean {
        val candidate = value.trim()
        return SCRIPT_FUNCTIONS.any { candidate.startsWith(it) } ||
            EXTENDED_KEY_PREFIXES.any { candidate.startsWith(it) }
    }

    @Suppress("ReturnCount")
    internal fun convertSlip132ToStandard(key: String): String {
        val decoded = base58CheckDecode(key) ?: return key

        if (decoded.size < VERSION_PREFIX_LENGTH) return key

        val prefix = decoded.sliceArray(0 until VERSION_PREFIX_LENGTH).toList()
        val standardPrefix = SLIP132_TO_STANDARD[prefix] ?: return key

        standardPrefix.copyInto(decoded, 0)
        return base58CheckEncode(decoded)
    }

    /** Re-encodes an extended key with new version bytes (the inverse of the SLIP-132 mapping). */
    private fun reencodeVersion(key: String, target: ByteArray): String? {
        val decoded = base58CheckDecode(key) ?: return null
        if (decoded.size < VERSION_PREFIX_LENGTH) return null
        target.copyInto(decoded, 0)
        return base58CheckEncode(decoded)
    }

    /** The Base58Check text of [payload]: the payload, then the first 4 bytes of its double SHA-256. */
    fun base58Check(payload: ByteArray): String = base58CheckEncode(payload)

    // --- Base58Check ---

    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    @Suppress("ReturnCount")
    /** The payload of base58check text [input], or null when it isn't that or its checksum fails. */
    fun base58CheckDecode(input: String): ByteArray? {
        val decoded = base58Decode(input) ?: return null
        if (decoded.size < CHECKSUM_LENGTH) return null

        val payload = decoded.sliceArray(0 until decoded.size - CHECKSUM_LENGTH)
        val checksum = decoded.sliceArray(decoded.size - CHECKSUM_LENGTH until decoded.size)
        val expectedChecksum = doubleSha256(payload).sliceArray(0 until CHECKSUM_LENGTH)

        return if (checksum.contentEquals(expectedChecksum)) payload else null
    }

    private fun base58CheckEncode(payload: ByteArray): String {
        val checksum = doubleSha256(payload).sliceArray(0 until CHECKSUM_LENGTH)
        return base58Encode(payload + checksum)
    }

    private fun base58Decode(input: String): ByteArray? {
        var result = java.math.BigInteger.ZERO
        for (c in input) {
            val digit = BASE58_ALPHABET.indexOf(c)
            if (digit < 0) return null
            result = result.multiply(java.math.BigInteger.valueOf(BASE58_RADIX)) + java.math.BigInteger.valueOf(digit.toLong())
        }

        val bytes = result.toByteArray()
        // BigInteger may add a leading zero byte for sign; strip it
        val stripped = if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.drop(1).toByteArray() else bytes

        // Count leading '1's in input — each represents a leading zero byte
        val leadingZeros = input.takeWhile { it == '1' }.length
        return ByteArray(leadingZeros) + stripped
    }

    private fun base58Encode(data: ByteArray): String {
        var num = java.math.BigInteger(1, data)
        val sb = StringBuilder()
        val fiftyEight = java.math.BigInteger.valueOf(BASE58_RADIX)

        while (num > java.math.BigInteger.ZERO) {
            val (quotient, remainder) = num.divideAndRemainder(fiftyEight)
            sb.append(BASE58_ALPHABET[remainder.toInt()])
            num = quotient
        }

        // Preserve leading zero bytes as '1'
        for (b in data) {
            if (b == 0.toByte()) sb.append('1') else break
        }

        return sb.reverse().toString()
    }

    private fun doubleSha256(data: ByteArray): ByteArray {
        val sha256 = MessageDigest.getInstance("SHA-256")
        return sha256.digest(sha256.digest(data))
    }
}
