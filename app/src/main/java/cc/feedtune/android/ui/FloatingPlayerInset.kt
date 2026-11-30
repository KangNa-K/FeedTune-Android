package cc.feedtune.android.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

/** Scroll content can pass behind the capsule and still reveal its last item above it. */
internal val LocalFloatingPlayerInset = staticCompositionLocalOf { 0.dp }
