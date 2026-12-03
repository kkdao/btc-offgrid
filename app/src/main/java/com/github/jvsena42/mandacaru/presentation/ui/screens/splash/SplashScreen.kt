package com.github.jvsena42.mandacaru.presentation.ui.screens.splash

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.presentation.ui.components.TerminalCursor
import com.github.jvsena42.mandacaru.presentation.ui.components.scanlines
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors
import kotlinx.coroutines.delay

private const val TYPE_DELAY_MS = 45L
private const val TAGLINE_FADE_MS = 300

/** The start screen: the app name typed out at a prompt, then the tagline as a comment. */
@Composable
fun SplashScreen(modifier: Modifier = Modifier) {
    val name = stringResource(R.string.app_name)
    var typed by remember { mutableIntStateOf(0) }
    val taglineAlpha by animateFloatAsState(
        targetValue = if (typed >= name.length) 1f else 0f,
        animationSpec = tween(durationMillis = TAGLINE_FADE_MS),
        label = "splash-tagline-alpha",
    )

    LaunchedEffect(name) {
        while (typed < name.length) {
            delay(TYPE_DELAY_MS)
            typed++
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TerminalColors.Screen)
            .scanlines(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("> ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.headlineMedium)
                Text(
                    // The whole name is laid out from the start, so nothing moves; only its ink is typed.
                    text = name,
                    color = TerminalColors.Phosphor,
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.drawWithContent {
                        val shown = size.width * typed / name.length.coerceAtLeast(1)
                        clipRect(right = shown) { this@drawWithContent.drawContent() }
                    },
                )
                TerminalCursor(text = "█")
            }
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.alpha(taglineAlpha)) {
                Text("# ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = stringResource(R.string.splash_tagline),
                    color = TerminalColors.TextDim,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Preview
@Preview(name = "Tablet", widthDp = 840, heightDp = 1280)
@Composable
private fun SplashScreenPreview() {
    MandacaruTheme {
        SplashScreen()
    }
}
