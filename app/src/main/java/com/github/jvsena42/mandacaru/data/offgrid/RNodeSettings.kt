package com.github.jvsena42.mandacaru.data.offgrid

/**
 * How an RNode radio sends. The radio keeps none of this by itself: the phone sets it on every
 * connection, and only radios with the same frequency, bandwidth, spreading factor and coding
 * rate hear each other.
 */
data class RNodeSettings(
    val frequencyHz: Int,
    val bandwidthHz: Int,
    val spreadingFactor: Int,
    val codingRate: Int,
    val powerDbm: Int,
) {
    companion object {
        /** Bandwidth, spreading factor and coding rate of Meshtastic's usual setting, LongFast, so the reach is the same. */
        private fun usual(frequencyHz: Int, powerDbm: Int) =
            RNodeSettings(frequencyHz, bandwidthHz = 250_000, spreadingFactor = 11, codingRate = 5, powerDbm = powerDbm)

        /**
         * One channel per region, inside the band in RadioRegions. The power is no more than the
         * Meshtastic firmware allows in that region (src/mesh/RadioInterface.cpp, read
         * 2026-12-29) and than a T-Echo can give, which is 22. The frequency in Japan is in the
         * middle of two of its 200 kHz channels.
         */
        val BY_REGION: Map<String, RNodeSettings> = mapOf(
            "PH_915" to usual(frequencyHz = 916_500_000, powerDbm = 22),
            "JP" to usual(frequencyHz = 921_900_000, powerDbm = 13),
        )
    }
}
