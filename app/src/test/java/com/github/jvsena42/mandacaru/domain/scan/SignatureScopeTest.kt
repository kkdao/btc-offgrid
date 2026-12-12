package com.github.jvsena42.mandacaru.domain.scan

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which signatures let others change what a transaction pays, read through the public decoder. */
@OptIn(ExperimentalStdlibApi::class)
class SignatureScopeTest {

    private val key = "21" + "02" + "22".repeat(32)

    private fun der(type: String) = "30" + "45" + "11".repeat(69) + type

    private fun push(hex: String) = "%02x".format(hex.length / 2) + hex

    private fun witness(vararg items: String) = "%02x".format(items.size) + items.joinToString("") { push(it) }

    private fun isOpen(witness: String, scriptSig: String = ""): Boolean {
        val marker = if (witness.isEmpty()) "" else "0001"
        val hex = "02000000" + marker + "01" + "66".repeat(32) + "00000000" + push(scriptSig) + "ffffffff" +
            "01" + "e803000000000000" + push("0014" + "33".repeat(20)) + witness + "00000000"
        return BdkTransactionDecoder().decode(hex.hexToByteArray(), ScanTransport.SINGLE).getOrThrow().isOpenToChange
    }

    private fun opens(sigs: (String) -> Boolean) = listOf("01", "02", "03", "81", "82", "83").filter(sigs)

    private val open = listOf("02", "03", "82", "83")

    @Test
    fun `a segwit, a legacy and a multisig signature that leaves outputs open is said`() {
        assertEquals(open, opens { isOpen(witness(der(it), "02" + "22".repeat(32))) })
        assertEquals(open, opens { isOpen("", push(der(it)) + key) })
        // The second signer's, behind the empty item and a full signature of the first.
        assertEquals(open, opens { isOpen(witness("", der("01"), der(it), "52" + key + key + "52ae")) })
        assertEquals(open, opens { isOpen("", "00" + push(der("01")) + push(der(it))) })
    }

    @Test
    fun `a Taproot signature that leaves outputs open is said, and a control block isn't one`() {
        assertEquals(open, opens { isOpen(witness("44".repeat(64) + it)) })
        assertEquals(open, opens { isOpen(witness("44".repeat(64) + it, "20" + "55".repeat(32) + "ac", "c0" + "55".repeat(32))) })
        assertEquals(emptyList<String>(), opens { isOpen(witness("44".repeat(64), "51", "c0" + "55".repeat(63) + it)) })
        assertEquals(false, isOpen(witness("44".repeat(63) + "02")))
    }
}
