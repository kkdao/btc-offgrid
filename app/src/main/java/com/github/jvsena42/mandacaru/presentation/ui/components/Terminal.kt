package com.github.jvsena42.mandacaru.presentation.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.github.jvsena42.mandacaru.presentation.ui.theme.MandacaruTheme
import com.github.jvsena42.mandacaru.presentation.ui.theme.TerminalColors

/*
 * The pieces a screen is built from in the terminal look: a prompt title with a cursor,
 * bordered panels, shell comment hints, bracket buttons, a status light and a log pane.
 */

private const val BLINK_MS = 1_000
private const val PULSE_MS = 900
private const val PULSE_LOW = 0.3f
private const val SCANLINE_ALPHA = 0.22f
private const val TIME_CHARS = 8

/** 1 for the first half of every second, 0 for the second half: a terminal cursor. */
@Composable
private fun rememberBlink(): State<Float> =
    rememberInfiniteTransition(label = "cursor").animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            keyframes {
                durationMillis = BLINK_MS
                1f at 0
                1f at BLINK_MS / 2 - 1
                0f at BLINK_MS / 2
                0f at BLINK_MS - 1
            },
        ),
        label = "cursor-alpha",
    )

/** The blinking block at the end of a prompt. Decoration only: screen readers skip it. */
@Composable
fun TerminalCursor(modifier: Modifier = Modifier, text: String = "_", color: Color = TerminalColors.Phosphor) {
    val blink = rememberBlink()
    Text(
        text = text,
        color = color,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier
            .graphicsLayer { alpha = blink.value }
            .clearAndSetSemantics { },
    )
}

/** A screen title written as a prompt: "> radio_". */
@Composable
fun TerminalTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    val blink = rememberBlink()
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("> ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.headlineSmall)
        Text(text, color = TerminalColors.Phosphor, style = MaterialTheme.typography.headlineSmall)
        Text(
            "_",
            color = TerminalColors.Phosphor,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier
                .weight(1f)
                .graphicsLayer { alpha = blink.value }
                .clearAndSetSemantics { },
        )
        trailing()
    }
}

/** A bordered panel whose title reads like a command: "$ link". */
@Composable
fun TerminalPanel(
    title: String,
    modifier: Modifier = Modifier,
    isLit: Boolean = false,
    trailing: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(TerminalColors.Panel)
            .border(1.dp, if (isLit) TerminalColors.LineBright else TerminalColors.Line, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$ ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.titleMedium)
            Text(
                title,
                color = TerminalColors.Phosphor,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            trailing()
        }
        content()
    }
}

/** A hint written as a shell comment: "# keep it on with internet". */
@Composable
fun TerminalHint(text: String, modifier: Modifier = Modifier, color: Color = TerminalColors.TextDim) {
    Row(modifier = modifier) {
        Text("# ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.bodySmall)
        Text(text, color = color, style = MaterialTheme.typography.bodySmall)
    }
}

/** One "name   value" line, the name dim and the value bright. */
@Composable
fun TerminalField(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = TerminalColors.TextBright) {
    Row(modifier = modifier.fillMaxWidth()) {
        Text(
            label,
            color = TerminalColors.TextDim,
            style = MaterialTheme.typography.bodyMedium,
            // Room for "frequency", the longest one, on one line.
            modifier = Modifier.width(80.dp),
        )
        Text(value, color = valueColor, style = MaterialTheme.typography.bodyMedium)
    }
}

enum class TerminalButtonKind { SOLID, OUTLINE, DANGER }

/** A button drawn as "[ label ]": solid for the main action, outline for the rest. */
@Composable
fun TerminalButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: TerminalButtonKind = TerminalButtonKind.OUTLINE,
    isEnabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    val accent = when {
        !isEnabled -> TerminalColors.TextFaint
        kind == TerminalButtonKind.DANGER -> TerminalColors.Red
        else -> TerminalColors.Phosphor
    }
    val isFilled = isEnabled && (kind == TerminalButtonKind.SOLID || isPressed)
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(shape)
            .background(if (isFilled) accent else TerminalColors.PanelHigh)
            .border(1.dp, accent, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = isEnabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "[ $text ]",
            color = if (isFilled) TerminalColors.OnPhosphor else accent,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A small light with a soft glow. It breathes while [isPulsing]. */
@Composable
fun StatusLed(color: Color, modifier: Modifier = Modifier, isPulsing: Boolean = false) {
    val level = if (isPulsing) rememberPulse() else remember { SteadyLevel }
    Canvas(modifier = modifier.size(18.dp)) {
        val glow = level.value
        drawCircle(
            brush = Brush.radialGradient(listOf(color.copy(alpha = GLOW_ALPHA * glow), Color.Transparent)),
            radius = size.minDimension / 2,
        )
        drawCircle(color = color.copy(alpha = PULSE_LOW + (1f - PULSE_LOW) * glow), radius = size.minDimension / LED_CORE_PART)
    }
}

private const val GLOW_ALPHA = 0.55f
private const val LED_CORE_PART = 4.5f

private object SteadyLevel : State<Float> {
    override val value = 1f
}

@Composable
private fun rememberPulse(): State<Float> =
    rememberInfiniteTransition(label = "led").animateFloat(
        initialValue = PULSE_LOW,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "led-level",
    )

/** Four bars for a Bluetooth signal strength in dBm; none lit when it is unknown. */
@Composable
fun SignalBars(rssi: Int?, modifier: Modifier = Modifier) {
    val lit = when {
        rssi == null -> 0
        rssi >= RSSI_STRONG -> BAR_COUNT
        rssi >= RSSI_GOOD -> BAR_COUNT - 1
        rssi >= RSSI_WEAK -> 2
        else -> 1
    }
    Canvas(modifier = modifier.size(width = 22.dp, height = 16.dp)) {
        val gap = 2.dp.toPx()
        val barWidth = (size.width - gap * (BAR_COUNT - 1)) / BAR_COUNT
        repeat(BAR_COUNT) { index ->
            val barHeight = size.height * (index + 1) / BAR_COUNT
            drawRoundRect(
                color = if (index < lit) TerminalColors.Phosphor else TerminalColors.Line,
                topLeft = Offset(index * (barWidth + gap), size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(1.dp.toPx()),
            )
        }
    }
}

private const val BAR_COUNT = 4
private const val RSSI_STRONG = -60
private const val RSSI_GOOD = -75
private const val RSSI_WEAK = -90

/** A switch with its title and a comment under it. */
@Composable
fun TerminalSwitchRow(
    title: String,
    hint: String,
    isChecked: Boolean,
    switchTag: String,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // The words switch it too: people tap the label as often as the small switch.
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onChange(!isChecked) },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                title,
                color = if (isChecked) TerminalColors.Phosphor else TerminalColors.TextBright,
                style = MaterialTheme.typography.bodyLarge,
            )
            TerminalHint(hint)
        }
        Switch(
            checked = isChecked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TerminalColors.OnPhosphor,
                checkedTrackColor = TerminalColors.Phosphor,
                checkedBorderColor = TerminalColors.Phosphor,
                uncheckedThumbColor = TerminalColors.TextFaint,
                uncheckedTrackColor = TerminalColors.ScreenDeep,
                uncheckedBorderColor = TerminalColors.LineBright,
            ),
            modifier = Modifier
                .padding(start = 12.dp)
                .testTag(switchTag),
        )
    }
}

