package com.github.jvsena42.mandacaru.domain.wallet

import org.junit.Assert.assertEquals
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
    fun `a request with no amount, or one that is not whole sats, gives no amount`() {
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("bitcoin:tb1qexample"))
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("bitcoin:tb1qexample?amount=0.000000001"))
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("bitcoin:tb1qexample?amount=-1"))
        assertEquals(PaymentText("tb1qexample", null), parsePaymentText("bitcoin:tb1qexample?amount=lots"))
    }
}
