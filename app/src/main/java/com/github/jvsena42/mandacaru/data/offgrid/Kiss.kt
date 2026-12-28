package com.github.jvsena42.mandacaru.data.offgrid

import java.io.ByteArrayOutputStream

/** One message between the phone and an RNode radio: what it is about and its bytes. */
class KissFrame(val command: Int, val payload: ByteArray)

/**
 * The framing an RNode radio uses towards its phone (Reticulum specification 8.1): an end mark,
 * the command, the bytes and an end mark, with both special bytes in between written as two.
 */
object Kiss {
    private const val END = 0xC0
    private const val ESCAPE = 0xDB
    private const val ESCAPED_END = 0xDC
    private const val ESCAPED_ESCAPE = 0xDD
    private const val BYTE = 0xFF

    /** More than any frame a radio sends: a packet is at most [RNode.MAX_PACKET] bytes. */
    private const val MAX_FRAME = 1024

    fun encode(command: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(END)
        out.write(command)
        for (byte in payload) {
            when (val value = byte.toInt() and BYTE) {
                END -> { out.write(ESCAPE); out.write(ESCAPED_END) }
                ESCAPE -> { out.write(ESCAPE); out.write(ESCAPED_ESCAPE) }
                else -> out.write(value)
            }
        }
        out.write(END)
        return out.toByteArray()
    }

    /**
     * Puts frames together from bytes that come in any pieces, as Bluetooth hands them over.
     * Bytes before the first end mark, and frames longer than any real one, are dropped.
     */
    class Decoder {
        private val frame = ByteArrayOutputStream()
        private var isInFrame = false
        private var isEscaped = false

        fun feed(bytes: ByteArray): List<KissFrame> = bytes.asList().mapNotNull { next(it.toInt() and BYTE) }

        private fun next(value: Int): KissFrame? {
            if (value == END) return endMark()
            if (!isInFrame) return null
            if (value == ESCAPE && !isEscaped) {
                isEscaped = true
                return null
            }
            val plain = when {
                isEscaped && value == ESCAPED_END -> END
                isEscaped && value == ESCAPED_ESCAPE -> ESCAPE
                else -> value
            }
            isEscaped = false
            if (frame.size() >= MAX_FRAME) isInFrame = false else frame.write(plain)
            return null
        }

        /** An end mark ends one frame and may also start the next. */
        private fun endMark(): KissFrame? {
            val done = frame.toByteArray().takeIf { isInFrame && it.isNotEmpty() }
            frame.reset()
            isInFrame = true
            isEscaped = false
            return done?.let { KissFrame(it[0].toInt() and BYTE, it.copyOfRange(1, it.size)) }
        }
    }
}
