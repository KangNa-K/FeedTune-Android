package cc.feedtune.android.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.core.*
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.settings.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Isolated content/settings: no network, real playback, or persisted settings writes. */
@RunWith(AndroidJUnit4::class)
class DarkThemeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val seed = Color(0xFFB94235)
    private val repository = ThemeRepository()
    private val playback = ThemePlayback()
    private val downloads = ThemeDownloads()

    @Test fun applicationOverridesUpdateBarsAndInheritedTextAgainstEitherSystemMode() {
        val state = ThemeState()
        setContent(state) { Text("主题默认文本") }
        for (systemDark in listOf(false, true)) for (mode in ThemeMode.entries) {
            compose.runOnIdle {
                state.systemDark = systemDark
                state.settings = state.settings.copy(theme = mode)
            }
            val dark = resolveDarkTheme(mode, systemDark)
            val colors = coverColorScheme(seed, dark)
            compose.waitForIdle()
            assertEquals(colors.onSurface, textColor("主题默认文本"))
            compose.runOnIdle {
                assertBars(compose.activity.window, dark)
                assertEquals(colors.surface.toArgb(), (compose.activity.window.decorView.background as ColorDrawable).color)
            }
        }
    }

    @Test fun dockAndFullPlayerResolveSystemAndExplicitModesIndependentlyOfApplication() {
        val state = ThemeState()
        var full by mutableStateOf(false)
        setContent(state) {
            val library by repository.library.collectAsState()
            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val controller = remember { LibraryUiController(repository, scope, snackbar) }
            Box(Modifier.fillMaxSize()) {
                if (full) FullPlayer(playback, downloads, library, emptySet(), controller, snackbar) { full = false }
                else Box(Modifier.width(320.dp).fillMaxHeight()) {
                    SidePlayer(playback, downloads, library, emptySet(), controller, onOpen = { full = true }, onQueue = {})
                }
            }
        }
        for (systemDark in listOf(false, true)) for (mode in ThemeMode.entries) {
            compose.runOnIdle {
                full = false
                state.systemDark = systemDark
                state.settings = state.settings.copy(theme = if (systemDark) ThemeMode.LIGHT else ThemeMode.DARK, playerTheme = mode)
            }
            val dark = resolveDarkTheme(mode, systemDark)
            assertSurface("side_player", sidePlayerColorScheme(seed, dark).surface)
            compose.runOnIdle { full = true }
            assertSurface("full_player", cirrusFullPlayerColorScheme(seed, dark).primaryContainer)
            compose.runOnIdle { assertBars(compose.activity.window, !systemDark) }
        }
    }

    @Test fun miniSideAndChannelUseCoverColorsHomeCardUsesAppSurface() {
        val state = ThemeState()
        var stage by mutableStateOf(0)
        var artwork by mutableStateOf<String?>(null)
        val fixtureColors = listOf(Color(0xFFE65451), Color(0xFF2060D0), Color(0xFF777777))
        val fixtures = fixtureColors.mapIndexed { index, color ->
            val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(color.toArgb()) }
            val file = java.io.File(compose.activity.cacheDir, "cover-palette-$index.png")
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            file.toURI().toString() to extractCoverTheme(bitmap).seed
        }
        val appSeed = Color(state.settings.seedColor.toInt())
        setContent(state) {
            val library by repository.library.collectAsState()
            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val controller = remember { LibraryUiController(repository, scope, snackbar) }
            Box(Modifier.fillMaxSize()) {
                when (stage) {
                    0 -> MiniPlayer(playback, onOpen = {}, onQueue = {})
                    1 -> Box(Modifier.width(320.dp).fillMaxHeight()) {
                        SidePlayer(playback, downloads, library, emptySet(), controller, {}, {})
                    }
                    2 -> Box(Modifier.width(600.dp).fillMaxHeight()) {
                        FeedDetailScreen(
                            library.feeds.first().copy(artworkUrl = artwork), library.episodes, "", emptySet(),
                            playback, downloads, controller, null, null,
                        )
                    }
                    3 -> EpisodeRow(
                        library.episodes.first(), library.feeds.first().copy(artworkUrl = artwork),
                        false, downloads, controller, {}, {},
                        Modifier.width(400.dp).height(100.dp).testTag("home_update_card"),
                        compact = true, shape = LibraryShapes.Card, homeCard = true,
                    )
                }
            }
        }
        try {
            for ((index, fixture) in fixtures.withIndex()) for (dark in listOf(false, true)) {
                val (url, seed) = fixture
                val colors = coverPlayerColorScheme(seed, dark)
                compose.runOnIdle {
                    stage = 0
                    artwork = url
                    playback.state.value = playback.state.value.copy(artworkUrl = url)
                    state.settings = state.settings.copy(
                        theme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
                        playerTheme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
                    )
                }
                compose.waitUntil(15_000) { PlayerCoverTheme.seed == seed }
                for ((surface, tag) in listOf("mini_player_bar", "side_player", "feed_detail_card", "home_update_card").withIndex()) {
                    compose.runOnIdle { stage = surface }
                    val expectedSurface = if (surface == 3) {
                        coverColorScheme(appSeed, dark).surfaceContainerLow
                    } else colors.primaryContainer
                    assertSurface(tag, expectedSurface)
                    if (surface == 3) {
                        assertReadable("主题测试当前集", expectedSurface)
                        assertReadable("主题测试订阅", expectedSurface)
                    }
                    if (index == 0) {
                        val output = java.io.File(compose.activity.getExternalFilesDir(null), "cover-palette-$surface-${if (dark) "dark" else "light"}.png")
                        output.outputStream().use {
                            compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                    }
                }
            }
            // Browsing another channel must not recolor the currently playing cover.
            compose.runOnIdle {
                stage = 0
                playback.state.value = playback.state.value.copy(artworkUrl = fixtures[0].first)
            }
            compose.waitUntil(15_000) { PlayerCoverTheme.seed == fixtures[0].second }
            compose.runOnIdle { stage = 2; artwork = fixtures[1].first }
            assertSurface("feed_detail_card", coverPlayerColorScheme(fixtures[1].second, true).primaryContainer)
            compose.runOnIdle { assertEquals(fixtures[0].second, PlayerCoverTheme.seed) }
            compose.runOnIdle { stage = 3 }
            assertSurface("home_update_card", coverColorScheme(appSeed, true).surfaceContainerLow)
            compose.runOnIdle { assertEquals(fixtures[0].second, PlayerCoverTheme.seed) }
        } finally {
            fixtures.forEach { (url, _) -> java.io.File(java.net.URI(url)).delete() }
        }
    }

    @Test fun miniPlayerGeometryDoesNotFollowSystemFontScale() {
        val state = ThemeState()
        var fontScale by mutableStateOf(1f)
        setContent(state) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MiniPlayer(playback, Modifier.fillMaxWidth(), onOpen = {}, onQueue = {})
            }
        }

        val normal = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { fontScale = 2f }
        val enlargedSystemText = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertEquals(normal.width, enlargedSystemText.width, 1f)
        assertEquals(normal.height, enlargedSystemText.height, 1f)
    }

    @Test fun actualPlayerOpenCloseAndMiniRecreationKeepApplicationCardColors() {
        val state = ThemeState().apply {
            settings = settings.copy(theme = ThemeMode.LIGHT, seedSource = SeedSource.COVER)
        }
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2060D0.toInt()) }
        val seed = extractCoverTheme(bitmap).seed
        val file = java.io.File.createTempFile("player-navigation-cover-", ".png", compose.activity.cacheDir)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        playback.state.value = playback.state.value.copy(artworkUrl = file.toURI().toString())
        var shown by mutableStateOf(false)
        var route by mutableStateOf(0)
        val frames = java.util.concurrent.CopyOnWriteArrayList<Color>()
        setContent(state) {
            val playerShown = shown
            val routeKey = route
            val card = MaterialTheme.colorScheme.primaryContainer
            SideEffect { frames += card }
            val library by repository.library.collectAsState()
            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val controller = remember { LibraryUiController(repository, scope, snackbar) }
            Box(Modifier.fillMaxSize().background(card).testTag("theme_transition_background")) {
                key(routeKey) { MiniPlayer(playback, active = !playerShown, onOpen = { shown = true }, onQueue = {}) }
                if (playerShown) FullPlayer(playback, downloads, library, emptySet(), controller, snackbar) { shown = false }
            }
        }
        try {
            compose.waitUntil(15_000) { PlayerCoverTheme.seed == seed }
            compose.waitForIdle()
            val expected = coverColorScheme(seed, dark = false).primaryContainer
            compose.runOnIdle { frames.clear(); shown = true }
            compose.onNodeWithTag("full_player").assertIsDisplayed()
            compose.onNodeWithTag("cirrus_player").assertIsDisplayed()
            compose.runOnIdle { assertTrue("Opening the player changed card colors: $frames", frames.all { it == expected }) }
            val screenshot = java.io.File(compose.activity.getExternalFilesDir(null), "palette-navigation-material.png")
            screenshot.outputStream().use {
                compose.onNodeWithTag("full_player").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.runOnIdle { frames.clear() }
            compose.onNodeWithContentDescription("收起播放器").performClick()
            compose.waitUntil(5_000) { !shown }
            compose.runOnIdle { assertTrue("Closing the player changed card colors: $frames", frames.all { it == expected }) }
            compose.runOnIdle { frames.clear(); route++ }
            compose.waitForIdle()
            compose.runOnIdle {
                assertTrue("Recreated cards must produce a frame", frames.isNotEmpty())
                assertTrue("Recreating the mini player changed card colors: $frames", frames.all { it == expected })
            }
        } finally {
            file.delete()
        }
    }

    @Test fun playerDialogBarsFollowPlayerAndLeaveHostThemeAfterDismissal() {
        val state = ThemeState()
        var shown by mutableStateOf(true)
        var dark by mutableStateOf(false)
        var dialogWindow: Window? = null
        setContent(state) {
            Text("应用背景")
            if (shown) Dialog(onDismissRequest = { shown = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                val view = LocalView.current
                val window = (view.parent as DialogWindowProvider).window
                SideEffect { dialogWindow = window }
                PlayerSystemBars(dark)
                Surface(Modifier.fillMaxSize()) { Text("播放器窗口") }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertNotNull(dialogWindow)
            assertBars(dialogWindow!!, false)
            assertBars(compose.activity.window, true)
            assertEquals(android.graphics.Color.TRANSPARENT, (dialogWindow!!.decorView.background as ColorDrawable).color)
            dark = true
            state.settings = state.settings.copy(theme = ThemeMode.LIGHT)
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertBars(dialogWindow!!, true)
            assertBars(compose.activity.window, false)
            shown = false
        }
        compose.waitForIdle()
        compose.runOnIdle { assertBars(compose.activity.window, false) }
    }

    @Test fun queueLyricsAndSpeedDialogRetainReadableTextInLightAndDarkPlayers() {
        val state = ThemeState()
        var stage by mutableStateOf(0)
        setContent(state) {
            val library by repository.library.collectAsState()
            val playbackState by playback.state.collectAsState()
            val colors = coverColorScheme(seed, playerDarkTheme(state.settings.playerTheme), expressive = true)
            val snackbar = remember { SnackbarHostState() }
            val backgroundFocus = remember { FocusRequester() }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) {
                    when (stage) {
                        0 -> Box(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize().focusRequester(backgroundFocus).focusGroup()) { Text("队列背景", Modifier.focusable()) }
                            PlayerQueueOverlay(true, playback, library, {}, backgroundFocus)
                        }
                        1 -> PlayerTextPanel(playbackState, playback, library.episodes.first(), snackbar, Modifier.fillMaxSize(), showTools = false)
                        2 -> PlayerSpeedDialog(1f, {}, {})
                    }
                }
            }
        }
        for (dark in listOf(false, true)) {
            val colors = coverColorScheme(seed, dark, expressive = true)
            compose.runOnIdle {
                state.settings = state.settings.copy(playerTheme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
                stage = 0
            }
            compose.onNodeWithTag("player_queue_panel").assertIsDisplayed()
            assertReadable("当前单集", colors.secondaryContainer)
            assertReadable("主题测试下一集", colors.surfaceContainerLow)
            compose.runOnIdle { stage = 1 }
            compose.onNodeWithTag("player_timed_text").assertIsDisplayed()
            assertReadable("下一句文本", colors.surface)
            assertReadable("下一句翻译", colors.surface)
            assertReadable("next line", colors.surface)
            compose.runOnIdle { stage = 2 }
            assertReadable("播放速度", colors.surfaceContainerHigh)
            assertReadable("0.5 倍", colors.surfaceContainerHigh)
        }
    }

    private fun setContent(state: ThemeState, content: @Composable () -> Unit) {
        val settingsRepository = (compose.activity.application as cc.feedtune.android.FeedTuneApplication).settings
        compose.setContent {
            val current = LocalConfiguration.current
            val configuration = remember(current, state.systemDark) {
                Configuration(current).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (state.systemDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
            }
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalAppSettings provides state.settings,
                LocalSettingsRepository provides settingsRepository,
                LocalContentRepository provides repository,
            ) { FeedTuneTheme(content) }
        }
    }

    private fun assertSurface(tag: String, expected: Color) {
        compose.waitForIdle()
        val pixels = compose.onNodeWithTag(tag).assertIsDisplayed().captureToImage().toPixelMap()
        // Sample the blank side gutter, away from controls and system-bar/camera pixels.
        val actual = pixels[min(4, pixels.width - 1), pixels.height / 2]
        assertTrue("$tag expected=$expected actual=$actual", abs(expected.red - actual.red) < .015f && abs(expected.green - actual.green) < .015f && abs(expected.blue - actual.blue) < .015f)
    }

    @Suppress("DEPRECATION")
    private fun assertBars(window: Window, dark: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        assertEquals("Status bar icon contrast", !dark, controller.isAppearanceLightStatusBars)
        assertEquals("Navigation bar icon contrast", !dark, controller.isAppearanceLightNavigationBars)
        assertEquals(android.graphics.Color.TRANSPARENT, window.statusBarColor)
        assertEquals(android.graphics.Color.TRANSPARENT, window.navigationBarColor)
        if (Build.VERSION.SDK_INT >= 29) {
            assertEquals(false, window.isStatusBarContrastEnforced)
            assertEquals(false, window.isNavigationBarContrastEnforced)
        }
    }

    private fun textColor(text: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style.color
    }

    private fun assertReadable(text: String, background: Color) {
        compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        val foreground = textColor(text)
        assertEquals("$text uses an opaque semantic foreground", 1f, foreground.alpha, .001f)
        val a = foreground.luminance()
        val b = background.luminance()
        val contrast = (max(a, b) + .05f) / (min(a, b) + .05f)
        assertTrue("$text contrast=$contrast", contrast >= 4.5f)
    }
}

