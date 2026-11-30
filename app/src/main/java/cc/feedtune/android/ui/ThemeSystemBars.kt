package cc.feedtune.android.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/** Each window owns its bars: the library must not overwrite the full player's choice. */
@Composable
@Suppress("DEPRECATION")
internal fun ThemeSystemBars(dark: Boolean, background: Color) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val activity = remember(view) { view.context.componentActivity() }
    val dialogWindow = (view.parent as? DialogWindowProvider)?.window
    val window = dialogWindow ?: activity?.window ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    val style = remember(dark) {
        if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
    }
    val windowBackground = remember(background) { ColorDrawable(background.toArgb()) }
    DisposableEffect(window, controller) {
        val previousStatus = controller.isAppearanceLightStatusBars
        val previousNavigation = controller.isAppearanceLightNavigationBars
        val previousStatusColor = window.statusBarColor
        val previousNavigationColor = window.navigationBarColor
        val previousDivider = if (Build.VERSION.SDK_INT >= 28) window.navigationBarDividerColor else null
        val previousStatusContrast = if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null
        val previousNavigationContrast = if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced else null
        val previousBackground = window.decorView.background
        onDispose {
            controller.isAppearanceLightStatusBars = previousStatus
            controller.isAppearanceLightNavigationBars = previousNavigation
            window.statusBarColor = previousStatusColor
            window.navigationBarColor = previousNavigationColor
            if (Build.VERSION.SDK_INT >= 28 && previousDivider != null) window.navigationBarDividerColor = previousDivider
            if (Build.VERSION.SDK_INT >= 29) {
                if (previousStatusContrast != null) window.isStatusBarContrastEnforced = previousStatusContrast
                if (previousNavigationContrast != null) window.isNavigationBarContrastEnforced = previousNavigationContrast
            }
            window.setBackgroundDrawable(previousBackground)
        }
    }
    SideEffect {
        if (dialogWindow == null && activity != null) {
            // Explicit styles also cover manual app overrides of the system's day/night mode.
            activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 28) window.navigationBarDividerColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        window.setBackgroundDrawable(windowBackground)
    }
}

private tailrec fun Context.componentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> if (baseContext === this) null else baseContext.componentActivity()
    else -> null
}
