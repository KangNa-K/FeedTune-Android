package cc.feedtune.android.ui

import android.annotation.SuppressLint
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.settings.ThemeMode

@Composable
internal fun playerDarkTheme(mode: ThemeMode): Boolean = resolveDarkTheme(mode, isSystemInDarkTheme())

/** App and player settings both resolve SYSTEM against the device, independently. */
internal fun resolveDarkTheme(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
@SuppressLint("DiscouragedApi") // The optional local font may be absent at build time.
internal fun miSansFontResource(): Int {
    val context = LocalContext.current
    return remember(context) {
        context.resources.getIdentifier("misans_variable", "font", context.packageName)
    }
}

private fun miSansFontFamily(resource: Int) = FontFamily(
    Font(resource, weight = FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(resource, weight = FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(resource, weight = FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(resource, weight = FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)

private fun expressiveTypography(family: FontFamily): Typography {
    val base = Typography()
    return base.copy(
        displayLarge = base.displayLarge.copy(fontFamily = family), displayMedium = base.displayMedium.copy(fontFamily = family), displaySmall = base.displaySmall.copy(fontFamily = family),
        headlineLarge = base.headlineLarge.copy(fontFamily = family, fontWeight = FontWeight.SemiBold),
        headlineMedium = base.headlineMedium.copy(fontFamily = family, fontWeight = FontWeight.SemiBold), headlineSmall = base.headlineSmall.copy(fontFamily = family),
        titleLarge = base.titleLarge.copy(fontFamily = family, fontWeight = FontWeight.SemiBold), titleMedium = base.titleMedium.copy(fontFamily = family, fontWeight = FontWeight.SemiBold), titleSmall = base.titleSmall.copy(fontFamily = family),
        bodyLarge = base.bodyLarge.copy(fontFamily = family), bodyMedium = base.bodyMedium.copy(fontFamily = family), bodySmall = base.bodySmall.copy(fontFamily = family),
        labelLarge = base.labelLarge.copy(fontFamily = family), labelMedium = base.labelMedium.copy(fontFamily = family), labelSmall = base.labelSmall.copy(fontFamily = family),
    )
}

@Composable
internal fun FeedTuneTheme(content: @Composable () -> Unit) {
    val settings = LocalAppSettings.current
    val dark = playerDarkTheme(settings.theme)
    val context = LocalContext.current
    val seed = when (settings.seedSource) {
        SeedSource.COVER -> PlayerCoverTheme.seed
        SeedSource.SYSTEM -> Color(0xFFB94235)
        SeedSource.FIXED -> Color(settings.seedColor.toInt())
    }
    val colors = when {
        settings.seedSource == SeedSource.SYSTEM && Build.VERSION.SDK_INT >= 31 ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        else -> remember(seed, dark) { coverColorScheme(seed, dark) }
    }
    val fontResource = miSansFontResource()
    val typography = remember(settings.useMiSans, fontResource) {
        val family = if (settings.useMiSans && fontResource != 0) miSansFontFamily(fontResource) else FontFamily.SansSerif
        expressiveTypography(family)
    }
    ThemeSystemBars(dark, colors.surface)
    MaterialTheme(colorScheme = colors, typography = typography) {
        // The sidebar and transparent surfaces also need an inherited foreground.
        CompositionLocalProvider(LocalContentColor provides colors.onSurface, content = content)
    }
}
