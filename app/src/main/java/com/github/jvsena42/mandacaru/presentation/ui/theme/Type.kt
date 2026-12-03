package com.github.jvsena42.mandacaru.presentation.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val base = Typography()

private fun TextStyle.mono(weight: FontWeight? = null): TextStyle = copy(
    fontFamily = FontFamily.Monospace,
    fontWeight = weight ?: fontWeight,
    letterSpacing = 0.sp,
)

/** Every text in the app is set in the phone's fixed width font, like a terminal. */
val Typography = Typography(
    displayLarge = base.displayLarge.mono(FontWeight.SemiBold),
    displayMedium = base.displayMedium.mono(FontWeight.SemiBold),
    displaySmall = base.displaySmall.mono(FontWeight.SemiBold),
    headlineLarge = base.headlineLarge.mono(FontWeight.SemiBold),
    headlineMedium = base.headlineMedium.mono(FontWeight.SemiBold),
    headlineSmall = base.headlineSmall.mono(FontWeight.SemiBold),
    titleLarge = base.titleLarge.mono(FontWeight.SemiBold),
    titleMedium = base.titleMedium.mono(FontWeight.SemiBold),
    titleSmall = base.titleSmall.mono(FontWeight.SemiBold),
    bodyLarge = base.bodyLarge.mono(),
    bodyMedium = base.bodyMedium.mono(),
    bodySmall = base.bodySmall.mono(),
    labelLarge = base.labelLarge.mono(FontWeight.SemiBold),
    labelMedium = base.labelMedium.mono(),
    labelSmall = base.labelSmall.mono(),
)
