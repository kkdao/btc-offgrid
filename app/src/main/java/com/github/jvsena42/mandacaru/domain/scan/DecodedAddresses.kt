package com.github.jvsena42.mandacaru.domain.scan

import org.bitcoindevkit.Address
import org.bitcoindevkit.Network
import org.bitcoindevkit.Script

/**
 * [this] with each output's address as [networkName] writes it. A script with no address, or
 * any script when the network isn't known, is shown as what it is instead of being left out.
 */
fun DecodedTransaction.withAddresses(networkName: String?): DecodedTransaction {
    val network = Network.entries.firstOrNull { it.name == networkName }
    return copy(outputs = outputs.map { it.copy(address = addressText(it.scriptHex, network)) })
}

@OptIn(ExperimentalStdlibApi::class)
private fun addressText(scriptHex: String, network: Network?): String {
    val address = network?.let { net ->
        runCatching {
            Script(scriptHex.hexToByteArray()).use { script -> Address.fromScript(script, net).use { it.toString() } }
        }.getOrNull()
    }
    val short = if (scriptHex.length > SHOWN_HEX) scriptHex.take(SHOWN_HEX) + "…" else scriptHex
    return when {
        address != null -> address
        network == null -> "Address not shown, this phone's network is unknown. Script $short"
        scriptHex.startsWith(OP_RETURN) -> "Data, no address: $short"
        else -> "No address, script $short"
    }
}

private const val OP_RETURN = "6a"
private const val SHOWN_HEX = 80
