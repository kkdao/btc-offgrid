package com.github.jvsena42.mandacaru.domain.floresta

import org.junit.Assert.assertEquals
import org.junit.Test

class WalletBirthdayTest {
    @Test
    fun `a wallet being loaded can only be searched from the year in use or an older one`() {
        assertEquals(listOf(2012, 2011, 2010, 2009), WalletBirthday.yearsForLoading(2012))
        assertEquals(listOf(2009), WalletBirthday.yearsForLoading(2009))
    }
}
