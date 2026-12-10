package com.github.jvsena42.mandacaru.domain.scan

import com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils
import com.sparrowwallet.hummingbird.registry.CryptoCoinInfo
import com.sparrowwallet.hummingbird.registry.CryptoHDKey
import com.sparrowwallet.hummingbird.registry.CryptoKeypath
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import com.sparrowwallet.hummingbird.registry.ScriptExpression
import com.sparrowwallet.hummingbird.registry.pathcomponent.IndexPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PairPathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.PathComponent
import com.sparrowwallet.hummingbird.registry.pathcomponent.WildcardPathComponent
import java.math.BigInteger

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
    val xpub = extendedKeyText(hd)
    val origin = hd.origin
    val originText = origin?.let { originText(it) }.orEmpty()
    val children = hd.children?.components?.takeIf { it.isNotEmpty() }?.let { pathText(it) } ?: DEFAULT_CHILDREN
    val key = "$originText$xpub/$children"
    return when (scriptExpressions.map { it }) {
        listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> "wpkh($key)"
        listOf(ScriptExpression.SCRIPT_HASH, ScriptExpression.WITNESS_PUBLIC_KEY_HASH) -> "sh(wpkh($key))"
        listOf(ScriptExpression.PUBLIC_KEY_HASH) -> "pkh($key)"
        listOf(ScriptExpression.TAPROOT) -> "tr($key)"
        else -> throw IllegalArgumentException(ONLY_SINGLE_KEY)
    }
}

// The key's BIP32 text, xpub or tpub.
private fun extendedKeyText(hd: CryptoHDKey): String {
    val origin = hd.origin
    val components = origin?.components.orEmpty()
    val last = components.lastOrNull() as? IndexPathComponent
    val depth = origin?.depth ?: components.size
    val childNumber = last?.let { it.index.toLong() or (if (it.isHardened) HARDENED else 0L) } ?: 0L
    val testnet = isBitcoinTestnet(hd.useInfo)
    // With one step in the path, its source fingerprint is the parent's. Left out further down,
    // it stays zero: no address depends on it.
    val parent = hd.parentFingerprint
        ?: origin?.sourceFingerprint?.takeIf { components.size == 1 }
        ?: ByteArray(FINGERPRINT_SIZE)
    val chainCode = hd.chainCode ?: throw IllegalArgumentException(ONLY_SINGLE_KEY)
    require(parent.size == FINGERPRINT_SIZE && chainCode.size == CHAIN_CODE_SIZE) { NOT_A_KEY }
    require(hd.key.size == KEY_SIZE && depth in 0..MAX_DEPTH) { NOT_A_KEY }
    require(isPublicKey(hd.key)) { NOT_A_KEY }
    // BIP32 serialization: version, depth, parent fingerprint, child number, chain code, key.
    val child = ByteArray(FINGERPRINT_SIZE) { i -> (childNumber shr (BITS_PER_BYTE * (FINGERPRINT_SIZE - 1 - i))).toByte() }
    return DescriptorUtils.base58Check(
        (if (testnet) TPUB else XPUB) + byteArrayOf(depth.toByte()) + parent + child + chainCode + hd.key,
    )
}

// A compressed secp256k1 public key: 2 or 3 (a private key in this field starts with 0), then an
// x below the field size with a y on the curve, y² = x³ + 7.
private fun isPublicKey(key: ByteArray): Boolean {
    if (key[0] != EVEN_Y && key[0] != ODD_Y) return false
    val x = BigInteger(1, key.copyOfRange(1, KEY_SIZE))
    if (x >= FIELD) return false
    val ySquared = (x.pow(CUBE) + SEVEN).mod(FIELD)
    val y = ySquared.modPow((FIELD + BigInteger.ONE).shiftRight(2), FIELD)
    // Not BigInteger.TWO: Android has it only from API 33.
    return y.multiply(y).mod(FIELD) == ySquared
}

// Whether the key is for bitcoin's testnets; throws for another coin or network. Left out, the
// coin is bitcoin and the network mainnet; a number hummingbird doesn't know reads as null.
private fun isBitcoinTestnet(coin: CryptoCoinInfo?): Boolean {
    require(coin == null || coin.type == CryptoCoinInfo.Type.BITCOIN) { ONLY_SINGLE_KEY }
    val network = coin?.network ?: CryptoCoinInfo.Network.MAINNET.takeIf { coin == null }
    require(network == CryptoCoinInfo.Network.MAINNET || network == CryptoCoinInfo.Network.TESTNET) { ONLY_SINGLE_KEY }
    return network == CryptoCoinInfo.Network.TESTNET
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
private val FIELD = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
private val SEVEN = BigInteger.valueOf(7)
private const val CUBE = 3
private const val EVEN_Y: Byte = 0x02
private const val ODD_Y: Byte = 0x03
private const val NOT_A_KEY = "The key in this QR is not a valid extended public key"
private const val DEFAULT_CHILDREN = "<0;1>/*"
private val XPUB = byteArrayOf(0x04, 0x88.toByte(), 0xB2.toByte(), 0x1E)
private val TPUB = byteArrayOf(0x04, 0x35, 0x87.toByte(), 0xCF.toByte())
private const val ONLY_SINGLE_KEY =
    "This QR holds a wallet this app can't read. In your coordinator show the wallet's descriptor as text"
