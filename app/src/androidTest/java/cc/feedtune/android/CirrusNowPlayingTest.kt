package cc.feedtune.android

import android.animation.ValueAnimator
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.core.SleepTimerKind
import cc.feedtune.android.playback.PlaybackService
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.settings.ThemeMode
import cc.feedtune.android.ui.CirrusFlightProgressKey
import cc.feedtune.android.ui.CirrusFlightStateKey
import cc.feedtune.android.ui.CirrusPlayerLayout
import cc.feedtune.android.ui.FeedTuneTheme
import cc.feedtune.android.ui.LibraryUiController
import cc.feedtune.android.ui.LocalAppSettings
import cc.feedtune.android.ui.LocalContentRepository
import cc.feedtune.android.ui.LocalMotionPolicy
import cc.feedtune.android.ui.MotionPolicy
import cc.feedtune.android.ui.PlayerTextPanel
import cc.feedtune.android.ui.SideTextPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Material/Cirrus acceptance tests against the real repository, HTTP audio and MediaSession.
 * Run the entire class once at >=900dp and once at <900dp;
 * every test executes a responsive branch, without assumptions or viewport mutation.
 * Screenshots: -e outputPrefix cirrus-now-playing -e viewport wide (or narrow).
 * A relative outputPrefix is resolved inside the app's external files directory.
 */
