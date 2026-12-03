package com.github.jvsena42.mandacaru.presentation.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CardElevation
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors

private val panelBorder = BorderStroke(1.dp, TerminalColors.Line)

/** The app's card: a flat panel with a thin green border, as in a terminal window. */
@Composable
fun TerminalCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    colors: CardColors = CardDefaults.cardColors(containerColor = TerminalColors.Panel),
    elevation: CardElevation = CardDefaults.cardElevation(),
    border: BorderStroke? = panelBorder,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = modifier, shape = shape, colors = colors, elevation = elevation, border = border, content = content)
}

/** The same panel, tappable. */
@Composable
fun TerminalCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.large,
    colors: CardColors = CardDefaults.cardColors(containerColor = TerminalColors.Panel),
    elevation: CardElevation = CardDefaults.cardElevation(),
    border: BorderStroke? = panelBorder,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        elevation = elevation,
        border = border,
        content = content,
    )
}
