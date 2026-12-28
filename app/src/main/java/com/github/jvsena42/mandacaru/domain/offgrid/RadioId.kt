package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * Which radio, on one of the two kinds of radio network this app speaks. A Meshtastic radio has
 * a 32 bit number. On Reticulum it is not the radio but the phone behind it that has an id: the
 * first 16 bytes of the hash of its public keys. Ids are kept and compared whole, and an id of
 * one kind is never equal to one of the other.
 */
@JvmInline
value class RadioId private constructor(private val hex: String) {

    val isMeshtastic: Boolean get() = hex.length == MESHTASTIC_HEX

    /** The number Meshtastic knows the radio by, or null for a Reticulum id. */
    val meshtasticNumber: Int? get() = if (isMeshtastic) hex.toLong(HEX).toInt() else null

    /** The id as the bytes a stamp covers: 4 for Meshtastic, the first one highest, 16 for Reticulum. */
    @OptIn(ExperimentalStdlibApi::class)
    fun bytes(): ByteArray = hex.hexToByteArray()

    /** How the settings store it: a Meshtastic number in decimals, as every version did, and a Reticulum id in hex. */
    fun stored(): String = if (isMeshtastic) hex.toLong(HEX).toString() else hex

    /** The id as shown and logged. A Meshtastic one the way its own apps show it, for example !a1b2c3d4. */
    override fun toString(): String = if (isMeshtastic) "!$hex" else hex

    companion object {
        private const val HEX = 16
        private const val MESHTASTIC_HEX = 8
        private const val RETICULUM_HEX = 32
        private const val MESHTASTIC_MASK = 0xFFFFFFFFL

        /** The Meshtastic radio with this [number], of which the low 32 bits count. */
        fun meshtastic(number: Long): RadioId =
            RadioId((number and MESHTASTIC_MASK).toString(HEX).padStart(MESHTASTIC_HEX, '0'))

        /** The Reticulum id written as [hex], or null unless that is exactly 32 lowercase hex digits. */
        fun reticulum(hex: String): RadioId? =
            hex.takeIf { it.length == RETICULUM_HEX && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }?.let(::RadioId)

        /** Reads what [stored] wrote. Null for anything else. */
        fun fromStored(text: String): RadioId? =
            reticulum(text) ?: text.takeIf { it.length < RETICULUM_HEX }?.toLongOrNull()
                ?.takeIf { it in 0..MESHTASTIC_MASK }?.let(::meshtastic)
    }
}
