package com.github.jvsena42.mandacaru.domain.scan

import com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PairPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.WildcardPathComponent

/**
 * The descriptor text of a UR crypto-output holding one extended public key, the QR Sparrow
 * shows for a single key wallet's descriptor. Throws with what to do instead for anything
 * else: a private key, a multisig or a single plain key.
 */
@Suppress("ThrowsCount")
internal fun CryptoOutput.toDescriptorText(): String {
    val hd = hdKey ?: throw IllegalArgumentException(ONLY_SINGLE_KEY)
    require(!hd.isPrivateKey) { "This QR holds a private key. Show the wallet's public descriptor instead" }
    require(!hd.isMaster) { ONLY_SINGLE_KEY }
    val origin = hd.origin
    val components = origin?.components.orEmpty()
    val last = components.lastOrNull() as? IndexPathComponent
    val depth = origin?.depth ?: components.size
    val childNumber = last?.let { it.index.toLong() or (if (it.isHardened) HARDENED else 0L) } ?: 0L
    val testnet = hd.useInfo?.network == CryptoCoinInfo.Network.TESTNET
    val parent = hd.parentFingerprint ?: ByteArray(FINGERPRINT_SIZE)
    val chainCode = hd.chainCode ?: throw IllegalArgumentException(ONLY_SINGLE_KEY)
    require(parent.size == FINGERPRINT_SIZE && chainCode.size == CHAIN_CODE_SIZE) { NOT_A_KEY }
    require(hd.key.size == KEY_SIZE && depth in 0..MAX_DEPTH) { NOT_A_KEY }
    // BIP32 serialization: version, depth, parent fingerprint, child number, chain code, key.
    val child = ByteArray(FINGERPRINT_SIZE) { i -> (childNumber shr (BITS_PER_BYTE * (FINGERPRINT_SIZE - 1 - i))).toByte() }
    val xpub = DescriptorUtils.base58Check(
        (if (testnet) TPUB else XPUB) + byteArrayOf(depth.toByte()) + parent + child + chainCode + hd.key,
    )
    val originText = origin?.let { originText(it) }.orEmpty()
    val children = hd.children?.components?.let { pathText(it) } ?: DEFAULT_CHILDREN
    val key = "$originText$xpub/$children"
    return when (scriptExpressions.map { it }) {
        listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> "wpkh($key)"
        listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> "sh(wpkh($key))"
        listOf(ScriptExpression.PUBLIC_KEY_HASH) -> "pkh($key)"
        listOf(ScriptExpression.TAPROOT) -> "tr($key)"
        else -> throw IllegalArgumentException(ONLY_SINGLE_KEY)
    }
}

// "[d34db33f/84h/1h/0h]", or "" when the QR names no fingerprint.
@OptIn(ExperimentalStdlibApi::class)
private fun originText(origin: CryptoKeypath): String {
    val fingerprint = origin.sourceFingerprint ?: return ""
    val path = pathText(origin.components)
    return "[" + fingerprint.toHexString() + (if (path.isEmpty()) "" else "/$path") + "]"
}

private fun pathText(components: List<PathComponent>): String = components.joinToString("/") { c ->
    when (c) {
        is IndexPathComponent -> c.index.toString() + if (c.isHardened) "h" else ""
        is PairPathComponent -> "<" + c.external.index + (if (c.external.isHardened) "h" else "") + ";" +
            c.internal.index + (if (c.internal.isHardened) "h" else "") + ">"
        is WildcardPathComponent -> "*" + if (c.isHardened) "h" else ""
        else -> throw IllegalArgumentException(ONLY_SINGLE_KEY)
    }
}

private const val HARDENED = 0x80000000L
private const val FINGERPRINT_SIZE = 4
private const val CHAIN_CODE_SIZE = 32
private const val KEY_SIZE = 33
private const val MAX_DEPTH = 255
private const val BITS_PER_BYTE = 8
private const val NOT_A_KEY = "The key in this QR is not a valid extended public key"
private const val DEFAULT_CHILDREN = "<0;1>/*"
private val XPUB = byteArrayOf(0x04, 0x88.toByte(), 0xB2.toByte(), 0x1E)
private val TPUB = byteArrayOf(0x04, 0x35, 0x87.toByte(), 0xCF.toByte())
private const val ONLY_SINGLE_KEY =
    "This QR holds a wallet this app can't read. In your coordinator show the wallet's descriptor as text"
