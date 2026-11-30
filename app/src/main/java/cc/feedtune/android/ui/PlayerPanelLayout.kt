package cc.feedtune.android.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val PlayerPanelGap = LibraryShapes.CardGap
internal val PlayerPanelOuterInset = 8.dp
internal val PlayerPanelVerticalInset = LibraryShapes.PageInset * 2

internal fun librarySidebarWidth(windowWidth: Dp, expanded: Boolean): Dp = when {
    windowWidth < 600.dp -> 0.dp
    windowWidth >= 840.dp && expanded -> 216.dp
    else -> 80.dp
}

/** Queue and docked player share their width and window insets on every viewport. */
internal fun playerPanelWidth(windowWidth: Dp, sidebarExpanded: Boolean, sidebarWidthOverride: Dp? = null): Dp {
    val availableWidth = windowWidth - (sidebarWidthOverride ?: librarySidebarWidth(windowWidth, sidebarExpanded))
    val preferredWidth = if (windowWidth < 600.dp) 360.dp
        else (availableWidth * .27f).coerceIn(300.dp, 340.dp)
    return preferredWidth
        .coerceAtMost((windowWidth - PlayerPanelOuterInset * 2 - 16.dp).coerceAtLeast(0.dp))
}
