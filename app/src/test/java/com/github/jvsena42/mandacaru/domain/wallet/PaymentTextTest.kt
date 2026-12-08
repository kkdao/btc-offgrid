package com.github.jvsena42.mandacaru.domain.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentTextTest {

    @Test
    fun `a plain address is kept as it is, trimmed`() {
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("  tb1qexample\n"))
    }

    @Test
    fun `a payment request gives its address and amount in sats`() {
        assertEquals(
            PaymentText("tb1qexample", 100_000),
            parsePaymentText("bitcoin:tb1qexample?amount=0.001&label=shop"),
        )
        assertEquals(PaymentText("TB1QEXAMPLE", 1), parsePaymentText("BITCOIN:TB1QEXAMPLE?AMOUNT=0.00000001"))
    }

    @Test
    fun `a request with no amount gives no amount and no problem`() {
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("bitcoin:tb1qexample"))
    }

    @Test
    fun `an amount that is not whole sats gives no amount and says so`() {
        listOf("0.000000001", "-1", "lots", "", "1e-3", "0x10").forEach { amount ->
            val parsed = parsePaymentText("bitcoin:tb1qexample?amount=$amount")
            assertEquals(amount, "tb1qexample", parsed.address)
            assertNull(amount, parsed.amountSats)
            assertNotNull(amount, parsed.problem)
        }
    }

    @Test
    fun `an amount named twice or a required parameter refuses the whole request`() {
        listOf(
            "bitcoin:tb1qexample?amount=0.001&amount=0.002",
            "bitcoin:tb1qexample?amount=0.001&req-somethingyoudontunderstand=50",
            "bitcoin:tb1qexample?amount=0.001&am%6Funt=0.002",
            "bitcoin:tb1qexample?%72eq-x=1",
        ).forEach { text ->
            val parsed = parsePaymentText(text)
            assertEquals(text, "", parsed.address)
            assertNull(text, parsed.amountSats)
            assertNotNull(text, parsed.problem)
        }
    }
}
