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
    /** The most of any hour the radio may send, in percent. At 100 it may always send. */
    val hourPercent: Int = NO_LIMIT,
) {
    companion object {
        const val NO_LIMIT = 100

        /** Bandwidth, spreading factor and coding rate of Meshtastic's usual setting, LongFast, so the reach is the same. */
        private fun usual(frequencyHz: Int, powerDbm: Int, hourPercent: Int = NO_LIMIT) =
            RNodeSettings(frequencyHz, bandwidthHz = 250_000, spreadingFactor = 11, codingRate = 5, powerDbm, hourPercent)

        /**
         * One channel per region, the same regions a Meshtastic radio is offered, each in the
         * middle of the band in RadioRegions. The power and the share of an hour are no more than
         * the Meshtastic firmware allows in that region (src/mesh/RadioInterface.cpp, read
         * 2026-12-29), and the power no more than a T-Echo can give, which is 22. In Japan the
         * middle of two of its 200 kHz channels is taken instead.
         */
        val BY_REGION: Map<String, RNodeSettings> = mapOf(
            "US" to usual(frequencyHz = 915_000_000, powerDbm = 22),
            "EU_433" to usual(frequencyHz = 433_500_000, powerDbm = 10, hourPercent = 10),
            "EU_868" to usual(frequencyHz = 869_525_000, powerDbm = 22, hourPercent = 10),
            "CN" to usual(frequencyHz = 490_000_000, powerDbm = 19),
            "JP" to usual(frequencyHz = 921_900_000, powerDbm = 13),
            "ANZ" to usual(frequencyHz = 921_500_000, powerDbm = 22),
            "RU" to usual(frequencyHz = 868_950_000, powerDbm = 20),
            "KR" to usual(frequencyHz = 921_500_000, powerDbm = 22),
            "TW" to usual(frequencyHz = 922_500_000, powerDbm = 22),
            "IN" to usual(frequencyHz = 866_000_000, powerDbm = 22),
            "NZ_865" to usual(frequencyHz = 866_000_000, powerDbm = 22),
            "TH" to usual(frequencyHz = 922_500_000, powerDbm = 22, hourPercent = 10),
            "UA_433" to usual(frequencyHz = 433_850_000, powerDbm = 10, hourPercent = 10),
            "MY_433" to usual(frequencyHz = 434_000_000, powerDbm = 20),
            "MY_919" to usual(frequencyHz = 921_500_000, powerDbm = 22),
            "SG_923" to usual(frequencyHz = 921_000_000, powerDbm = 20),
            "PH_868" to usual(frequencyHz = 868_700_000, powerDbm = 14),
            "PH_915" to usual(frequencyHz = 916_500_000, powerDbm = 22),
            "KZ_433" to usual(frequencyHz = 433_925_000, powerDbm = 10),
            // The firmware's row says 30, the note above it 25 mW, which is about 14.
            "KZ_863" to usual(frequencyHz = 865_500_000, powerDbm = 14),
            "NP_865" to usual(frequencyHz = 866_500_000, powerDbm = 22),
            "BR_902" to usual(frequencyHz = 904_750_000, powerDbm = 22),
        )
    }
}
