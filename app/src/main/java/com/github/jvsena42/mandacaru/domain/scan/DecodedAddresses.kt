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
    return copy(network = network?.name, outputs = outputs.map { it.copy(address = addressText(it.scriptHex, network)) })
}

/**
 * Why [this] can't be shown whole, so nobody could compare it with their signer; null when it
 * can. Far more than any radio send holds: a wallet's own batch payment fits.
 */
fun DecodedTransaction.tooLongToShow(): String? =
    if (outputs.size > MAX_OUTPUTS || outputs.sumOf { it.scriptHex.length } > MAX_SCRIPTS_HEX) {
        "It has $outputCount outputs, or scripts, too long to show here whole, so you couldn't check what it pays. Nothing was sent."
    } else {
        null
    }

@OptIn(ExperimentalStdlibApi::class)
private fun addressText(scriptHex: String, network: Network?): String {
    val address = network?.let { net ->
        runCatching {
            Script(scriptHex.hexToByteArray()).use { script -> Address.fromScript(script, net).use { it.toString() } }
        }.getOrNull()
    }
    return when {
        address != null -> address
        network == null -> "Address not shown, this phone's network is unknown. Script $scriptHex"
        scriptHex.startsWith(OP_RETURN) -> "Data, no address: $scriptHex"
        else -> "No address, script $scriptHex"
    }
}

private const val OP_RETURN = "6a"
private const val MAX_OUTPUTS = 500
private const val MAX_SCRIPTS_HEX = 50_000