private class ThemeState {
    var systemDark by mutableStateOf(false)
    var settings by mutableStateOf(AppSettings(
        theme = ThemeMode.DARK, playerTheme = ThemeMode.SYSTEM, seedSource = SeedSource.FIXED,
        useMiSans = false, reducedMotion = true,
    ))
}

private class ThemeRepository : LibraryRepository, cc.feedtune.android.core.LocalContentRepository {
    private val episode = Episode("theme-current", "theme-feed", "theme-current", "主题测试当前集", "https://example.invalid/current")
    override val library = MutableStateFlow(LibrarySnapshot(
        feeds = listOf(Feed("theme-feed", "https://example.invalid/feed", "主题测试订阅")),
        episodes = listOf(episode, episode.copy(id = "theme-next", guid = "theme-next", title = "主题测试下一集")),
    ))
    override val features = MutableStateFlow(LocalFeatures(documents = mapOf(episode.id to EpisodeDocument(
        episode.id, cues = listOf(
            TextCue("当前句文本", 0, 5_000),
            TextCue("下一句文本", 5_000, 10_000, translation = "下一句翻译", romanization = "next line"),
        ),
    ))))
    override suspend fun importFeed(url: String, mode: PlaybackMode) = error("Not used by theme tests")
    override suspend fun refreshFeed(feedId: String) = Unit
    override suspend fun deleteFeed(feedId: String) = Unit
    override suspend fun setFavorite(episodeId: String, favorite: Boolean) = Unit
    override suspend fun saveProgress(episodeId: String, positionMs: Long, durationMs: Long) = Unit
    override suspend fun setPlayed(episodeId: String, played: Boolean) = Unit
    override suspend fun setDownloadedFile(episodeId: String, path: String?) = Unit
    override suspend fun createPlaylist(title: String, mode: PlaybackMode) = error("Not used by theme tests")
    override suspend fun renamePlaylist(id: String, title: String) = Unit
    override suspend fun deletePlaylist(id: String) = Unit
    override suspend fun setPlaylistItems(id: String, episodeIds: List<String>) = Unit
    override suspend fun recordListening(episodeId: String, mode: PlaybackMode, startedAt: Long, listenedMs: Long) = Unit
    override suspend fun clearListening() = Unit
    override suspend fun importDocument(episodeId: String, filename: String, content: String) = Unit
    override suspend fun loadPublisherDocument(episodeId: String) = Unit
    override suspend fun clearPublisherDocuments() = Unit
    override suspend fun setDocumentOffset(episodeId: String, offsetMs: Long) = Unit
    override suspend fun saveSearch(query: String) = Unit
    override suspend fun clearSearches() = Unit
}

private class ThemePlayback : PlaybackActions {
    override val state = MutableStateFlow(PlayerSnapshot(episodeId = "theme-current", title = "主题测试当前集", queueIds = listOf("theme-current", "theme-next"), positionMs = 1_000, durationMs = 10_000))
    override fun play(episode: Episode, source: List<Episode>) = Unit
    override fun toggle() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun enqueue(episode: Episode) = Unit
    override fun removeFromQueue(index: Int) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSleepTimer(minutes: Int?) = Unit
    override fun clearError() = Unit
}

private class ThemeDownloads : DownloadActions {
    override val downloads = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    override fun download(episode: Episode) = Unit
    override fun pause(episodeId: String) = Unit
    override fun remove(episodeId: String) = Unit
}
