package com.github.jvsena42.mandacaru.data.floresta

import com.github.jvsena42.mandacaru.domain.model.florestaRPC.RpcMethods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RpcLogTextTest {

    @Test
    fun `a signed transaction is kept out of the log`() {
        val rawTx = "0200000001abcdef"
        val request = """{"jsonrpc":"2.0","method":"sendrawtransaction","params":["$rawTx"],"id":1}"""

        for (text in listOf(rawTx, request)) {
            val logged = loggableRpcText(RpcMethods.SEND_RAW_TRANSACTION.method, text)

            assertFalse(logged, logged.contains(rawTx))
            assertEquals("${text.length} characters, not logged", logged)
        }
    }

    @Test
    fun `other requests are logged as they are`() {
        assertEquals("[]", loggableRpcText(RpcMethods.GET_BLOCK_COUNT.method, "[]"))
    }
}