/** Faint dark lines across the content, like an old tube screen. */
fun Modifier.scanlines(): Modifier = drawWithContent {
    drawContent()
    val pitch = 3.dp.toPx()
    val thickness = 1.dp.toPx()
    var y = 0f
    while (y < size.height) {
        drawRect(
            color = Color.Black.copy(alpha = SCANLINE_ALPHA),
            topLeft = Offset(0f, y),
            size = Size(size.width, thickness),
        )
        y += pitch
    }
}

/**
 * The log as a terminal pane: the time dim, the part before the first colon lit, the rest
 * plain, and a prompt with a cursor waiting under the last line. Lines read "HH:mm:ss text".
 */
@Composable
fun TerminalLog(lines: List<String>, emptyText: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(TerminalColors.ScreenDeep)
            .border(1.dp, TerminalColors.Line, shape)
            .scanlines()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SelectionContainer {
            Text(
                text = if (lines.isEmpty()) AnnotatedString(emptyText) else logText(lines),
                color = if (lines.isEmpty()) TerminalColors.TextDim else TerminalColors.Text,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row {
            Text("$ ", color = TerminalColors.TextFaint, style = MaterialTheme.typography.bodySmall)
            TerminalCursor(text = "█")
        }
    }
}

private fun logText(lines: List<String>): AnnotatedString = buildAnnotatedString {
    lines.forEachIndexed { index, line ->
        if (index > 0) append('\n')
        val time = line.take(TIME_CHARS)
        val rest = line.drop(TIME_CHARS)
        val tagEnd = rest.indexOf(':')
        withStyle(SpanStyle(color = TerminalColors.TextFaint)) { append(time) }
        if (tagEnd > 0) {
            withStyle(SpanStyle(color = TerminalColors.Phosphor)) { append(rest.take(tagEnd + 1)) }
            append(rest.drop(tagEnd + 1))
        } else {
            append(rest)
        }
    }
}

@Preview
@Composable
private fun TerminalPreview() {
    MandacaruTheme {
        Column(
            modifier = Modifier
                .background(TerminalColors.Screen)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TerminalTitle("radio") { StatusLed(TerminalColors.Phosphor, isPulsing = true) }
            TerminalPanel(title = "link", isLit = true) {
                TerminalField("name", "T-Echo c3d4")
                TerminalField("region", "JP")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TerminalButton("scan", onClick = {}, kind = TerminalButtonKind.SOLID)
                    TerminalButton("disconnect", onClick = {})
                    SignalBars(rssi = -70)
                }
                TerminalHint("a radio with no screen uses 123456")
                TerminalSwitchRow("This phone is an exit", "Keep it on with internet.", true, "preview", onChange = {})
            }
            TerminalLog(
                lines = listOf("12:00:01 Radio: connected", "12:00:09 Sender: part 1 of 2 reached the exit radio"),
                emptyText = "",
            )
        }
    }
}
