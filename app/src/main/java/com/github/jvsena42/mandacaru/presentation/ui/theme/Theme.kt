package com.github.jvsena42.mandacaru.presentation.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** One scheme for day and night: a terminal does not have a light mode. */
private val terminalScheme = darkColorScheme(
    primary = TerminalColors.Phosphor,
    onPrimary = TerminalColors.OnPhosphor,
    primaryContainer = TerminalColors.PhosphorDeep,
    onPrimaryContainer = TerminalColors.TextBright,
    secondary = TerminalColors.TextSoft,
    onSecondary = TerminalColors.OnPhosphor,
    secondaryContainer = TerminalColors.PanelBright,
    onSecondaryContainer = TerminalColors.TextBright,
    tertiary = TerminalColors.Orange,
    onTertiary = TerminalColors.OnPhosphor,
    tertiaryContainer = TerminalColors.OrangeDeep,
    onTertiaryContainer = TerminalColors.Amber,
    error = TerminalColors.Red,
    onError = TerminalColors.OnPhosphor,
    errorContainer = TerminalColors.RedDeep,
    onErrorContainer = TerminalColors.RedSoft,
    background = TerminalColors.Screen,
    onBackground = TerminalColors.Text,
    surface = TerminalColors.Screen,
    onSurface = TerminalColors.Text,
    surfaceVariant = TerminalColors.PanelHigh,
    onSurfaceVariant = TerminalColors.TextDim,
    surfaceTint = TerminalColors.Phosphor,
    outline = TerminalColors.LineBright,
    outlineVariant = TerminalColors.Line,
    scrim = Color.Black,
    inverseSurface = TerminalColors.Text,
    inverseOnSurface = TerminalColors.Screen,
    inversePrimary = TerminalColors.TextFaint,
    surfaceDim = TerminalColors.ScreenDeep,
    surfaceBright = TerminalColors.PanelBright,
    surfaceContainerLowest = TerminalColors.ScreenDeep,
    surfaceContainerLow = TerminalColors.Panel,
    surfaceContainer = TerminalColors.PanelRaised,
    surfaceContainerHigh = TerminalColors.PanelHigh,
    surfaceContainerHighest = TerminalColors.PanelBright,
)

private val terminalShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(18.dp),
)

@Composable
fun MandacaruTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = terminalScheme,
        typography = Typography,
        shapes = terminalShapes,
        content = content,
    )
}
