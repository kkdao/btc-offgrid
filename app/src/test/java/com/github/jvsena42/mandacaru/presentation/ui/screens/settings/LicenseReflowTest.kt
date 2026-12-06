package com.github.jvsena42.mandacaru.presentation.ui.screens.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class LicenseReflowTest {

    @Test
    fun `joins wrapped lines and keeps paragraph breaks`() {
        val text = "MIT License\n\nCopyright (c) 2025 Someone\n\n" +
            "Permission is hereby granted,\n  free of charge,\nto any person.\n   \nTHE SOFTWARE\nIS PROVIDED\n"

        assertEquals(
            "MIT License\n\nCopyright (c) 2025 Someone\n\n" +
                "Permission is hereby granted, free of charge, to any person.\n\nTHE SOFTWARE IS PROVIDED",
            reflowLicense(text),
        )
    }
}
