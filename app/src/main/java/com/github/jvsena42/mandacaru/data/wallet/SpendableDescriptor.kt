package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorType
import org.bitcoindevkit.Network
import org.bitcoindevkit.NetworkKind
import java.security.MessageDigest

/**
 * One of the node's descriptors that the app can build transactions for: a single key, with a
 * receive and a change path in one multipath descriptor (`<0;1>` before the last step).
 *
 * [hasKeyOrigin] is false when the key has no `[fingerprint/path]` in front. A signer finds its
 * own inputs by that fingerprint, so without it most signers will not sign.
 */
data class SpendableDescriptor(val text: String, val network: Network, val hasKeyOrigin: Boolean) {

    /** A short name for the wallet file, the same for the same descriptor and network. */
    val fileKey: String
        get() = network.name.lowercase() + "-" + MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .take(FILE_KEY_BYTES)
            .joinToString("") { "%02x".format(it) }

    companion object {

        /** Whether [descriptor], as the node lists it, is one the app can spend from on [network]. */
        fun check(descriptor: String, network: Network): SpendableCheck {
            val parsed = runCatching { Descriptor(descriptor.trim(), network.kind()) }
                .getOrElse { return SpendableCheck.Unreadable }
            return parsed.use { d ->
                when {
                    d.descType() !in SINGLE_KEY_TYPES || hasScriptTree(d) -> SpendableCheck.NotSingleKey
                    !d.isMultipath() || d.toSingleDescriptors().also { it.forEach(Descriptor::close) }.size != 2 ->
                        SpendableCheck.NoChangePath
                    else -> {
                        val text = d.toString()
                        SpendableCheck.Usable(SpendableDescriptor(text, network, hasKeyOrigin = text.contains('[')))
                    }
                }
            }
        }

        // tr(KEY) has one key; tr(KEY,{...}) also has scripts with other keys.
        private fun hasScriptTree(d: Descriptor): Boolean =
            d.descType() == DescriptorType.TR && d.toString().substringBefore('#').contains(',')

        private const val FILE_KEY_BYTES = 8

        private val SINGLE_KEY_TYPES = setOf(
            DescriptorType.WPKH,
            DescriptorType.SH_WPKH,
            DescriptorType.PKH,
            DescriptorType.TR,
        )
    }
}

sealed interface SpendableCheck {
    data class Usable(val descriptor: SpendableDescriptor) : SpendableCheck

    /** Multisig or scripts: the app builds only for one key so far. */
    data object NotSingleKey : SpendableCheck

    /** Only one path, so change would have nowhere of the wallet's own to go. */
    data object NoChangePath : SpendableCheck

    /** Not a descriptor for this network. */
    data object Unreadable : SpendableCheck
}

fun Network.kind(): NetworkKind = if (this == Network.BITCOIN) NetworkKind.MAIN else NetworkKind.TEST

/** The BDK network named like the node's, for example SIGNET; null for a name BDK does not have. */
fun bdkNetworkNamed(name: String): Network? = Network.entries.firstOrNull { it.name == name }
