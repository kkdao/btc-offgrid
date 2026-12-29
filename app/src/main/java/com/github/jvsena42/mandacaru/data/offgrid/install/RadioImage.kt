package com.github.jvsena42.mandacaru.data.offgrid.install

import java.io.IOException

/**
 * The firmware this app carries for a radio: [firmware] itself and [init], the few bytes the
 * radio's bootloader reads first to see that the firmware is for it and came over whole.
 */
class RadioImage(val firmware: ByteArray, val init: ByteArray) {

    /** Throws when the two do not belong together, so a damaged copy never reaches a radio. */
    fun check() {
        val sum = init.takeIf { it.size == INIT_SIZE }?.let { it[SUM_AT].toInt() and BYTE or ((it[SUM_AT + 1].toInt() and BYTE) shl BYTE_BITS) }
        // The bootloader writes whole words only.
        if (firmware.isEmpty() || firmware.size % WORD != 0 || sum != crc16(firmware)) {
            throw IOException("the RNode file in this app is damaged, install the app again")
        }
    }

    companion object {
        /** Where the app keeps them. The Radio firmware workflow checks that they are what the source builds. */
        const val FIRMWARE_FILE = "rnode/t-echo.bin"
        const val INIT_FILE = "rnode/t-echo.dat"

        /** Kind of board, its revision, version, one Bluetooth part it runs on, and the sum of the firmware. */
        private const val INIT_SIZE = 14
        private const val SUM_AT = 12
        private const val WORD = 4
        private const val BYTE = 0xFF
        private const val BYTE_BITS = 8
        private const val SUM_START = 0xFFFF
        private const val SUM_MASK = 0xFFFF
        private const val HALF_BYTE_BITS = 4
        private const val POLYNOMIAL_HIGH = 12
        private const val POLYNOMIAL_LOW = 5

        /** The sum Nordic's bootloader uses, for the whole file and for each packet over a cable. */
        fun crc16(bytes: ByteArray): Int = bytes.fold(SUM_START) { before, byte ->
            var sum = (before shr BYTE_BITS) or (before shl BYTE_BITS and SUM_MASK)
            sum = sum xor (byte.toInt() and BYTE)
            sum = sum xor ((sum and BYTE) shr HALF_BYTE_BITS)
            sum = sum xor (sum shl POLYNOMIAL_HIGH and SUM_MASK)
            sum xor ((sum and BYTE) shl POLYNOMIAL_LOW)
        }
    }
}
