package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorSecretKey
import org.bitcoindevkit.KeychainKind
import org.bitcoindevkit.Mnemonic
import org.bitcoindevkit.Network
import org.bitcoindevkit.NetworkKind

/**
 * A wallet kept on this phone, as the send card names it: the fingerprint of the signer's key,
 * the kind of addresses, and its network.
 */
data class WalletChoice(
    val descriptor: String,
    /** The 8 hex digits in front of the key, lowercase; null when the descriptor has none. */
    val fingerprint: String?,
    val type: Type,
    val network: Network?,
    val isInUse: Boolean,
    /** The account number, the path's third step, when it isn't 0; null otherwise. */
    val account: Long? = null,
    /** Every key in it is the public test seed's (see [of]). */
    private val isTestKey: Boolean = false,
) {
    enum class Type { NATIVE_SEGWIT, NESTED_SEGWIT, TAPROOT, LEGACY, MULTISIG, OTHER }

    /**
     * The key comes from the 12 words "abandon ... about" printed in every developer guide:
     * anyone can spend its coins.
     */
    val isPublicTestSeed: Boolean get() = isTestKey

    companion object {
        /** The master fingerprint of "abandon abandon ... abandon about" with no passphrase. */
        const val PUBLIC_TEST_FINGERPRINT = "73c5da0a"

        private val FINGERPRINT = Regex("""\[([0-9a-fA-F]{8})[/\]]""")
        private val ACCOUNT = Regex("""\[[0-9a-fA-F]{8}/[0-9]+[hH']/[0-9]+[hH']/([0-9]+)[hH']""")
        private val EXTENDED_KEY = Regex("""[xt]pub[1-9A-HJ-NP-Za-km-z]{100,115}""")

        // A key with the fingerprint written before it, if any.
        private val KEY_EXPRESSION = Regex("""(?:\[([0-9a-fA-F]{8})[^\]]*\])?([xt]pub[1-9A-HJ-NP-Za-km-z]{100,115})""")
        private const val TEST_WORDS =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        // The account keys (account 0) of the public test seed for each single-key type, on the
        // main and the test networks: the fingerprint a QR states can be anything, the key can't.
        private val TEST_KEYS: Set<String> by lazy {
            runCatching {
                val words = Mnemonic.fromString(TEST_WORDS)
                listOf(NetworkKind.MAIN, NetworkKind.TEST).flatMap { kind ->
                    val secret = DescriptorSecretKey(kind, words, null)
                    listOf(
                        Descriptor.newBip44(secret, KeychainKind.EXTERNAL, kind),
                        Descriptor.newBip49(secret, KeychainKind.EXTERNAL, kind),
                        Descriptor.newBip84(secret, KeychainKind.EXTERNAL, kind),
                        Descriptor.newBip86(secret, KeychainKind.EXTERNAL, kind),
                    ).mapNotNull { d -> d.use { EXTENDED_KEY.find(it.toString())?.value?.let(::keyItself) } }
                }.toSet()
            }.getOrDefault(emptySet())
        }

        fun of(descriptor: String, network: Network?, isInUse: Boolean): WalletChoice {
            val text = descriptor.trim()
            val type = when {
                text.contains("multi(") || text.contains("sortedmulti(") -> Type.MULTISIG
                text.startsWith("wpkh(") -> Type.NATIVE_SEGWIT
                text.startsWith("sh(wpkh(") -> Type.NESTED_SEGWIT
                text.startsWith("tr(") -> Type.TAPROOT
                text.startsWith("pkh(") -> Type.LEGACY
                else -> Type.OTHER
            }
            val fingerprint = FINGERPRINT.find(text)?.groupValues?.get(1)?.lowercase()
            val account = ACCOUNT.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it != 0L }
            // Anyone can spend only when every key is the test seed's: one of its account keys
            // (matched by the key and chain code, whatever parent data the QR wrote), or one the
            // signer says comes from it by its fingerprint. With no key, the fingerprint alone.
            val keys = KEY_EXPRESSION.findAll(text).toList()
            val isTestKey = if (keys.isEmpty()) {
                fingerprint == PUBLIC_TEST_FINGERPRINT
            } else {
                keys.all { k ->
                    k.groupValues[1].lowercase() == PUBLIC_TEST_FINGERPRINT || keyItself(k.groupValues[2]) in TEST_KEYS
                }
            }
            return WalletChoice(descriptor, fingerprint, type, network, isInUse, account, isTestKey)
        }

        // An extended key's chain code and public key, without the version, depth, parent and
        // child number a QR may write differently for the same key.
        private fun keyItself(extendedKey: String): String? =
            com.github.jvsena42.mandacaru.domain.wallet.DescriptorUtils.base58CheckDecode(extendedKey)
                ?.takeIf { it.size == EXTENDED_KEY_SIZE }
                ?.copyOfRange(CHAIN_CODE_AT, EXTENDED_KEY_SIZE)
                ?.joinToString("") { "%02x".format(it) }

        private const val EXTENDED_KEY_SIZE = 78
        private const val CHAIN_CODE_AT = 13
    }
}
