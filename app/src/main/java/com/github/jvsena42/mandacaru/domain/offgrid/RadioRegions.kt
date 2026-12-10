package com.github.jvsena42.mandacaru.domain.offgrid

/**
 * Which radio region each country uses, and the band of each region, so the Radio tab can
 * offer a country instead of a bare code. Countries and their regions are from Meshtastic's
 * "LoRa Region by Country" page (meshtastic/meshtastic, docs/configuration/region-by-country.mdx);
 * the bands are from the firmware's own table (meshtastic/firmware, src/mesh/RadioInterface.cpp),
 * both read 2026-12-11. A region in neither list is not offered.
 */
object RadioRegions {

    /** A country and one region it uses; a country with two regions gives two choices. */
    data class Choice(val country: String, val region: String)

    /** Each region's band in MHz, lowest and highest, as the firmware sets it. */
    val BANDS: Map<String, Pair<String, String>> = mapOf(
        "US" to ("902" to "928"),
        "EU_433" to ("433" to "434"),
        "EU_868" to ("869.4" to "869.65"),
        "CN" to ("470" to "510"),
        "JP" to ("920.5" to "923.5"),
        "ANZ" to ("915" to "928"),
        "RU" to ("868.7" to "869.2"),
        "KR" to ("920" to "923"),
        "TW" to ("920" to "925"),
        "IN" to ("865" to "867"),
        "NZ_865" to ("864" to "868"),
        "TH" to ("920" to "925"),
        "UA_433" to ("433" to "434.7"),
        "MY_433" to ("433" to "435"),
        "MY_919" to ("919" to "924"),
        "SG_923" to ("917" to "925"),
        "PH_868" to ("868" to "869.4"),
        "PH_915" to ("915" to "918"),
        "KZ_433" to ("433.075" to "434.775"),
        "KZ_863" to ("863" to "868"),
        "NP_865" to ("865" to "868"),
        "BR_902" to ("902" to "907.5"),
    )

    /** Countries in alphabetical order, each with its regions, the usual one first. */
    val COUNTRIES: List<Pair<String, List<String>>> = listOf(
        "Albania" to listOf("EU_868", "EU_433"),
        "Argentina" to listOf("ANZ"),
        "Australia" to listOf("ANZ"),
        "Austria" to listOf("EU_868", "EU_433"),
        "Belgium" to listOf("EU_868", "EU_433"),
        "Bosnia-Herzegowina" to listOf("EU_868", "EU_433"),
        "Brazil" to listOf("ANZ", "BR_902"),
        "Bulgaria" to listOf("EU_868", "EU_433"),
        "Canada" to listOf("US"),
        "Chile" to listOf("ANZ"),
        "China" to listOf("CN"),
        "Colombia" to listOf("ANZ"),
        "Croatia" to listOf("EU_868", "EU_433"),
        "Cyprus" to listOf("EU_868", "EU_433"),
        "Czech Republic" to listOf("EU_868", "EU_433"),
        "Denmark" to listOf("EU_868", "EU_433"),
        "Ecuador" to listOf("ANZ"),
        "Estonia" to listOf("EU_868", "EU_433"),
        "Finland" to listOf("EU_868", "EU_433"),
        "France" to listOf("EU_868", "EU_433"),
        "Germany" to listOf("EU_868", "EU_433"),
        "Greece" to listOf("EU_868", "EU_433"),
        "Hungary" to listOf("EU_868", "EU_433"),
        "India" to listOf("IN"),
        "Indonesia" to listOf("SG_923"),
        "Ireland" to listOf("EU_868", "EU_433"),
        "Italy" to listOf("EU_868", "EU_433"),
        "Japan" to listOf("JP"),
        "Kazakhstan" to listOf("KZ_433", "KZ_863"),
        "Korea" to listOf("KR"),
        "Latvia" to listOf("EU_868", "EU_433"),
        "Lithuania" to listOf("EU_868", "EU_433"),
        "Luxembourg" to listOf("EU_868", "EU_433"),
        "Malaysia" to listOf("MY_919", "MY_433"),
        "Malta" to listOf("EU_868", "EU_433"),
        "Montenegro" to listOf("EU_868", "EU_433"),
        "Nepal" to listOf("NP_865"),
        "Netherlands" to listOf("EU_868", "EU_433"),
        "New Zealand" to listOf("ANZ", "NZ_865"),
        "North Macedonia" to listOf("EU_868", "EU_433"),
        "Norway" to listOf("EU_868", "EU_433"),
        "Philippines" to listOf("PH_915", "PH_868"),
        "Poland" to listOf("EU_868", "EU_433"),
        "Portugal" to listOf("EU_868", "EU_433"),
        "Romania" to listOf("EU_868", "EU_433"),
        "Russia" to listOf("RU"),
        "Serbia" to listOf("EU_868", "EU_433"),
        "Singapore" to listOf("SG_923"),
        "Slovakia" to listOf("EU_868", "EU_433"),
        "Slovenia" to listOf("EU_868", "EU_433"),
        "South Africa" to listOf("EU_868", "EU_433"),
        "Spain" to listOf("EU_868", "EU_433"),
        "Sweden" to listOf("EU_868", "EU_433"),
        "Switzerland" to listOf("EU_868", "EU_433"),
        "Taiwan" to listOf("TW"),
        "Thailand" to listOf("TH"),
        "Türkiye" to listOf("EU_868", "EU_433"),
        "Ukraine" to listOf("EU_868", "UA_433"),
        "United Kingdom (UK)" to listOf("EU_868", "EU_433"),
        "United States" to listOf("US"),
        "Vatican City" to listOf("EU_868", "EU_433"),
    )

    /** "915 to 918 MHz" for [region], or null for a region with no known band. */
    fun bandText(region: String): String? = BANDS[region]?.let { (from, to) -> "$from to $to MHz" }

    /** [region] with its band, for example "PH_915, 915 to 918 MHz", or [region] alone. */
    fun describe(region: String): String = bandText(region)?.let { "$region, $it" } ?: region

    /**
     * The choices whose country contains [query], ignoring case, and whose region is one of
     * [offered], the regions the radio library can set.
     */
    fun choices(query: String, offered: Collection<String>): List<Choice> {
        val wanted = query.trim()
        return COUNTRIES
            .filter { (country, _) -> country.contains(wanted, ignoreCase = true) }
            .flatMap { (country, regions) -> regions.filter { it in offered && it in BANDS }.map { Choice(country, it) } }
    }
}
