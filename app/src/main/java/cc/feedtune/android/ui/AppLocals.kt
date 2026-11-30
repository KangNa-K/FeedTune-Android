package cc.feedtune.android.ui

import androidx.compose.runtime.staticCompositionLocalOf
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SettingsRepository

internal val LocalAppSettings = staticCompositionLocalOf { AppSettings() }
internal val LocalSettingsRepository = staticCompositionLocalOf<SettingsRepository> { error("Settings not provided") }
internal val LocalContentRepository = staticCompositionLocalOf<LocalContentRepository> { error("Local content not provided") }
