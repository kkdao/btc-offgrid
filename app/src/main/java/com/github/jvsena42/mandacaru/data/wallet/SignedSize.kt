package com.github.jvsena42.mandacaru.data.wallet

import org.bitcoindevkit.Descriptor
import org.bitcoindevkit.DescriptorType
import org.bitcoindevkit.Psbt

/** The bytes [draft]'s transaction has once signed, at most; null when that can't be told. */
internal fun signedBytesAtMost(draft: PendingSend.Draft): Int? = runCatching {
    val unsigned = Psbt(draft.built.psbtBase64).use { psbt ->
        psbt.extractTxUncheckedFeeRate().use { it.serialize().size }
    }
    val type = Descriptor(draft.wallet.text, draft.wallet.network.kind()).use { it.descType() }
    val perInput = when (type) {
        DescriptorType.WPKH -> SEGWIT_KEY_SPEND
        DescriptorType.SH_WPKH -> SEGWIT_KEY_SPEND + NESTED_SCRIPT
        DescriptorType.PKH -> LEGACY_KEY_SPEND
        DescriptorType.TR -> TAPROOT_KEY_SPEND
        else -> return null
    }
    unsigned + SEGWIT_MARKER + draft.built.inputs.size * perInput
}.getOrNull()

private const val SEGWIT_MARKER = 2

// Item count, then a 72 byte signature and a 33 byte key, each with its length.
private const val SEGWIT_KEY_SPEND = 1 + 1 + 72 + 1 + 33
private const val NESTED_SCRIPT = 23
private const val LEGACY_KEY_SPEND = 1 + 72 + 1 + 33
private const val TAPROOT_KEY_SPEND = 1 + 1 + 65
