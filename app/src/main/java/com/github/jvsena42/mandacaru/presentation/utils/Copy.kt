package com.github.jvsena42.mandacaru.presentation.utils

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import com.github.jvsena42.mandacaru.R

/**
 * Copies text with a short vibration and a "Copied" note, so a tap on a copy button never
 * feels dead: Android before 13 shows nothing of its own when an app copies.
 */
@Composable
fun rememberCopy(): (String) -> Unit {
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    return remember(clipboard, haptic, context) {
        { text ->
            clipboard.setText(AnnotatedString(text))
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }
}
