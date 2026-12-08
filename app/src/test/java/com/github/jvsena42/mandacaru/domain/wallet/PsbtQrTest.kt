package com.github.jvsena42.mandacaru.domain.wallet

import com.github.jvsena42.mandacaru.domain.scan.DefaultQrTransactionScanner
import com.github.jvsena42.mandacaru.domain.scan.ScanState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class PsbtQrTest {

    private fun psbt(size: Int): ByteArray =
        byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte()) + Random(size).nextBytes(size)

    private fun scanBack(qr: PsbtQr, maxFrames: Int = 500): ByteArray {
        val scanner = DefaultQrTransactionScanner()
        repeat(maxFrames) {
            val state = scanner.ingest(qr.nextPart())
            if (state is ScanState.Complete) return state.payload
            assertFalse("scan failed: $state", state is ScanState.Error)
        }
        error("not complete after $maxFrames frames")
    }

    @Test
    fun `a small PSBT is one QR and scans back the same`() {
        val bytes = psbt(60)
        val qr = PsbtQr(Base64.getEncoder().encodeToString(bytes))

        assertTrue(qr.isSinglePart)
        assertArrayEquals(bytes, scanBack(qr))
    }

    @Test
    fun `a large PSBT is animated and scans back the same`() {
        val bytes = psbt(3_000)
        val qr = PsbtQr(Base64.getEncoder().encodeToString(bytes))

        assertFalse(qr.isSinglePart)
        assertTrue(qr.partCount > 10)
        assertArrayEquals(bytes, scanBack(qr))
    }

    @Test
    fun `each part is a crypto-psbt UR in capitals`() {
        val qr = PsbtQr(Base64.getEncoder().encodeToString(psbt(3_000)))

        repeat(5) { assertTrue(qr.nextPart().startsWith("UR:CRYPTO-PSBT/")) }
    }
}
