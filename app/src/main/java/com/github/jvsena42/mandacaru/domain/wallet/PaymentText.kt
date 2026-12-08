package com.github.jvsena42.mandacaru.domain.wallet

import java.math.BigDecimal
import java.net.URLDecoder

/**
 * An address to pay, and the amount a payment request asked for, if it named one. [problem]
 * says why the request can't be used as it is; the amount is then null, for the person to type.
 */
data class PaymentText(val address: String, val amountSats: Long?, val problem: String? = null)

/**
 * Reads a pasted or scanned address, or a BIP21 payment request such as
 * `bitcoin:tb1q...?amount=0.001&label=shop`. Only the address and the amount are used. An amount
 * named twice, one that is not a whole number of sats, or a `req-` parameter this app can't
 * honour (BIP21 says to refuse those) gives a [PaymentText.problem].
 */
fun parsePaymentText(text: String): PaymentText {
    val trimmed = text.trim()
    if (!trimmed.startsWith(BIP21_SCHEME, ignoreCase = true)) return PaymentText(trimmed, null)
    val rest = trimmed.substring(BIP21_SCHEME.length)
    val address = rest.substringBefore('?')
    // Each name and value decoded once, so "am%6Funt" is the amount and "%72eq-x" a req- parameter.
    val params = rest.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        .map { decoded(it.substringBefore('=')).lowercase() to decoded(it.substringAfter('=', "")) }
    val names = params.map { it.first }
    val amounts = params.filter { it.first == "amount" }.map { it.second }
    val amount = amounts.singleOrNull()?.let(::btcToSats)
    val refused = when {
        names.any { it.startsWith("req-") } -> "This payment request asks for something this app can't do, so it isn't used."
        amounts.size > 1 -> "This payment request names its amount more than once, so it isn't used."
        else -> null
    }
    return when {
        refused != null -> PaymentText("", null, refused)
        amounts.isNotEmpty() && amount == null ->
            PaymentText(address, null, "This payment request's amount can't be read. Type the amount in sats.")
        else -> PaymentText(address, amount)
    }
}

private fun decoded(text: String): String =
    runCatching { URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8.name()) }.getOrDefault(text)

// BIP21 amounts are plain decimals in BTC: digits, then at most one point and eight decimals.
private fun btcToSats(btc: String): Long? = btc.takeIf { DECIMAL.matches(it) }?.let {
    runCatching { BigDecimal(it).movePointRight(SATS_DECIMALS).longValueExact() }.getOrNull()
}?.takeIf { it > 0 }

private val DECIMAL = Regex("[0-9]+(\\.[0-9]{0,8})?|\\.[0-9]{1,8}")

private const val BIP21_SCHEME = "bitcoin:"
private const val SATS_DECIMALS = 8
