package cc.feedtune.android

import android.media.AudioManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.*
import cc.feedtune.android.ui.coverColorScheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CirrusHomeMiniStyleTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: CirrusFixture
    private lateinit var original: AppSettings

    @Before fun prepare() {
        fixture = CirrusFixture()
        original = runBlocking { app.settings.awaitLoaded() }
        app.settings.update { AppSettings(reducedMotion = true, seedSource = SeedSource.FIXED,
            seedColor = 0xFF9B486B, theme = ThemeMode.DARK, dockPlayer = false, sidebarExpanded = false) }
        runBlocking {
            app.repository.importFeed("${fixture.baseUrl}/feed-music.xml", PlaybackMode.MUSIC)
            app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
        }
        compose.waitUntil(15_000) { app.repository.library.value.feeds.count { it.sourceUrl.startsWith(fixture.baseUrl) } == 2 }
        val episodes = app.repository.library.value.episodes.filter { episode ->
            app.repository.library.value.feeds.any { it.id == episode.feedId && it.sourceUrl.startsWith(fixture.baseUrl) }
        }.sortedBy { it.title }
        runBlocking {
            app.repository.setFavorite(episodes[0].id, true)
            app.repository.saveProgress(episodes[0].id, 30_000, 180_000)
            app.repository.recordListening(episodes[0].id, PlaybackMode.MUSIC, System.currentTimeMillis() - 86 * 60_000, 86 * 60_000)
        }
        if (compose.onAllNodesWithText("音乐", substring = false).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithContentDescription("切换内容模式").performClick()
        }
        compose.onNodeWithText("音乐", substring = false).performClick()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        compose.waitForIdle()
    }

    @After fun clean() {
        compose.activity.runOnUiThread { if (app.playback.state.value.isPlaying) app.playback.toggle() }
        runBlocking { app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }.forEach { app.repository.deleteFeed(it.id) } }
        app.settings.update { original }
        fixture.close()
    }

    @Test fun homeSurfaceRolesAndResponsivePlayerMatchCirrus() {
        val density = compose.activity.resources.displayMetrics.density
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun assertSurface(tag: String, color: Color) {
            val pixels = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
            assertEquals("$tag uses its Cirrus surface role", color.toArgb(), pixels[pixels.width / 2, (4 * density).toInt()].toArgb())
        }
        for (dark in listOf(true, false)) {
            app.settings.update { it.copy(theme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT) }
            compose.waitUntil(10_000) { app.settings.settings.value.theme == if (dark) ThemeMode.DARK else ThemeMode.LIGHT }
            compose.waitForIdle()
            val colors = coverColorScheme(Color(0xFF9B486B), dark)
            assertSurface("home_favorites", colors.surfaceContainerLow)
            assertSurface("statistics_entry", colors.surfaceContainerLow)
            assertEquals("Both shortcut captions share a baseline grid", bounds("home_favorites_caption").top, bounds("home_week_caption").top, 1f)
            assertEquals("The favorite caption uses the shared content inset", 16 * density,
                bounds("home_favorites_caption").left - bounds("home_favorites").left, 1f)
            assertEquals("The statistics caption uses the shared content inset", 16 * density,
                bounds("home_week_caption").left - bounds("statistics_entry").left, 1f)
            if (compose.activity.resources.configuration.screenWidthDp < 600) {
                assertTrue("Compact shortcuts use spare card height", bounds("home_favorites").height >= 72 * density - 1f)
                assertEquals("Both compact values share a baseline grid", bounds("home_favorites_count").top, bounds("home_week_duration").top, 1f)
                assertEquals("The compact text block has balanced top and bottom space",
                    bounds("home_favorites_caption").top - bounds("home_favorites").top,
                    bounds("home_favorites").bottom - bounds("home_favorites_count").bottom, 1f)
                val pending = bounds("home_pending")
                compose.onNodeWithTag("home_pending_caption", useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithText("待播清单", substring = false).assertDoesNotExist()
                val list = bounds("home_pending_list")
                assertEquals("The pending row keeps a compact top inset", 12 * density, list.top - pending.top, 1f)
                assertEquals("The pending row keeps a compact bottom inset", 12 * density, pending.bottom - list.bottom, 1f)
                assertEquals("The pending row no longer pads the 56dp artwork twice", 56 * density, list.height, 1f)
            }
            if (compose.onAllNodesWithTag("home_next").fetchSemanticsNodes().isNotEmpty()) {
                assertSurface("home_next", colors.surfaceContainer)
                val updates = compose.onAllNodes(hasTestTag("home_updates_list"), useUnmergedTree = true).fetchSemanticsNodes()
                if (updates.isNotEmpty()) {
                    val first = app.repository.library.value.episodes.filter { !it.played && it.newEpisodesDismissedAt == null }
                        .sortedWith(compareByDescending<cc.feedtune.android.core.Episode> { it.publishedAt }.thenBy { it.id }).first()
                    assertSurface("home_update:${first.id}", colors.surfaceContainer)
                }
                if (compose.onAllNodesWithTag("home_week_chart", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
                    repeat(7) { bounds("home_week_day:$it") }
                    val tile = bounds("statistics_entry")
                    val chart = bounds("home_week_chart")
                    assertEquals(16 * density, tile.bottom - chart.bottom, 1f)
                    assertTrue(chart.right < tile.right && chart.left > tile.left)
                }
            }
            val bar = bounds("mini_player_bar")
            assertEquals("Cirrus's toolbar is 64dp tall", 64 * density, bar.height, 1f)
            val group = bounds("mini_player_group")
            val home = bounds("library_home")
            assertEquals(home.center.x, group.center.x, 1f)
            compose.onAllNodesWithTag("dock_player").fetchSemanticsNodes().firstOrNull()?.let { dock ->
                assertEquals("The separate FAB has an 8dp gap", 8 * density, dock.boundsInRoot.left - bar.right, 1f)
            }
            compose.onAllNodesWithTag("mini_player_seek").fetchSemanticsNodes().firstOrNull()?.let { seek ->
                assertTrue("The slider keeps usable width", seek.boundsInRoot.width >= 80 * density)
                val play = bounds("player_toggle")
                assertTrue("The wide play button is wider than tall", play.width > play.height)
            }
            if (compose.onAllNodesWithTag("mini_player_mode").fetchSemanticsNodes().isNotEmpty()) {
                compose.runOnIdle { app.playback.setRepeatMode(0); app.playback.setShuffle(false) }
                compose.waitUntil(10_000) { app.playback.state.value.repeatMode == 0 && !app.playback.state.value.shuffle }
                compose.onNodeWithTag("mini_player_mode").performClick()
                compose.waitUntil(10_000) { app.playback.state.value.repeatMode == 2 }
                compose.onNodeWithTag("mini_player_volume").performClick()
                compose.onNodeWithTag("mini_player_volume_slider").assertIsDisplayed()
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                compose.onNodeWithTag("open_queue").performClick()
                compose.onNodeWithText("播放队列", substring = false).assertIsDisplayed()
                compose.onNodeWithTag("queue_close").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("queue_close").assertDoesNotExist()
            } else if (compose.onAllNodesWithTag("mini_player_seek").fetchSemanticsNodes().isEmpty()) {
                val ring = bounds("mini_player_progress_ring")
                val toggle = bounds("player_toggle")
                assertEquals("The progress ring has square bounds", ring.width, ring.height, 1f)
                assertEquals("The compact ring keeps a close gap around the 40dp button", 52 * density, ring.width, 1f)
                assertEquals("The ring and playback button share their horizontal center", ring.center.x, toggle.center.x, 1f)
                assertEquals("The ring and playback button share their vertical center", ring.center.y, toggle.center.y, 1f)
            }
            capture(if (dark) "dark" else "light")
        }
        if (compose.onAllNodesWithTag("home_favorites_play").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("home_favorites_play").performClick()
            compose.waitUntil(15_000) { app.playback.state.value.isPlaying }
            assertTrue(app.repository.library.value.episodes.first { it.id == app.playback.state.value.episodeId }.favorite)
            compose.runOnIdle { app.playback.toggle() }
        }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        compose.onNodeWithTag("home_favorites").performClick()
        compose.onNodeWithText("喜欢的声音", substring = false).assertIsDisplayed()
    }

    @Test fun wideMiniVolumePopupTracksExternalChangesAndReadsBackSliderWrites() {
        assumeTrue("The volume popup is available in the wide toolbar",
            compose.onAllNodesWithTag("mini_player_volume").fetchSemanticsNodes().isNotEmpty())
        val audio = compose.activity.getSystemService(AudioManager::class.java)
        assumeFalse("This device has adjustable media volume", audio.isVolumeFixed)
        assumeTrue(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) >= 3)
        val originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val slider = compose.onNodeWithTag("mini_player_volume_slider")
        fun waitForActualVolume() {
            compose.waitUntil(5_000) {
                val info = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
                info.current == audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() &&
                    info.range.endInclusive == audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat()
            }
        }
        try {
            compose.runOnIdle { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0) }
            compose.onNodeWithTag("mini_player_volume").performClick()
            slider.assertIsDisplayed()
            waitForActualVolume()
            val before = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

            // This bypasses the slider, just as a hardware key or another app does.
            compose.runOnIdle { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0) }
            assertNotEquals("The external change must exercise a different system value",
                before, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            waitForActualVolume()

            slider.performSemanticsAction(SemanticsActions.SetProgress) { set -> assertTrue(set(before.toFloat())) }
            assertEquals("The slider writes the selected volume to the system",
                before, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            waitForActualVolume()

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            slider.assertDoesNotExist()
            compose.runOnIdle { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0) }
            compose.onNodeWithTag("mini_player_volume").performClick()
            slider.assertIsDisplayed()
            waitForActualVolume()
        } finally {
            if (compose.onAllNodesWithTag("mini_player_volume_slider").fetchSemanticsNodes().isNotEmpty()) {
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            }
            compose.runOnIdle { audio.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0) }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        // Semantics can disappear before a platform popup's exit frame is committed.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        android.os.SystemClock.sleep(350)
        val label = InstrumentationRegistry.getArguments().getString("viewport") ?: "phone"
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "cirrus-style-$label-$name.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}
