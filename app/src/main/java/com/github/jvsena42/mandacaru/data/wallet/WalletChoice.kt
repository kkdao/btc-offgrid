package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Network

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
) {
    enum class Type { NATIVE_SEGWIT, NESTED_SEGWIT, TAPROOT, LEGACY, MULTISIG, OTHER }

    /**
     * The key comes from the 12 words "abandon ... about" printed in every developer guide:
     * anyone can spend its coins.
     */
    val isPublicTestSeed: Boolean get() = fingerprint == PUBLIC_TEST_FINGERPRINT

    companion object {
        /** The master fingerprint of "abandon abandon ... abandon about" with no passphrase. */
        const val PUBLIC_TEST_FINGERPRINT = "73c5da0a"

        private val FINGERPRINT = Regex("""\[([0-9a-fA-F]{8})[/\]]""")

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
            return WalletChoice(descriptor, fingerprint, type, network, isInUse)
        }
    }
}
