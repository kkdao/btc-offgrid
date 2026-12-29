package com.github.jvsena42.mandacaru.domain.floresta

object WalletBirthday {
    const val MIN_YEAR = 2009
    private const val BLOCKS_PER_YEAR = 52_560

    /**
     * The year searched from until the user picks one. A fixed year: the releases of 2026 worked
     * it out as two years back and showed 2024 without storing it, so a later one here would skip
     * coins of wallets loaded under that promise.
     */
    const val DEFAULT_YEAR = 2024

    /**
     * The years a wallet being loaded may ask for, newest first: [current], the year searched
     * from now, and every one before it. Never a later one, which would hide coins of the
     * wallets loaded before.
     */
    fun yearsForLoading(current: Int): List<Int> = (current downTo MIN_YEAR).toList()

    fun bitcoinHeightForYear(year: Int): Int {
        if (year <= MIN_YEAR) return 0
        BITCOIN_JAN_1_HEIGHTS[year]?.let { return it }
        val (lastYear, lastHeight) = BITCOIN_JAN_1_HEIGHTS.maxBy { it.key }
        val extrapolated = lastHeight + (year - lastYear) * BLOCKS_PER_YEAR
        return extrapolated.coerceAtLeast(0)
    }

    private val BITCOIN_JAN_1_HEIGHTS = mapOf(
        2009 to 1,
        2010 to 32_256,
        2011 to 100_388,
        2012 to 160_255,
        2013 to 214_935,
        2014 to 278_287,
        2015 to 336_860,
        2016 to 391_182,
        2017 to 446_033,
        2018 to 501_950,
        2019 to 556_445,
        2020 to 610_682,
        2021 to 663_913,
        2022 to 717_050,
        2023 to 769_800,
        2024 to 822_375,
        2025 to 877_130,
        2026 to 929_690,
    )
}
