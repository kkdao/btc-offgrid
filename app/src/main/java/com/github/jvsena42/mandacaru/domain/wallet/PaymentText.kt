package com.github.jvsena42.mandacaru.domain.wallet

import java.math.BigDecimal

/** An address to pay, and the amount a payment request asked for, if it named one. */
data class PaymentText(val address: String, val amountSats: Long?)

/**
 * Reads a pasted or scanned address, or a BIP21 payment request such as
 * `bitcoin:tb1q...?amount=0.001&label=shop`. Only the address and the amount are used; an
 * amount that is not a whole number of sats is left out, for the person to type.
 */
fun parsePaymentText(text: String): PaymentText {
    val trimmed = text.trim()
    if (!trimmed.startsWith(BIP21_SCHEME, ignoreCase = true)) return PaymentText(trimmed, null)
    val rest = trimmed.substring(BIP21_SCHEME.length)
    val address = rest.substringBefore('?')
    val amount = rest.substringAfter('?', "")
        .split('&')
        .firstOrNull { it.startsWith("amount=", ignoreCase = true) }
        ?.substringAfter('=')
        ?.let(::btcToSats)
    return PaymentText(address, amount)
}

private fun btcToSats(btc: String): Long? = runCatching {
    BigDecimal(btc).movePointRight(SATS_DECIMALS).longValueExact()
}.getOrNull()?.takeIf { it > 0 }

private const val BIP21_SCHEME = "bitcoin:"
private const val SATS_DECIMALS = 8
