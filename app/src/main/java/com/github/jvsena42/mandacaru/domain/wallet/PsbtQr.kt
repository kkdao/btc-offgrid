package com.github.jvsena42.mandacaru.domain.wallet

import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.CryptoPSBT
import java.util.Base64

/**
 * A PSBT as the QR codes a signer scans: one UR (crypto-psbt) when it fits, otherwise an
 * endless run of parts to show one after another. Signers that read animated UR codes, such as
 * Krux, SeedSigner, Jade and Passport, take this format.
 */
class PsbtQr(psbtBase64: String, maxPartChars: Int = MAX_PART_CHARS) {

    private val encoder = UREncoder(
        CryptoPSBT(Base64.getDecoder().decode(psbtBase64)).toUR(),
        maxPartChars,
        MIN_PART_CHARS,
        0,
    )

    /** Whether one QR holds it all, so there is nothing to animate. */
    val isSinglePart: Boolean get() = encoder.isSinglePart

    /** How many parts make up the PSBT once; a signer needs a few more than that to finish. */
    val partCount: Int get() = encoder.seqLen

    /** The next QR to show, in capitals so it fits a denser QR mode. */
    fun nextPart(): String = encoder.nextPart().uppercase()

    private companion object {
        // Small parts keep each QR easy to read for a signer's camera.
        const val MAX_PART_CHARS = 200
        const val MIN_PART_CHARS = 10
    }
}