@RunWith(AndroidJUnit4::class)
class CirrusNowPlayingTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: NowPlayingFixture
    private lateinit var originalSettings: AppSettings
    private var originalPlayback: PlayerSnapshot? = null
    private lateinit var episodes: List<Episode>

    @Before fun prepare() {
        originalSettings = runBlocking { app.settings.awaitLoaded() }
        originalPlayback = app.playback.state.value
        // Do not inherit a previous test's persistent choice of lyrics/cover view.
        val fresh = AppSettings(
            reducedMotion = true,
            playerLyricsShown = null,
            theme = ThemeMode.LIGHT,
            playerTheme = ThemeMode.LIGHT,
            seedSource = SeedSource.FIXED,
            dockPlayer = false,
            resumeOnStart = false,
        )
        app.settings.update { fresh }
        compose.waitUntil(10_000) { app.settings.settings.value == fresh }
        instrumentation.runOnMainSync {
            pausePlayback()
            app.playback.setShuffle(false)
            app.playback.setRepeatMode(0)
            app.playback.setSleepTimer(null)
        }
        fixture = NowPlayingFixture()
        runBlocking { app.repository.importFeed(fixture.feedUrl, PlaybackMode.MUSIC) }
        compose.waitUntil(15_000) {
            val feed = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == fixture.feedUrl }
            feed != null && app.repository.library.value.episodes.count { it.feedId == feed.id } == 3
        }
        val feed = app.repository.library.value.feeds.single { it.sourceUrl == fixture.feedUrl }
        episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            episodes.forEach { episode ->
                app.repository.importDocument(episode.id, "cirrus-now-playing.lrc", """
                    [00:00.00]${episode.title}，从这一刻开始
                    [00:16.00]Listen to the melody
                    [00:32.00]把日常的光收进旋律
                    [00:48.00]We will meet in the next song
                    [01:20.00]下一段声音正在路上
                """.trimIndent())
            }
        }
        compose.waitUntil(10_000) {
            episodes.all { app.repository.features.value.documents[it.id]?.cues?.size == 5 }
        }
    }

    @After fun cleanUp() {
        // Never ask Compose to become idle while a playing wave still requests frames.
        try {
            instrumentation.runOnMainSync {
                pausePlayback()
                originalPlayback?.let {
                    app.playback.setShuffle(it.shuffle)
                    app.playback.setRepeatMode(it.repeatMode)
                }
            }
            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.autoAdvance = true
            if (::fixture.isInitialized) {
                runBlocking {
                    app.repository.library.value.feeds.filter { it.sourceUrl == fixture.feedUrl }
                        .forEach { app.repository.deleteFeed(it.id) }
                }
                compose.waitUntil(10_000) {
                    app.repository.library.value.feeds.none { it.sourceUrl == fixture.feedUrl } &&
                        (!::episodes.isInitialized || app.playback.state.value.episodeId !in episodes.map { it.id })
                }
            }
        } finally {
            try {
                if (::originalSettings.isInitialized) {
                    app.settings.update { originalSettings }
                    compose.waitUntil(10_000) { app.settings.settings.value == originalSettings }
                    assertEquals(originalSettings, runBlocking { app.settings.awaitLoaded() })
                }
            } finally {
                if (::fixture.isInitialized) fixture.close()
            }
        }
    }

    @Test(timeout = 120_000)
    fun materialPageStartsResponsiveAndCapturesPlaybackThemes() {
        openPlayer()
        val wide = isWide()
        assertLyricsView(wide, wide)
        assertListeningGeometry(wide)
        assertNull("A first open must not persist the responsive default", app.settings.settings.value.playerLyricsShown)
        listOf("cirrus_lyrics_toggle", "open_queue", "wide_player_more").forEach {
            node(it).assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("cirrus_player_toolbar")))
        }
        node("cirrus_fullscreen").assertDoesNotExist()
        val toolbarTabs = listOf("cirrus_lyrics_toggle", "open_queue", "open_player_settings")
        toolbarTabs.forEach { node(it).assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("cirrus_toolbar_capsule"))) }
        val tabBounds = toolbarTabs.map(::layoutBounds)
        tabBounds.zipWithNext().forEach { (left, right) ->
            assertEquals("Toolbar segments keep their 2dp separators", px(2f), right.left - left.right, 1f)
            assertEquals("Toolbar segments share one width", tabBounds.first().width, right.width, 1f)
        }
        if (layoutBounds("cirrus_player").width >= px(600f)) {
            node("player_chapters_tab").assertDoesNotExist()
            node("player_description_tab").assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("cirrus_toolbar_capsule")))
        }
        node("open_player_settings").assertIsDisplayed()

        control("player_toggle").performClick()
        awaitPlayback { it.isPlaying && !it.isBuffering }
        val before = app.playback.state.value.positionMs
        awaitPlayback { it.positionMs > before + 500 }
        capture("01-light-playing")
        control("player_toggle").performClick()
        awaitPlayback { !it.isPlaying && !it.isBuffering }
        capture("01-light-paused")

        app.settings.update { it.copy(theme = ThemeMode.DARK, playerTheme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.playerTheme == ThemeMode.DARK }
        compose.waitForIdle()
        assertLyricsView(wide, wide)
        capture("01-dark-paused")
        control("player_toggle").performClick()
        awaitPlayback { it.isPlaying && !it.isBuffering }
        capture("01-dark-playing")
        control("player_toggle").performClick()
        awaitPlayback { !it.isPlaying }
    }

    @Test(timeout = 180_000)
    fun displaySettingsUpdateRenderedLyricsFromBothEntrancesAndSurviveRecreation() {
        openPlayer()
        if (!isWide()) node("cirrus_lyrics_toggle").performClick()
        assertEquals(40f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
        compose.onNodeWithContentDescription("收起播放器").performClick()
        node("navigation_settings").performClick()
        node("settings_category:歌词与文本").performScrollTo().performClick()
        setFontSlider("settings_lyric_size", 60f)
        compose.waitUntil(10_000) { app.settings.settings.value.playerLyricSize == 60f }
        setFontSlider("settings_text_size", 36f)
        compose.waitUntil(10_000) { app.settings.settings.value.textSize == 36f }
        capture("display-settings-main", viewportWide = compose.activity.resources.configuration.screenWidthDp >= 900)
        node("mini_player").performClick()
        assertEquals(60f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
        val saved = app.playback.state.value
        val settingsButton = layoutBounds("open_player_settings")
        val toolbar = layoutBounds("cirrus_player_toolbar")
        assertTrue("The settings button stays inside the toolbar", settingsButton.left >= toolbar.left && settingsButton.right <= toolbar.right)
        node("open_player_settings").assert(hasAnyAncestor(hasTestTag("cirrus_toolbar_capsule")))
        assertTrue("Settings is the third segment", settingsButton.left >= layoutBounds("open_queue").right && settingsButton.right <= layoutBounds("cirrus_toolbar_capsule").right)
        assertTrue("Settings and more do not overlap", settingsButton.right <= layoutBounds("wide_player_more").left)

        node("open_player_settings").performClick()
        node("cirrus_settings_panel").assertIsDisplayed()
        node("player_settings").performScrollToIndex(0)
        compose.onNode(hasText("播放页主题") and hasAnyAncestor(hasTestTag("player_settings"))).assertIsDisplayed()
        listOf("播放器样式", "播放器风格", "Material", "Flow", "流光", "背景", "模糊封面", "静态渐变", "纯色",
            "宽屏控制靠下", "宽屏自动隐藏").forEach { label ->
            compose.onAllNodes(hasText(label, substring = false) and hasAnyAncestor(hasTestTag("player_settings")),
                useUnmergedTree = true).assertCountEquals(0)
        }
        listOf("流光速度", "流动速度").forEach { label ->
            compose.onAllNodes(hasText(label, substring = true) and hasAnyAncestor(hasTestTag("player_settings")),
                useUnmergedTree = true).assertCountEquals(0)
        }
        setFontSlider("player_lyric_size", 20f)
        compose.waitUntil(10_000) { app.settings.settings.value.playerLyricSize == 20f }
        capture("display-settings-player-small")
        compose.onNodeWithContentDescription("关闭播放页设置").performClick()
        assertEquals(20f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)

        node("open_player_settings").performClick()
        setFontSlider("player_lyric_size", 72f)
        compose.waitUntil(10_000) { app.settings.settings.value.playerLyricSize == 72f }
        compose.activityRule.scenario.recreate()
        node("cirrus_settings_panel").assertIsDisplayed()
        assertEquals(72f, runBlocking { app.settings.awaitLoaded().playerLyricSize }, .01f)
        back()
        node("cirrus_settings_panel").assertDoesNotExist()
        assertEquals(72f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
        assertEquals(36f, app.settings.settings.value.textSize, .01f)
        assertEquals(saved.episodeId, app.playback.state.value.episodeId)
        assertEquals(saved.queueIds, app.playback.state.value.queueIds)
        assertFalse(app.playback.state.value.isPlaying)
        capture("display-settings-player-large")

        node("open_player_settings").performClick()
        clickScrim("cirrus_settings_dismiss")
        node("cirrus_settings_panel").assertDoesNotExist()
        compose.onNodeWithContentDescription("收起播放器").performClick()
        node("settings_lyric_size").performScrollTo().assertIsDisplayed()
        assertEquals(72f, node("settings_lyric_size").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, .01f)
        node("mini_player").performClick()
        val feed = app.repository.library.value.feeds.single { it.id == episodes[0].feedId }
        for (mode in PlaybackMode.entries) {
            runBlocking { app.repository.editFeed(feed.id, feed.customTitle, feed.customDescription, feed.customArtworkUrl, feed.sourceUrl, mode) }
            compose.waitUntil(10_000) { app.repository.library.value.feeds.single { it.id == feed.id }.mode == mode }
            val button = layoutBounds("open_player_settings")
            val header = layoutBounds("cirrus_player_toolbar")
            assertTrue("$mode settings stays inside the toolbar", button.left >= header.left && button.right <= header.right)
            node("open_player_settings").assert(hasAnyAncestor(hasTestTag("cirrus_toolbar_capsule")))
            assertTrue("$mode settings follows the queue segment", button.left >= layoutBounds("open_queue").right)
            assertTrue("$mode settings does not overlap the more button", button.right <= layoutBounds("wide_player_more").left)
            if (mode == PlaybackMode.PODCAST) {
                val directTabs = if (compose.activity.resources.configuration.screenWidthDp >= 600)
                    listOf("player_description_tab", "player_chapters_tab") else emptyList()
                (directTabs + listOf("cirrus_lyrics_toggle", "open_queue", "open_player_settings"))
                    .forEach { node(it).assert(hasAnyAncestor(hasTestTag("cirrus_toolbar_capsule"))) }
                if (directTabs.isEmpty()) {
                    node("wide_player_more").performClick()
                    listOf("player_description_tab", "player_chapters_tab").forEach { node(it).assertIsDisplayed() }
                    back()
                }
            }
            node("open_player_settings").assertIsDisplayed().performClick()
            node("cirrus_settings_panel").assertIsDisplayed()
            back()
            node("full_player").assertIsDisplayed()
            assertEquals(72f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
            if (mode == PlaybackMode.PODCAST) capture("display-settings-podcast-toolbar")
        }
    }

    @Test(timeout = 180_000)
    fun readerAndSidePreviewRespectFontChangesAboveTheirPreviousCaps() {
        openPlayer()
        val wide = isWide()
        compose.onNodeWithContentDescription("收起播放器").performClick()
        node("navigation_settings").performClick()
        node("settings_category:歌词与文本").performScrollTo().performClick()
        setFontSlider("settings_text_size", 40f)
        compose.waitUntil(10_000) { app.settings.settings.value.textSize == 40f }

        // Render the ordinary reader and real sidebar independently of the home
        // screen's responsive choice to show or hide a docked player.
        val application = app
        val document = checkNotNull(application.repository.features.value.documents[episodes[0].id])
        val playbackState = application.playback.state.value
        var sidePreview by mutableStateOf(false)
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                val settings by application.settings.settings.collectAsStateWithLifecycle()
                val snackbar = remember { SnackbarHostState() }
                CompositionLocalProvider(LocalContentRepository provides application.repository, LocalAppSettings provides settings,
                    LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = true)) {
                    FeedTuneTheme {
                        if (sidePreview) {
                            Box(Modifier.width(320.dp).fillMaxSize()) {
                                SideTextPreview(document, playbackState, application.playback, active = false)
                            }
                        } else {
                            PlayerTextPanel(playbackState, application.playback, episodes[0], snackbar,
                                Modifier.fillMaxSize(), active = false, showTools = false)
                        }
                    }
                }
            }
        }
        assertEquals(40f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
        application.settings.update { it.copy(textSize = 48f) }
        compose.waitUntil(10_000) { application.settings.settings.value.textSize == 48f }
        assertEquals(48f, firstCueLayout("player_text_cue:0").layoutInput.style.fontSize.value, .01f)
        assertEquals(40f, application.settings.settings.value.playerLyricSize, .01f)
        capture("display-settings-reader-large", wide)

        compose.runOnIdle { sidePreview = true }
        assertEquals(48f, firstCueLayout("side_text_preview").layoutInput.style.fontSize.value, .01f)
        application.settings.update { it.copy(textSize = 32f, textLineHeight = 2.2f) }
        compose.waitUntil(10_000) { application.settings.settings.value.textSize == 32f }
        val style = firstCueLayout("side_text_preview").layoutInput.style
        assertEquals(32f, style.fontSize.value, .01f)
        assertEquals(32f * 2.2f, style.lineHeight.value, .01f)
        capture("display-settings-side-preview", wide)
    }

    @Test(timeout = 180_000)
    fun toolbarTextButtonsTogglePanelsAndSwitchContentAcrossModes() {
        openPlayer()
        val wide = isWide()
        val directTabs = layoutBounds("cirrus_player").width >= px(600f)
        val feed = app.repository.library.value.feeds.single { it.id == episodes[0].feedId }
        for (mode in PlaybackMode.entries) {
            runBlocking {
                app.repository.editFeed(feed.id, feed.customTitle, feed.customDescription,
                    feed.customArtworkUrl, feed.sourceUrl, mode)
            }
            compose.waitUntil(10_000) { app.repository.library.value.feeds.single { it.id == feed.id }.mode == mode }
            val tabs = listOf("player_description_tab") +
                (if (mode == PlaybackMode.PODCAST) listOf("player_chapters_tab") else emptyList()) +
                "cirrus_lyrics_toggle"
            for (tag in tabs) {
                if (!directTabs && tag != "cirrus_lyrics_toggle") node("wide_player_more").performClick()
                node(tag).assertIsDisplayed().performClick()
                assertLyricsView(wide, shown = true)
                val content = when (tag) {
                    "player_description_tab" -> compose.onNodeWithText("关于这一集", substring = false)
                    "player_chapters_tab" -> node("player_chapters")
                    else -> node("player_timed_text")
                }
                content.assertIsDisplayed()
                if (directTabs || tag == "cirrus_lyrics_toggle") {
                    node(tag).assertIsSelected().performClick()
                    assertLyricsView(wide, shown = false)
                    node(tag).assertIsNotSelected()
                    compose.waitUntil(10_000) { app.settings.settings.value.playerLyricsShown == false }
                    if (mode == PlaybackMode.PODCAST && tag == "player_chapters_tab") {
                        capture("toolbar-chapters-hidden", wide)
                        compose.activityRule.scenario.recreate()
                        assertLyricsView(wide, shown = false)
                        node(tag).assertIsNotSelected()
                    }
                    node(tag).performClick()
                    assertLyricsView(wide, shown = true)
                    node(tag).assertIsSelected()
                    content.assertIsDisplayed()
                    compose.waitUntil(10_000) { app.settings.settings.value.playerLyricsShown == true }
                    if (mode == PlaybackMode.PODCAST) capture("toolbar-$tag-reopened", wide)
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun lyricsToggleReflowsLayoutAndSeeksImportedCues() {
        openPlayer()
        val wide = isWide()
        if (wide) {
            val splitCover = layoutBounds("wide_player_cover")
            node("cirrus_lyrics_toggle").performClick()
            assertLyricsView(wide = true, shown = false)
            val centered = layoutBounds("wide_player_cover")
            assertTrue("Hiding text moves the cover to the right", centered.center.x > splitCover.center.x + px(24f))
            assertEquals("Cover-only mode centers the listening column", layoutBounds("cirrus_player").center.x, centered.center.x, 1f)
            assertListeningGeometry(false)
            capture("02-cover-only")
            node("cirrus_lyrics_toggle").performClick()
            assertLyricsView(wide = true, shown = true)
            assertEquals("Returning to lyrics restores the column", splitCover.center.x, layoutBounds("wide_player_cover").center.x, 1f)
            assertListeningGeometry(true)
            capture("02-split-lyrics")
        } else {
            capture("02-cover-only")
            node("cirrus_lyrics_toggle").performClick()
            assertLyricsView(wide = false, shown = true)
            val pill = layoutBounds("cirrus_lyrics_pill")
            val viewport = layoutBounds("cirrus_player")
            assertEquals(px(72f), pill.height, 1f)
            assertEquals("Compact lyrics reserve the bottom tray", px(24f), viewport.bottom - pill.bottom, 1f)
            assertTrue("Lyrics finish above the tray", layoutBounds("wide_player_text").bottom <= pill.top)
            val toggle = layoutBounds("player_toggle")
            val seek = layoutBounds("player_seek")
            val next = layoutBounds("cirrus_pill_next")
            capture("02-lyrics-only")
            assertTrue("The compact tray orders play, seek and next: play=$toggle, seek=$seek, next=$next",
                toggle.right <= seek.left && seek.right <= next.left)
        }

        // Content selection belongs to the top toolbar or its narrow-screen overflow.
        val directTabs = layoutBounds("cirrus_player").width >= px(600f)
        if (!directTabs) node("wide_player_more").performClick()
        node("player_chapters_tab").assertDoesNotExist()
        val descriptionTab = node("player_description_tab").assertIsDisplayed()
        if (directTabs) descriptionTab.assert(hasAnyAncestor(hasTestTag("cirrus_player_toolbar")))
        descriptionTab.performClick()
        if (directTabs) node("player_description_tab").assertIsSelected()
        compose.onNodeWithText("关于这一集", substring = false).assertIsDisplayed()
        capture("02-toolbar-description")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("关于这一集", substring = false).assertIsDisplayed()
        if (directTabs) node("player_description_tab").assertIsSelected()
        node("cirrus_lyrics_toggle").performClick()
        node("player_timed_text").assertIsDisplayed()
        compose.onAllNodes(hasAnyAncestor(hasTestTag("wide_player_text")) and
            (hasTestTag("player_description_tab") or hasTestTag("player_chapters_tab") or hasTestTag("text_offset_plus")))
            .assertCountEquals(0)

        node("wide_player_more").performClick()
        node("text_import").assertDoesNotExist()
        node("text_load_publisher").assertDoesNotExist()
        compose.onAllNodes(hasText("文本来源 ·", substring = true)).assertCountEquals(0)
        capture("02-text-overflow")
        reveal(node("player_text_tools")).performClick()
        node("text_offset_plus").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { app.repository.features.value.documents[episodes[0].id]?.offsetMs == 100L }
        capture("02-time-calibration")
        compose.onNodeWithText("完成", substring = false).performClick()
        node("text_offset_plus").assertDoesNotExist()

        // Import was through the real repository; the UI click must reach MediaSession,
        // including the stored offset rather than merely changing the selected lyric.
        runBlocking { app.repository.setDocumentOffset(episodes[0].id, 1_250) }
        compose.waitUntil(10_000) { app.repository.features.value.documents[episodes[0].id]?.offsetMs == 1_250L }
        node("player_timed_text").performScrollToNode(hasTestTag("player_text_cue:2"))
        node("player_text_cue:2").assertIsDisplayed().performClick()
        awaitPlayback { !it.isPlaying && abs(it.positionMs - 33_250) <= 750 }
        capture("02-lyric-seek")

        if (wide) {
            transport("下一集").performClick()
        } else {
            // Exercise the actual compact controls, not the full-column controls
            // retained offscreen by an unfinished fade.
            pillControl("player_toggle").performClick()
            awaitPlayback { it.isPlaying }
            pillControl("player_toggle").performClick()
            awaitPlayback { !it.isPlaying }
            seekTo(.25f)
            pillControl("cirrus_pill_next").assertIsEnabled().performClick()
        }
        awaitPlayback { it.episodeId == episodes[1].id && it.durationMs > 0 && !it.isBuffering }
        assertEquals(episodes.map { it.id }, app.playback.state.value.queueIds)
        assertLyricsView(wide, true)
        node("player_timed_text").performScrollToNode(hasTestTag("player_text_cue:0"))
        compose.onNodeWithText("${episodes[1].title}，从这一刻开始", substring = false).assertIsDisplayed()
        capture("02-next-episode-lyrics")
        if (!wide) {
            node("cirrus_lyrics_toggle").performClick()
            assertLyricsView(wide = false, shown = false)
            assertListeningGeometry(false)
        }
    }

    @Test(timeout = 120_000)
    fun lyricsDelayControlsApplyPersistAndStayScopedToTrack() {
        openPlayer()
        val wide = isWide()
        if (!wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, true)
        if (!wide) awaitLyricsChoice(true)
        val first = episodes[0]
        val second = episodes[1]
        val originalDocument = app.repository.features.value.documents.getValue(first.id)

        fun assertDelay(episode: Episode, offsetMs: Long) {
            assertEquals("Delay controls belong to the current track", episode.id, app.playback.state.value.episodeId)
            compose.waitUntil(10_000) {
                app.repository.features.value.documents[episode.id]?.offsetMs == offsetMs
            }
            val value = "歌词延迟 ${if (offsetMs > 0) "+" else ""}$offsetMs ms"
            node("lyric_offset_controls").assertIsDisplayed()
                .assert(hasAnyAncestor(hasTestTag("wide_player_text")))
                .assert(hasAnyDescendant(hasText(value, substring = false)))
        }

        // These controls must already be visible on the lyrics page, without opening a menu.
        assertDelay(first, 0)
        node("text_offset_plus").assertDoesNotExist()
        node("player_text_tools").assertDoesNotExist()
        node("lyric_offset_minus").assertIsDisplayed().assertIsEnabled()
        node("lyric_offset_reset").assertIsDisplayed().assertIsNotEnabled()
        node("lyric_offset_plus").assertIsDisplayed().assertIsEnabled().performClick()
        assertDelay(first, 100)
        node("lyric_offset_reset").assertIsEnabled()

        // Inject a single burst without waiting for a repository save between taps.
        node("lyric_offset_plus").performTouchInput { repeat(12) { click() } }
        assertDelay(first, 1_300)
        node("lyric_offset_minus").performClick()
        assertDelay(first, 1_200)
        capture("12-lyrics-delay-adjusted", wide)

        val saved = app.playback.state.value
        compose.activityRule.scenario.recreate()
        assertLyricsView(wide, true)
        assertPlaybackRestored(saved)
        assertDelay(first, 1_200)

        // The UI-saved 1,200 ms exceeds the seek tolerance, so ignoring it cannot pass.
        node("player_timed_text").performScrollToNode(hasTestTag("player_text_cue:2"))
        node("player_text_cue:2").assertIsDisplayed().performClick()
        awaitPlayback { it.episodeId == first.id && !it.isPlaying && abs(it.positionMs - 33_200) <= 750 }

        if (wide) transport("下一集").performClick()
        else pillControl("cirrus_pill_next").assertIsEnabled().performClick()
        awaitPlayback { it.episodeId == second.id && it.durationMs > 0 && !it.isPlaying && !it.isBuffering }
        assertLyricsView(wide, true)
        assertDelay(second, 0)
        node("lyric_offset_reset").assertIsNotEnabled()
        node("lyric_offset_minus").performClick()
        assertDelay(second, -100)
        assertEquals(1_200L, app.repository.features.value.documents.getValue(first.id).offsetMs)

        // Compact lyrics expose next only; use the cover's actual previous control to return.
        if (!wide) {
            node("cirrus_lyrics_toggle").performClick()
            assertLyricsView(wide, false)
        }
        seekTo(0f) // Previous restarts the current track when it is beyond three seconds.
        transport("上一集").assertIsEnabled().performClick()
        awaitPlayback { it.episodeId == first.id && it.durationMs > 0 && !it.isPlaying && !it.isBuffering }
        if (!wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, true)
        assertDelay(first, 1_200)
        assertEquals(-100L, app.repository.features.value.documents.getValue(second.id).offsetMs)

        // A different source on the same track must not inherit the timed lyrics' calibration.
        val plainLyrics = "这是一段没有时间戳的歌词"
        runBlocking { app.repository.importDocument(first.id, "cirrus-delay-plain.txt", plainLyrics) }
        compose.waitUntil(10_000) {
            app.repository.features.value.documents[first.id]?.cues?.singleOrNull()
                ?.let { it.text == plainLyrics && it.startMs < 0 } == true
        }
        assertEquals(0L, app.repository.features.value.documents.getValue(first.id).offsetMs)
        node("player_timed_text").assertIsDisplayed()
        compose.onNodeWithText(plainLyrics, substring = false).assertIsDisplayed()
        listOf("lyric_offset_controls", "lyric_offset_minus", "lyric_offset_plus", "lyric_offset_reset")
            .forEach { node(it).assertDoesNotExist() }
        runBlocking {
            app.repository.importDocument(first.id, "cirrus-now-playing.lrc", checkNotNull(originalDocument.originalContent))
        }
        assertDelay(first, 1_200)

        node("lyric_offset_reset").assertIsDisplayed().assertIsEnabled().performClick()
        assertDelay(first, 0)
        node("lyric_offset_reset").assertIsNotEnabled()
        assertEquals("Resetting this track preserves the other track's delay",
            -100L, app.repository.features.value.documents.getValue(second.id).offsetMs)
        capture("12-lyrics-delay-reset", wide)
        node("player_timed_text").performScrollToNode(hasTestTag("player_text_cue:2"))
        node("player_text_cue:2").assertIsDisplayed().performClick()
        awaitPlayback { it.episodeId == first.id && !it.isPlaying && abs(it.positionMs - 32_000) <= 750 }
    }

    @Test(timeout = 120_000)
    fun transportActionsUpdateRealPlaybackAndLibraryState() {
        openPlayer()
        val wide = isWide()
        // The same listening controls are exercised in both responsive layouts.
        if (wide) node("wide_player").assertIsDisplayed() else node("wide_player").assertDoesNotExist()
        control("player_toggle").performClick()
        awaitPlayback { it.isPlaying }
        control("player_toggle").performClick()
        awaitPlayback { !it.isPlaying && !it.isBuffering }
        seekTo(.5f)

        control("player_shuffle").assertIsOff().performClick()
        awaitPlayback { it.shuffle }
        node("player_shuffle").assertIsOn()
        control("player_shuffle").performClick()
        awaitPlayback { !it.shuffle }
        node("player_shuffle").assertIsOff()

        listOf(2 to "列表循环", 1 to "单集循环", 0 to "不循环").forEach { (mode, label) ->
            control("player_repeat").performClick()
            awaitPlayback { it.repeatMode == mode }
            node("player_repeat").assertContentDescriptionEquals("循环方式：$label")
        }
        control("player_favorite").assertIsOff().performClick()
        awaitFavorite(episodes[0].id, true)
        node("player_favorite").assertIsOn().assertContentDescriptionEquals("取消收藏")
        control("player_favorite").performClick()
        awaitFavorite(episodes[0].id, false)
        node("player_favorite").assertIsOff()

        node("player_volume").assertDoesNotExist()
        val trayTags = listOf("player_shuffle", "player_repeat", "player_favorite", "player_speed", "player_sleep")
        trayTags.forEach { tag ->
            control(tag).assertIsEnabled().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        trayTags.zipWithNext().forEach { (left, right) ->
            assertTrue("$right follows $left", layoutBounds(left).right <= layoutBounds(right).left + px(1f))
        }
        control("player_speed").assertContentDescriptionEquals("播放速度").performClick()
        compose.onNodeWithText("播放设置", substring = false).assertIsDisplayed()
        capture("03-speed-dialog")
        compose.onNodeWithText("1.5 倍速", substring = false).performScrollTo().performClick()
        awaitPlayback { it.speed == 1.5f }
        compose.onNodeWithText("完成", substring = false).performClick()
        control("player_speed").assert(hasAnyDescendant(hasText("1.5×")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1.5 倍速"))

        control("player_sleep").assertContentDescriptionEquals("睡眠定时").performClick()
        compose.onNodeWithText("睡眠定时", substring = false).assertIsDisplayed()
        capture("03-sleep-dialog")
        compose.onNodeWithText("播完当前集后停止", substring = false).performClick()
        awaitPlayback { it.sleepTimer.kind == SleepTimerKind.END_CURRENT }
        control("player_sleep").assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, "播完当前集后停止"))
        capture("03-speed-sleep-active")
        compose.activityRule.scenario.recreate()
        node("full_player").assertIsDisplayed()
        control("player_speed").assert(hasAnyDescendant(hasText("1.5×")))
        control("player_sleep").assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, "播完当前集后停止")).performClick()
        compose.onNodeWithText("关闭定时", substring = false).performClick()
        awaitPlayback { it.sleepTimer.kind == SleepTimerKind.OFF }
        control("player_sleep").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未开启"))
        control("player_speed").performClick()
        compose.onNodeWithText("1 倍速", substring = false).performScrollTo().performClick()
        awaitPlayback { it.speed == 1f }
        compose.onNodeWithText("完成", substring = false).performClick()
        control("player_sleep")
        capture("03-speed-sleep-tray")

        val queue = app.playback.state.value.queueIds.toList()
        transport("下一集").assertIsEnabled().performClick()
        awaitPlayback { it.episodeId == episodes[1].id && it.durationMs > 0 && !it.isBuffering }
        assertEquals("Next preserves the real queue", queue, app.playback.state.value.queueIds)
        control("wide_player_heading")
        compose.onNode(
            hasText(episodes[1].title) and hasAnyAncestor(hasTestTag("wide_player_heading")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        seekTo(0f)
        transport("上一集").assertIsEnabled().performClick()
        awaitPlayback { it.episodeId == episodes[0].id }
        capture("03-transport-result")
    }

    @Test(timeout = 120_000)
    fun textViewKeepsSpeedAndSleepActionsAccessible() {
        openPlayer()
        val wide = isWide()
        if (!wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, true)
        val saved = app.playback.state.value

        fun openAction(menuTag: String, trayTag: String) {
            node("wide_player_more").performClick()
            if (menuTag == "player_menu_speed") capture("text-playback-menu")
            if (wide) {
                node("player_menu_speed").assertDoesNotExist()
                node("player_menu_sleep").assertDoesNotExist()
                back()
                control(trayTag).performClick()
            } else {
                reveal(node(menuTag)).performClick()
            }
        }

        openAction("player_menu_speed", "player_speed")
        compose.onNodeWithText("播放设置", substring = false).assertIsDisplayed()
        node("dialogue_enhancement").assertIsDisplayed()
        compose.onNodeWithText("1.25 倍速", substring = false).performScrollTo().performClick()
        awaitPlayback { it.speed == 1.25f }
        compose.onNodeWithText("完成", substring = false).performClick()
        assertLyricsView(wide, true)

        val directTabs = layoutBounds("cirrus_player").width >= px(600f)
        if (!directTabs) node("wide_player_more").performClick()
        node("player_description_tab").performClick()
        compose.onNodeWithText("关于这一集", substring = false).assertIsDisplayed()
        openAction("player_menu_sleep", "player_sleep")
        compose.onNodeWithText("播完当前集后停止", substring = false).performClick()
        awaitPlayback { it.sleepTimer.kind == SleepTimerKind.END_CURRENT }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("关于这一集", substring = false).assertIsDisplayed()
        openAction("player_menu_sleep", "player_sleep")
        compose.onNodeWithText("关闭定时", substring = false).performClick()
        awaitPlayback { it.sleepTimer.kind == SleepTimerKind.OFF }
        compose.onNodeWithText("关于这一集", substring = false).assertIsDisplayed()
        assertPlaybackRestored(saved)
        capture("text-playback-actions")

        // Returning to the cover restores the tray, so the menu needs no duplicates.
        node("cirrus_lyrics_toggle").performClick()
        node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, false)
        node("wide_player_more").performClick()
        node("player_menu_speed").assertDoesNotExist()
        node("player_menu_sleep").assertDoesNotExist()
        back()
        control("player_speed").assertIsDisplayed()
        control("player_sleep").assertIsDisplayed()
        instrumentation.runOnMainSync { app.playback.setSpeed(saved.speed) }
        awaitPlayback { it.speed == saved.speed }
    }

    @Test(timeout = 120_000)
    fun queueAndMenuFloatWithoutMovingPlayerAndDismissLocally() {
        openPlayer()
        val wide = isWide()
        val backgroundTags = listOf("cirrus_player", "wide_player_cover", "wide_player_heading", "wide_player_controls") +
            if (wide) listOf("wide_player_text") else emptyList()
        val background = backgroundTags.associateWith(::layoutBounds)
        val state = app.playback.state.value
        fun assertBackgroundUnchanged() {
            background.forEach { (tag, before) -> assertSameBounds("Floating panels keep $tag fixed", before, layoutBounds(tag)) }
            assertEquals(state.episodeId, app.playback.state.value.episodeId)
            assertEquals(state.queueIds, app.playback.state.value.queueIds)
            assertFalse(app.playback.state.value.isPlaying)
            node("full_player").assertIsDisplayed()
        }

        node("open_queue").performClick()
        assertFloatingPanel("player_queue_panel", "player_queue_overlay", wide)
        node("queue_current").assertIsDisplayed()
        assertBackgroundUnchanged()
        capture("04-queue")
        back()
        node("player_queue_panel").assertDoesNotExist()
        assertBackgroundUnchanged()
        node("open_queue").performClick()
        clickScrim("player_queue_dismiss")
        node("player_queue_panel").assertDoesNotExist()
        assertBackgroundUnchanged()

        node("wide_player_more").performClick()
        compose.onNodeWithText("睡眠定时", substring = false).assertDoesNotExist()
        compose.onNodeWithText("播放速度 · 1×", substring = false).assertDoesNotExist()
        node("player_match_lyrics").assertIsDisplayed()
        capture("04-menu")
        back()
        assertBackgroundUnchanged()
    }

    @Test(timeout = 120_000)
    fun playerMenuMarksPlayedAndOpensLyricsForCurrentSong() {
        openPlayer()
        node("open_player_settings").assertIsDisplayed()
        val before = app.playback.state.value
        val document = app.repository.features.value.documents[episodes[0].id]
        val playlists = app.repository.features.value.playlists
        node("wide_player_more").performClick()
        listOf("加入待播", "复制链接", "复制歌曲信息", "加入播放列表").forEach { label ->
            compose.onNodeWithText(label, substring = false).assertDoesNotExist()
        }
        node("player_match_transcript").assertDoesNotExist()
        reveal(node("player_mark_played")).assert(hasAnyDescendant(hasText("已播完", substring = false))).performClick()
        compose.waitUntil(10_000) {
            app.repository.library.value.episodes.single { it.id == episodes[0].id }.played
        }
        compose.onNodeWithText("已将「${episodes[0].title}」标记为已播完", substring = false).assertIsDisplayed()
        assertEquals("Marking played must preserve saved playlists", playlists, app.repository.features.value.playlists)
        assertPlaybackRestored(before)

        node("wide_player_more").performClick()
        node("player_match_lyrics").assertIsDisplayed().performClick()
        node("lyrics_search_query").assertTextContains(episodes[0].title)
        node("lyrics_search_apply").assertIsNotEnabled()
        compose.onNodeWithText("查找歌词与歌曲信息", substring = false).assertIsDisplayed()
        capture("04-match-lyrics")
        compose.onNodeWithText("取消", substring = false).performClick()
        node("lyrics_search_query").assertDoesNotExist()
        assertEquals("Cancelling preserves the existing lyrics", document, app.repository.features.value.documents[episodes[0].id])
        assertPlaybackRestored(before)
    }

    @Test(timeout = 120_000)
    fun markPlayedSurvivesOngoingPlaybackProgressSaves() {
        openPlayer()
        val target = episodes[0]
        control("player_toggle").performClick()
        awaitPlayback { it.isPlaying && !it.isBuffering }
        try {
            node("wide_player_more").performClick()
            reveal(node("player_mark_played")).performClick()
            compose.waitUntil(10_000) {
                app.repository.library.value.episodes.single { it.id == target.id }.played
            }
            val positionWhenMarked = app.playback.state.value.positionMs
            // Cross the service's five-second progress-save interval using actual decoded audio.
            // This deliberately fails if saveProgress overwrites an explicit played=true.
            awaitPlayback { it.isPlaying && it.positionMs >= positionWhenMarked + 7_000 }
            assertEquals(target.id, app.playback.state.value.episodeId)
            assertTrue("Explicitly marking played must survive ongoing progress saves",
                app.repository.library.value.episodes.single { it.id == target.id }.played)
        } finally {
            instrumentation.runOnMainSync { pausePlayback() }
            awaitPlayback { !it.isPlaying && !it.isBuffering }
        }
    }

    @Test fun transcriptMatchPinsEpisodeAndBlocksRepeatedClicks() {
        val harness = showMenuHarness()
        val completion = CompletableDeferred<Unit>()
        harness.repository.onMatch = { completion.await() }
        node("wide_player_more").performClick()
        node("player_match_transcript").assert(hasAnyDescendant(hasText("匹配逐字稿", substring = false))).performClick()
        compose.waitUntil(5_000) { harness.repository.transcriptRequests.size == 1 }
        node("player_match_transcript").assertDoesNotExist()

        node("wide_player_more").performClick()
        node("player_match_transcript").assertIsNotEnabled().assert(hasAnyDescendant(hasText("正在匹配逐字稿…", substring = false)))
            .performTouchInput { click() }
        compose.runOnIdle { harness.episode.value = episodes[1] }
        node("player_match_transcript").assertIsNotEnabled().performTouchInput { click() }
        assertEquals(listOf(episodes[0].id), harness.repository.transcriptRequests.toList())
        completion.complete(Unit)
        node("player_match_transcript").assertIsEnabled()
        back()
        compose.onNodeWithText("已匹配「${episodes[0].title}」的逐字稿", substring = false).assertIsDisplayed()
        assertEquals("A track change must not retarget the pending request", listOf(episodes[0].id), harness.repository.transcriptRequests.toList())
    }

    @Test fun transcriptMatchShowsRepositoryErrorAndCanRetry() {
        val harness = showMenuHarness()
        val reason = "HTTP 403：需要完成小宇宙验证（request-id: manual-123）"
        harness.repository.onMatch = { throw IllegalStateException(reason) }
        node("wide_player_more").performClick()
        node("player_match_transcript").performClick()
        compose.onNodeWithText("匹配逐字稿失败：$reason", substring = false).assertIsDisplayed()
        compose.runOnIdle {
            harness.snackbar.currentSnackbarData?.dismiss()
            harness.repository.onMatch = { }
        }
        node("wide_player_more").performClick()
        node("player_match_transcript").assertIsEnabled().performClick()
        compose.onNodeWithText("已匹配「${episodes[0].title}」的逐字稿", substring = false).assertIsDisplayed()
        assertEquals(listOf(episodes[0].id, episodes[0].id), harness.repository.transcriptRequests.toList())
    }

    @Test fun transcriptCancellationPropagatesWithoutFailureAndAllowsRetry() {
        val harness = showMenuHarness()
        harness.repository.onMatch = { throw CancellationException("取消逐字稿请求") }
        node("wide_player_more").performClick()
        node("player_match_transcript").performClick()
        compose.waitUntil(5_000) { harness.repository.transcriptJob?.isCompleted == true }
        assertTrue("Cancellation must escape the UI error handler", harness.repository.transcriptJob?.isCancelled == true)
        compose.runOnIdle {
            assertNull(harness.snackbar.currentSnackbarData)
            harness.repository.onMatch = { }
        }
        node("wide_player_more").performClick()
        node("player_match_transcript").assertIsEnabled().performClick()
        compose.onNodeWithText("已匹配「${episodes[0].title}」的逐字稿", substring = false).assertIsDisplayed()
    }

    @Test fun disposingPlayerCancelsPendingTranscriptRequest() {
        val harness = showMenuHarness()
        val pending = CompletableDeferred<Unit>()
        harness.repository.onMatch = { pending.await() }
        node("wide_player_more").performClick()
        node("player_match_transcript").performClick()
        compose.waitUntil(5_000) { harness.repository.transcriptRequests.size == 1 }
        compose.runOnIdle { harness.visible.value = false }
        compose.waitUntil(5_000) { harness.repository.transcriptJob?.isCancelled == true }
        compose.runOnIdle { assertNull(harness.snackbar.currentSnackbarData) }
        assertEquals(listOf(episodes[0].id), harness.repository.transcriptRequests.toList())
    }

    @Test fun transcriptMenuIsOnlyAvailableForPodcastEpisodes() {
        val harness = showMenuHarness()
        node("wide_player_more").performClick()
        for (mode in PlaybackMode.entries) {
            compose.runOnIdle { harness.feed.value = harness.feed.value?.copy(mode = mode) }
            node("text_import").assertDoesNotExist()
            node("text_load_publisher").assertDoesNotExist()
            compose.onAllNodes(hasText("文本来源 ·", substring = true)).assertCountEquals(0)
            node("cirrus_fullscreen_menu").assertDoesNotExist()
            compose.onNodeWithText("全屏", substring = false).assertDoesNotExist()
            compose.onNodeWithText("退出全屏", substring = false).assertDoesNotExist()
            if (mode == PlaybackMode.PODCAST) {
                node("player_match_transcript").assertIsDisplayed()
                node("player_chapters_tab").assertIsDisplayed()
                capture("podcast-match-menu")
            }
            else {
                node("player_match_transcript").assertDoesNotExist()
                node("player_chapters_tab").assertDoesNotExist()
            }
            if (mode == PlaybackMode.MUSIC) node("player_match_lyrics").assertIsDisplayed()
            else node("player_match_lyrics").assertDoesNotExist()
        }
        compose.runOnIdle {
            harness.feed.value = harness.feed.value?.copy(mode = PlaybackMode.PODCAST)
            harness.episode.value = null
        }
        node("player_match_transcript").assertDoesNotExist()
        node("player_mark_played").assertDoesNotExist()
        compose.runOnIdle { harness.feed.value = harness.feed.value?.copy(mode = PlaybackMode.MUSIC) }
        node("player_match_lyrics").assertDoesNotExist()
    }

    @Test fun markPlayedPinsEpisodeAndBlocksRepeatedClicksUntilSaved() {
        val harness = showMenuHarness()
        val completion = CompletableDeferred<Unit>()
        harness.repository.onPlayed = { _, _ -> completion.await() }
        node("wide_player_more").performClick()
        compose.onNodeWithText("加入播放列表", substring = false).assertDoesNotExist()
        reveal(node("player_mark_played")).performClick()
        compose.waitUntil(5_000) { harness.repository.playedRequests.size == 1 }
        node("wide_player_more").performClick()
        reveal(node("player_mark_played")).assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { harness.episode.value = episodes[1] }
        reveal(node("player_mark_played")).assertIsNotEnabled().performTouchInput { click() }
        assertEquals(listOf(episodes[0].id to true), harness.repository.playedRequests.toList())
        compose.runOnIdle { assertNull(harness.snackbar.currentSnackbarData) }
        completion.complete(Unit)
        compose.waitUntil(5_000) { harness.repository.library.value.episodes.single { it.id == episodes[0].id }.played }
        assertFalse(harness.repository.library.value.episodes.single { it.id == episodes[1].id }.played)
        // Dismiss the still-open menu so it cannot obscure the completion feedback.
        back()
        compose.onNodeWithText("已将「${episodes[0].title}」标记为已播完", substring = false).assertIsDisplayed()
    }

    @Test fun markPlayedReportsErrorsAndPropagatesCancellation() {
        val harness = showMenuHarness()
        harness.repository.onPlayed = { _, _ -> error("资料库只读，无法保存") }
        node("wide_player_more").performClick()
        reveal(node("player_mark_played")).performClick()
        compose.onNodeWithText("播放状态更新失败：资料库只读，无法保存", substring = false).assertIsDisplayed()
        assertFalse(harness.repository.library.value.episodes.single { it.id == episodes[0].id }.played)
        compose.runOnIdle {
            harness.snackbar.currentSnackbarData?.dismiss()
            harness.repository.onPlayed = { _, _ -> throw CancellationException("取消保存") }
        }
        node("wide_player_more").performClick()
        reveal(node("player_mark_played")).assertIsEnabled().performClick()
        compose.waitUntil(5_000) { harness.repository.playedRequests.size == 2 && harness.repository.playedJob?.isCompleted == true }
        assertTrue(harness.repository.playedJob?.isCancelled == true)
        compose.runOnIdle { assertNull(harness.snackbar.currentSnackbarData) }
        assertFalse(harness.repository.library.value.episodes.single { it.id == episodes[0].id }.played)
        node("wide_player_more").performClick()
        reveal(node("player_mark_played")).assertIsEnabled()
    }

    @Test(timeout = 120_000)
    fun recreationRestoresLyricsViewAndPlaybackState() {
        openPlayer()
        val wide = isWide()
        seekTo(.4f)
        control("player_shuffle").performClick()
        awaitPlayback { it.shuffle }
        control("player_repeat").performClick()
        awaitPlayback { it.repeatMode == 2 }
        control("player_favorite").performClick()
        awaitFavorite(episodes[0].id, true)
        // Save the opposite of the responsive default so recreation cannot pass
        // simply by rebuilding the initial wide/narrow layout.
        val savedLyrics = !wide
        node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, savedLyrics)
        awaitLyricsChoice(savedLyrics)
        val saved = app.playback.state.value
        capture("05-before-recreation")
        compose.activityRule.scenario.recreate()
        assertLyricsView(wide, savedLyrics)
        assertPlaybackRestored(saved)
        assertTrue(app.repository.library.value.episodes.single { it.id == episodes[0].id }.favorite)
        assertEquals(savedLyrics, app.settings.settings.value.playerLyricsShown)
        capture("05-after-recreation")

        // Closing destroys FullPlayer's rememberSaveable scope. Reopening proves
        // the preference was persisted as well as saved for activity recreation.
        compose.onNodeWithContentDescription("收起播放器").performClick()
        node("full_player").assertDoesNotExist()
        node("mini_player").performClick()
        assertLyricsView(wide, savedLyrics)
        assertPlaybackRestored(saved)
        node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, !savedLyrics)
        awaitLyricsChoice(!savedLyrics)
        compose.activityRule.scenario.recreate()
        assertLyricsView(wide, !savedLyrics)
        assertPlaybackRestored(saved)
        capture("05-recreated-opposite-view")
    }

    @Test(timeout = 120_000)
    fun animatedPressExpandsTransportAndReleaseRestoresWidth() {
        openPlayer()
        val wide = isWide()
        assertTrue("Enable the emulator's animator duration scale for real motion acceptance", ValueAnimator.areAnimatorsEnabled())
        app.settings.update { it.copy(reducedMotion = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.reducedMotion }
        compose.waitForIdle() // Playback is paused, so no continuous wave is scheduled.
        compose.mainClock.autoAdvance = false
        var fingerDown = false
        val play = node("player_toggle")
        try {
            if (wide) {
                val split = layoutBounds("wide_player_cover")
                node("cirrus_lyrics_toggle").performClick()
                compose.mainClock.advanceTimeBy(80)
                val middle = layoutBounds("wide_player_cover")
                assertTrue("The column has an actual intermediate horizontal position", middle.center.x > split.center.x + 1f)
                assertTrue("Controls stay below the moving cover", layoutBounds("wide_player_controls").top >= middle.bottom)
                capture("06-column-moving")
                compose.mainClock.advanceTimeBy(1_200)
                val end = layoutBounds("wide_player_cover")
                assertTrue("The captured frame precedes the final centered layout", middle.center.x < end.center.x - 1f)
                assertEquals(layoutBounds("cirrus_player").center.x, end.center.x, 1f)
            } else {
                node("cirrus_lyrics_pill").assertDoesNotExist()
                node("wide_player_cover").assertIsDisplayed()
                capture("06-compact-cover-rest")
            }
            control("player_toggle")
            compose.mainClock.advanceTimeBy(1_200)
            val rest = layoutBounds("player_toggle")
            val row = layoutBounds("wide_player_transport")
            val previousButton = transport("上一集")
            val nextButton = transport("下一集")
            val previous = previousButton.fetchSemanticsNode().boundsInRoot.width
            val next = nextButton.fetchSemanticsNode().boundsInRoot.width
            capture("06-motion-paused")
            // Keep the real pointer down across clock steps. performClick would
            // release before a measurable pressed-state frame was rendered.
            play.performTouchInput { down(center) }
            fingerDown = true
            compose.mainClock.advanceTimeBy(80)
            val pressed = layoutBounds("player_toggle")
            assertTrue("Pressing grows the actual measured play button", pressed.width > rest.width + 1f)
            assertEquals("The group borrows width without moving its outside edges", row.width, layoutBounds("wide_player_transport").width, 1f)
            assertTrue("The previous neighbour lends width", previousButton.fetchSemanticsNode().boundsInRoot.width < previous)
            assertTrue("The next neighbour lends width", nextButton.fetchSemanticsNode().boundsInRoot.width < next)
            assertFalse("A down event alone must not toggle playback", app.playback.state.value.isPlaying)
            capture("06-press-down")

            play.performTouchInput { up() }
            fingerDown = false
            awaitPlayback { it.isPlaying && !it.isBuffering }
            compose.mainClock.advanceTimeBy(80)
            val returning = layoutBounds("player_toggle")
            assertTrue("Release springs back toward the natural width", abs(returning.width - rest.width) < abs(pressed.width - rest.width))
            capture("06-release-middle")
            compose.mainClock.advanceTimeBy(1_200)
            assertEquals("The released button returns to its natural width", rest.width, layoutBounds("player_toggle").width, 1f)
            capture("06-motion-playing") // Cover scale/corners can be compared with motion-paused.
            play.performClick()
            awaitPlayback { !it.isPlaying && !it.isBuffering }
            compose.mainClock.advanceTimeBy(80)
            capture("06-cover-pause-middle")
            compose.mainClock.advanceTimeBy(1_200)
            capture("06-cover-paused-settled")

            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.advanceTimeBy(300)
            val reduced = layoutBounds("player_toggle").width
            play.performTouchInput { down(center) }
            fingerDown = true
            compose.mainClock.advanceTimeBy(80)
            assertEquals("Reduced motion removes expressive width motion", reduced, layoutBounds("player_toggle").width, 1f)
            play.performTouchInput { cancel() }
            fingerDown = false
            assertFalse("Cancelling the reduced-motion press does not start playback", app.playback.state.value.isPlaying)
        } finally {
            if (fingerDown) runCatching { play.performTouchInput { cancel() } }
            instrumentation.runOnMainSync { pausePlayback() }
            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.advanceTimeBy(300)
            compose.mainClock.autoAdvance = true
        }
    }

    @Test(timeout = 120_000)
    fun keyboardBubblesWithinCurrentPlayerAndDismissesOneLayerAtATime() {
        openPlayer()
        val wide = isWide()
        node("full_player").assertIsDisplayed()
        // Switch the current Dialog out of Android touch mode before requesting
        // focus on SystemDefined clickable nodes. No Activity root is retained.
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)

        // Focus a toolbar button in the Dialog, never the Activity root or slider.
        focusAndPress(node("cirrus_lyrics_toggle"), Key.L)
        assertLyricsView(wide, !wide)
        awaitLyricsChoice(!wide)
        focusAndPress(node("cirrus_lyrics_toggle"), Key.L)
        assertLyricsView(wide, wide)
        awaitLyricsChoice(wide)

        assertTrue("The decoded fixture exposes real seek capability", app.playback.state.value.seekable)
        val beforeSeek = app.playback.state.value.positionMs
        focusAndPress(node("cirrus_lyrics_toggle"), Key.DirectionRight)
        awaitPlayback { !it.isPlaying && abs(it.positionMs - (beforeSeek + 5_000)) <= 750 }
        focusAndPress(node("cirrus_lyrics_toggle"), Key.DirectionLeft)
        awaitPlayback { !it.isPlaying && abs(it.positionMs - beforeSeek) <= 750 }

        if (!wide) focusAndPress(node("cirrus_lyrics_toggle"), Key.L)
        assertLyricsView(wide, true)
        awaitLyricsChoice(true)
        // Start inside cue zero so browsing and actual seeking have distinct results.
        compose.runOnIdle { app.playback.seekTo(8_000) }
        awaitPlayback { !it.isPlaying && abs(it.positionMs - 8_000) <= 750 }
        val beforeBrowsing = app.playback.state.value.positionMs
        focusAndPress(node("player_text_keyboard"), Key.DirectionDown)
        node("player_text_cue:1").assertIsSelected()
        focusAndPress(node("player_text_keyboard"), Key.DirectionDown)
        node("player_text_cue:2").assertIsSelected()
        focusAndPress(node("player_text_keyboard"), Key.DirectionUp)
        node("player_text_cue:1").assertIsSelected()
        assertTrue("Arrow browsing alone must not seek", abs(app.playback.state.value.positionMs - beforeBrowsing) <= 750)
        capture("07-keyboard-lyric-selection")
        focusAndPress(node("player_text_keyboard"), Key.Enter)
        awaitPlayback { !it.isPlaying && abs(it.positionMs - 16_000) <= 750 }
        node("player_text_cue:1").assertIsNotSelected()
        val saved = app.playback.state.value

        focusAndPress(node("cirrus_lyrics_toggle"), Key.F)
        assertFullscreenActionRemoved()
        focusAndPress(node("cirrus_lyrics_toggle"), Key.Q)
        compose.waitForIdle()
        node("player_queue_panel").assertIsDisplayed()
        node("queue_current").assertIsDisplayed()
        capture("07-keyboard-queue")

        // Re-resolve and focus inside the currently shown panel for each key.
        focusAndPress(node("queue_close"), Key.Escape)
        compose.waitForIdle()
        node("player_queue_panel").assertDoesNotExist()
        node("full_player").assertIsDisplayed()
        assertFullscreenActionRemoved()
        node("wide_player_more").performClick()
        node("player_match_lyrics").performClick()
        node("lyrics_search_query").assertIsDisplayed()
        back()
        // Android may consume the first Back to hide the text-entry keyboard.
        if (compose.onAllNodesWithTag("lyrics_search_query").fetchSemanticsNodes().isNotEmpty()) back()
        node("lyrics_search_query").assertDoesNotExist()
        node("full_player").assertIsDisplayed()
        assertFullscreenActionRemoved()
        assertPlaybackRestored(saved)
        focusAndPress(node("cirrus_lyrics_toggle"), Key.Escape)
        compose.waitForIdle()
        node("full_player").assertDoesNotExist()
        node("mini_player").assertIsDisplayed().performClick()
        assertLyricsView(wide, true)
        awaitLyricsChoice(true)
        assertPlaybackRestored(saved)
        capture("07-keyboard-reopened-persisted-lyrics")
    }

    @Test(timeout = 120_000)
    fun animatedMiniExpansionAndReturnKeepPlaybackAcrossIntermediateFrames() {
        openPlayer()
        val wide = isWide()
        assertTrue("Enable animator duration scale for real expansion acceptance", ValueAnimator.areAnimatorsEnabled())
        // Both viewports need a real cover endpoint for the shared artwork path.
        if (wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, false)
        compose.onNodeWithContentDescription("收起播放器").performClick()
        node("full_player").assertDoesNotExist()
        node("mini_player").assertIsDisplayed()
        val miniBounds = layoutBounds("mini_player_bar")
        app.settings.update { it.copy(reducedMotion = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.reducedMotion }
        compose.waitForIdle() // Freeze before starting the continuous playing wave.
        compose.mainClock.autoAdvance = false
        try {
            node("player_toggle").assertIsEnabled().performClick()
            awaitPlayback { it.isPlaying && !it.isBuffering }
            compose.mainClock.advanceTimeBy(1_200)
            val playing = app.playback.state.value
            fun assertStillPlaying() {
                awaitPlayback {
                    it.isPlaying && !it.isBuffering && it.episodeId == playing.episodeId &&
                        it.queueIds == playing.queueIds && it.shuffle == playing.shuffle &&
                        it.repeatMode == playing.repeatMode && it.speed == playing.speed &&
                        it.positionMs >= playing.positionMs - 500
                }
            }
            node("cirrus_cover_flight").assertDoesNotExist()
            val mini = capture("08-mini-playing-before-expand", wide)
            // A real tap selects the source panel and its artwork, unlike a semantics click.
            node("mini_player").performTouchInput { click(center) }
            // The platform Dialog has a separate Compose root. Drain its creation before
            // measuring elapsed animation frames; advancing the parent clock alone may
            // otherwise spend all 128ms before the dialog's effects even exist.
            compose.mainClock.advanceTimeByFrame()
            node("full_player").assertExists()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(128)
            node("full_player").assertExists()
            node("cirrus_player").assertExists()
            node("wide_player_cover").assertExists()
            val opening = capture("08-expand-middle", wide)
            node("cirrus_cover_flight").assertExists("Actual cover overlay required: " +
                node("cirrus_player_flight").fetchSemanticsNode().config)
            compose.onAllNodesWithTag("player_toggle", useUnmergedTree = true).assertCountEquals(1)
            assertStillPlaying()

            compose.mainClock.advanceTimeBy(1_600)
            node("cirrus_cover_flight").assertDoesNotExist()
            assertLyricsView(wide, false)
            node("player_toggle").assert(hasContentDescription("暂停"))
            assertListeningGeometry(false)
            assertStillPlaying()
            val full = capture("08-full-playing-settled", wide)
            assertFrameChanged("Expansion has visibly left the mini endpoint", mini, opening)
            assertFrameChanged("Expansion middle precedes the settled full page", opening, full)

            compose.onNodeWithContentDescription("收起播放器").performTouchInput { click(center) }
            compose.mainClock.advanceTimeBy(96)
            node("full_player").assertExists() // It stays composed until the return spring ends.
            node("cirrus_cover_flight").assertExists()
            assertStillPlaying()
            val closing = capture("08-return-middle", wide)
            compose.mainClock.advanceTimeBy(1_600)
            node("cirrus_cover_flight").assertDoesNotExist()
            node("full_player").assertDoesNotExist()
            node("cirrus_player_toolbar").assertDoesNotExist()
            node("mini_player").assertIsDisplayed()
            node("player_toggle").assertIsDisplayed().assertIsEnabled()
            assertSameBounds("Returning restores the original mini panel", miniBounds, layoutBounds("mini_player_bar"))
            assertStillPlaying()
            awaitPlayback { it.isPlaying && it.positionMs > playing.positionMs + 300 }
            val returned = capture("08-mini-playing-after-return", wide)
            // Sample away from the bottom wave, so continuous audio motion cannot
            // make an instant open/close masquerade as an expansion middle frame.
            assertFrameChanged("Return has visibly left the full endpoint", full, closing)
            assertFrameChanged("Return middle precedes the restored mini page", closing, returned)
        } finally {
            instrumentation.runOnMainSync { pausePlayback() }
            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.advanceTimeBy(300)
            compose.mainClock.autoAdvance = true
        }
    }

    @Test(timeout = 120_000)
    fun dragCollapseSharesButtonFlightAndTracksHeldAndReversedFinger() {
        openPlayer()
        val wide = isWide()
        if (wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, false)
        app.settings.update { it.copy(reducedMotion = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.reducedMotion }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val surface = node("full_player")
        var fingerDown = false
        fun progress() = node("cirrus_player_flight").fetchSemanticsNode().config[CirrusFlightProgressKey]
        fun assertFlying() {
            node("cirrus_cover_flight").assertExists()
            assertEquals("A drag uses the same real cover flight as the collapse button", "flying",
                node("cirrus_player_flight").fetchSemanticsNode().config[CirrusFlightStateKey])
        }
        try {
            compose.mainClock.advanceTimeBy(1_600)
            val saved = app.playback.state.value
            val height = layoutBounds("full_player").height
            surface.performTouchInput {
                down(percentOffset(.5f, .2f))
                moveBy(Offset(0f, height * .1f), delayMillis = 500)
            }
            fingerDown = true
            compose.mainClock.advanceTimeByFrame()
            assertFlying()
            val dragged = progress()
            assertTrue("The flight moves while the finger is still down", dragged in .85f.. .98f)
            capture("11-drag-held", wide)
            compose.mainClock.advanceTimeBy(160)
            assertEquals("Holding the finger holds the exact animation progress", dragged, progress(), .001f)

            surface.performTouchInput { moveBy(Offset(0f, -height * .04f), delayMillis = 300) }
            compose.mainClock.advanceTimeByFrame()
            assertEquals("Reversing the finger immediately reverses the shared flight", dragged + .04f, progress(), .005f)
            capture("11-drag-reversed", wide)
            surface.performTouchInput { up() }
            fingerDown = false
            compose.mainClock.advanceTimeBy(64)
            assertTrue("A short drag rebounds toward the full page", progress() > dragged + .04f)
            assertFlying()

            // Interrupt the rebound with another drag and cancel it, retaining the same path.
            surface.performTouchInput {
                down(percentOffset(.5f, .2f))
                moveBy(Offset(0f, height * .06f), delayMillis = 300)
            }
            fingerDown = true
            compose.mainClock.advanceTimeByFrame()
            assertFlying()
            surface.performTouchInput { cancel() }
            fingerDown = false
            compose.mainClock.advanceTimeBy(1_600)
            surface.assertIsDisplayed()
            node("cirrus_cover_flight").assertDoesNotExist()
            assertEquals(1f, progress(), .001f)
            assertPlaybackRestored(saved)

            // A short, fast flick commits by velocity even below the distance threshold.
            surface.performTouchInput {
                down(percentOffset(.5f, .2f))
                repeat(5) { moveBy(Offset(0f, height * .02f), delayMillis = 10) }
            }
            fingerDown = true
            compose.mainClock.advanceTimeByFrame()
            val release = progress()
            assertTrue("The flick remains below the distance-only threshold", release > .84f)
            assertFlying()
            surface.performTouchInput { up() }
            fingerDown = false
            compose.mainClock.advanceTimeByFrame()
            assertTrue("Release continues from the dragged position", progress() <= release + .005f)
            compose.mainClock.advanceTimeBy(96)
            assertFlying()
            capture("11-drag-close-middle", wide)
            compose.mainClock.advanceTimeBy(1_600)
            surface.assertDoesNotExist()
            node("mini_player").assertIsDisplayed()
            assertPlaybackRestored(saved)

            node("mini_player").performTouchInput { click(center) }
            compose.mainClock.advanceTimeByFrame()
            surface.assertExists()
            compose.mainClock.advanceTimeBy(1_600)
            compose.onNodeWithContentDescription("收起播放器").performClick()
            compose.mainClock.advanceTimeBy(96)
            assertFlying()
            capture("11-button-close-middle", wide)
            compose.mainClock.advanceTimeBy(1_600)
            surface.assertDoesNotExist()
            assertPlaybackRestored(saved)
        } finally {
            if (fingerDown) runCatching { surface.performTouchInput { cancel() } }
            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.advanceTimeBy(300)
            compose.mainClock.autoAdvance = true
        }
    }

    @Test(timeout = 120_000)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun queueEditsCurrentItemAndConfirmedClearStopsRealMediaSession() {
        openPlayer()
        val wide = isWide()
        node("cirrus_player").assertIsDisplayed()
        lateinit var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>
        compose.runOnIdle {
            connection = MediaController.Builder(compose.activity, SessionToken(compose.activity,
                ComponentName(compose.activity, PlaybackService::class.java))).buildAsync()
        }
        val media = connection.get(15, TimeUnit.SECONDS)
        fun awaitMediaState(matches: (MediaController) -> Boolean) {
            // Independent controllers receive their session events asynchronously.
            compose.waitUntil(10_000) {
                var ready = false
                instrumentation.runOnMainSync { ready = matches(media) }
                ready
            }
        }
        try {
            control("player_toggle").performClick()
            awaitPlayback { it.isPlaying && !it.isBuffering && it.durationMs >= 175_000 }
            node("open_queue").performClick()
            assertFloatingPanel("player_queue_panel", "player_queue_overlay", wide)
            val currentTag = "queue_entry:${episodes[0].id}:0"
            node(currentTag).assertIsDisplayed()
            node("queue_current").assert(hasAnyAncestor(hasTestTag(currentTag)))
            val beforeMove = app.playback.state.value
            val actions = node(currentTag).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            assertTrue("The current Cirrus row exposes move and remove actions",
                actions.map { it.label }.containsAll(listOf("向下移动", "移出队列")))
            compose.runOnIdle {
                assertTrue("The current row accepts its accessibility move action",
                    actions.single { it.label == "向下移动" }.action())
            }
            val moved = listOf(episodes[1].id, episodes[0].id, episodes[2].id)
            awaitPlayback {
                it.queueIds == moved && it.episodeId == episodes[0].id && it.isPlaying &&
                    !it.isBuffering && it.positionMs >= beforeMove.positionMs - 500
            }
            node("queue_current").assert(hasAnyAncestor(hasTestTag(currentTag)))
            val movedActions = node(currentTag).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            assertTrue("The moved current row can move in both directions",
                movedActions.map { it.label }.containsAll(listOf("向上移动", "向下移动", "移出队列")))
            awaitMediaState { player ->
                (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } == moved &&
                    player.currentMediaItem?.mediaId == episodes[0].id && player.isPlaying
            }
            compose.runOnIdle {
                assertEquals(moved, (0 until media.mediaItemCount).map { media.getMediaItemAt(it).mediaId })
                assertEquals(1, media.currentMediaItemIndex)
                assertEquals(episodes[0].id, media.currentMediaItem?.mediaId)
                assertTrue(media.isPlaying)
            }
            capture("09-current-row-moved", wide)

            // Delete the actual playing row. The successor is episode 3 in the
            // edited timeline, rather than episode 2 in the original source list.
            compose.onNode(hasContentDescription("将${episodes[0].title}移出队列") and
                hasAnyAncestor(hasTestTag(currentTag))).assertIsDisplayed().performClick()
            val remaining = listOf(episodes[1].id, episodes[2].id)
            awaitPlayback {
                it.queueIds == remaining && it.episodeId == episodes[2].id && it.isPlaying &&
                    !it.isBuffering && it.durationMs >= 175_000 && it.positionMs < 8_000
            }
            node(currentTag).assertDoesNotExist()
            node("queue_current").assert(hasAnyAncestor(hasTestTag("queue_entry:${episodes[2].id}:0")))
            awaitMediaState { player ->
                (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } == remaining &&
                    player.currentMediaItem?.mediaId == episodes[2].id && player.isPlaying &&
                    player.playbackState == Player.STATE_READY
            }
            compose.runOnIdle {
                assertEquals(remaining, (0 until media.mediaItemCount).map { media.getMediaItemAt(it).mediaId })
                assertEquals(episodes[2].id, media.currentMediaItem?.mediaId)
                assertTrue(media.isPlaying)
                assertTrue(media.playWhenReady)
                assertEquals(Player.STATE_READY, media.playbackState)
            }
            capture("09-delete-current-plays-successor", wide)

            val beforeCancel = app.playback.state.value
            node("queue_clear_all").assertIsEnabled().performClick()
            node("queue_clear_confirm").assertIsDisplayed()
            node("queue_clear_cancel").assertIsDisplayed()
            capture("09-clear-confirmation", wide)
            node("queue_clear_cancel").performClick()
            node("queue_clear_confirm").assertDoesNotExist()
            awaitPlayback {
                it.episodeId == beforeCancel.episodeId && it.queueIds == beforeCancel.queueIds &&
                    it.isPlaying && !it.isBuffering && it.shuffle == beforeCancel.shuffle &&
                    it.repeatMode == beforeCancel.repeatMode && it.speed == beforeCancel.speed &&
                    it.durationMs == beforeCancel.durationMs && it.positionMs > beforeCancel.positionMs + 300
            }
            node("queue_current").assert(hasAnyAncestor(hasTestTag("queue_entry:${episodes[2].id}:0")))

            node("queue_clear_all").performClick()
            node("queue_clear_confirm").assertIsDisplayed().performClick()
            awaitPlayback { it.queueIds.isEmpty() && it.episodeId == null && !it.isPlaying && !it.isBuffering }
            awaitMediaState {
                it.mediaItemCount == 0 && it.currentMediaItem == null &&
                    it.playbackState == Player.STATE_IDLE && !it.playWhenReady && !it.isPlaying
            }
            val restarts = AtomicInteger()
            compose.runOnIdle {
                assertEquals("Clear removes the real Media3 timeline", 0, media.mediaItemCount)
                assertNull(media.currentMediaItem)
                assertEquals("Clear stops rather than only pausing", Player.STATE_IDLE, media.playbackState)
                assertFalse("Clear resets the latent auto-play flag", media.playWhenReady)
                assertFalse(media.isPlaying)
                media.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) restarts.incrementAndGet()
                    }
                })
            }
            node("queue_clear_confirm").assertDoesNotExist()
            node("queue_clear_all").assertDoesNotExist()
            node("queue_current").assertDoesNotExist()
            node("player_queue_panel").assertIsDisplayed()
            compose.onNode(hasText("队列还是空的") and hasAnyAncestor(hasTestTag("player_queue_panel")))
                .assertIsDisplayed()
            capture("09-cleared-and-stopped", wide)
            // Watch across several real 500ms session publications, not Compose
            // clock advances, to catch delayed recovery or accidental resumption.
            val quietUntil = android.os.SystemClock.elapsedRealtime() + 1_500
            compose.waitUntil(5_000) {
                val state = app.playback.state.value
                assertTrue("The cleared queue stays empty", state.queueIds.isEmpty())
                assertNull(state.episodeId)
                assertNull(state.error)
                assertFalse(state.isPlaying)
                assertFalse(state.isBuffering)
                assertEquals("Clearing must never restart playback", 0, restarts.get())
                android.os.SystemClock.elapsedRealtime() >= quietUntil
            }
            compose.runOnIdle {
                assertEquals(0, media.mediaItemCount)
                assertEquals(Player.STATE_IDLE, media.playbackState)
                assertFalse(media.playWhenReady)
                assertFalse(media.isPlaying)
            }
        } finally {
            instrumentation.runOnMainSync { media.release() }
        }
    }

    @Test(timeout = 240_000)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun timedTranscriptRendersWordGlowInterludeAndFarJumpFramesDuringRealPlayback() {
        openPlayer()
        val wide = isWide()
        if (!wide) node("cirrus_lyrics_toggle").performClick()
        assertLyricsView(wide, true)
        // JSON seconds, genuine paragraph/word ends, and an eight-second silence.
        // The final row is deliberately outside the initial lazy viewport. Its
        // words finish before the jump destination so fill cannot fake a fade.
        val transcript = """
            {"version":"1.0","segmentGranularity":"paragraph","segments":[
              {"startTime":0,"endTime":12,"body":"一二啊","words":[
                {"startTime":0,"endTime":2,"body":"一"},
                {"startTime":2,"endTime":4,"body":"二"},
                {"startTime":4,"endTime":12,"body":"啊"}]},
              {"startTime":20,"endTime":24,"body":"间奏之后","words":[{"startTime":20,"endTime":21,"body":"间奏之后"}]},
              {"startTime":24,"endTime":28,"body":"第三句继续","words":[{"startTime":24,"endTime":28,"body":"第三句继续"}]},
              {"startTime":28,"endTime":32,"body":"第四句继续","words":[{"startTime":28,"endTime":32,"body":"第四句继续"}]},
              {"startTime":32,"endTime":36,"body":"第五句继续","words":[{"startTime":32,"endTime":36,"body":"第五句继续"}]},
              {"startTime":36,"endTime":40,"body":"第六句继续","words":[{"startTime":36,"endTime":40,"body":"第六句继续"}]},
              {"startTime":40,"endTime":44,"body":"第七句继续","words":[{"startTime":40,"endTime":44,"body":"第七句继续"}]},
              {"startTime":44,"endTime":48,"body":"第八句继续","words":[{"startTime":44,"endTime":48,"body":"第八句继续"}]},
              {"startTime":48,"endTime":52,"body":"第九句继续","words":[{"startTime":48,"endTime":52,"body":"第九句继续"}]},
              {"startTime":52,"endTime":56,"body":"第十句继续","words":[{"startTime":52,"endTime":56,"body":"第十句继续"}]},
              {"startTime":56,"endTime":80,"body":"十一句继续","words":[{"startTime":56,"endTime":80,"body":"十一句继续"}]},
              {"startTime":80,"endTime":160,"body":"远跳落点","words":[
                {"startTime":80,"endTime":80.4,"body":"远跳"},
                {"startTime":80.4,"endTime":80.8,"body":"落点"}]}
            ]}
        """.trimIndent()
        runBlocking { app.repository.importDocument(episodes[0].id, "transcript.json", transcript) }
        compose.waitUntil(10_000) {
            app.repository.features.value.documents[episodes[0].id]?.cues?.let {
                it.size == 12 && it[0].text == "一二啊" && it[0].words.size == 3
            } == true
        }
        val cues = checkNotNull(app.repository.features.value.documents[episodes[0].id]).cues
        assertEquals(12_000L, cues[0].endMs)
        assertEquals(listOf(0L, 2_000L, 4_000L), cues[0].words.map { it.startMs })
        assertEquals(listOf(2_000L, 4_000L, 12_000L), cues[0].words.map { it.endMs })
        assertEquals(8_000L, cues[1].startMs - cues[0].endMs)
        assertEquals(80_800L, cues.last().words.last().endMs)
        assertTrue("Real motion requires Android animator duration scale", ValueAnimator.areAnimatorsEnabled())

        lateinit var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>
        compose.runOnIdle {
            connection = MediaController.Builder(compose.activity, SessionToken(compose.activity,
                ComponentName(compose.activity, PlaybackService::class.java))).buildAsync()
            app.playback.setSpeed(.5f, rememberChannel = false)
        }
        val media = connection.get(15, TimeUnit.SECONDS)
        val queue = app.playback.state.value.queueIds
        // All helpers stay local: no changes to the nine acceptance tests or their helpers.
        data class Frame(val width: Int, val height: Int, val pixels: IntArray)
        fun viewport() = node("player_text_keyboard")
        fun text(index: Int) = compose.onNode(hasText(cues[index].text, substring = false) and
            hasAnyAncestor(hasTestTag("player_text_cue:$index")), useUnmergedTree = true)
        fun relative(bounds: Rect): Rect {
            val origin = viewport().fetchSemanticsNode().boundsInRoot
            return Rect(bounds.left - origin.left, bounds.top - origin.top,
                bounds.right - origin.left, bounds.bottom - origin.top)
        }
        fun glyphs(index: Int, range: IntRange): Rect {
            val target = text(index)
            val layouts = mutableListOf<TextLayoutResult>()
            target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue("Use the actual drawn Text layout", it(layouts))
            }
            val layout = layouts.single()
            val boxes = range.map { layout.getBoundingBox(it) }
            val origin = relative(target.fetchSemanticsNode().boundsInRoot)
            return Rect(origin.left + boxes.minOf { it.left }, origin.top + boxes.minOf { it.top },
                origin.left + boxes.maxOf { it.right }, origin.top + boxes.maxOf { it.bottom })
        }
        fun frame(name: String, fullPage: Boolean = false): Frame {
            assertFalse("Do not substitute reduced-motion frames", app.settings.settings.value.reducedMotion)
            if (fullPage) capture("10-$name", wide)
            // Capture the real rendered lyric viewport densely; transport/wave pixels
            // and a new semantics-only effect tag cannot satisfy the visual assertions.
            val bitmap = viewport().assertIsDisplayed().captureToImage().asAndroidBitmap()
            return try {
                val args = InstrumentationRegistry.getArguments()
                val prefix = args.getString("outputPrefix")?.takeIf { it.isNotBlank() } ?: "cirrus-now-playing"
                val size = (args.getString("viewport") ?: if (wide) "wide" else "narrow")
                    .replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val path = File("$prefix-$size-10-$name-lyrics.png")
                val output = if (path.isAbsolute) path else File(checkNotNull(compose.activity.getExternalFilesDir(null)), path.path)
                output.parentFile?.let { check(it.isDirectory || it.mkdirs()) }
                output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                check(output.length() > 0)
                Log.i("CirrusNowPlayingTest", "SCREENSHOT ${output.absolutePath}")
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                Frame(bitmap.width, bitmap.height, pixels)
            } finally { bitmap.recycle() }
        }
        fun delta(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
            abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
        fun changed(a: Frame, b: Frame, area: Rect, threshold: Int = 8): Int {
            assertEquals(a.width, b.width)
            assertEquals(a.height, b.height)
            var count = 0
            for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(a.height)) {
                for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(a.width)) {
                    if (delta(a.pixels[y * a.width + x], b.pixels[y * b.width + x]) > threshold) count++
                }
            }
            return count
        }
        fun contrast(image: Frame, area: Rect, maximum: Boolean = false): Double {
            // The fixed Material background at the unused right end of this same
            // row supplies a local reference, independent of palette and density.
            val background = image.pixels[area.center.y.toInt().coerceIn(0, image.height - 1) * image.width + image.width - 3]
            var total = 0L
            var count = 0
            var peak = 0
            for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(image.height)) {
                for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(image.width)) {
                    val value = delta(image.pixels[y * image.width + x], background)
                    total += value
                    count++
                    peak = maxOf(peak, value)
                }
            }
            assertTrue("The measured glyph occupies real pixels", count > 0)
            return if (maximum) peak.toDouble() else total.toDouble() / count
        }
        fun assertPlaying(from: Long, until: Long) {
            instrumentation.runOnMainSync {
                assertEquals(episodes[0].id, media.currentMediaItem?.mediaId)
                assertEquals(Player.STATE_READY, media.playbackState)
                assertTrue(media.playWhenReady)
                assertTrue(media.isPlaying)
                assertEquals(.5f, media.playbackParameters.speed, .001f)
                assertTrue("Bounded real playback position ${media.currentPosition}, expected $from..$until",
                    media.currentPosition in from..until)
            }
            assertEquals(queue, app.playback.state.value.queueIds)
            assertNull(app.playback.state.value.error)
        }
        fun seekPaused(position: Long) {
            instrumentation.runOnMainSync { media.pause(); media.seekTo(position) }
            awaitPlayback { !it.isPlaying && !it.isBuffering && abs(it.positionMs - position) < 300 }
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        fun play() {
            instrumentation.runOnMainSync { media.play() }
            awaitPlayback { it.isPlaying && !it.isBuffering && it.speed == .5f }
            compose.mainClock.advanceTimeByFrame()
        }
        fun seekPlaying(position: Long) {
            instrumentation.runOnMainSync { media.seekTo(position) }
            awaitPlayback { it.isPlaying && !it.isBuffering && it.positionMs in position - 100..position + 2_000 }
            // First frame observes the session seek; the second releases the
            // production follow effect's withFrameNanos before measuring motion.
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
        }

        try {
            awaitPlayback { it.speed == .5f && !it.isPlaying }
            app.settings.update { it.copy(reducedMotion = false, wordHighlight = true,
                playerLyricBlur = false, playerLyricSize = 40f, playerLyricSpacing = 9f) }
            compose.waitUntil(10_000) { app.settings.settings.value.let {
                !it.reducedMotion && it.wordHighlight && !it.playerLyricBlur && it.playerLyricSize == 40f
            } }
            compose.waitForIdle() // Still paused; freeze before starting any repeating clock.
            compose.mainClock.autoAdvance = false

            seekPaused(250)
            play()
            val first = glyphs(0, 0..0)
            val future = glyphs(0, 2..2)
            val wordEarly = frame("word-early")
            assertPlaying(250, 1_500)
            seekPaused(1_700)
            play()
            val wordLate = frame("word-filled")
            assertPlaying(1_700, 3_300)
            assertTrue("The first word gains actual ink as its real timestamp advances",
                contrast(wordLate, first) > contrast(wordEarly, first) * 1.10)
            assertTrue("A future word remains unchanged; a whole-row fade is insufficient",
                changed(wordEarly, wordLate, future) <= maxOf(4, (future.width * future.height / 100).toInt()))

            seekPaused(5_000)
            play()
            val heldEarly = frame("held-note-early")
            assertPlaying(5_000, 7_500)
            seekPaused(10_000)
            play()
            val heldLate = frame("held-note-glow-api${android.os.Build.VERSION.SDK_INT}", fullPage = true)
            assertPlaying(10_000, 11_900)
            val heldGlyph = glyphs(0, 2..2)
            assertTrue("A held note changes its rendered glyph, rather than only its semantics",
                changed(heldEarly, heldLate, heldGlyph.inflate(px(5f))) > 8)

            // Keep the selected row and timestamp fixed; remove only word effects
            // for an actual no-glow image. Exclude the whole glyph bounding box
            // plus 8dp, so fill, lift, scale and antialiasing cannot fake a halo.
            seekPaused(10_000)
            app.settings.update { it.copy(wordHighlight = false) }
            compose.waitUntil(10_000) { !app.settings.settings.value.wordHighlight }
            compose.mainClock.advanceTimeBy(300)
            val noGlow = frame("held-note-reference-without-word-effects")
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val solidText = glyphs(0, 0..2).inflate(px(8f))
                val halo = heldGlyph.inflate(px(32f))
                var haloPixels = 0
                for (y in halo.top.toInt().coerceAtLeast(0) until halo.bottom.toInt().coerceAtMost(noGlow.height)) {
                    for (x in halo.left.toInt().coerceAtLeast(0) until halo.right.toInt().coerceAtMost(noGlow.width)) {
                        if (!solidText.contains(Offset(x + .5f, y + .5f))) {
                            val offset = y * noGlow.width + x
                            val glowing = heldLate.pixels[offset]
                            val plain = noGlow.pixels[offset]
                            if (delta(glowing, plain) > 2 &&
                                Color.red(glowing) + Color.green(glowing) + Color.blue(glowing) <
                                Color.red(plain) + Color.green(plain) + Color.blue(plain) - 6) haloPixels++
                        }
                    }
                }
                assertTrue("API31+ must render a diffuse long-note halo outside scaled glyphs ($haloPixels pixels)", haloPixels > 8)
            } else {
                // Execute the same real-playback test on older devices; only the
                // unavailable RenderEffect halo assertion is API-specific.
                assertTrue("Pre31 still draws progressive held-note fill/lift/scale",
                    changed(heldLate, noGlow, heldGlyph.inflate(px(5f))) > 8)
            }
            app.settings.update { it.copy(wordHighlight = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.wordHighlight }

            seekPaused(11_000)
            val ordinaryHeight = node("player_text_cue:1").fetchSemanticsNode().boundsInRoot.height
            play()
            seekPlaying(14_000)
            compose.mainClock.advanceTimeBy(64)
            val openingHeight = node("player_text_cue:1").fetchSemanticsNode().boundsInRoot.height
            node("player_text_interlude:1").assertIsDisplayed()
            val gapMiddle = frame("interlude-open-middle", fullPage = true)
            assertPlaying(14_000, 18_500)
            compose.mainClock.advanceTimeBy(1_000)
            val gapSettled = frame("interlude-open-settled")
            val expandedHeight = node("player_text_cue:1").fetchSemanticsNode().boundsInRoot.height
            assertTrue("The interlude room is genuinely between its spring endpoints",
                openingHeight > ordinaryHeight + 1f && openingHeight < expandedHeight - 1f)
            assertTrue("Dots and their room produce different actual intermediate pixels",
                changed(gapMiddle, gapSettled, relative(node("player_text_cue:1").fetchSemanticsNode().boundsInRoot).inflate(px(40f))) > 8)
            assertPlaying(14_000, 19_000)
            seekPlaying(21_500)
            compose.mainClock.advanceTimeBy(64)
            node("player_text_interlude:1").assertDoesNotExist()
            val closingHeight = node("player_text_cue:1").fetchSemanticsNode().boundsInRoot.height
            frame("interlude-close-middle")
            compose.mainClock.advanceTimeBy(1_000)
            frame("interlude-close-settled")
            val closedHeight = node("player_text_cue:1").fetchSemanticsNode().boundsInRoot.height
            assertTrue("The empty interlude room springs closed after the true endpoint",
                closingHeight > closedHeight + 1f && closingHeight < expandedHeight - 1f)
            assertEquals("The room leaves no permanent spacer", ordinaryHeight, closedHeight, 1f)
            assertPlaying(21_500, 23_900)

            seekPaused(1_000)
            node("player_text_cue:11").assertDoesNotExist()
            play()
            seekPlaying(82_000) // Cue 0 -> 11, never adjacent-row waterfall motion.
            var frames = 0
            while (compose.onAllNodesWithTag("player_text_cue:11", useUnmergedTree = true)
                    .fetchSemanticsNodes().isEmpty() && frames++ < 6) compose.mainClock.advanceTimeByFrame()
            node("player_text_cue:11").assertExists()
            compose.mainClock.advanceTimeBy(32)
            val jumpEarly = frame("jump-over-two-lines-early")
            val earlyInk = contrast(jumpEarly, glyphs(11, 0..3), maximum = true)
            compose.mainClock.advanceTimeBy(64)
            val jumpMiddle = frame("jump-over-two-lines-middle", fullPage = true)
            val middleInk = contrast(jumpMiddle, glyphs(11, 0..3), maximum = true)
            compose.mainClock.advanceTimeBy(800)
            val jumpSettled = frame("jump-over-two-lines-settled", fullPage = true)
            val finalInk = contrast(jumpSettled, glyphs(11, 0..3), maximum = true)
            // The first composed frame may still be fully transparent (the source
            // starts this fade at zero). Require real ink growth in both later frames.
            assertTrue("A newly composed, already-filled target visibly fades in: early=$earlyInk middle=$middleInk final=$finalInk",
                middleInk > earlyInk + 4 && finalInk > middleInk + 2)
            assertTrue("The actual far-jump middle differs from the settled render",
                changed(jumpMiddle, jumpSettled, Rect(0f, 0f, jumpMiddle.width.toFloat(), jumpMiddle.height.toFloat())) > 8)
            assertPlaying(82_000, 95_000)
            assertTrue("The test decoded real HTTP PCM audio", fixture.audioRequests.get() > 0)
        } finally {
            instrumentation.runOnMainSync { media.pause(); app.playback.setSpeed(1f, rememberChannel = false) }
            app.settings.update { it.copy(reducedMotion = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
            compose.mainClock.advanceTimeBy(500)
            compose.mainClock.autoAdvance = true
            instrumentation.runOnMainSync { media.release() }
        }
    }

    /** Render the real player/menu with controllable suspend operations and no live account calls. */
    private fun showMenuHarness(): PlayerMenuHarness {
        val application = app
        val repository = PlayerMenuRepository(application.repository, application.repository)
        val episode = mutableStateOf<Episode?>(episodes[0])
        val feed = mutableStateOf<Feed?>(repository.library.value.feeds.single { it.id == episodes[0].feedId }
            .copy(mode = PlaybackMode.PODCAST))
        val visible = mutableStateOf(true)
        val snackbar = SnackbarHostState()
        val settings = application.settings.settings.value
        val activity = compose.activity
        activity.runOnUiThread {
            activity.setContent {
                CompositionLocalProvider(LocalContentRepository provides repository, LocalAppSettings provides settings,
                    LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = true)) {
                    FeedTuneTheme {
                        val scope = rememberCoroutineScope()
                        val controller = remember { LibraryUiController(repository, scope, snackbar) }
                        var menuOpen by remember { mutableStateOf(false) }
                        Box(Modifier.fillMaxSize()) {
                            if (visible.value) {
                                val target = episode.value
                                CirrusPlayerLayout(
                                    state = PlayerSnapshot(episodeId = target?.id, title = target?.title.orEmpty(),
                                        durationMs = 180_000, queueIds = episodes.map { it.id }),
                                    playback = application.playback, episode = target, feed = feed.value, coverUrl = null,
                                    downloads = application.downloads, offlineIds = emptySet(), controller = controller,
                                    snackbar = snackbar, active = false, lyricsShown = false, onLyrics = {},
                                    toolsShown = false, onTools = {}, queueShown = false, onQueue = {},
                                    menuOpen = menuOpen, onMenu = { menuOpen = it }, onClose = { visible.value = false },
                                    onSpeed = {}, onSleep = {},
                                    settingsShown = false, onSettings = {},
                                )
                            }
                            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        return PlayerMenuHarness(repository, episode, feed, visible, snackbar)
    }

    private data class PlayerMenuHarness(
        val repository: PlayerMenuRepository,
        val episode: MutableState<Episode?>,
        val feed: MutableState<Feed?>,
        val visible: MutableState<Boolean>,
        val snackbar: SnackbarHostState,
    )

    // The same provided object implements both contracts, as the production repository does.
    private class PlayerMenuRepository(
        content: cc.feedtune.android.core.LocalContentRepository,
        libraryRepository: LibraryRepository,
    ) : cc.feedtune.android.core.LocalContentRepository by content, LibraryRepository by libraryRepository {
        override val library = MutableStateFlow(libraryRepository.library.value)
        val transcriptRequests = CopyOnWriteArrayList<String>()
        val playedRequests = CopyOnWriteArrayList<Pair<String, Boolean>>()
        var onMatch: suspend (String) -> Unit = { }
        var onPlayed: suspend (String, Boolean) -> Unit = { _, _ -> }
        @Volatile var transcriptJob: Job? = null
        @Volatile var playedJob: Job? = null

        override suspend fun matchXiaoyuzhouTranscript(episodeId: String) {
            transcriptJob = currentCoroutineContext()[Job]
            transcriptRequests += episodeId
            onMatch(episodeId)
        }

        override suspend fun setPlayed(episodeId: String, played: Boolean) {
            playedJob = currentCoroutineContext()[Job]
            playedRequests += episodeId to played
            onPlayed(episodeId, played)
            library.value = library.value.copy(episodes = library.value.episodes.map {
                if (it.id == episodeId) it.copy(played = played) else it
            })
        }
    }

    private fun openPlayer() {
        if (compose.onAllNodesWithTag("mode_icon:MUSIC", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithContentDescription("切换内容模式").performClick()
            // The wide inline picker may also show "音乐" on its trigger.
            compose.onNode(hasText("音乐", substring = false) and hasAnyAncestor(isPopup())).performClick()
        }
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        awaitPlayback { it.episodeId == episodes[0].id && it.isPlaying && it.durationMs >= 175_000 && !it.isBuffering }
        assertTrue("The player must consume the fixture's real HTTP WAV", fixture.audioRequests.get() > 0)
        compose.runOnIdle {
            pausePlayback()
            app.playback.setShuffle(false)
            app.playback.setRepeatMode(0)
            app.playback.setSpeed(1f, rememberChannel = false)
            app.playback.seekTo(8_000)
        }
        awaitPlayback { !it.isPlaying && !it.isBuffering && abs(it.positionMs - 8_000) <= 750 && !it.shuffle && it.repeatMode == 0 && it.speed == 1f }
        node("mini_player").assertIsDisplayed().performClick()
        node("full_player").assertIsDisplayed()
        node("cirrus_player").assertIsDisplayed()
        compose.waitUntil(10_000) { fixture.coverRequests.get() > 0 }
        compose.waitForIdle()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private fun setFontSlider(tag: String, size: Float) {
        if (tag.startsWith("player_")) node("player_settings").performScrollToNode(hasTestTag(tag))
        node(tag).performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.SetProgress) { set ->
            assertTrue("The font slider must accept $size", set(size))
        }
    }
    private fun firstCueLayout(scopeTag: String): TextLayoutResult {
        val cue = checkNotNull(app.repository.features.value.documents[episodes[0].id]).cues.first().text
        val results = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(cue, substring = false) and hasAnyAncestor(hasTestTag(scopeTag)), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single()
    }
    private fun control(tag: String) = reveal(node(tag))
    private fun transport(description: String) = reveal(compose.onNode(
        hasContentDescription(description) and hasAnyAncestor(hasTestTag("wide_player_transport")),
        useUnmergedTree = true,
    ))
    private fun reveal(target: SemanticsNodeInteraction): SemanticsNodeInteraction {
        val semantics = target.fetchSemanticsNode()
        val visible: Rect = semantics.boundsInRoot
        val whole = target.getUnclippedBoundsInRoot()
        val wholeWidthPx = with(compose.density) { (whole.right - whole.left).toPx() }
        val wholeHeightPx = with(compose.density) { (whole.bottom - whole.top).toPx() }
        val scrollable = generateSequence(semantics.parent) { it.parent }
            .any { SemanticsActions.ScrollBy in it.config }
        // Sliders can expose minimum touch bounds larger than their visible track.
        // A fitting column has no ScrollBy ancestor, even if those bounds differ.
        val clipped = visible.height + 1f < wholeHeightPx || visible.width + 1f < wholeWidthPx
        if (scrollable && (!target.isDisplayed() || clipped)) {
            target.performScrollTo()
        }
        return target.assertIsDisplayed()
    }
    private fun pillControl(tag: String) = compose.onNode(
        hasTestTag(tag) and hasAnyAncestor(hasTestTag("cirrus_lyrics_pill")), useUnmergedTree = true,
    ).assertIsDisplayed()

    private fun px(dp: Float) = with(compose.density) { dp.dp.toPx() }
    private fun layoutBounds(tag: String): Rect {
        // Unclipped bounds keep ordering assertions meaningful on short phones,
        // where the listening column legitimately scrolls below the viewport.
        val bounds = node(tag).getUnclippedBoundsInRoot()
        return with(compose.density) { Rect(bounds.left.toPx(), bounds.top.toPx(), bounds.right.toPx(), bounds.bottom.toPx()) }
    }
    private fun isWide() = layoutBounds("cirrus_player").width >= px(900f)

    private fun assertLyricsView(wide: Boolean, shown: Boolean) {
        compose.waitForIdle() // Reduced motion still allows a short exit fade.
        node("full_player").assertIsDisplayed()
        node("cirrus_player_toolbar").assertIsDisplayed()
        if (wide) node("wide_player").assertIsDisplayed() else node("wide_player").assertDoesNotExist()
        if (shown) node("wide_player_text").assertIsDisplayed() else node("wide_player_text").assertDoesNotExist()
        if (!wide && shown) {
            node("wide_player_cover").assertDoesNotExist()
            node("wide_player_controls").assertDoesNotExist()
            node("cirrus_lyrics_pill").assertIsDisplayed()
            listOf("player_toggle", "player_seek", "cirrus_pill_next").forEach { pillControl(it) }
        } else {
            node("wide_player_cover").assertExists()
            node("wide_player_controls").assertExists()
            node("cirrus_lyrics_pill").assertDoesNotExist()
        }
    }

    private fun assertListeningGeometry(split: Boolean) {
        val cover = layoutBounds("wide_player_cover")
        val controls = layoutBounds("wide_player_controls")
        val heading = layoutBounds("wide_player_heading")
        val seek = layoutBounds("player_seek")
        val transport = layoutBounds("wide_player_transport")
        assertEquals("The cover remains square", cover.width, cover.height, 1f)
        assertTrue("Controls follow the cover's 32dp gap", controls.top >= cover.bottom + px(31f))
        assertEquals("Controls remain horizontally aligned below the cover", cover.center.x, controls.center.x, 1f)
        assertTrue("Metadata precedes the seek bar", heading.bottom <= seek.top)
        assertEquals("The author stays close to one- and two-line titles", px(6f),
            layoutBounds("wide_player_author").top - layoutBounds("wide_player_title").bottom, 1f)
        assertTrue("The seek bar precedes transport", seek.bottom <= transport.top)
        val primary = layoutBounds("player_toggle")
        val previous = compose.onNode(
            hasContentDescription("上一集") and hasAnyAncestor(hasTestTag("wide_player_transport")),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        assertTrue("The primary transport is wider than the side controls", primary.width > with(compose.density) { (previous.right - previous.left).toPx() })
        assertTrue("The primary transport is taller than the side controls", primary.height > with(compose.density) { (previous.bottom - previous.top).toPx() })
        if (split) {
            assertTrue("Wide lyrics occupy the right column", cover.right < layoutBounds("wide_player_text").left)
        } else {
            assertEquals("A single listening column is centered", layoutBounds("cirrus_player").center.x, cover.center.x, 1f)
        }
    }

    private fun seekTo(fraction: Float) {
        val duration = app.playback.state.value.durationMs
        assertTrue("Seek requires decoded media duration", duration > 0)
        val targetPosition = (duration * fraction).toLong()
        val alreadyAtTarget = abs(app.playback.state.value.positionMs - targetPosition) <= 1_000
        val seek = node("player_seek")
        if (compose.onAllNodesWithTag("cirrus_lyrics_pill", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) reveal(seek)
        seek.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.SetProgress) { set ->
            // Material correctly returns false for an unchanged SetProgress value.
            assertTrue("The slider must accept a changed real seek", set(fraction) || alreadyAtTarget)
        }
        awaitPlayback { abs(it.positionMs - targetPosition) <= 1_000 }
    }

    private fun assertFloatingPanel(panelTag: String, containerTag: String, wide: Boolean) {
        node(panelTag).assertIsDisplayed()
        val panel = layoutBounds(panelTag)
        val area = layoutBounds(containerTag)
        val expectedWidth = if (wide) px(440f) else minOf(px(440f), area.width - px(48f))
        assertEquals("$panelTag width follows Cirrus", expectedWidth, panel.width, 1.5f)
        assertEquals("$panelTag top inset", px(72f), panel.top - area.top, 1.5f)
        assertEquals("$panelTag bottom inset", px(24f), area.bottom - panel.bottom, 1.5f)
        assertEquals("$panelTag right inset", px(24f), area.right - panel.right, 1.5f)
        assertTrue("$panelTag leaves a live dismiss strip", panel.left >= area.left + px(23f))
    }

    private fun assertSameBounds(message: String, before: Rect, after: Rect) {
        assertEquals("$message (left)", before.left, after.left, 1f)
        assertEquals("$message (top)", before.top, after.top, 1f)
        assertEquals("$message (right)", before.right, after.right, 1f)
        assertEquals("$message (bottom)", before.bottom, after.bottom, 1f)
    }

    private fun assertPlaybackRestored(saved: PlayerSnapshot) {
        awaitPlayback {
            it.episodeId == saved.episodeId && it.queueIds == saved.queueIds && it.shuffle == saved.shuffle &&
                it.repeatMode == saved.repeatMode && it.isPlaying == saved.isPlaying && abs(it.positionMs - saved.positionMs) <= 750
        }
        assertEquals(saved.durationMs, app.playback.state.value.durationMs)
        assertNull(app.playback.state.value.error)
    }

    private fun awaitPlayback(predicate: (PlayerSnapshot) -> Boolean) {
        compose.waitUntil(20_000) { app.playback.state.value.let { it.error == null && predicate(it) } }
        assertNull("Playback must not silently fail", app.playback.state.value.error)
    }
    private fun awaitFavorite(id: String, favorite: Boolean) {
        compose.waitUntil(10_000) { app.repository.library.value.episodes.singleOrNull { it.id == id }?.favorite == favorite }
    }
    private fun awaitLyricsChoice(shown: Boolean) {
        compose.waitUntil(10_000) { app.settings.settings.value.playerLyricsShown == shown }
        assertEquals(shown, runBlocking { app.settings.awaitLoaded().playerLyricsShown })
    }
    private fun pausePlayback() {
        if (app.playback.state.value.let { it.isPlaying || it.isBuffering }) app.playback.toggle()
    }
    private fun back() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }
    private fun focusAndPress(target: SemanticsNodeInteraction, key: Key) {
        target.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("full_player")))
            .performSemanticsAction(SemanticsActions.RequestFocus) { request ->
                assertTrue("The current player target must accept focus", request())
            }
        // performKeyInput injects into this node's root; do not retain a root or
        // focused interaction across panel/dialog changes.
        target.assertIsFocused().performKeyInput { pressKey(key) }
    }
    private fun assertFullscreenActionRemoved() {
        node("cirrus_fullscreen").assertDoesNotExist()
        node("wide_player_more").performClick()
        node("cirrus_fullscreen_menu").assertDoesNotExist()
        compose.onNodeWithText("全屏", substring = false).assertDoesNotExist()
        compose.onNodeWithText("退出全屏", substring = false).assertDoesNotExist()
        // Tap the toolbar gutter to close the popup without dismissing the player.
        node("cirrus_player_toolbar").performTouchInput { click(Offset(px(70f), px(36f))) }
    }
    private fun assertFrameChanged(message: String, before: IntArray, after: IntArray) {
        assertEquals("Screenshot sample dimensions", before.size, after.size)
        val changed = before.indices.count { i ->
            maxOf(abs(Color.red(before[i]) - Color.red(after[i])),
                abs(Color.green(before[i]) - Color.green(after[i])),
                abs(Color.blue(before[i]) - Color.blue(after[i]))) > 20
        }
        assertTrue("$message ($changed/${before.size} changed samples)", changed > before.size / 50)
    }
    private fun clickScrim(tag: String) {
        val x = px(8f)
        node(tag).performTouchInput { click(Offset(x, centerY)) }
        compose.waitForIdle()
    }
    private fun capture(name: String, viewportWide: Boolean? = null): IntArray {
        compose.waitForIdle() // With autoAdvance=false this preserves the chosen animation frame.
        val arguments = InstrumentationRegistry.getArguments()
        val prefix = arguments.getString("outputPrefix")?.takeIf { it.isNotBlank() } ?: "cirrus-now-playing"
        val viewport = (arguments.getString("viewport") ?: if (viewportWide ?: isWide()) "wide" else "narrow")
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val path = File("$prefix-$viewport-$name.png")
        val output = if (path.isAbsolute) path else File(checkNotNull(compose.activity.getExternalFilesDir(null)), path.path)
        output.parentFile?.let { check(it.isDirectory || it.mkdirs()) { "Cannot create screenshot directory: $it" } }
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Screenshot capture returned null" }
        return try {
            output.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            check(output.length() > 0)
            Log.i("CirrusNowPlayingTest", "SCREENSHOT ${output.absolutePath}")
            // A small interior sample excludes system bars and the mini-player wave.
            IntArray(36 * 48) { i ->
                val x = (image.width * (.06f + .88f * (i % 36) / 35f)).toInt().coerceIn(0, image.width - 1)
                val y = (image.height * (.12f + .70f * (i / 36) / 47f)).toInt().coerceIn(0, image.height - 1)
                image.getPixel(x, y)
            }
        } finally { image.recycle() }
    }
}

/** File-private, independent of CirrusInterfaceTest's private fixture. */
private class NowPlayingFixture : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool { task -> Thread(task, "cirrus-now-playing-http").apply { isDaemon = true } }
    private val wav = wave(180)
    private val covers = (0..2).map(::cover)
    private val root = "/cirrus-now-playing-${UUID.randomUUID()}"
    private val baseUrl = "http://127.0.0.1:${server.localPort}$root"
    val feedUrl = "$baseUrl/feed.xml"
    val audioRequests = AtomicInteger()
    val coverRequests = AtomicInteger()
    private val rss = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
        <title>Cirrus Now Playing Fixture</title><description>Isolated player acceptance fixture</description>
        <itunes:author>Cirrus Fixture</itunes:author><itunes:image href="$baseUrl/cover-0.png"/>
        ${(0..2).joinToString("\n") { index -> """
            <item><guid isPermaLink="false">$baseUrl/episode-$index</guid>
            <title>Cirrus ${index + 1} · 测试旋律</title><itunes:author>Cirrus Fixture</itunes:author>
            <itunes:duration>180</itunes:duration><itunes:image href="$baseUrl/cover-$index.png"/>
            <pubDate>${listOf("Sat, 28", "Fri, 27", "Thu, 26")[index]} Nov 2026 10:00:00 GMT</pubDate>
            <enclosure url="$baseUrl/track-$index.wav" type="audio/wav" length="${wav.size}"/></item>
        """.trimIndent() }}
        </channel></rss>
    """.trimIndent().trimStart().toByteArray(Charsets.UTF_8)

    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                // A player may abandon a range request while seeking/changing track.
                executor.execute { socket.use { runCatching { serve(it) } } }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val request = input.readLine()?.split(' ') ?: return
        val method = request.firstOrNull() ?: return
        val path = request.getOrNull(1)?.substringBefore('?') ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val relative = path.removePrefix(root)
        val (body, mime) = when {
            path == "$root/feed.xml" -> rss to "application/rss+xml; charset=utf-8"
            relative.matches(Regex("/cover-[0-2]\\.png")) && path.startsWith("$root/") -> {
                coverRequests.incrementAndGet()
                covers[relative.substringAfter("/cover-").substringBefore('.').toInt()] to "image/png"
            }
            relative.matches(Regex("/track-[0-2]\\.wav")) && path.startsWith("$root/") -> {
                audioRequests.incrementAndGet()
                wav to "audio/wav"
            }
            else -> {
                socket.getOutputStream().apply { write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
                return
            }
        }
        val range = headers["range"]?.takeIf { it.startsWith("bytes=") }?.removePrefix("bytes=")?.substringBefore(',')
        val first = range?.substringBefore('-').orEmpty()
        val last = range?.substringAfter('-', "").orEmpty()
        val start = if (range != null && first.isBlank()) (body.size - (last.toIntOrNull() ?: body.size)).coerceAtLeast(0)
            else first.toIntOrNull() ?: 0
        val end = if (first.isBlank()) body.lastIndex else (last.toIntOrNull() ?: body.lastIndex).coerceAtMost(body.lastIndex)
        if (start !in body.indices || end < start) {
            socket.getOutputStream().apply {
                write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${body.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            return
        }
        val length = end - start + 1
        val response = buildString {
            append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
            append("Content-Type: $mime\r\nContent-Length: $length\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (range != null) append("Content-Range: bytes $start-$end/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(response.toByteArray(Charsets.US_ASCII))
            if (method != "HEAD") write(body, start, length)
            flush()
        }
    }

    override fun close() {
        try { server.close() } finally { executor.shutdownNow() }
    }

    private fun wave(seconds: Int): ByteArray {
        val samples = 16_000 * seconds
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(samples * 2)
            // ByteBuffer.allocate zero-fills the remaining PCM, without external assets.
        }.array()
    }

    private fun cover(index: Int): ByteArray {
        val image = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val backgrounds = intArrayOf(0xffd7dcff.toInt(), 0xffead9e5.toInt(), 0xffc8e2db.toInt())
            val inks = intArrayOf(0xff233fa6.toInt(), 0xff833c68.toInt(), 0xff23685c.toInt())
            canvas.drawColor(backgrounds[index])
            paint.color = inks[index]
            canvas.drawCircle(330f, 155f, 180f, paint)
            paint.color = backgrounds[index]
            canvas.drawCircle(330f, 155f, 100f, paint)
            paint.color = inks[index]
            paint.strokeWidth = 6f
            repeat(10) { canvas.drawLine(0f, 250f + it * 13, 480f, 170f + it * 18, paint) }
            paint.textSize = 42f
            canvas.drawText("CIRRUS / ${index + 1}", 30f, 420f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(50f + index * 45f, 55f, 16f, paint)
            return ByteArrayOutputStream().use { bytes ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                bytes.toByteArray()
            }
        } finally { image.recycle() }
    }
}
