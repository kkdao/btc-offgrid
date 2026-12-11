package com.github.jvsena42.mandacaru.presentation.utils

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * A short vibration each time [key] turns into a new value that isn't null: a QR read, a
 * transaction built, the exit's answer. Not when the screen first shows, so coming back to a
 * screen or turning the phone doesn't buzz. LongPress is used as every Android version has it.
 */
@Composable
fun VibrateOnNew(key: Any?) {
    val haptic = LocalHapticFeedback.current
    var seen by remember { mutableStateOf(key) }
    LaunchedEffect(key) {
        if (key != null && key != seen) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        seen = key
    }
}
