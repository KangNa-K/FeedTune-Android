package cc.feedtune.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.Chapter
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.settings.*
import cc.feedtune.android.ui.FeedTuneTheme
import cc.feedtune.android.ui.LocalAppSettings
import cc.feedtune.android.ui.LocalContentRepository
import cc.feedtune.android.ui.LocalMotionPolicy
import cc.feedtune.android.ui.MotionPolicy
import cc.feedtune.android.ui.PlayerTextPanel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class CirrusInterfaceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: CirrusFixture
    private var playlistId: String? = null
    private lateinit var original: AppSettings
    @Before fun prepare() {
        fixture = CirrusFixture()
        original = runBlocking { app.settings.awaitLoaded() }
        app.settings.update { AppSettings(reducedMotion = true, seedSource = SeedSource.FIXED) }
        compose.waitUntil(10000) { app.settings.settings.value.reducedMotion }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-music.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(15000) { app.repository.library.value.feeds.any { it.sourceUrl.startsWith(fixture.baseUrl) } }
    }
    @After fun clean() {
        // Animated playback intentionally keeps scheduling frames; stop it before awaiting idle.
        compose.activity.runOnUiThread { if (app.playback.state.value.isPlaying) app.playback.toggle() }
        runBlocking {
            playlistId?.let { app.repository.deletePlaylist(it) }
            app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }.forEach { app.repository.deleteFeed(it.id) }
        }
        app.settings.update { original }
        fixture.close()
    }
    @Test fun readerTabsPreserveDescriptionChaptersAndSeekableTranscriptOrLyrics() {
        for (mode in PlaybackMode.entries) for (cirrus in listOf(false, true)) {
            val seeks = showReaderPanel(mode, cirrus, withText = true, initialTab = 2)
            compose.onNodeWithTag("player_description_tab").assertTextEquals("简介").assertIsSelected()
            compose.onNodeWithTag("episode_description").assertTextContains("保留节目简介")
            val chapters = compose.onNodeWithTag("player_chapters_tab").assertTextEquals("章节 · 1")
            val textTag = if (mode == PlaybackMode.MUSIC) "player_lyrics_tab" else "player_transcript_tab"
            val text = compose.onNodeWithTag(textTag).assertTextEquals(if (mode == PlaybackMode.MUSIC) "歌词" else "逐字稿")
            assertTrue("The text tab follows chapters", chapters.getUnclippedBoundsInRoot().right <= text.getUnclippedBoundsInRoot().left)
            listOf("文本", "导入", "发布者").forEach { compose.onNodeWithText(it, substring = false).assertDoesNotExist() }
            listOf("text_import", "text_load_publisher").forEach { compose.onNodeWithTag(it).assertDoesNotExist() }
            if (mode == PlaybackMode.MUSIC) compose.onNodeWithTag("text_search_lyrics").assertExists()
            else compose.onNodeWithTag("text_search_lyrics").assertDoesNotExist()

            chapters.performClick().assertIsSelected()
            compose.onNodeWithText("章节跳转测试", substring = false).performClick()
            text.performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("player_timed_text").performScrollToNode(hasTestTag("player_text_cue:0"))
            if (cirrus && mode == PlaybackMode.PODCAST) capture("podcast-transcript-tabs")
            compose.onNodeWithTag("player_text_cue:0").assertIsDisplayed().performClick()
            assertEquals("Both readers preserve chapter seek and the saved text offset", listOf(60_000L, 11_250L), seeks)
        }
    }

    @Test fun readerEmptyStatesExplainChapterSourcesAndOfferPodcastOnlyTranscriptRetry() {
        val retry = "暂无逐字稿，可在右上角菜单选择“匹配逐字稿”重试。"
        for (mode in PlaybackMode.entries) for (showTools in listOf(true, false)) {
            showReaderPanel(mode, cirrus = true, withText = false, showTools = showTools)
            if (mode == PlaybackMode.PODCAST) compose.onNodeWithText(retry, substring = false).assertIsDisplayed()
            else compose.onNodeWithText(retry, substring = false).assertDoesNotExist()
            compose.onNodeWithText("导入文本或查看章节", substring = false).assertDoesNotExist()
            compose.onNodeWithTag("text_import").assertDoesNotExist()
            compose.onNodeWithTag("text_load_publisher").assertDoesNotExist()
            if (showTools) {
                if (mode == PlaybackMode.MUSIC) compose.onNodeWithTag("text_search_lyrics").assertExists()
                compose.onNodeWithTag("player_chapters_tab").assertTextEquals("章节 · 0").performClick()
                compose.onNodeWithText("本期暂无章节时间轴。章节来自节目简介或发布者提供的章节，与小宇宙登录状态无关。", substring = false).assertIsDisplayed()
            }
        }
    }

    private fun showReaderPanel(
        mode: PlaybackMode, cirrus: Boolean, withText: Boolean, showTools: Boolean = true, initialTab: Int = 0,
    ): MutableList<Long> {
        val application = app
        val source = application.repository
        val feed = source.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }.copy(mode = mode)
        val episode = source.library.value.episodes.first { it.feedId == feed.id }.copy(description = "保留节目简介", durationSeconds = 180.0)
        val document = EpisodeDocument(episode.id,
            cues = if (withText) listOf(TextCue("逐字稿与歌词共用的第一句", startMs = 10_000, endMs = 20_000)) else emptyList(),
            chapters = if (withText) listOf(Chapter("章节跳转测试", startMs = 60_000)) else emptyList(), offsetMs = 1_250)
        val repository = object : cc.feedtune.android.core.LocalContentRepository by source, LibraryRepository by source {
            override val library = MutableStateFlow(source.library.value.copy(feeds = listOf(feed), episodes = listOf(episode)))
            override val features = MutableStateFlow(LocalFeatures(documents = mapOf(episode.id to document)))
        }
        val seeks = mutableListOf<Long>()
        val playback = object : PlaybackActions by application.playback {
            override fun seekTo(positionMs: Long) { seeks += positionMs }
        }
        val state = PlayerSnapshot(episodeId = episode.id, durationMs = 180_000)
        val snackbar = SnackbarHostState()
        val settings = application.settings.settings.value
        val activity = compose.activity
        activity.runOnUiThread {
            activity.setContent {
                CompositionLocalProvider(LocalContentRepository provides repository, LocalAppSettings provides settings,
                    LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = true)) {
                    FeedTuneTheme {
                        key(mode, cirrus, withText, showTools) {
                            PlayerTextPanel(state, playback, episode, snackbar, Modifier.fillMaxSize(), active = false,
                                initialTab = initialTab, showTools = showTools, cirrus = cirrus)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        return seeks
    }

    @Test fun compactChannelCardFitsAboveFloatingPlayer() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = false, theme = ThemeMode.LIGHT) }
        val url = "${fixture.baseUrl}/feed-detail.xml"
        runBlocking { app.repository.importFeed(url, PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            val id = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == url }?.id
            id != null && app.repository.library.value.episodes.count { it.feedId == id } == 24
        }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedByDescending { it.publishedAt }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes.first(), episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        val pager = compose.onNodeWithTag("feed_detail_pager")
        fun assertPage(card: Boolean) {
            pager.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                if (card) "频道信息，第 1 页，共 2 页" else "单集列表，第 2 页，共 2 页"))
        }
        fun openList() {
            pager.performTouchInput { swipeUp(startY = height * .55f, endY = height * .1f, durationMillis = 300) }
            assertPage(false)
            compose.onNodeWithTag("feed_detail_list").assertIsDisplayed()
        }
        fun assertCard(label: String) {
            compose.waitForIdle()
            assertPage(true)
            fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            val card = bounds("feed_detail_card")
            val player = bounds("mini_player_bar")
            val viewport = bounds("feed_detail_pager")
            val cover = bounds("feed_detail_artwork")
            capture("floating-channel-$label")
            assertTrue("The complete card and rounded bottom fit above the capsule", card.bottom <= player.top)
            assertTrue("The pager continues behind the floating capsule", viewport.bottom > player.top + (player.bottom - player.top) / 2)
            assertEquals("The cover retains its full width inside the original 20dp insets",
                card.right - card.left - 40.dp, cover.right - cover.left)
            assertEquals("The full-width cover stays square", cover.right - cover.left, cover.bottom - cover.top)
            for (tag in listOf("feed_play_all", "feed_filter_menu", "feed_actions")) {
                val action = bounds(tag)
                assertTrue("$tag remains wholly inside the card", action.top >= card.top && action.bottom <= card.bottom)
                assertTrue("$tag remains wholly above the player", action.bottom <= player.top)
            }
        }
        assertCard("light")
        compose.onNodeWithTag("feed_actions").performClick()
        compose.onNodeWithText("频道信息与简介", substring = false).performClick()
        compose.onNode(hasText(feed.title, substring = false) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText("关闭", substring = false).performClick()
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        assertCard("dark")
        compose.activityRule.scenario.recreate()
        assertCard("recreated")
        openList()
        val capsule = compose.onNodeWithTag("feed_filter_sort_capsule").assertIsDisplayed().getUnclippedBoundsInRoot()
        val filter = compose.onNodeWithTag("feed_filter_menu").getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("feed_sort_menu").getUnclippedBoundsInRoot()
        val play = compose.onNodeWithTag("feed_detail_compact_play").getUnclippedBoundsInRoot()
        assertEquals("Filter and sort share one capsule row", filter.top, sort.top)
        assertEquals("The capsule stays centered beside playback", (sort.top + sort.bottom) / 2, (play.top + play.bottom) / 2)
        assertTrue("Both menu targets stay inside the capsule", filter.left >= capsule.left && sort.right <= capsule.right)
        assertEquals("The split capsule retains 48dp targets without an outer tray", 48.dp, capsule.bottom - capsule.top)
        capture("floating-list-capsule")
        compose.onNodeWithTag("feed_sort_menu").performClick()
        compose.onNodeWithTag("feed_sort:OLDEST").performClick()
        compose.onNodeWithTag("episode:${episodes.last().id}").assertIsDisplayed()
        compose.onNodeWithTag("feed_sort_menu").performClick()
        compose.onNodeWithTag("feed_sort:DEFAULT").performClick()
        val rows = compose.onNodeWithTag("feed_detail_list")
        rows.performScrollToIndex(2)
        rows.performTouchInput { swipeDown(startY = height * .05f, endY = height * .9f, durationMillis = 450) }
        assertPage(false)
        compose.onNodeWithTag("episode:${episodes.first().id}").assertIsDisplayed()
        capture("floating-list-at-top")
        // A second, fresh drag is required after the list has reached its top.
        rows.performTouchInput { swipeDown(startY = height * .05f, endY = height * .9f, durationMillis = 300) }
        assertCard("returned")
        openList()
        rows.performScrollToIndex(episodes.lastIndex)
        val finalRow = compose.onNodeWithTag("episode:${episodes.last().id}").assertIsDisplayed().getUnclippedBoundsInRoot()
        val player = compose.onNodeWithTag("mini_player_bar").getUnclippedBoundsInRoot()
        assertTrue("The final row can scroll completely clear of the player", finalRow.bottom <= player.top)
        capture("floating-list-bottom")
        compose.activityRule.scenario.recreate()
        assertPage(false)
        compose.onNodeWithTag("episode:${episodes.last().id}").assertIsDisplayed()
        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        val playerCapsule = compose.onNodeWithTag("cirrus_toolbar_capsule").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals("Detail and player capsules share their height",
            (capsule.bottom - capsule.top).value, (playerCapsule.bottom - playerCapsule.top).value, .01f)
        val playerSegment = compose.onNodeWithTag("cirrus_lyrics_toggle").getUnclippedBoundsInRoot()
        assertEquals("Two- and three-segment capsules share the same segment width",
            (filter.right - filter.left).value, (playerSegment.right - playerSegment.left).value, .5f)
        capture("shared-capsule-player")
    }

    @Test fun compactUpdatesUsesPagedCardAndCombinedMenus() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = false) }
        val url = "${fixture.baseUrl}/feed-detail.xml"
        runBlocking { app.repository.importFeed(url, PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            val feedId = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == url }?.id
            feedId != null && app.repository.library.value.episodes.count { it.feedId == feedId } == 24
        }
        chooseMusic()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("updates_entry"))
        compose.onNodeWithTag("updates_entry").performClick()
        val pager = compose.onNodeWithTag("updates_detail_pager").assertIsDisplayed()
        pager.performTouchInput { swipeUp(startY = height * .8f, endY = height * .1f, durationMillis = 300) }
        pager.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "单集列表，第 2 页，共 2 页"))
        val filter = compose.onNodeWithTag("updates_filter_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        val sort = compose.onNodeWithTag("updates_sort_menu").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals("Updates shares the single-row menu capsule", filter.top, sort.top)
        compose.onNodeWithTag("updates_sort_menu").performClick()
        compose.onNodeWithTag("updates_sort:OLDEST").performClick()
        compose.onNodeWithTag("updates_filter_menu").performClick()
        compose.onNodeWithTag("updates_filter:ALL").performClick()
        capture("floating-updates-list-capsule")
        compose.onNodeWithTag("updates_collection").performTouchInput {
            swipeDown(startY = height * .05f, endY = height * .9f, durationMillis = 300)
        }
        pager.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "频道信息，第 1 页，共 2 页"))
        compose.onNodeWithTag("updates_detail_card").assertIsDisplayed()
    }

    @Test fun channelDetailUsesCoverCardAndSearchableEpisodeTable() {
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = true, theme = ThemeMode.LIGHT) }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-detail.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            val feedId = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }?.id
            feedId != null && app.repository.library.value.episodes.count { it.feedId == feedId } == 24
        }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedByDescending { it.publishedAt }
        assertEquals(24, episodes.size)
        runBlocking {
            val duration = (episodes.first().durationSeconds * 1_000).toLong()
            app.repository.saveProgress(episodes.first().id, duration, duration)
        }
        chooseMusic()
        val width = compose.activity.resources.configuration.screenWidthDp
        val homeReference = if (width >= 1000) {
            compose.onNodeWithTag("navigation_home").performClick()
            if (compose.onAllNodesWithTag("home_section_tabs").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("home_section_tabs").performScrollToNode(hasText("最近更新", substring = false))
                compose.onNodeWithText("最近更新", substring = false).performClick()
            }
            val homeEpisode = episodes.firstOrNull { episode ->
                compose.onAllNodesWithTag("home_update:${episode.id}").fetchSemanticsNodes().isNotEmpty()
            }
            assertNotNull("At least one imported channel episode appears in home recent updates", homeEpisode)
            val episode = requireNotNull(homeEpisode)
            val artwork = compose.onNodeWithTag("episode_artwork:${episode.id}", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithTag("episode_title:${episode.id}", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            episode.id to ((artwork.right - artwork.left) to (title.bottom - title.top))
        } else null
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("library_grid").assertDoesNotExist()
        if (width >= 1000) {
            compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
            val card = compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot
            val list = compose.onNodeWithTag("feed_episode_pane").fetchSemanticsNode().boundsInRoot
            assertTrue("The cover card stays to the left of the episode pane", card.right < list.left)
            assertEquals("Card and episode pane align at the top", card.top, list.top, 1f)
            homeReference?.let { (episodeId, homeMetrics) ->
                compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:$episodeId"))
                val artwork = compose.onNodeWithTag("episode_artwork:$episodeId", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val title = compose.onNodeWithTag("episode_title:$episodeId", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val channelCoverSize = artwork.right - artwork.left
                assertEquals("The channel row retains square artwork", channelCoverSize, artwork.bottom - artwork.top, 1f)
                assertTrue("The channel cover shares the home size range while the dashboard fits its height budget",
                    channelCoverSize >= homeMetrics.first - 1f && channelCoverSize <= homeMetrics.first + with(compose.density) { 8.dp.toPx() })
                assertTrue("Channel titles may use a second line with the home row's line height",
                    title.height >= homeMetrics.second - 1f && title.height <= homeMetrics.second * 2 + 1f)
                compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
            }
            compose.onNodeWithContentDescription("返回资料库").assertDoesNotExist()
            compose.onNodeWithTag("toggle_sidebar").assertDoesNotExist()
            capture("channel-detail-toolbar-check")
            val detail = compose.onNodeWithTag("feed_detail").fetchSemanticsNode().boundsInRoot
            assertEquals("Only the page inset separates the card from the safe content area", with(compose.density) { 12.dp.toPx() }, card.top - detail.top, 1f)
            val persistentSearch = compose.onAllNodesWithTag("library_search").fetchSemanticsNodes().isNotEmpty()
            val searchControl = compose.onNodeWithTag(if (persistentSearch) "library_search" else "feed_search_button").assertIsDisplayed()
            if (persistentSearch) searchControl.assertIsNotFocused()
            val searchBounds = searchControl.fetchSemanticsNode().boundsInRoot
            val filters = compose.onNodeWithTag("feed_episode_filters").fetchSemanticsNode().boundsInRoot
            val sort = compose.onNodeWithTag("feed_sort_menu").fetchSemanticsNode().boundsInRoot
            val play = compose.onNodeWithTag("feed_play_all").fetchSemanticsNode().boundsInRoot
            assertEquals("Filtering sits beside the channel play button", play.center.y, filters.center.y, 1f)
            assertTrue("Filtering belongs to the channel card", filters.left >= card.left && filters.right <= card.right)
            assertEquals("Search and sorting share one row", searchBounds.center.y, sort.center.y, 1f)
            assertTrue("Search sits next to sorting", searchBounds.right <= sort.left)
            assertEquals("The channel card fills the episode pane height", list.bottom, card.bottom, 1f)
            val toolbar = compose.onNodeWithTag("feed_episode_toolbar").fetchSemanticsNode().boundsInRoot
            val viewport = compose.onNodeWithTag("feed_detail_list").fetchSemanticsNode().boundsInRoot
            assertTrue("The toolbar reserves space above the rows", toolbar.bottom <= viewport.top)
            compose.onNodeWithTag("feed_detail_description").assertIsDisplayed().assertTextContains("把平凡的日子", substring = true)
            compose.onNodeWithTag("feed_episode_columns").assertDoesNotExist()
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes[15].id}"))
            assertEquals("Scrolling episodes keeps the channel card fixed", card, compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
            capture("channel-detail-light")
            compose.onNodeWithTag("feed_actions").performClick()
            listOf("小宇宙完整目录与官方收听", "下载当前筛选的 24 集", "将当前筛选标记为已播放", "将当前筛选标记为未播放", "将当前筛选从新单集中移除", "频道简介").forEach {
                compose.onNodeWithText(it, substring = false).assertDoesNotExist()
            }
            compose.onNodeWithText("编辑频道信息", substring = false).assertIsDisplayed().performClick()
            compose.onNodeWithText("取消", substring = false).performClick()
            val favoriteTag = "episode_favorite:${episodes[0].id}"
            compose.onNodeWithTag(favoriteTag).assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == episodes[0].id }.favorite }
            compose.onNodeWithTag(favoriteTag).performClick()
            compose.waitUntil(10_000) { !app.repository.library.value.episodes.first { it.id == episodes[0].id }.favorite }
            // Filtering follows the statuses offered in this mode and search stays in the episode pane.
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:已播放").performClick()
            compose.onNodeWithTag("episode:${episodes[0].id}").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes[1].id}").assertDoesNotExist()
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:全部").performClick()
            openChannelSearch()
            val search = compose.onNodeWithTag("library_search").assertIsDisplayed()
            assertTrue("Search belongs to the right column", search.fetchSemanticsNode().boundsInRoot.left > card.right)
            search.performTextReplacement("第12集")
            compose.onNodeWithTag("episode:${episodes[11].id}").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes[0].id}").assertDoesNotExist()
            compose.onNodeWithTag("library_grid").assertDoesNotExist()
            compose.onNodeWithTag("library_search").performTextReplacement("没有这样的单集")
            compose.onNodeWithText("没有匹配的单集").assertIsDisplayed()
            compose.onNodeWithTag("feed_play_all").assertIsNotEnabled()
            compose.onNodeWithContentDescription("清除搜索").performClick()
            compose.onNodeWithTag("library_search").assertIsDisplayed()
            dismissChannelSearch()
            openChannelSearch()
            compose.onNodeWithTag("library_search").performTextReplacement("第12集")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("library_search").assertTextEquals("第12集")
            compose.onNodeWithTag("episode:${episodes[11].id}").assertIsDisplayed()
            dismissChannelSearch()
            if (compose.onAllNodesWithTag("feed_sort_menu").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag("feed_sort_menu").performClick()
            compose.onNodeWithTag("feed_sort:OLDEST").performClick()
            compose.onNodeWithTag("episode:${episodes.last().id}").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes.first().id}").assertDoesNotExist()
            capture("channel-detail-sorted")
            app.settings.update { it.copy(theme = ThemeMode.DARK) }
            compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
            compose.waitForIdle()
            capture("channel-detail-dark")
            // Moving the toolbar actions into the card preserves refresh and delete confirmation.
            compose.onNodeWithTag("feed_actions").performClick()
            compose.onNodeWithText("刷新订阅", substring = false).assertIsEnabled().performClick()
            val refreshMessage = "「${feed.title}」已刷新"
            compose.waitUntil(15_000) { compose.onAllNodesWithText(refreshMessage, substring = false).fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(6_000)
            compose.waitForIdle()
            compose.onNodeWithText(refreshMessage, substring = false).assertDoesNotExist()
            compose.onNodeWithTag("feed_actions").performClick()
            compose.onNodeWithText("删除订阅", substring = false).performClick()
            compose.onNodeWithText("删除订阅？", substring = false).assertIsDisplayed()
            compose.onNodeWithText("保留订阅", substring = false).performClick()
            compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes.last().id}").assertIsDisplayed()
            // Playback uses the displayed order, including after recreation.
            compose.runOnIdle { app.playback.setShuffle(false) }
            compose.onNodeWithTag("feed_play_all").assertIsDisplayed().performClick()
            compose.waitUntil(20_000) { app.playback.state.value.episodeId == episodes.last().id && app.playback.state.value.isPlaying }
            assertEquals(episodes.reversed().map { it.id }, app.playback.state.value.queueIds)
            compose.runOnIdle { app.playback.toggle() }
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes.first().id}"))
            val finalRow = compose.onNodeWithTag("episode:${episodes.first().id}").fetchSemanticsNode().boundsInRoot
            val viewportEnd = compose.onNodeWithTag("feed_detail_list").fetchSemanticsNode().boundsInRoot
            val miniPlayer = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("The final episode stays fully inside the list", finalRow.bottom <= viewportEnd.bottom + 1f)
            assertTrue("The mini player reserves its own space below the list", viewportEnd.bottom <= miniPlayer.top)
            capture("channel-detail-flat-mini-player")
        } else {
            compose.onNodeWithTag("feed_detail_split").assertDoesNotExist()
            compose.onNodeWithTag("feed_detail_card").assertIsDisplayed()
            capture("channel-detail-compact")
            val filterMenu = compose.onNodeWithTag("feed_filter_menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val play = compose.onNodeWithTag("feed_play_all").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("Compact filtering sits beside playback", filterMenu.center.y, play.center.y, 1f)
            capture("channel-detail-compact-controls")
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:已播放").performClick()
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes[0].id}"))
            compose.onNodeWithTag("episode:${episodes[0].id}").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes[1].id}").assertDoesNotExist()
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:全部").performClick()
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes[0].id}"))
            compose.onNodeWithTag("episode:${episodes[0].id}").assertIsDisplayed()
            compose.onNodeWithContentDescription("${episodes[0].title}的更多操作").performClick()
            compose.onNodeWithText("加入待播", substring = false).assertIsDisplayed()
        }
    }
    @Test fun podcastChannelKeepsDescriptionInlineAndRemovesBulkActions() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1000)
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = false, theme = ThemeMode.LIGHT) }
        val url = "${fixture.baseUrl}/feed-detail-podcast.xml"
        runBlocking { app.repository.importFeed(url, PlaybackMode.PODCAST) }
        compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.sourceUrl == url } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
        val description = "这是作者下方直接展示的频道简介。".repeat(40)
        runBlocking { app.repository.editFeed(feed.id, feed.customTitle, "<p>$description</p>", feed.customArtworkUrl, feed.sourceUrl, feed.mode) }
        compose.onNodeWithContentDescription("切换内容模式").performClick()
        compose.onNodeWithText("播客", substring = false).performClick()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("feed_detail_description").assertIsDisplayed().assertTextEquals(description)
        compose.onNodeWithTag("feed_description_toggle").performScrollTo().assertTextEquals("展开简介").performClick()
        compose.onNodeWithTag("feed_description_toggle").performScrollTo().assertTextEquals("收起简介").performClick()
        compose.onNodeWithTag("feed_detail_artwork").performScrollTo()
        compose.onNodeWithTag("feed_play_all").assertIsDisplayed()
        compose.onNodeWithTag("feed_actions").performClick()
        listOf("小宇宙完整目录与官方收听", "下载当前筛选的 24 集", "将当前筛选标记为已播放", "将当前筛选标记为未播放", "将当前筛选从新单集中移除", "频道简介").forEach {
            compose.onNodeWithText(it, substring = false).assertDoesNotExist()
        }
        listOf("编辑频道信息", "刷新订阅", "删除订阅").forEach { compose.onNodeWithText(it, substring = false).assertIsDisplayed() }
        capture("channel-detail-remaining-menu")
        compose.onNodeWithText("编辑频道信息", substring = false).performClick()
        compose.onNodeWithText("取消", substring = false).performClick()
        compose.onNodeWithTag("feed_search_button").assertDoesNotExist()
        compose.onNodeWithTag("library_search").assertIsNotFocused()
        compose.onNodeWithTag("library_search").assertIsDisplayed().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("library_search").assertIsDisplayed().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("library_search").assertDoesNotExist()
        compose.onNodeWithTag("library_grid").assertIsDisplayed()
    }
    @Test fun channelPlaybackFilterAndCompletionPersist() {
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = true, theme = ThemeMode.LIGHT) }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-detail.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            val feedId = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }?.id
            feedId != null && app.repository.library.value.episodes.count { it.feedId == feedId } == 24
        }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedByDescending { it.publishedAt }
        val target = episodes[1]
        chooseMusic()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        val split = compose.onAllNodesWithTag("feed_detail_split").fetchSemanticsNodes().isNotEmpty()
        fun selectFilter(label: String) {
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:$label").performClick()
        }
        fun reopenChannel(expected: String) {
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
            compose.onNodeWithTag("feed:${feed.id}").performClick()
            compose.onNodeWithTag("feed_filter_menu").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected))
        }
        compose.onAllNodes(hasTestTag("feed_filter_menu") and hasAnyAncestor(hasTestTag("feed_episode_toolbar"))).assertCountEquals(0)
        selectFilter("未播放")
        reopenChannel("未播放")
        if (!split) compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${target.id}"))
        compose.onNodeWithContentDescription("${target.title}的更多操作").performClick()
        compose.onNodeWithText("标记为已播完", substring = false).assertIsDisplayed()
        capture("channel-completion-menu")
        compose.onNodeWithTag("episode_played:${target.id}").performClick()
        compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == target.id }.played }
        compose.onNodeWithTag("episode:${target.id}").assertDoesNotExist()
        selectFilter("已播放")
        reopenChannel("已播放")
        if (!split) compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${target.id}"))
        compose.onNodeWithTag("episode:${target.id}").assertIsDisplayed()
        compose.onNodeWithTag("episode:${episodes[2].id}").assertDoesNotExist()
        capture("channel-completion-played-filter")
        compose.activityRule.scenario.recreate()
        if (!split) compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${target.id}"))
        compose.onNodeWithTag("episode:${target.id}").assertIsDisplayed()
        compose.onNodeWithTag("episode:${episodes[2].id}").assertDoesNotExist()
        compose.onNodeWithContentDescription("${target.title}的更多操作").performClick()
        compose.onNodeWithText("标记为未播放", substring = false).assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { !app.repository.library.value.episodes.first { it.id == target.id }.played }
        compose.onNodeWithTag("episode:${target.id}").assertDoesNotExist()
        selectFilter("未播放")
        if (!split) compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${target.id}"))
        compose.onNodeWithTag("episode:${target.id}").assertIsDisplayed()
        selectFilter("全部")
        reopenChannel("全部")
        if (split) {
            app.settings.update { it.copy(dockPlayer = true) }
            compose.onNodeWithTag("feed_play_all").performClick()
            compose.waitUntil(20_000) { app.playback.state.value.isPlaying }
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            compose.onNodeWithTag("feed_filter_menu").assertIsDisplayed()
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes[15].id}"))
            compose.onNodeWithTag("feed_detail_compact_header").assertIsDisplayed()
            compose.onAllNodesWithTag("feed_filter_menu").assertCountEquals(1)
            compose.onNodeWithTag("feed_filter_menu").performClick()
            compose.onNodeWithTag("feed_filter:未播放").performClick()
            compose.onNodeWithTag("feed_filter_menu").assertIsDisplayed()
            capture("channel-filter-docked")
            compose.runOnIdle { app.playback.toggle() }
        }
    }
    @Test fun homeRecentUpdatesShowsFourWithMoreOpeningTheFullCollection() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 600)
        chooseMusic()
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-detail.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            app.repository.library.value.feeds.any { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }
                && app.repository.library.value.episodes.count { episode ->
                    val feed = app.repository.library.value.feeds.firstOrNull { it.id == episode.feedId }
                    feed?.sourceUrl == "${fixture.baseUrl}/feed-detail.xml"
                } == 24
        }
        val musicFeedIds = app.repository.library.value.feeds.filter { it.mode == PlaybackMode.MUSIC }.map { it.id }.toSet()
        val updates = app.repository.library.value.episodes.filter { it.feedId in musicFeedIds }.sortedByDescending { it.publishedAt }
        val first = updates.first()

        if (compose.onAllNodesWithTag("home_sections").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("home_section_tabs").performScrollToNode(hasText("最近更新", substring = false))
            compose.onNodeWithText("最近更新", substring = false).performClick()
        }
        val updateList = compose.onNodeWithTag("home_updates_list").assertIsDisplayed()
        compose.onNodeWithTag("home_update:${first.id}").assertIsDisplayed()
        val preview = updates.take(4)
        preview.forEach { episode ->
            updateList.performScrollToNode(hasTestTag("home_update:${episode.id}"))
            compose.onNodeWithTag("home_update:${episode.id}").assertIsDisplayed()
        }
        compose.onNodeWithTag("home_update:${updates[4].id}").assertDoesNotExist()
        compose.onNodeWithText("查看更多", substring = false).assertDoesNotExist()
        compose.onNodeWithTag("home_updates_more").assertContentDescriptionEquals("查看更多").performClick()
        compose.onNodeWithTag("updates_collection").assertIsDisplayed()
        compose.onNodeWithTag("updates_collection").performScrollToNode(hasTestTag("episode:${updates.last().id}"))
        compose.onNodeWithTag("episode:${updates.last().id}").assertIsDisplayed()
        compose.onNodeWithTag("updates_collection").performScrollToIndex(0)
        val wide = compose.activity.resources.configuration.screenWidthDp >= 1000
        if (wide) {
            compose.onNodeWithTag("updates_detail_split").assertIsDisplayed()
            val card = compose.onNodeWithTag("updates_detail_card").fetchSemanticsNode().boundsInRoot
            val pane = compose.onNodeWithTag("updates_episode_pane").fetchSemanticsNode().boundsInRoot
            assertTrue("The collection uses the same left card and right list as channel detail", card.right < pane.left)
            assertEquals(card.top, pane.top, 1f)
            assertEquals(card.bottom, pane.bottom, 1f)
            val toolbar = compose.onNodeWithTag("updates_episode_toolbar").fetchSemanticsNode().boundsInRoot
            val rows = compose.onNodeWithTag("updates_collection").fetchSemanticsNode().boundsInRoot
            assertTrue("The toolbar stays above the scrolling rows", toolbar.bottom <= rows.top)
            compose.onNodeWithTag("updates_actions").performClick()
            compose.onNodeWithTag("updates_clear_filtered").performClick()
            compose.onNodeWithText("清除", substring = false).performClick()
            compose.waitUntil(10_000) {
                app.repository.library.value.episodes.filter { it.feedId in musicFeedIds }.all { it.newEpisodesDismissedAt != null }
            }
            compose.onNodeWithTag("updates_filter_menu").performClick()
            compose.onNodeWithTag("updates_filter:DISMISSED").performClick()
            compose.onNodeWithTag("updates_collection").performScrollToNode(hasTestTag("episode:${first.id}"))
            compose.onNodeWithTag("updates_actions").performClick()
            compose.onNodeWithTag("updates_restore_filtered").performClick()
            compose.onNodeWithText("恢复", substring = false).performClick()
            compose.waitUntil(10_000) {
                app.repository.library.value.episodes.filter { it.feedId in musicFeedIds }.all { it.newEpisodesDismissedAt == null }
            }
            compose.onNodeWithTag("updates_filter_menu").performClick()
            compose.onNodeWithTag("updates_filter:NEW").performClick()
        } else {
            compose.onNodeWithTag("updates_detail_split").assertDoesNotExist()
            compose.onNodeWithTag("updates_collection").performScrollToNode(hasTestTag("updates_episode_toolbar"))
        }
        compose.onNodeWithTag("updates_search_button").performClick()
        compose.onNodeWithTag("updates_search").performTextInput(first.title)
        compose.onNodeWithTag("updates_collection").performScrollToNode(hasTestTag("episode:${first.id}"))
        compose.onNodeWithTag("episode:${first.id}").assertIsDisplayed()
        compose.onNodeWithTag("updates_search_button").performClick()
        compose.onNodeWithTag("updates_sort_menu").performClick()
        compose.onNodeWithTag("updates_sort:TITLE").performClick()
        capture(if (wide) "updates-detail-tablet" else "updates-detail-phone")
        if (wide) {
            compose.onNodeWithTag("updates_play_all").performClick()
            compose.waitUntil(20_000) { app.playback.state.value.isPlaying }
            compose.runOnIdle { app.playback.toggle() }
            app.settings.update { it.copy(dockPlayer = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer }
            compose.waitForIdle()
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            compose.onNodeWithTag("updates_detail_split").assertDoesNotExist()
            compose.onNodeWithTag("updates_collection").performScrollToNode(hasTestTag("episode:${updates.last().id}"))
            compose.onNodeWithTag("updates_detail_compact_header").assertIsDisplayed()
            capture("updates-detail-docked")
        }
    }
    @Test fun channelCardsAlignWithSidebarAndDock() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1240)
        app.settings.update { it.copy(dockPlayer = true, sidebarExpanded = true, theme = ThemeMode.LIGHT) }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-detail.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }
        val longDescription = "频道简介保持紧凑，完整内容可在限定区域内滚动阅读。".repeat(80)
        runBlocking { app.repository.editFeed(feed.id, feed.customTitle, longDescription, feed.customArtworkUrl, feed.sourceUrl, feed.mode) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes.first(), episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        fun assertLayoutChangesWithDock(state: String) {
            compose.onNodeWithTag("feed_episode_pane").assertIsDisplayed()
            compose.onNodeWithTag("feed_detail_split").assertDoesNotExist()
            val card = compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot
            val artwork = compose.onNodeWithTag("feed_detail_artwork").fetchSemanticsNode().boundsInRoot
            val pane = compose.onNodeWithTag("feed_episode_pane").fetchSemanticsNode().boundsInRoot
            assertEquals("The docked channel banner spans the episode pane", pane.width, card.width, 1f)
            assertEquals("The docked cover stays compact and square", with(compose.density) { 136.dp.toPx() }, artwork.width, 1f)
            assertEquals("The docked cover stays square", artwork.width, artwork.height, 1f)
            compose.onNodeWithTag("side_player_header").performTouchInput { swipeRight() }
            compose.waitUntil(5_000) { !app.settings.settings.value.dockPlayer }
            compose.onNodeWithTag("side_player").assertDoesNotExist()
            compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
            compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
            val undockedCard = compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot
            val undockedArtwork = compose.onNodeWithTag("feed_detail_artwork").fetchSemanticsNode().boundsInRoot
            assertTrue("The undocked layout restores a fixed-width information card", undockedCard.width < card.width)
            assertTrue("The undocked layout restores a large square cover", undockedArtwork.width > artwork.width)
            assertEquals("The cover stays square", undockedArtwork.width, undockedArtwork.height, 1f)
            capture("channel-layout-$state-undocked")
            compose.onNodeWithTag("dock_player").performClick()
            compose.waitUntil(5_000) { app.settings.settings.value.dockPlayer }
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            compose.onNodeWithTag("feed_episode_pane").assertIsDisplayed()
            compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
            val redockedCard = compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot
            assertEquals("$state: reopening the player restores the horizontal banner", card, redockedCard)
            capture("channel-layout-$state-docked")
        }
        fun assertAligned(state: String) {
            compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
            compose.waitForIdle()
            val card = compose.onNodeWithTag("feed_detail_card").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val pane = compose.onNodeWithTag("feed_episode_pane").fetchSemanticsNode().boundsInRoot
            val dock = compose.onNodeWithTag("side_player").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val modePicker = compose.onNodeWithTag("mode_picker").fetchSemanticsNode().boundsInRoot
            val settings = compose.onNodeWithTag("navigation_settings").fetchSemanticsNode().boundsInRoot
            val channelList = compose.onNodeWithTag("library_sidebar").fetchSemanticsNode().boundsInRoot
            val surface = compose.onNodeWithTag("library_surface").fetchSemanticsNode().boundsInRoot
            val inset = with(compose.density) { 12.dp.toPx() }
            assertEquals("The channel shell and player align at the top", surface.top, dock.top, 1f)
            assertEquals("The channel shell and player align at the bottom", surface.bottom, dock.bottom, 1f)
            assertEquals("The card has the shared top inset", inset, card.top - surface.top, 1f)
            assertEquals("The card has the shared left inset", inset, card.left - surface.left, 1f)
            assertEquals("The episode pane has the shared right inset", inset, surface.right - pane.right, 1f)
            assertEquals("The shell and dock use the shared gutter", inset, dock.left - surface.right, 1f)
            val artwork = compose.onNodeWithTag("feed_detail_artwork").fetchSemanticsNode().boundsInRoot
            val horizontalCoverInset = with(compose.density) { 20.dp.toPx() }
            assertEquals("Artwork has room inside the channel card", with(compose.density) { 16.dp.toPx() }, artwork.top - card.top, 1f)
            assertEquals("Artwork shares the card's content inset", horizontalCoverInset, artwork.left - card.left, 1f)
            assertEquals("The docked artwork remains a compact square", with(compose.density) { 136.dp.toPx() }, artwork.width, 1f)
            assertEquals("The docked artwork remains square", artwork.width, artwork.height, 1f)
            val description = compose.onNodeWithTag("feed_detail_description").assertIsDisplayed()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            description.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals("The collapsed channel description occupies only two lines", 2, layouts.single().lineCount)
            val count = compose.onNodeWithTag("feed_detail_count").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val toggle = compose.onNodeWithTag("feed_description_toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("The episode count and description action share one footer row", count.center.y, toggle.center.y, 1f)
            assertEquals("Navigation and player share the safe top edge", dock.top, modePicker.top - with(compose.density) { 12.dp.toPx() }, 1f)
            assertEquals("The channel list and player share the safe bottom edge", channelList.bottom, dock.bottom, 1f)
            assertEquals("The episode pane stays inside the shell beside the player", inset * 2, dock.left - pane.right, 1f)
            compose.onNodeWithTag("feed_episode_pane").assertIsDisplayed()
            compose.onNodeWithTag("feed_detail_split").assertDoesNotExist()
            assertEquals("The docked channel banner and episode pane share the top edge", card.top, pane.top, 1f)
            assertEquals("The docked channel banner fills the episode pane", card.right, pane.right, 1f)
            android.util.Log.i("ChannelAlignmentTest", "$state: card=$card, pane=$pane, modePicker=$modePicker, settings=$settings, dock=$dock")
            capture("channel-aligned-$state")
            if (state == "expanded-light") {
                compose.onNodeWithTag("feed_description_toggle").performClick().assertTextEquals("收起简介")
                val expanded = compose.onNodeWithTag("feed_detail_description").assertIsDisplayed()
                assertTrue("Long descriptions stay within a bounded reading area", expanded.fetchSemanticsNode().boundsInRoot.height <= with(compose.density) { 144.dp.toPx() } + 1f)
                val scroll = expanded.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                assertTrue("The full description remains available by scrolling", scroll.maxValue() > 0f)
                expanded.performTouchInput { swipeUp() }
                assertTrue("Scrolling the description advances its own reading position", expanded.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
                compose.onNodeWithTag("feed_play_all").assertIsDisplayed()
                capture("channel-description-expanded-bounded")
                compose.onNodeWithTag("feed_description_toggle").performClick().assertTextEquals("展开简介")
                assertEquals("Collapsing the description restores the compact banner", card, compose.onNodeWithTag("feed_detail_card").fetchSemanticsNode().boundsInRoot)
            }
            val search = compose.onNodeWithTag("library_search").assertIsDisplayed()
            if (state == "expanded-light") search.assertIsNotFocused()
            compose.onNodeWithTag("feed_search_button").assertDoesNotExist()
            val searchBounds = search.fetchSemanticsNode().boundsInRoot
            val playBounds = compose.onNodeWithTag("feed_play_all").fetchSemanticsNode().boundsInRoot
            assertEquals("The default search field stays on the action row", playBounds.center.y, searchBounds.center.y, 1f)
            assertTrue("The search field reserves a compact part of the pane", searchBounds.width < pane.width / 2)
            compose.onAllNodes(hasText("1", substring = false) and hasAnyAncestor(hasTestTag("feed_detail_list")), useUnmergedTree = true).assertCountEquals(0)
            search.performTextReplacement("第12集")
            compose.onNodeWithTag("episode:${episodes.first { it.title.startsWith("第12集") }.id}").assertIsDisplayed()
            capture("channel-search-filtered-$state")
            compose.onNodeWithContentDescription("清除搜索").performClick()
            compose.onNodeWithTag("library_search").assertIsDisplayed().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")),
            )
            if (state == "expanded-light") {
                app.settings.update { it.copy(reducedMotion = false) }
                compose.waitUntil(5_000) { !app.settings.settings.value.reducedMotion }
                compose.onNodeWithTag("feed_detail_list").performTouchInput { swipeUp(durationMillis = 600) }
                compose.onNodeWithTag("feed_detail_compact_header").assertIsDisplayed()
                capture("channel-detail-gesture-collapsed")
                compose.onNodeWithTag("feed_detail_list").performTouchInput { swipeDown(durationMillis = 600) }
                compose.onNodeWithTag("feed_detail_card").assertIsDisplayed()
                compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
                app.settings.update { it.copy(reducedMotion = true) }
                compose.waitUntil(5_000) { app.settings.settings.value.reducedMotion }
                compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episodes[15].id}"))
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("feed_detail_compact_header").fetchSemanticsNodes().isNotEmpty()
                }
                val compact = compose.onNodeWithTag("feed_detail_compact_header").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("The compact channel header sticks to the episode pane", pane.top, compact.top, 1f)
                val search = compose.onNodeWithTag("library_search").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("The compact channel controls share one row", compact.center.y, search.center.y, 1f)
                capture("channel-detail-collapsed-header")
                compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
                compose.onNodeWithTag("feed_detail_card").assertIsDisplayed()
            }
        }
        assertAligned("expanded-light")
        assertLayoutChangesWithDock("expanded-light")
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
        assertAligned("collapsed-light")
        assertLayoutChangesWithDock("collapsed-light")
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        assertAligned("collapsed-dark")
        assertLayoutChangesWithDock("collapsed-dark")
        compose.activityRule.scenario.recreate()
        assertAligned("recreated-dark")
        assertLayoutChangesWithDock("recreated-dark")
    }
    @Test fun homeControlsStayAlignedAcrossSidebarAndCompactLayouts() {
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = true, miniQueue = true, miniFavorite = true) }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer && app.settings.settings.value.sidebarExpanded }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
            app.repository.importFeed("${fixture.baseUrl}/feed-weekend.xml", PlaybackMode.MUSIC)
            episodes.forEachIndexed { index, episode ->
                app.repository.saveProgress(episode.id, (30_000L + index * 10_000), 180_000)
                app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - index * 60_000, 18_000)
            }
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        val play = compose.onNodeWithTag("home_hero_play").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The hero play button is a wide capsule", play.width > play.height * 1.5f)
        compose.onNodeWithText("接着听", substring = false).assertDoesNotExist()
        fun assertMiniCentered() {
            val bar = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val home = compose.onNodeWithTag("library_home").fetchSemanticsNode().boundsInRoot
            val group = compose.onNodeWithTag("mini_player_group").fetchSemanticsNode().boundsInRoot
            assertEquals("The toolbar and separate dock FAB are centered together", home.center.x, group.center.x, 1f)
            val toggle = compose.onNodeWithTag("player_toggle").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithTag("mini_player").fetchSemanticsNode().boundsInRoot
            assertEquals("Cover/title and play control share a center line", title.center.y, toggle.center.y, 1f)
            compose.onAllNodesWithTag("dock_player").fetchSemanticsNodes().firstOrNull()?.let { dock ->
                assertEquals("Dock control shares the capsule center line", bar.center.y, dock.boundsInRoot.center.y, 1f)
                assertTrue("The dock FAB sits beside the capsule", dock.boundsInRoot.left > bar.right)
            }
        }
        assertMiniCentered()
        val width = compose.activity.resources.configuration.screenWidthDp
        capture("polish-home-expanded")
        if (width >= 840) {
            val homeIcon = compose.onNodeWithTag("navigation_home:icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val libraryIcon = compose.onNodeWithTag("navigation_library:icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val firstFeed = compose.onNodeWithTag("sidebar:feed:${feed.id}").fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
            compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
            compose.waitForIdle()
            val collapsedHome = compose.onNodeWithTag("navigation_home:icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val collapsedLibrary = compose.onNodeWithTag("navigation_library:icon", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(homeIcon.center.x, collapsedHome.center.x, 1f)
            assertEquals(homeIcon.center.y, collapsedHome.center.y, 1f)
            assertEquals(libraryIcon.center.y, collapsedLibrary.center.y, 1f)
            assertEquals(firstFeed.top, compose.onNodeWithTag("sidebar:feed:${feed.id}").fetchSemanticsNode().boundsInRoot.top, 1f)
            compose.onNodeWithText("资料库", substring = false).assertDoesNotExist()
            compose.onNodeWithTag("navigation_library").assertContentDescriptionEquals("资料库")
            assertMiniCentered()
            capture("polish-home-collapsed")
            compose.onNodeWithTag("sidebar").performTouchInput { swipeRight() }
            compose.waitUntil(10_000) { app.settings.settings.value.sidebarExpanded }
        } else if (width < 600) {
            val add = compose.onNodeWithTag("library_menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val home = compose.onNodeWithTag("navigation_home").fetchSemanticsNode().boundsInRoot
            val library = compose.onNodeWithTag("navigation_library").fetchSemanticsNode().boundsInRoot
            val settings = compose.onNodeWithTag("navigation_settings").fetchSemanticsNode().boundsInRoot
            assertTrue("Adding content belongs to the top toolbar", add.bottom < home.top)
            assertEquals(home.width, library.width, 1f)
            assertEquals(library.width, settings.width, 1f)
        }
        compose.onNodeWithTag("library_menu").performClick()
        compose.onNodeWithTag("feed_url").assertIsDisplayed()
        compose.onNodeWithText("取消", substring = false).performClick()
        if (compose.onAllNodesWithTag("open_queue").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("mini_player").performClick()
        }
        compose.onNodeWithTag("open_queue").performClick()
        compose.onNodeWithText("播放队列", substring = false).assertIsDisplayed()
    }
    @Test fun compactCollectionsAndSearchShareOneContextualAppBar() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        chooseMusic()
        val bar = compose.onNodeWithTag("compact_top_bar").fetchSemanticsNode().boundsInRoot
        assertEquals(with(compose.density) { 64.dp.toPx() }, bar.height, 1f)
        compose.onNodeWithTag("home_favorites").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("喜欢的声音")
        compose.onNodeWithTag("mode_picker").assertDoesNotExist()
        compose.onAllNodesWithText("喜欢的声音", substring = false, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("返回", substring = false).assertDoesNotExist()
        capture("compact-single-header-favorites")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("喜欢的声音")
        compose.onNodeWithContentDescription("搜索资料库").performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("library_search").assertDoesNotExist()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("喜欢的声音")
        compose.onNodeWithContentDescription("返回资料库").performClick()
        compose.onNodeWithTag("mode_picker").assertIsDisplayed()
        compose.onNodeWithContentDescription("搜索资料库").performClick()
        val searchBar = compose.onNodeWithTag("compact_top_bar").fetchSemanticsNode().boundsInRoot
        assertEquals("Opening search preserves the single row", bar.height, searchBar.height, 1f)
        compose.onNodeWithTag("library_search").performTextInput("Cirrus")
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithTag("library_search").assertDoesNotExist()
        compose.onNodeWithTag("mode_picker").assertIsDisplayed()
        compose.onNodeWithTag("statistics_entry").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("收听统计")
        compose.onAllNodesWithText("收听统计", substring = false, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithContentDescription("返回资料库").performClick()
        compose.onNodeWithTag("home_updates_more").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("新单集")
        compose.onNodeWithTag("updates_back").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回资料库").performClick()
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:资料库与存储").performClick()
        compose.onNodeWithText("下载管理", substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("下载与离线")
        compose.onAllNodesWithText("下载与离线", substring = false, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithContentDescription("返回资料库").performClick()
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:资料库与存储").performClick()
        compose.onNodeWithText("播放列表", substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("播放列表")
        compose.onAllNodesWithText("播放列表", substring = false, useUnmergedTree = true).assertCountEquals(1)
        capture("compact-single-header-playlists")
        compose.onNodeWithContentDescription("返回资料库").performClick()
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals(feed.title)
        compose.onNodeWithTag("mode_picker").assertDoesNotExist()
        compose.onNodeWithContentDescription("搜索资料库").performClick()
        compose.onNodeWithTag("library_search").performTextInput("不存在的单集标题")
        compose.onNodeWithTag("feed_detail_card").assertExists()
        compose.onNodeWithTag("library_grid").assertDoesNotExist()
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals(feed.title)
        capture("compact-single-header-feed")
    }
    @Test fun compactHomeShowsPendingCardAndMiniTransportFollowsPlayingMode() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = false, miniQueue = false, forwardSeconds = 15) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        chooseMusic()
        compose.onNodeWithTag("home_pending").assertIsDisplayed()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        val hero = compose.onNodeWithTag("home_hero").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val pending = compose.onNodeWithTag("home_pending").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val favorites = compose.onNodeWithTag("home_favorites").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val subscriptions = compose.onNodeWithTag("home_subscriptions").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val mini = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The hero leaves room for pending episodes", hero.bottom <= pending.top)
        assertTrue("Shortcuts stay between pending episodes and subscriptions", pending.bottom <= favorites.top && favorites.bottom <= subscriptions.top)
        assertTrue("Subscriptions remain above the mini player", subscriptions.bottom <= mini.top)
        compose.onNodeWithTag("home_section_tabs").assertDoesNotExist()
        compose.onNodeWithTag("home_updates").assertDoesNotExist()
        compose.onNodeWithTag("pending:${episodes[0].id}").assertIsDisplayed()
        compose.onNodeWithTag("home_pending_list")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "第 1 项，共 1 项"))
        compose.onNodeWithTag("pending:${episodes[1].id}").assertDoesNotExist()
        assertTrue("Compact player uses a single control row", mini.height <= with(compose.density) { 68.dp.toPx() })
        compose.onNodeWithTag("mini_player_seek").assertDoesNotExist()
        compose.onNodeWithContentDescription("打开播放队列").assertDoesNotExist()
        compose.onNodeWithContentDescription("下一首").assertIsDisplayed().performClick()
        compose.waitUntil(20_000) { app.playback.state.value.let { it.episodeId == episodes[1].id && it.durationMs > 0 } }
        compose.runOnIdle { if (app.playback.state.value.isPlaying) app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        capture("compact-home-music-next")
        // Keep browsing music while the playing channel changes mode.
        for (mode in listOf(PlaybackMode.PODCAST, PlaybackMode.AUDIOBOOK)) {
            runBlocking { app.repository.editFeed(feed.id, null, null, null, feed.sourceUrl, mode) }
            compose.waitUntil(10_000) { app.repository.library.value.feeds.first { it.id == feed.id }.mode == mode }
            compose.runOnIdle { app.playback.seekTo(30_000) }
            compose.waitUntil(10_000) { app.playback.state.value.positionMs in 29_500..30_500 }
            compose.onNodeWithContentDescription("前进 15 秒").assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { app.playback.state.value.positionMs in 44_500..45_500 }
            assertEquals("Spoken audio keeps the same episode", episodes[1].id, app.playback.state.value.episodeId)
            capture("compact-home-${mode.name.lowercase()}-forward")
        }
        app.settings.update { it.copy(forwardSeconds = 30) }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("前进 30 秒").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("前进 30 秒").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { app.playback.state.value.positionMs in 74_500..75_500 }
    }
    @Test fun homePendingUsesExplicitChoicesAndProgressWithoutReplacingPlaybackSource() {
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = false, theme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val source = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) {
            val imported = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == "${fixture.baseUrl}/feed-evening.xml" }
            imported != null && app.repository.library.value.episodes.count { it.feedId == imported.id } == 3
        }
        val extraFeed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-evening.xml" }
        val extra = app.repository.library.value.episodes.filter { it.feedId == extraFeed.id }.sortedBy { it.title }
        val manual = extra[0]
        val unfinished = extra[1]
        runBlocking {
            app.repository.saveProgress(unfinished.id, 45_000, 180_000)
            app.repository.recordListening(unfinished.id, PlaybackMode.MUSIC, System.currentTimeMillis(), 18_000)
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(source[0], source) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle(); app.playback.enqueue(manual) }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying && app.playback.state.value.manualQueueIds == listOf(manual.id) }
        val fullQueue = listOf(source[0].id, manual.id, source[1].id, source[2].id)
        assertEquals(fullQueue, app.playback.state.value.queueIds)
        val pending = compose.onNodeWithTag("home_pending_list").assertIsDisplayed()
        // Adding current/manual items preserves the previously browsed episode's key.
        pending.performScrollToIndex(0)
        pending.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "第 1 项，共 3 项"))
        source.drop(1).forEach { compose.onNodeWithTag("pending:${it.id}").assertDoesNotExist() }
        pending.performScrollToIndex(2)
        compose.onNodeWithTag("pending:${unfinished.id}").assertIsDisplayed()
        compose.runOnIdle { app.playback.removeFromQueue(1) }
        compose.waitUntil(10_000) { app.playback.state.value.manualQueueIds.isEmpty() }
        assertTrue("Removing a manual item reduces the pending count without introducing automatic episodes",
            pending.fetchSemanticsNode().config[SemanticsProperties.StateDescription].endsWith("共 2 项"))
        compose.onNodeWithTag("pending:${unfinished.id}").assertIsDisplayed()
        capture("pending-removed-manual")
        compose.runOnIdle { app.playback.enqueue(manual) }
        compose.waitUntil(10_000) { app.playback.state.value.manualQueueIds == listOf(manual.id) }
        pending.performScrollToIndex(1)
        compose.onNodeWithTag("pending:${manual.id}").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("pending:${manual.id}").assertIsDisplayed()
        assertEquals(listOf(manual.id), app.playback.state.value.manualQueueIds)
        capture("pending-real-manual-item")
        compose.onNodeWithTag("pending:${manual.id}").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.let { it.episodeId == manual.id && it.isPlaying } }
        assertEquals("Selecting a pending item keeps the channel continuation and queue identity", fullQueue, app.playback.state.value.queueIds)
        assertTrue("The current manual item has been consumed", app.playback.state.value.manualQueueIds.isEmpty())
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
    }
    @Test fun homeSubscriptionsFollowLibraryOrderAndOpenChannels() {
        if (compose.activity.resources.configuration.screenWidthDp >= 600) {
            chooseMusic()
            compose.onNodeWithTag("library_home").assertIsDisplayed()
            compose.onNodeWithTag("home_subscriptions").assertDoesNotExist()
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("library_home").assertIsDisplayed()
            compose.onNodeWithTag("home_subscriptions").assertDoesNotExist()
            capture("home-subscriptions-hidden")
            return
        }
        val layouts = LibraryLayoutStore.get(compose.activity)
        val originalLayout = layouts.layouts.value.getValue(PlaybackMode.MUSIC)
        try {
            runBlocking {
                app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
                app.repository.importFeed("${fixture.baseUrl}/feed-weekend.xml", PlaybackMode.MUSIC)
                app.repository.importFeed("${fixture.baseUrl}/feed-afternoon.xml", PlaybackMode.MUSIC)
                app.repository.importFeed("${fixture.baseUrl}/feed-night.xml", PlaybackMode.MUSIC)
                app.repository.importFeed("${fixture.baseUrl}/feed-podcast.xml", PlaybackMode.PODCAST)
            }
            compose.waitUntil(15_000) { app.repository.library.value.feeds.count { it.sourceUrl.startsWith(fixture.baseUrl) } == 6 }
            val feeds = app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) && it.mode == PlaybackMode.MUSIC }
                .sortedByDescending { it.sourceUrl }
            val podcast = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-podcast.xml" }
            compose.runOnIdle { layouts.update(PlaybackMode.MUSIC) { it.copy(feedSort = "manual", feedOrder = feeds.map { it.id }) } }
            chooseMusic()
            fun showSubscriptions() {
                try {
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithTag("home_subscriptions").fetchSemanticsNodes().any {
                            it.boundsInRoot.width > 0 && it.boundsInRoot.height > 0
                        }
                    }
                    compose.onNodeWithTag("home_subscriptions").assertIsDisplayed()
                } catch (failure: Throwable) {
                    capture("home-subscriptions-failure")
                    throw AssertionError(compose.onRoot(useUnmergedTree = true).printToString(), failure)
                }
            }
            showSubscriptions()
            val shelf = compose.onNodeWithTag("home_subscriptions").fetchSemanticsNode().boundsInRoot
            val first = compose.onNodeWithTag("feed:${feeds.first().id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("Home channels follow the library's manual order", shelf.left, first.left, 1f)
            val artwork = compose.onNodeWithTag("home_subscription_artwork:${feeds.first().id}", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithTag("home_subscription_title:${feeds.first().id}", useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals(feeds.first().title).fetchSemanticsNode().boundsInRoot
            assertEquals("Subscribed channels use square covers", artwork.width, artwork.height, 1f)
            assertEquals("Channel names are centered below their covers", artwork.center.x, title.center.x, 1f)
            assertTrue("Channel names stay below their covers", title.top > artwork.bottom)
            assertTrue("Channel names fit inside the subscription row", title.bottom <= shelf.bottom)
            compose.onNodeWithTag("feed:${podcast.id}").assertDoesNotExist()
            val last = feeds.last()
            compose.onNodeWithTag("home_subscriptions").performScrollToNode(hasTestTag("feed:${last.id}"))
            compose.onNodeWithTag("feed_count:${last.id}", useUnmergedTree = true).assertDoesNotExist()
            capture("home-subscriptions-light")
            compose.activityRule.scenario.recreate()
            showSubscriptions()
            compose.onNodeWithTag("feed:${last.id}").assertIsDisplayed().performClick()
            compose.onNodeWithTag("feed_detail").assertIsDisplayed()
            InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            showSubscriptions()
            app.settings.update { it.copy(theme = ThemeMode.DARK) }
            compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
            capture("home-subscriptions-dark")
            runBlocking { feeds.forEach { app.repository.deleteFeed(it.id) } }
            compose.waitUntil(10_000) { app.repository.library.value.feeds.none { it.mode == PlaybackMode.MUSIC } }
            showSubscriptions()
            compose.onNodeWithTag("home_subscriptions").assertTextContains("订阅的频道").assertIsEnabled().performClick()
            compose.onNodeWithTag("feed_url").assertIsDisplayed()
            compose.onNodeWithText("取消", substring = false).performClick()
        } finally {
            compose.runOnIdle { layouts.update(PlaybackMode.MUSIC) { originalLayout } }
        }
    }
    @Test fun compactHomePinsMiniPlayerBeforePlaybackAndAfterQueueClears() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = true, theme = ThemeMode.LIGHT) }
        chooseMusic()
        compose.runOnIdle { app.playback.clearQueue() }
        compose.waitUntil(10_000) { app.playback.state.value.episodeId == null }

        fun pinnedBounds(label: String): List<androidx.compose.ui.geometry.Rect> {
            compose.waitForIdle()
            val home = compose.onNodeWithTag("library_home").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val cards = listOf("home_hero", "home_pending", "home_favorites", "home_subscriptions").map { tag ->
                compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val mini = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val navigation = compose.onNodeWithTag("navigation_home").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Home content reserves the fixed mini-player slot", home.bottom <= mini.top)
            assertTrue("The mini player stays above bottom navigation", mini.bottom <= navigation.top)
            assertTrue("Subscriptions finish close to the fixed player", mini.top - cards.last().bottom in 0f..with(compose.density) { 24.dp.toPx() })
            val expectedHero = if (compose.activity.resources.configuration.fontScale > 1.3f) 228.dp else 176.dp
            assertTrue("Pinning the mini player preserves room for hero content", cards.first().height >= with(compose.density) { expectedHero.toPx() } - 1f)
            compose.onNodeWithTag("side_player").assertDoesNotExist()
            capture("pinned-mini-$label")
            // Activity recreation can move the Compose root's origin while window positions stay
            // unchanged. Compare the complete layout relative to its reserved content viewport.
            return (cards + mini + navigation).map { it.translate(Offset(-home.left, -home.top)) }
        }

        val idle = pinnedBounds("idle")
        compose.onNodeWithTag("mini_player").assertTextContains("还未开始播放").assertIsNotEnabled()
        compose.onNodeWithTag("player_toggle").assertIsNotEnabled()
        compose.onNodeWithTag("mini_player_forward").assertIsNotEnabled()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("mini_player_bar").assertDoesNotExist()
        compose.onNodeWithTag("navigation_home").performClick()
        assertEquals("Returning home restores the fixed player slot", idle, pinnedBounds("returned"))
        compose.activityRule.scenario.recreate()
        assertEquals("Recreation preserves the fixed player slot", idle, pinnedBounds("recreated"))
        compose.onNodeWithTag("home_hero_play").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying }
        compose.onNodeWithTag("player_toggle").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        assertEquals("Starting playback does not move home sections", idle, pinnedBounds("paused"))
        compose.runOnIdle { app.playback.clearQueue() }
        compose.waitUntil(10_000) { app.playback.state.value.episodeId == null }
        assertEquals("Clearing playback keeps the mini player pinned", idle, pinnedBounds("cleared"))
        compose.onNodeWithTag("player_toggle").assertIsNotEnabled()
    }
    @Test fun compactHomeCentersSubscriptionNamesInEveryMode() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = false, theme = ThemeMode.LIGHT) }
        for (mode in PlaybackMode.entries) {
            val url = "${fixture.baseUrl}/feed-home-caption-${mode.name}.xml"
            runBlocking { app.repository.importFeed(url, mode) }
            compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.sourceUrl == url } }
            val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
            if (compose.onAllNodesWithText(mode.label, substring = false).fetchSemanticsNodes().isEmpty()) {
                compose.onNodeWithContentDescription("切换内容模式").performClick()
            }
            compose.onNodeWithText(mode.label, substring = false).performClick()
            compose.onNodeWithTag("home_subscriptions").performScrollToNode(hasTestTag("feed:${feed.id}"))
            fun assertCaption() {
                val cover = compose.onNodeWithTag("home_subscription_artwork:${feed.id}", useUnmergedTree = true)
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val title = compose.onNodeWithTag("home_subscription_title:${feed.id}", useUnmergedTree = true)
                    .assertIsDisplayed().assertTextEquals(feed.title).fetchSemanticsNode().boundsInRoot
                assertEquals("${mode.name}: title is centered below the cover", cover.center.x, title.center.x, 1f)
                assertTrue("${mode.name}: caption stays below the cover", title.top >= cover.bottom)
            }
            assertCaption()
            capture("home-caption-${mode.name.lowercase()}")
            compose.activityRule.scenario.recreate()
            assertCaption()
            compose.onNodeWithTag("home_subscription_title:${feed.id}", useUnmergedTree = true).performClick()
            compose.onNodeWithTag("feed_detail").assertIsDisplayed()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        }
    }
    @Test fun compactHomeKeepsSectionsFixedAndSwipesPendingEpisodes() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        app.settings.update { it.copy(dockPlayer = false, theme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            episodes.forEachIndexed { index, episode ->
                app.repository.saveProgress(episode.id, 30_000L + index * 10_000, 180_000)
                app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - index * 60_000, 18_000)
            }
        }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.count { it.feedId == feed.id && it.positionMs > 0 } == episodes.size }
        chooseMusic()

        fun assertFixedDashboard(label: String) {
            compose.waitForIdle()
            compose.onNodeWithTag("home_section_tabs").assertDoesNotExist()
            compose.onNodeWithTag("home_sections").assertDoesNotExist()
            compose.onNodeWithTag("home_updates").assertDoesNotExist()
            compose.onNodeWithTag("home_next").assertDoesNotExist()
            compose.onNodeWithTag("home_compact_dashboard").assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.VerticalScrollAxisRange))
            val home = compose.onNodeWithTag("library_home").fetchSemanticsNode().boundsInRoot
            val cards = listOf("home_hero", "home_pending", "home_favorites", "home_subscriptions").map { tag ->
                compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val expectedHeroHeight = if (compose.activity.resources.configuration.fontScale > 1.3f) 228.dp else 176.dp
            assertTrue("The continue-listening card uses spare height without shrinking its content", cards.first().height >= with(compose.density) { expectedHeroHeight.toPx() } - 1f)
            cards.forEach { card ->
                assertTrue("Every section fits in the fixed home viewport", home.contains(card.topLeft) && home.contains(card.bottomRight))
            }
            val minimumGap = with(compose.density) { 12.dp.toPx() }
            val gaps = cards.zipWithNext().map { (first, second) -> second.top - first.bottom }
            gaps.forEach { gap ->
                assertTrue("Home sections keep their minimum gutter", gap >= minimumGap - 1f)
                assertEquals("Home sections keep a fixed 12dp gutter", minimumGap, gap, 1f)
            }
            compose.onNodeWithText("待播清单", substring = false).assertDoesNotExist()
            assertEquals("Subscriptions finish at the bottom of the dashboard",
                compose.onNodeWithTag("home_compact_dashboard").fetchSemanticsNode().boundsInRoot.bottom, cards.last().bottom, 1f)
            val cover = compose.onNodeWithTag("home_subscription_artwork:${feed.id}", useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("Subscription covers remain square", cover.width, cover.height, 1f)
            val title = compose.onNodeWithTag("home_subscription_title:${feed.id}", useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals(feed.title).fetchSemanticsNode().boundsInRoot
            assertEquals("Channel names stay centered below square covers", cover.center.x, title.center.x, 1f)
            assertTrue("Channel names do not overlap covers or the player", title.top >= cover.bottom && title.bottom <= cards.last().bottom)
            val pendingList = compose.onNodeWithTag("home_pending_list").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("The compact pending card ends at its compact vertical padding", with(compose.density) { 12.dp.toPx() },
                cards[1].bottom - pendingList.bottom, 1f)
            capture("fixed-home-$label")
        }
        assertFixedDashboard("light")
        compose.onNodeWithTag("home_pending_list")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "第 1 项，共 3 项"))
            .performTouchInput { swipeLeft() }
        compose.onNodeWithTag("home_pending_list")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "第 2 项，共 3 项"))
        val selected = episodes[1]
        compose.onNodeWithTag("pending:${selected.id}").assertIsDisplayed().assertTextContains(selected.title)
        assertFixedDashboard("swiped")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("home_pending_list")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "第 2 项，共 3 项"))
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        assertFixedDashboard("dark-restored")
        compose.onNodeWithTag("pending:${selected.id}").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.let { it.episodeId == selected.id && it.isPlaying } }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        assertFixedDashboard("with-player")
        val subscriptions = compose.onNodeWithTag("home_subscriptions").fetchSemanticsNode().boundsInRoot
        val mini = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Subscriptions finish close to the fixed player", mini.top - subscriptions.bottom in 0f..with(compose.density) { 24.dp.toPx() })
        app.settings.update { it.copy(theme = ThemeMode.LIGHT) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.LIGHT }
        assertFixedDashboard("light-with-player")
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("feed_detail").assertIsDisplayed()
    }
    @Test fun tabletHomeKeepsDashboardAboveBottomPlayer() {
        val configuration = compose.activity.resources.configuration
        org.junit.Assume.assumeTrue(configuration.screenWidthDp >= 1000 && configuration.screenHeightDp >= 720 && configuration.fontScale <= 1.3f)
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = true, theme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            episodes.forEachIndexed { index, episode ->
                app.repository.saveProgress(episode.id, 30_000L + index * 10_000, 180_000)
                app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - index * 60_000, 18_000)
            }
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }

        fun assertDashboard(label: String) {
            compose.waitForIdle()
            compose.onNodeWithTag("home_section_tabs").assertDoesNotExist()
            fun bounds(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val home = bounds("library_home")
            val hero = bounds("home_hero")
            val next = bounds("home_next")
            val favorites = bounds("home_favorites")
            val statistics = bounds("statistics_entry")
            compose.onNodeWithTag("home_subscriptions").assertDoesNotExist()
            val updates = bounds("home_updates")
            val pending = bounds("home_pending")
            val mini = bounds("mini_player_bar")
            val gap = with(compose.density) { 12.dp.toPx() }
            assertEquals("The hero and next episode share the top row", hero.top, next.top, 1f)
            assertEquals("The top row keeps its card gutter", gap, next.left - hero.right, 1f)
            assertEquals("Shortcuts remain below the next episode", gap, favorites.top - next.bottom, 1f)
            assertEquals("Both shortcut cards share the same bottom", favorites.bottom, statistics.bottom, 1f)
            assertEquals("Shortcuts and hero share the same bottom", hero.bottom, favorites.bottom, 1f)
            assertEquals("Updates remain below the hero", gap, updates.top - hero.bottom, 1f)
            assertEquals("Both lists share their top edge", updates.top, pending.top, 1f)
            assertTrue("The lower sections remain side by side", updates.right < pending.left)
            assertTrue("The hero leaves room for the lower sections", hero.height < home.height * .65f)
            listOf(hero, next, favorites, statistics, updates, pending).forEach { card ->
                assertTrue("Dashboard cards stay inside the home viewport", home.contains(card.topLeft) && home.contains(card.bottomRight))
                assertTrue("Dashboard cards stay above the bottom player", card.bottom <= mini.top)
            }
            compose.onNodeWithTag("home_hero_play").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("home_updates_more").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("home_pending_list").assertIsDisplayed()
            capture("tablet-dashboard-$label")
        }
        assertDashboard("expanded")
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
        assertDashboard("collapsed")
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        assertDashboard("dark")
        compose.activityRule.scenario.recreate()
        assertDashboard("recreated")
    }
    @Test fun homeHeroUsesReferenceLayoutAndKeepsPlaybackReachable() {
        app.settings.update { it.copy(theme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        runBlocking {
            app.repository.saveProgress(episode.id, 45_000, 180_000)
            app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis(), 18_000)
        }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.any { it.id == episode.id && it.positionMs == 45_000L } }
        chooseMusic()
        fun assertResumeCard(label: String) {
            compose.waitForIdle()
            val card = compose.onNodeWithTag("home_hero").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithTag("home_hero_title").assertTextEquals(episode.title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val play = compose.onNodeWithTag("home_hero_play").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("home_hero_play").assertTextContains("播放")
                .assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已听 0:45 · 剩余 2:15"))
            assertTrue("The labeled play control is a wide capsule", play.width > play.height * 1.5f)
            assertTrue("The entire play target stays inside the card", card.contains(play.topLeft) && card.contains(play.bottomRight))
            assertTrue("The episode title stays above the play action", title.bottom <= play.top)
            compose.onAllNodesWithTag("home_hero_heading").fetchSemanticsNodes().firstOrNull()?.let { heading ->
                assertTrue("The heading stays above the episode", heading.boundsInRoot.bottom <= title.top)
            }
            compose.onAllNodesWithTag("home_hero_artwork").fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.let { artwork ->
                assertTrue("Artwork leaves the episode readable", title.right <= artwork.left || title.bottom <= artwork.top)
                assertTrue("Artwork leaves the play control reachable", play.right <= artwork.left || play.top >= artwork.bottom)
                assertTrue("Artwork stays inside the card", card.contains(artwork.topLeft) && card.contains(artwork.bottomRight))
            }
            capture("hero-resume-$label")
        }
        assertResumeCard("light")
        fun heroBackground(): androidx.compose.ui.graphics.Color {
            val pixels = compose.onNodeWithTag("home_hero").captureToImage().toPixelMap()
            return pixels[pixels.width / 2, 2]
        }
        val originalHeroBackground = heroBackground()
        app.settings.update { it.copy(seedSource = SeedSource.FIXED, seedColor = 0xFF006A60) }
        compose.waitUntil(10_000) { app.settings.settings.value.seedColor == 0xFF006A60L }
        compose.waitForIdle()
        assertNotEquals("The continue card follows a changed theme seed without recreation", originalHeroBackground, heroBackground())
        assertResumeCard("changed-seed")
        listOf("evening", "weekend").forEach { variant ->
            val url = "${fixture.baseUrl}/feed-$variant.xml"
            runBlocking { app.repository.importFeed(url, PlaybackMode.MUSIC) }
            compose.waitUntil(10_000) {
                val library = app.repository.library.value
                library.feeds.any { it.sourceUrl == url && library.episodes.any { episode -> episode.feedId == it.id } }
            }
            val addedFeed = app.repository.library.value.feeds.first { it.sourceUrl == url }
            val addedEpisode = app.repository.library.value.episodes.first { it.feedId == addedFeed.id }
            runBlocking {
                app.repository.saveProgress(addedEpisode.id, 60_000, 180_000)
                app.repository.recordListening(addedEpisode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - 60_000, 18_000)
            }
        }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.count { it.positionMs > 0 && !it.played } >= 3 }
        assertResumeCard("collage")
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        compose.activityRule.scenario.recreate()
        assertResumeCard("dark-restored")
        compose.onNodeWithTag("home_hero_play").performClick()
        compose.waitUntil(20_000) {
            app.playback.state.value.let { it.episodeId == episode.id && it.isPlaying && it.positionMs >= 44_000 }
        }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
    }
    @Test(timeout = 120_000) fun widePlayerKeepsControlsBelowCoverAndFloatsTheQueue() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 900)
        app.settings.update { it.copy(dockPlayer = false, playerTheme = ThemeMode.LIGHT) }
        runBlocking { app.repository.importFeed("${fixture.baseUrl}/feed-detail.xml", PlaybackMode.MUSIC) }
        compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed-detail.xml" }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.count { it.feedId == feed.id } == 24 }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedByDescending { it.publishedAt }.take(8)
        val current = episodes[2]
        runBlocking {
            app.repository.importDocument(current.id, "player-layout.lrc", """
                [00:00.00]Let the city slow down for a moment
                [00:16.00]Listen to the stories along the way
                [00:32.00]Every ordinary day holds a little light
                [00:48.00]We will meet again in the next chapter
                [01:04.00]把平凡的日子，过成值得听见的故事
                [01:20.00]在声音之间，发现生活的另一种可能
            """.trimIndent())
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(current, episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle(); app.playback.seekTo(35_000) }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying && app.playback.state.value.positionMs in 34_000..36_000 }
        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("wide_player").assertIsDisplayed()
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val cover = bounds("wide_player_cover")
        val heading = bounds("wide_player_heading")
        val seek = bounds("player_seek")
        val transport = bounds("wide_player_transport")
        val text = bounds("wide_player_text")
        assertEquals("The cover stays square", cover.width, cover.height, 1f)
        assertTrue("The cover remains large enough to read", cover.width >= with(compose.density) { 240.dp.toPx() })
        assertTrue("Metadata follows the cover", heading.top >= cover.bottom)
        assertTrue("The progress bar follows metadata", seek.top >= heading.bottom)
        assertTrue("Playback controls follow the progress bar", transport.top >= seek.bottom)
        assertTrue("Text has its own right column", text.left > cover.right)
        compose.onNodeWithTag("player_timed_text").assertIsDisplayed()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        compose.onNodeWithTag("player_text_cue:2").assertIsDisplayed()
        capture("player-light")
        compose.onNodeWithTag("player_text_cue:2").performClick()
        compose.waitUntil(10_000) { app.playback.state.value.positionMs in 31_500..32_500 }
        compose.onNodeWithTag("player_description_tab").assertIsDisplayed()
        compose.onNodeWithTag("player_chapters_tab").assertDoesNotExist()
        compose.onAllNodes(hasAnyAncestor(hasTestTag("wide_player_text")) and
            (hasTestTag("player_description_tab") or hasTestTag("player_chapters_tab"))).assertCountEquals(0)
        compose.onNodeWithTag("wide_player_more").performClick()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        compose.onNodeWithTag("text_load_publisher").assertDoesNotExist()
        compose.onAllNodes(hasText("文本来源 ·", substring = true)).assertCountEquals(0)
        compose.onNodeWithTag("player_text_tools").performClick()
        compose.onNodeWithText("文本时间校准", substring = false).assertIsDisplayed()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        compose.onNodeWithTag("text_offset_plus").performClick()
        compose.waitUntil(10_000) { app.repository.features.value.documents[current.id]?.offsetMs == 100L }
        compose.onNodeWithText("完成", substring = false).performClick()
        compose.onNodeWithTag("text_offset_plus").assertDoesNotExist()
        compose.onNodeWithTag("player_text_cue:2").assertIsDisplayed()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        compose.onNode(hasContentDescription("收藏当前单集") and hasAnyAncestor(hasTestTag("wide_player"))).performClick()
        compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == current.id }.favorite }
        compose.onNodeWithTag("open_queue").performClick()
        val panel = bounds("player_queue_panel")
        assertTrue("The floating queue stays right of the cover", panel.left > cover.right)
        assertEquals("Opening the queue keeps the cover fixed", cover, bounds("wide_player_cover"))
        capture("player-queue")
        compose.onNodeWithTag("queue_current", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("queue_drag_${current.id}:0").assertIsDisplayed()
        compose.onNodeWithContentDescription("将${current.title}移出队列").assertIsDisplayed()
        // Exercise the actual list gesture, including its preview-to-live-order commit.
        val drag = bounds("queue_drag_${episodes[3].id}:0")
        val target = bounds("queue_drag_${episodes[4].id}:0")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downAt = android.os.SystemClock.uptimeMillis()
        fun pointer(action: Int, position: androidx.compose.ui.geometry.Offset) {
            val event = android.view.MotionEvent.obtain(downAt, android.os.SystemClock.uptimeMillis(), action, position.x, position.y, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        pointer(android.view.MotionEvent.ACTION_DOWN, drag.center)
        pointer(android.view.MotionEvent.ACTION_MOVE, target.center)
        Thread.sleep(100) // Allow a real frame to render the in-progress preview.
        pointer(android.view.MotionEvent.ACTION_CANCEL, target.center)
        compose.waitForIdle()
        assertEquals("Cancelling a drag leaves the live queue unchanged", episodes.map { it.id }, app.playback.state.value.queueIds)
        // Inject a real device swipe so the queue's edge-scroll coroutine does not
        // cause Compose's test clock to await idleness while the finger is still down.
        val command = "input touchscreen swipe ${drag.center.x.toInt()} ${drag.center.y.toInt()} ${target.center.x.toInt()} ${target.center.y.toInt()} 650"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        val reordered = episodes.toMutableList().apply { add(4, removeAt(3)) }.map { it.id }
        compose.waitUntil(10_000) { app.playback.state.value.queueIds == reordered }
        compose.onNodeWithContentDescription("将${episodes[3].title}移出队列").performClick()
        compose.waitUntil(10_000) { episodes[3].id !in app.playback.state.value.queueIds }
        compose.onNodeWithTag("player_queue_dismiss").performTouchInput { click(androidx.compose.ui.geometry.Offset(20f, centerY)) }
        compose.onNodeWithTag("player_queue_panel").assertDoesNotExist()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        compose.onNodeWithTag("open_queue").performClick()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("player_queue_panel").assertDoesNotExist()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        compose.onNodeWithTag("wide_player_more").performClick()
        compose.onNodeWithText("播放速度 · 1×", substring = false).assertDoesNotExist()
        compose.onNodeWithText("睡眠定时", substring = false).assertDoesNotExist()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        app.settings.update { it.copy(playerTheme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.playerTheme == ThemeMode.DARK }
        compose.waitForIdle()
        Thread.sleep(350) // SystemUI animates icon contrast outside Compose's idle clock.
        capture("player-dark")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("wide_player").assertIsDisplayed()
        compose.onNodeWithTag("player_text_cue:2").assertIsDisplayed()
        compose.onNodeWithTag("open_queue").performClick()
        compose.onNodeWithTag("queue_current", useUnmergedTree = true).assertIsDisplayed()
        capture("player-dark-queue")
        compose.onNodeWithContentDescription("关闭播放队列").performClick()
        compose.onNode(hasContentDescription("下一集") and hasAnyAncestor(hasTestTag("wide_player"))).performClick()
        compose.waitUntil(10_000) { app.playback.state.value.episodeId == episodes[4].id }
        if (app.playback.state.value.isPlaying) compose.runOnIdle { app.playback.toggle() }
        compose.onNodeWithText("暂无歌词或文本", substring = false).assertIsDisplayed()
        compose.onNodeWithText("查看简介与章节", substring = false).performClick()
        compose.onNodeWithTag("player_description_tab").assertIsSelected()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        capture("player-without-text")
    }
    @Test fun widePlayerDismissesFromTheRightBody() {
        openWidePlayerForGestureRegression()
        compose.onNodeWithText("暂无歌词或文本", substring = false).assertIsDisplayed()
        val player = playerBounds("full_player")
        val body = playerBounds("wide_player_text")
        val scroll = compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(hasTestTag("wide_player_text")),
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals("The fixture body fits without scrolling", 0f, scroll.maxValue(), .5f)
        capture("player-body-before-dismiss")
        // Start at the user's indicated position: the middle of the right body.
        // Its non-overflowing verticalScroll must leave dismissal available.
        val start = body.center - player.topLeft
        compose.onNodeWithTag("full_player").performTouchInput {
            swipe(
                start = start,
                end = start + Offset(0f, player.height * .28f),
                durationMillis = 600,
            )
        }
        compose.onNodeWithTag("full_player").assertDoesNotExist()
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
    }
    @Test fun widePlayerDismissesFromTheCover() {
        openWidePlayerForGestureRegression()
        val player = playerBounds("full_player")
        val start = playerBounds("wide_player_cover").center - player.topLeft
        compose.onNodeWithTag("full_player").performTouchInput {
            swipe(start, start + Offset(0f, player.height * .28f), durationMillis = 600)
        }
        compose.onNodeWithTag("full_player").assertDoesNotExist()
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
    }
    @Test fun widePlayerDismissesFromTheMiddleGap() {
        openWidePlayerForGestureRegression()
        val player = playerBounds("full_player")
        val start = widePlayerMiddleGap()
        // This blank strip belongs to neither scrollable column nor the toolbar.
        compose.onNodeWithTag("full_player").performTouchInput {
            swipe(start, start + Offset(0f, player.height * .28f), durationMillis = 600)
        }
        compose.onNodeWithTag("full_player").assertDoesNotExist()
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
    }
    @Test fun widePlayerShortBodyDragMovesThenSpringsBack() {
        openWidePlayerForGestureRegression()
        val player = playerBounds("full_player")
        val cover = playerBounds("wide_player_cover")
        val start = widePlayerMiddleGap()
        compose.onNodeWithTag("full_player").performTouchInput {
            down(start)
            // Cross touch slop, but stay below both distance and fling thresholds.
            for (step in 1..10) {
                moveTo(start + Offset(0f, player.height * .10f * step / 10f), delayMillis = 60)
            }
        }
        val dragged = try {
            playerBounds("full_player")
        } finally {
            compose.onNodeWithTag("full_player").performTouchInput { up() }
        }
        assertTrue("A body drag must actually move the player before returning", dragged.top > player.top + 1f)
        val restored = playerBounds("full_player")
        assertEquals("A short drag restores the player's top edge", player.top, restored.top, 1f)
        assertEquals("A short drag restores the player's width", player.width, restored.width, 1f)
        assertEquals("A short drag restores the cover's vertical position", cover.center.y, playerBounds("wide_player_cover").center.y, 1f)
        compose.onNodeWithTag("player_toggle").assertExists().assertIsEnabled()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
    }
    @Test fun widePlayerScrollableTextConsumesSwipesWithoutDismissing() {
        val transcript = (0 until 80).joinToString("\n") { index ->
            val seconds = index * 2
            "[${(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}.00]Scrollable transcript line $index"
        }
        openWidePlayerForGestureRegression(document = transcript)
        compose.runOnIdle { app.playback.seekTo(60_000) }
        compose.waitUntil(10_000) { app.playback.state.value.positionMs in 59_000..61_000 }
        compose.onNodeWithTag("player_text_cue:30").assertIsDisplayed()
        val player = playerBounds("full_player")
        val cover = playerBounds("wide_player_cover")
        val text = compose.onNodeWithTag("player_timed_text").assertIsDisplayed()
        fun scrollPosition() = text.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val initial = scrollPosition()
        assertTrue("The transcript starts away from its leading edge", initial > 0f)
        text.performTouchInput {
            swipe(start = percentOffset(.5f, .8f), end = percentOffset(.5f, .25f), durationMillis = 600)
        }
        val afterUp = scrollPosition()
        assertTrue("An upward swipe scrolls the transcript forward", afterUp > initial)
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        assertEquals("Scrolling text keeps the player fixed", player, playerBounds("full_player"))
        // A downward gesture this long would dismiss the parent if it stole the scroll.
        assertTrue("The downward test gesture exceeds the dismissal distance", playerBounds("player_timed_text").height * .55f > player.height * .16f)
        text.performTouchInput {
            swipe(start = percentOffset(.5f, .25f), end = percentOffset(.5f, .8f), durationMillis = 600)
        }
        assertTrue("A downward swipe scrolls the transcript back", scrollPosition() < afterUp)
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        assertEquals("Child scrolling never moves the player", player, playerBounds("full_player"))
        assertEquals("Child scrolling keeps the listening column fixed", cover, playerBounds("wide_player_cover"))
    }
    @Test fun widePodcastSeekIconsAlignWithThePlaybackControl() {
        // Inline seek steps require a listening column at least 360 dp wide.
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1100)
        openWidePlayerForGestureRegression(mode = PlaybackMode.PODCAST)
        compose.onNodeWithTag("player_toggle").assertIsDisplayed()
        val play = playerBounds("player_toggle")
        val settings = app.settings.settings.value
        val labels = listOf("上一集", "后退 ${settings.rewindSeconds} 秒", "前进 ${settings.forwardSeconds} 秒", "下一集")
        labels.forEach { label ->
            val icon = compose.onNode(
                hasContentDescription(label) and hasAnyAncestor(hasTestTag("wide_player_transport")) and hasClickAction().not(),
                useUnmergedTree = true,
            ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            // Measure the icon itself: the merged 48 dp button can be centered even
            // when a Column's number has pushed its icon above the transport center.
            assertTrue("$label resolves to the icon rather than its button", icon.height < with(compose.density) { 32.dp.toPx() })
            assertEquals("$label is visually centered with play", play.center.y, icon.center.y, 1f)
        }
        capture("player-seek-centered")
    }
    private fun openWidePlayerForGestureRegression(document: String? = null, mode: PlaybackMode = PlaybackMode.MUSIC) {
        val configuration = compose.activity.resources.configuration
        org.junit.Assume.assumeTrue(
            configuration.screenWidthDp >= 840 && configuration.screenHeightDp >= 480 &&
                configuration.screenWidthDp > configuration.screenHeightDp && configuration.fontScale < 1.8f,
        )
        app.settings.update {
            it.copy(dockPlayer = false, playerTheme = ThemeMode.LIGHT, reducedMotion = true)
        }
        val url = if (mode == PlaybackMode.MUSIC) "${fixture.baseUrl}/feed-music.xml" else "${fixture.baseUrl}/feed-player-${mode.name}.xml"
        if (mode != PlaybackMode.MUSIC) runBlocking { app.repository.importFeed(url, mode) }
        compose.waitUntil(10_000) {
            val feedId = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == url }?.id
            feedId != null && app.repository.library.value.episodes.any { it.feedId == feedId }
        }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        if (document != null) runBlocking { app.repository.importDocument(episode.id, "gesture-regression.lrc", document) }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
        compose.waitUntil(20_000) {
            app.playback.state.value.let { it.episodeId == episode.id && it.isPlaying && it.durationMs > 0 }
        }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        // Enable spatial motion only after pausing, so playback's repeating
        // animations do not prevent Compose from becoming idle during setup.
        app.settings.update { it.copy(reducedMotion = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.reducedMotion }
        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        compose.onNodeWithTag("wide_player").assertIsDisplayed()
    }
    private fun playerBounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private fun widePlayerMiddleGap(): Offset {
        val player = playerBounds("full_player")
        val listening = playerBounds("wide_player_listening")
        val text = playerBounds("wide_player_text")
        assertTrue("The gesture has a blank gap between the listening and text columns", text.left > listening.right)
        return Offset((listening.right + text.left) / 2f - player.left, text.center.y - player.top)
    }
    @Test(timeout = 120_000) fun everyQueueEntryPointUsesTheRightPanel() {
        app.settings.update { it.copy(dockPlayer = false, miniQueue = true, theme = ThemeMode.LIGHT, playerTheme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        fun assertRightPanel() {
            val overlay = compose.onNodeWithTag("player_queue_overlay").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val panel = compose.onNodeWithTag("player_queue_panel").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("The panel leaves space to dismiss on the left", panel.left > overlay.left)
            assertTrue("The queue stays aligned to the right", overlay.right - panel.right in 1f..with(compose.density) { 25.dp.toPx() })
            assertTrue("The queue begins near the top, rather than rising as a bottom sheet", panel.top - overlay.top < with(compose.density) { 40.dp.toPx() })
            assertTrue("The queue uses the available vertical space", panel.height > overlay.height * .7f)
            if (compose.activity.resources.configuration.screenWidthDp >= 840) {
                assertTrue("Wide screens retain the content beside the panel", panel.left > overlay.center.x)
            }
            compose.onNodeWithTag("queue_current", useUnmergedTree = true).assertIsDisplayed()
        }
        fun closeOutside() {
            compose.onNodeWithTag("player_queue_dismiss").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, centerY)) }
            compose.onNodeWithTag("player_queue_panel").assertDoesNotExist()
        }
        fun closeBack() {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("player_queue_panel").fetchSemanticsNodes().isEmpty() }
        }
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_TAB)
        compose.onNodeWithTag("open_queue").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus) { it() }
        compose.onNodeWithTag("open_queue").assertIsFocused()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ENTER)
        compose.onNodeWithTag("queue_close").assertIsFocused()
        compose.onNodeWithTag("queue_close").performKeyInput { repeat(12) { pressKey(androidx.compose.ui.input.key.Key.Tab) } }
        compose.onNode(isFocused() and hasAnyAncestor(hasTestTag("player_queue_panel"))).assertExists()
        closeBack()
        compose.waitUntil(5_000) {
            compose.onAllNodes(isFocused() and hasTestTag("open_queue")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("open_queue").assertIsFocused().performClick()
        assertRightPanel()
        capture("queue-from-mini")
        // Empty space inside the card must not fall through to the dismiss layer.
        compose.onNodeWithTag("player_queue_panel").performTouchInput { click(androidx.compose.ui.geometry.Offset(centerX, height - 20f)) }
        assertRightPanel()
        compose.activityRule.scenario.recreate()
        assertRightPanel()
        compose.onNodeWithTag("queue_options").performClick()
        compose.onNodeWithText("开启随机播放", substring = false).performClick()
        compose.waitUntil(10_000) { app.playback.state.value.shuffle }
        compose.waitUntil(5_000) { compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty() }
        closeBack()
        compose.onNodeWithTag("mini_player").assertIsDisplayed()

        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("open_queue").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus) { it() }
        compose.onNodeWithTag("open_queue").assertIsFocused().performClick()
        assertRightPanel()
        closeBack()
        compose.waitUntil(5_000) {
            compose.onAllNodes(isFocused() and hasTestTag("open_queue")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("open_queue").performClick()
        assertRightPanel()
        capture("queue-from-full")
        compose.onNodeWithTag("queue_entry:${episodes[1].id}:0").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.episodeId == episodes[1].id && app.playback.state.value.isPlaying }
        compose.runOnIdle { app.playback.toggle() }
        assertEquals("Choosing an item preserves the queue", episodes.map { it.id }, app.playback.state.value.queueIds)
        compose.activityRule.scenario.recreate()
        assertRightPanel()
        closeBack()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        compose.onNodeWithTag("open_queue").performClick()
        closeOutside()
        compose.onNodeWithContentDescription("收起播放器").performClick()
        compose.onNodeWithTag("full_player").assertDoesNotExist()

        if (compose.activity.resources.configuration.screenWidthDp >= 1240) {
            compose.onNodeWithTag("dock_player").performClick()
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            val dockBounds = compose.onNodeWithTag("side_player").fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("open_queue").performClick()
            assertRightPanel()
            assertEquals("Queue and docked player have the same bounds", dockBounds, compose.onNodeWithTag("player_queue_panel").fetchSemanticsNode().boundsInRoot)
            capture("queue-from-side")
            closeOutside()
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
            compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
            compose.waitForIdle()
            val collapsedDockBounds = compose.onNodeWithTag("side_player").fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("open_queue").performClick()
            assertEquals("Panel sizes also match with the sidebar collapsed", collapsedDockBounds, compose.onNodeWithTag("player_queue_panel").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithContentDescription("关闭播放队列").performClick()
            compose.onNodeWithTag("player_queue_panel").assertDoesNotExist()
        }
    }
    @Test fun shortLandscapePlayerKeepsPlaybackAndTextReachable() {
        val configuration = compose.activity.resources.configuration
        org.junit.Assume.assumeTrue(configuration.screenWidthDp >= 840 && configuration.screenHeightDp < 480)
        app.settings.update { it.copy(dockPlayer = false, playerTheme = ThemeMode.LIGHT) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        runBlocking { app.repository.importDocument(episode.id, "short-window.lrc", "[00:00]短窗口仍可阅读和控制播放\n[00:20]滚动不会挡住播放按钮") }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("cirrus_player").assertIsDisplayed()
        val wide = compose.onAllNodesWithTag("wide_player").fetchSemanticsNodes().isNotEmpty()
        if (wide) compose.onNodeWithTag("cirrus_lyrics_toggle").performClick()
        compose.onNodeWithTag("player_toggle").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { app.playback.state.value.isPlaying }
        compose.runOnIdle { app.playback.toggle() }
        capture("player-short-controls")
        compose.onNodeWithTag("cirrus_lyrics_toggle").performClick().assertIsSelected()
        compose.onNodeWithTag("text_import").assertDoesNotExist()
        compose.onNodeWithTag("player_timed_text").assertIsDisplayed()
        compose.onNodeWithText("短窗口仍可阅读和控制播放", substring = false).assertIsDisplayed()
        capture("player-short-text")
    }
    @Test fun dualPlayersTextQueueAndSettingsRemainUsable() {
        app.settings.update { it.copy(playerTheme = ThemeMode.LIGHT, playerLyricsShown = false) }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        assertEquals(3, episodes.size)
        runBlocking {
            playlistId = app.repository.createPlaylist("验收播放列表", PlaybackMode.MUSIC)
            app.repository.setPlaylistItems(playlistId!!, episodes.reversed().map { it.id })
            app.repository.importDocument(episodes[0].id, "sample.lrc", "[00:00.00]第一句，聆听此刻\n[00:05.00]第二句，声音继续")
        }
        chooseMusic()
        capture("home")
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10000) { !app.playback.state.value.isPlaying }
        compose.runOnIdle {
            app.playback.moveQueueItem(2,1)
            app.playback.setRepeatMode(2)
            app.playback.setShuffle(true)
        }
        compose.waitUntil(10000) { app.playback.state.value.queueIds == listOf(episodes[0].id,episodes[2].id,episodes[1].id) && app.playback.state.value.shuffle && app.playback.state.value.repeatMode == 2 }
        val saved = app.playback.state.value
        // Compact shell opens from its capsule; wide shell from the docked title/cover.
        if (compose.onAllNodesWithTag("mini_player").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag("mini_player").performClick()
        else compose.onNodeWithTag("side_player_cover").performClick()
        compose.onNodeWithTag("full_player").assertIsDisplayed()
        compose.onNodeWithTag("player_toggle").assertIsDisplayed()
        capture("material-light")
        app.settings.update { it.copy(playerTheme = ThemeMode.DARK) }
        compose.waitUntil(10000) { app.settings.settings.value.playerTheme == ThemeMode.DARK }
        compose.waitForIdle()
        compose.onNodeWithTag("cirrus_player").assertIsDisplayed()
        capture("material-dark")
        compose.onNodeWithTag("cirrus_lyrics_toggle").performClick()
        compose.onNode(hasText("第一句，聆听此刻") and hasAnyAncestor(hasTestTag("full_player"))).assertIsDisplayed()
        capture("text")
        compose.onNodeWithContentDescription("收起播放器").performClick()
        compose.onAllNodesWithText("资料库")[0].performClick()
        capture("library")
        compose.onAllNodesWithText("设置")[0].performClick()
        compose.onNodeWithTag("settings_category:播放页").performScrollTo().performClick()
        compose.onNodeWithText("播放器明暗", substring = false).performScrollTo().assertIsDisplayed()
        listOf("播放器", "播放器样式", "播放器风格", "Material", "Flow", "流光", "背景", "模糊封面", "静态渐变", "纯色",
            "流动速度", "流光速度", "宽屏控制区置底", "控件自动隐藏").forEach { label ->
            compose.onAllNodes(hasText(label, substring = false), useUnmergedTree = true).assertCountEquals(0)
        }
        compose.onNodeWithText("播放器明暗", substring = false).performClick()
        compose.onNode(hasText("亮色", substring = false) and hasAnyAncestor(isPopup())).performClick()
        compose.waitUntil(10000) { app.settings.settings.value.playerTheme == ThemeMode.LIGHT }
        compose.onNodeWithText("播放器明暗", substring = false).performClick()
        compose.onNode(hasText("暗色", substring = false) and hasAnyAncestor(isPopup())).performClick()
        compose.waitUntil(10000) { app.settings.settings.value.playerTheme == ThemeMode.DARK }
        capture("settings")
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10000) { app.settings.settings.value.playerTheme == ThemeMode.DARK && app.settings.settings.value.reducedMotion }
        assertEquals(episodes.reversed().map { it.id }, app.repository.features.value.playlists.first { it.id == playlistId }.episodeIds)
        assertEquals(saved.episodeId, app.playback.state.value.episodeId)
        assertEquals(saved.queueIds, app.playback.state.value.queueIds)
        assertEquals(saved.shuffle, app.playback.state.value.shuffle)
        assertEquals(saved.repeatMode, app.playback.state.value.repeatMode)
        assertFalse(app.playback.state.value.isPlaying)
    }
    @Test fun sidePlayerMenuMarksPlayedAndKeepsSwipeToCollapse() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1240)
        app.settings.update { it.copy(dockPlayer = true, sidebarExpanded = false, theme = ThemeMode.LIGHT) }
        chooseMusic()
        for (mode in PlaybackMode.entries) {
            val url = "${fixture.baseUrl}/feed-side-menu-${mode.name}.xml"
            runBlocking { app.repository.importFeed(url, mode) }
            compose.waitUntil(10_000) {
                val id = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == url }?.id
                id != null && app.repository.library.value.episodes.any { it.feedId == id }
            }
            val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
            val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
            compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
            compose.waitUntil(20_000) { app.playback.state.value.episodeId == episode.id && app.playback.state.value.durationMs > 0 && app.playback.state.value.isPlaying }
            compose.runOnIdle { app.playback.toggle() }
            compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
            compose.onNodeWithTag("collapse_side_player").assertDoesNotExist()
            compose.onNodeWithContentDescription("收起右侧播放器，显示底部播放器").assertDoesNotExist()
            val queueBefore = app.playback.state.value.queueIds
            val moreOptions = hasContentDescription("更多播放选项") and hasAnyAncestor(hasTestTag("side_player"))
            compose.onNode(moreOptions).performClick()
            compose.onNodeWithText("加入待播", substring = false).assertDoesNotExist()
            compose.onNodeWithTag("side_player_played").assertTextEquals("标记为已播完")
            capture("side-menu-${mode.name.lowercase()}")
            compose.onNodeWithTag("side_player_played").performClick()
            compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == episode.id }.played }
            assertEquals("Marking an episode played keeps the playback queue", queueBefore, app.playback.state.value.queueIds)
            compose.activityRule.scenario.recreate()
            compose.onNode(moreOptions).performClick()
            compose.onNodeWithTag("side_player_played").assertTextEquals("标记为未播放").performClick()
            compose.waitUntil(10_000) { !app.repository.library.value.episodes.first { it.id == episode.id }.played }
        }
        compose.onNodeWithTag("side_player_header").performTouchInput { swipeRight() }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
        compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        compose.onNodeWithTag("side_player").assertDoesNotExist()
        compose.onNodeWithTag("dock_player").performClick()
        compose.onNodeWithTag("side_player").assertIsDisplayed()
        compose.onNodeWithTag("collapse_side_player").assertDoesNotExist()
    }
    @Test fun sidePlayerShowsModeTextAndSeekableChapters() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1240)
        app.settings.update { it.copy(dockPlayer = true, sidebarExpanded = false, theme = ThemeMode.LIGHT) }
        chooseMusic()
        val labels = mapOf(PlaybackMode.PODCAST to "章节", PlaybackMode.MUSIC to "歌词", PlaybackMode.AUDIOBOOK to "章节")
        for ((mode, label) in labels) {
            val url = "${fixture.baseUrl}/feed-mode-${mode.name}.xml"
            runBlocking { app.repository.importFeed(url, mode) }
            compose.waitUntil(10_000) {
                val id = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == url }?.id
                id != null && app.repository.library.value.episodes.any { it.feedId == id }
            }
            val feed = app.repository.library.value.feeds.first { it.sourceUrl == url }
            val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
            compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
            compose.waitUntil(20_000) { app.playback.state.value.episodeId == episode.id && app.playback.state.value.durationMs > 0 && app.playback.state.value.isPlaying }
            compose.runOnIdle { app.playback.toggle() }
            compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
            val music = mode == PlaybackMode.MUSIC
            val contentTab = if (music) "side_text_tab" else "side_chapters_tab"
            compose.onNodeWithTag(if (music) "side_chapters_tab" else "side_text_tab").assertDoesNotExist()
            compose.onNodeWithTag("side_description_tab").assertTextEquals("简介").performClick().assertIsSelected()
            compose.onNodeWithTag(contentTab).assertTextEquals(label).performClick().assertIsSelected()
            compose.onNodeWithText(if (music) "暂无歌词" else "本期暂无章节时间轴。章节来自节目简介或发布者提供的章节，与小宇宙登录状态无关。").assertIsDisplayed()
            compose.onNodeWithContentDescription("打开完整播放器").assertDoesNotExist()
            runBlocking {
                app.repository.importDocument(episode.id, "sample.lrc", "[00:00]${label}第一句\n[00:30]${label}第二句")
                app.repository.importDocument(episode.id, "chapters.json", """{"chapters":[{"startTime":0,"title":"开场"},{"startTime":60,"title":"主题章节"}]}""")
            }
            if (music) {
                compose.onNodeWithTag("side_text_preview").assertIsDisplayed()
            } else {
                compose.onNodeWithTag("player_chapters").performScrollToNode(hasText("主题章节"))
                compose.onNodeWithText("主题章节").performClick()
                compose.waitUntil(10_000) { app.playback.state.value.positionMs in 59_000..61_000 }
            }
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag(contentTab).assertTextEquals(label).assertIsSelected()
            compose.onNodeWithTag(if (music) "side_chapters_tab" else "side_text_tab").assertDoesNotExist()
            capture("side-content-${mode.name.lowercase()}")
            compose.onNodeWithTag("side_description_tab").performClick().assertIsSelected()
            compose.onNodeWithTag(contentTab).performClick().assertIsSelected()
        }
    }
    @Test fun dockedPlayerUsesWidePaneAndEvenHomeGap() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 1240)
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
            app.repository.importFeed("${fixture.baseUrl}/feed-weekend.xml", PlaybackMode.MUSIC)
            episodes.forEachIndexed { index, episode ->
                app.repository.saveProgress(episode.id, 30_000L + index * 10_000, 180_000)
                app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - index * 60_000, 18_000)
            }
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10000) { !app.playback.state.value.isPlaying }
        val density = compose.activity.resources.displayMetrics.density
        fun assertDockGeometry(state: String) {
            compose.waitForIdle()
            compose.onNodeWithTag("home_subscriptions").assertDoesNotExist()
            val pane = compose.onNodeWithTag("side_player").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val hero = compose.onNodeWithTag("home_hero").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val next = compose.onNodeWithTag("home_next").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val pending = compose.onNodeWithTag("home_pending").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val surface = compose.onNodeWithTag("library_surface").fetchSemanticsNode().boundsInRoot
            val favorites = compose.onNodeWithTag("home_favorites").fetchSemanticsNode().boundsInRoot
            val statistics = compose.onNodeWithTag("statistics_entry").fetchSemanticsNode().boundsInRoot
            val cardGap = next.left - hero.right
            val dockGap = pane.left - surface.right
            val inset = 12 * density
            android.util.Log.i("DockLayoutTest", "$state: surface=$surface, hero=$hero, pending=$pending, dock=$pane, gap=${dockGap / density}dp")
            capture("docked-home-$state")
            assertTrue("The docked player keeps enough room for its controls", pane.width >= 300 * density - 1f)
            assertTrue("The docked player stays narrow beside the library", pane.width <= 340 * density + 1f)
            assertTrue("The home cards and dock stay separate", dockGap > 0f)
            assertEquals("The dock gutter matches the neighboring card gutter", cardGap, dockGap, 2f)
            assertEquals("Both home rows share the same right edge", next.right, pending.right, 1f)
            compose.onNodeWithTag("home_organization_shortcuts").assertDoesNotExist()
            assertEquals("Favorite tile stays square", favorites.width, favorites.height, 1f)
            assertEquals("Listening tile stays square", statistics.width, statistics.height, 1f)
            val chart = compose.onNodeWithTag("home_week_chart", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals("Listening bars keep the uniform home content inset", 16 * density, statistics.bottom - chart.bottom, 1f)
            val sectionTabs = compose.onAllNodesWithTag("home_section_tabs").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
            val homeStart = surface.top
            val expectedHeroTop = sectionTabs?.bottom?.plus(inset) ?: homeStart + inset
            assertEquals("The hero follows the section tabs or shared page inset", expectedHeroTop, hero.top, 1f)
            assertEquals("The hero has the shared left inset", inset, hero.left - surface.left, 1f)
            assertEquals("The top row has the shared right inset", inset, surface.right - next.right, 1f)
            assertEquals("The home surface and dock share their top edge", pane.top, surface.top, 1f)
            assertEquals("The home surface and dock share their bottom edge", pane.bottom, surface.bottom, 1f)
            assertEquals("The lower home sections have the shared bottom inset", inset, surface.bottom - pending.bottom, 1f)
            val pendingCards = compose.onNodeWithTag("home_pending_list").fetchSemanticsNode().boundsInRoot
            val pendingArtwork = compose.onNodeWithTag("pending_artwork:${episodes[0].id}", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
            val artworkWidth = pendingArtwork.right - pendingArtwork.left
            val artworkHeight = pendingArtwork.bottom - pendingArtwork.top
            assertEquals("Pending artwork stays square even when the fitted card is tall", artworkWidth, artworkHeight)
            assertTrue("The cover leaves a color extension below the square image", pendingCards.height > with(compose.density) { artworkHeight.toPx() } + 1f)
            compose.onNodeWithTag("home_updates_list").performScrollToIndex(0)
            assertEquals("Visible pending artwork reaches the shared bottom inset", inset, surface.bottom - pendingCards.bottom, 1f)
            val visibleUpdates = app.repository.library.value.episodes.mapNotNull { episode ->
                compose.onAllNodesWithTag("home_update:${episode.id}").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
            }
            assertEquals("All four update rows remain visible", 4, visibleUpdates.size)
            assertEquals("The final update reaches the shared bottom inset", inset, surface.bottom - visibleUpdates.maxOf { it.bottom }, 1f)
            assertEquals("The hero and shortcut cards share their bottom edge", hero.bottom, favorites.bottom, 1f)
            assertEquals("Both shortcut cards share their top edge", favorites.top, statistics.top, 1f)
            assertEquals("The stacked cards use the same gutter as the dock", dockGap, favorites.top - next.bottom, 2f)
            assertEquals("The shortcut cards use the same gutter as the dock", dockGap, statistics.left - favorites.right, 2f)
        }
        assertDockGeometry("expanded")
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
        assertDockGeometry("collapsed")
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        assertDockGeometry("collapsed-dark")
        compose.activityRule.scenario.recreate()
        assertDockGeometry("recreated-dark")
        compose.onNodeWithTag("side_player_header").performTouchInput { swipeRight() }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
        compose.waitUntil(10_000) { compose.onNodeWithTag("mini_player_bar").isDisplayed() }
        val mini = compose.onNodeWithTag("mini_player_bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("home_section_tabs").assertDoesNotExist()
        val hero = compose.onNodeWithTag("home_hero").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val updates = compose.onNodeWithTag("home_updates").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val pending = compose.onNodeWithTag("home_pending").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Collapsing the dock keeps updates below the hero", updates.top > hero.bottom)
        assertEquals("Collapsing the dock preserves both lower columns", updates.top, pending.top, 1f)
        assertTrue("Both lower columns stay above the mini player", maxOf(updates.bottom, pending.bottom) <= mini.top)
        capture("docked-home-bottom-player")
        compose.onNodeWithTag("dock_player").performClick()
        compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer }
        assertDockGeometry("redocked")
        val touchTarget = app.repository.library.value.episodes.first { episode ->
            episode.id != app.playback.state.value.episodeId &&
                compose.onAllNodesWithTag("home_update:${episode.id}").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("home_update:${touchTarget.id}").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(center.x, height - with(compose.density) { 4.dp.toPx() }))
        }
        compose.waitUntil(20_000) { app.playback.state.value.let { it.episodeId == touchTarget.id && it.isPlaying } }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
    }
    @Test fun narrowTabletRestoresDockWhenSidebarMakesRoom() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp in 960..1060)
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        compose.onNodeWithTag("side_player").assertDoesNotExist()
        assertTrue("The dock preference survives an automatic compact fallback", app.settings.settings.value.dockPlayer)
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
        compose.onNodeWithTag("side_player").assertIsDisplayed()
        compose.onNodeWithTag("mini_player_bar").assertDoesNotExist()
        val home = compose.onNodeWithTag("library_home").fetchSemanticsNode().boundsInRoot
        val surface = compose.onNodeWithTag("library_surface").fetchSemanticsNode().boundsInRoot
        val pane = compose.onNodeWithTag("side_player").fetchSemanticsNode().boundsInRoot
        assertEquals("The narrow home surface and dock align at the top", pane.top, surface.top, 1f)
        assertEquals("The narrow home surface and dock align at the bottom", pane.bottom, surface.bottom, 1f)
        assertTrue("The dock leaves the library readable", home.width >= 480 * compose.activity.resources.displayMetrics.density)
        capture("docked-home-narrow-collapsed")
        compose.onNodeWithTag("sidebar").performTouchInput { swipeRight() }
        compose.waitUntil(10_000) { app.settings.settings.value.sidebarExpanded }
        compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        compose.onNodeWithTag("side_player").assertDoesNotExist()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { !app.settings.settings.value.sidebarExpanded }
        // The home can dock at this width; the channel keeps room for its card and episodes.
        compose.onNodeWithTag("feed_detail_split").assertIsDisplayed()
        compose.onNodeWithTag("side_player").assertDoesNotExist()
        compose.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        assertTrue("The user's dock preference survives the channel's space requirement", app.settings.settings.value.dockPlayer)
        capture("channel-card-narrow-fallback")
    }
    @Test fun waveProgressSettingUpdatesMiniFullAndDockedPlayers() {
        app.settings.update { it.copy(dockPlayer = false, miniWave = true) }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episode, listOf(episode)) }
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle(); app.playback.seekTo(90_000) }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying && app.playback.state.value.positionMs in 89_000..91_000 }
        // Freeze the Compose clock, not playback: real frames must change while playing.
        // The old regression only compared paused music screenshots under reduced motion.
        compose.mainClock.autoAdvance = false
        fun settle() { compose.mainClock.advanceTimeBy(1_600); compose.waitForIdle() }
        fun settings(change: (AppSettings) -> AppSettings) {
            app.settings.update(change)
            compose.waitUntil(10_000) { app.settings.settings.value == change(app.settings.settings.value) }
            settle()
        }
        fun track(tag: String): PixelMap {
            fun part(part: String) = compose.onNode(hasTestTag(part) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            assertEquals("$tag: thumb and track centers match", part("player_seek_track").fetchSemanticsNode().boundsInRoot.center.y,
                part("player_seek_thumb").fetchSemanticsNode().boundsInRoot.center.y, 1f)
            return part("player_seek_track").captureToImage().toPixelMap()
        }
        fun difference(before: PixelMap, after: PixelMap): Int {
            // Time labels can resize the mini track; compare a shared interior region.
            assertEquals(before.height, after.height)
            var changed = 0
            // Ignore moving progress endpoint; inspect only the already-played track.
            for (x in minOf(before.width, after.width) / 8 until minOf(before.width, after.width) * 3 / 8) for (y in 0 until before.height) {
                val a = before[x, y]
                val b = after[x, y]
                // Window-level positioning can round a straight stroke edge by one
                // color unit after reduced-motion layout changes. Count visible changes.
                if (maxOf(kotlin.math.abs(a.red - b.red), kotlin.math.abs(a.green - b.green),
                        kotlin.math.abs(a.blue - b.blue), kotlin.math.abs(a.alpha - b.alpha)) > 2f / 255f) changed++
            }
            return changed
        }
        fun playing(value: Boolean) {
            compose.runOnIdle { if (app.playback.state.value.isPlaying != value) app.playback.toggle() }
            compose.waitUntil(10_000) { app.playback.state.value.isPlaying == value }
            settle()
        }
        fun verify(tag: String, label: String) {
            playing(false)
            settings { it.copy(reducedMotion = false, miniWave = true) }
            val flat = track(tag)
            playing(true)
            val first = track(tag)
            assertTrue("$label: playback unfolds the wave", difference(flat, first) > 16)
            compose.mainClock.advanceTimeBy(256); compose.waitForIdle()
            assertTrue("$label: playback moves the wave between frames", difference(first, track(tag)) > 16)
            capture("wave-$label-playing")
            settings { it.copy(reducedMotion = true) }
            assertEquals("$label: reduced motion flattens the track", 0, difference(flat, track(tag)))
            val reduced = track(tag)
            compose.mainClock.advanceTimeBy(256); compose.waitForIdle()
            assertEquals("$label: reduced motion schedules no wave movement", 0, difference(reduced, track(tag)))
            settings { it.copy(reducedMotion = false, miniWave = false) }
            assertEquals("$label: the switch restores a straight track", 0, difference(flat, track(tag)))
            settings { it.copy(miniWave = true) }
            assertTrue("$label: enabling during playback unfolds the wave", difference(flat, track(tag)) > 16)
            val seek = compose.onNodeWithTag(tag)
            seek.performTouchInput { down(percentOffset(.65f, .5f)); moveTo(percentOffset(.8f, .5f)) }
            settle()
            assertEquals("$label: dragging flattens the track", 0, difference(flat, track(tag)))
            seek.performTouchInput { up() }
            settle()
            playing(false)
            assertEquals("$label: pause settles to a straight track", 0, difference(flat, track(tag)))
            compose.runOnIdle { app.playback.seekTo(90_000) }
            compose.waitUntil(10_000) { app.playback.state.value.positionMs in 89_000..91_000 }
            settle()
        }
        try {
            // Changing the actual channel mode reproduces the original podcast/audiobook bug.
            for (mode in PlaybackMode.entries) {
                runBlocking { app.repository.editFeed(feed.id, feed.customTitle, feed.customDescription, feed.customArtworkUrl, feed.sourceUrl, mode) }
                compose.waitUntil(10_000) { app.repository.library.value.feeds.first { it.id == feed.id }.mode == mode }
                settle()
                // The narrow mini player intentionally has no timeline.
                if (compose.onAllNodesWithTag("mini_player_seek").fetchSemanticsNodes().isNotEmpty()) {
                    verify("mini_player_seek", "${mode.name}-mini")
                }
                compose.onNodeWithTag("mini_player").performClick(); settle()
                compose.onNodeWithTag("full_player").assertIsDisplayed()
                verify("player_seek", "${mode.name}-full")
                compose.mainClock.autoAdvance = true
                compose.onNodeWithTag("open_player_settings").assertIsDisplayed()
                settings { it.copy(miniWave = false) }
                assertFalse(app.settings.settings.value.miniWave)
                compose.onNodeWithContentDescription("收起播放器").performClick(); settle()
                compose.mainClock.autoAdvance = false
                if (compose.activity.resources.configuration.screenWidthDp >= 1240) {
                    settings { it.copy(dockPlayer = true) }
                    compose.onNodeWithTag("side_player").assertIsDisplayed()
                    verify("player_seek", "${mode.name}-side")
                    settings { it.copy(dockPlayer = false) }
                }
            }
            settings { it.copy(reducedMotion = true, miniWave = false) }
            compose.mainClock.autoAdvance = true
            compose.activityRule.scenario.recreate()
            compose.waitUntil(10_000) { !app.settings.settings.value.miniWave }
            assertFalse("The switch is saved to DataStore", runBlocking { app.settings.awaitLoaded() }.miniWave)
            compose.onNodeWithTag("navigation_settings").performClick()
            compose.onNodeWithTag("settings_category:外观").performClick()
            // Scroll clear of the floating toolbar, then tap the actual switch.
            compose.onNodeWithText("波浪进度", substring = false).performScrollTo()
            compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("波浪进度", substring = false)))
                .performTouchInput { swipeUp() }
            compose.onNodeWithText("波浪进度", substring = false)
                .onChildren().filter(isToggleable()).onFirst().assertIsOff().performClick()
            try { compose.waitUntil(10_000) { app.settings.settings.value.miniWave } }
            catch (failure: Throwable) {
                capture("wave-setting-toggle-failure")
                compose.onRoot(useUnmergedTree = true).printToLog("WaveSettingFailure")
                throw failure
            }
        } finally {
            compose.activity.runOnUiThread { if (app.playback.state.value.isPlaying) app.playback.toggle() }
            compose.mainClock.autoAdvance = true
        }
    }
    @Test fun pendingCarouselMorphsBrowsesAndRespectsReducedMotion() {
        app.settings.update { it.copy(dockPlayer = false, sidebarExpanded = false, reducedMotion = false) }
        runBlocking {
            app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
            app.repository.importFeed("${fixture.baseUrl}/feed-weekend.xml", PlaybackMode.MUSIC)
        }
        val feedIds = app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }.map { it.id }.toSet()
        val episodes = app.repository.library.value.episodes.filter { it.feedId in feedIds }.sortedBy { it.id }
        runBlocking {
            episodes.forEachIndexed { index, episode ->
                app.repository.saveProgress(episode.id, 30_000L + index * 1_000, 180_000)
                app.repository.recordListening(episode.id, PlaybackMode.MUSIC, System.currentTimeMillis() - index * 60_000, 18_000)
            }
        }
        chooseMusic()
        fun showPendingSection() {
            if (compose.onAllNodesWithTag("home_section_tabs").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(hasText("待播清单") and hasAnyAncestor(hasTestTag("home_section_tabs"))).performClick()
            }
        }
        showPendingSection()
        val carousel = compose.onNodeWithTag("home_pending_list").assertIsDisplayed()
        compose.onNodeWithTag("pending_previous").assertDoesNotExist()
        compose.onNodeWithTag("pending_next").assertDoesNotExist()
        if (!carousel.fetchSemanticsNode().config.contains(androidx.compose.ui.semantics.SemanticsProperties.StateDescription)) {
            // Short windows and large text retain the accessible vertical row layout.
            carousel.performScrollToNode(hasTestTag("pending:${episodes[0].id}"))
            capture("pending-compact-rows")
            compose.onNodeWithTag("pending:${episodes[0].id}").performClick()
            compose.waitUntil(20_000) { app.playback.state.value.episodeId == episodes[0].id && app.playback.state.value.isPlaying }
            return
        }
        fun currentItem(): Int = Regex("第 (\\d+) 项").find(
            carousel.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription],
        )!!.groupValues[1].toInt()
        assertEquals(1, currentItem())
        capture("pending-carousel-start")
        val playingBeforeSwipe = app.playback.state.value.episodeId
        carousel.performTouchInput {
            swipe(start = percentOffset(.8f, .4f), end = percentOffset(.6f, .4f), durationMillis = 80)
        }
        compose.waitForIdle()
        assertEquals("A short fast fling settles on the next item instead of skipping ahead", 2, currentItem())
        assertEquals("Dragging a cover does not trigger playback", playingBeforeSwipe, app.playback.state.value.episodeId)
        capture("pending-carousel-short-fling")
        val restoredItem = currentItem()
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        showPendingSection()
        assertEquals("The carousel keeps its position after activity recreation", restoredItem, currentItem())
        carousel.performTouchInput {
            swipe(start = percentOffset(.3f, .4f), end = percentOffset(.5f, .4f), durationMillis = 80)
        }
        compose.waitForIdle()
        assertEquals("The reverse fling settles back on the first item", 1, currentItem())
        carousel.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue("Touch scrolling advances the carousel", currentItem() > 1)
        capture("pending-carousel-next")
        app.settings.update { it.copy(reducedMotion = true) }
        compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion }
        compose.waitForIdle()
        assertTrue("Enabling reduced motion preserves the browsing position", currentItem() > 1)
        compose.onNodeWithTag("pending_previous").assertDoesNotExist()
        compose.onNodeWithTag("pending_next").assertDoesNotExist()
        carousel.performTouchInput { swipeRight() }
        compose.waitForIdle()
        capture("pending-carousel-reduced-motion")
        carousel.performScrollToIndex(0)
        compose.onNodeWithTag("pending:${episodes[0].id}").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.episodeId == episodes[0].id && app.playback.state.value.isPlaying }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        app.settings.update { it.copy(dockPlayer = true, reducedMotion = false) }
        compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer && !app.settings.settings.value.reducedMotion }
        compose.waitForIdle()
        if (compose.activity.resources.configuration.screenWidthDp >= 1100) compose.onNodeWithTag("side_player").assertIsDisplayed()
        capture("pending-carousel-with-player")
        if (compose.activity.resources.configuration.screenWidthDp >= 1100) {
            carousel.performTouchInput { swipeLeft() }
            compose.waitForIdle()
            val dockedItem = currentItem()
            assertTrue(dockedItem > 1)
            app.settings.update { it.copy(dockPlayer = false) }
            compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
            compose.waitForIdle()
            assertEquals("Widening the carousel keeps the current item", dockedItem, currentItem())
            app.settings.update { it.copy(dockPlayer = true) }
            compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer }
            compose.waitForIdle()
            assertEquals("Narrowing the carousel keeps the current item", dockedItem, currentItem())
            capture("pending-carousel-resized")
        }
    }
    @Test fun tabletSidebarPersistsAndOpensTheRealPlaylist() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp >= 840)
        val feed = app.repository.library.value.feeds.first { it.sourceUrl.startsWith(fixture.baseUrl) }
        val episodes = app.repository.library.value.episodes.filter { it.feedId == feed.id }.sortedBy { it.title }
        runBlocking {
            playlistId = app.repository.createPlaylist("慢慢听 · 日常选集", PlaybackMode.MUSIC)
            app.repository.setPlaylistItems(playlistId!!, episodes.map { it.id })
            app.repository.importFeed("${fixture.baseUrl}/feed-evening.xml", PlaybackMode.MUSIC)
            app.repository.importFeed("${fixture.baseUrl}/feed-weekend.xml", PlaybackMode.MUSIC)
            app.repository.recordListening(episodes[0].id, PlaybackMode.MUSIC, System.currentTimeMillis() - 50_000, 18_000)
            app.repository.recordListening(episodes[1].id, PlaybackMode.MUSIC, System.currentTimeMillis() - 25_000, 12_000)
            app.repository.setFavorite(episodes[0].id, true)
        }
        chooseMusic()
        compose.runOnIdle { app.playback.play(episodes[0], episodes) }
        compose.waitUntil(20000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10000) { !app.playback.state.value.isPlaying }
        compose.onNodeWithTag("side_player").assertIsDisplayed()
        compose.onNodeWithTag("toggle_sidebar").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_mode_title").assertTextEquals("音乐")
        capture("home-expanded")
        compose.onNodeWithTag("sidebar").performTouchInput { swipeLeft() }
        compose.waitUntil(10000) { !app.settings.settings.value.sidebarExpanded }
        compose.onNodeWithTag("sidebar_mode_title").assertDoesNotExist()
        capture("home-collapsed")
        val shortcut = "sidebar:playlist:${playlistId!!}"
        compose.onNodeWithTag("library_sidebar").performScrollToNode(hasTestTag(shortcut))
        compose.onNodeWithTag(shortcut).performClick()
        compose.onNodeWithTag("playlist_detail").assertIsDisplayed()
        assertEquals(episodes.map { it.id }, app.repository.features.value.playlists.first { it.id == playlistId }.episodeIds)
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("sidebar_mode_title").assertDoesNotExist()
        compose.onNodeWithTag("playlist_detail").assertIsDisplayed()
        compose.onAllNodesWithText("资料库")[0].performClick()
        compose.onNodeWithTag("library_grid").assertIsDisplayed()
        capture("library-collapsed")
        compose.onNodeWithTag("open_library_search").performClick()
        compose.onNodeWithTag("library_search").performTextInput("开始收听")
        compose.onNodeWithText("搜索结果").assertIsDisplayed()
        compose.onNodeWithTag("library_search").performTextClearance()
        compose.onNodeWithTag("sidebar").performTouchInput { swipeRight() }
        compose.waitUntil(10000) { app.settings.settings.value.sidebarExpanded }
        compose.onNodeWithTag("sidebar_mode_title").assertTextEquals("音乐")
    }
    private fun chooseMusic() {
        if (compose.onAllNodesWithText("音乐", substring = false).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithContentDescription("切换内容模式").performClick()
        }
        compose.onNodeWithText("音乐", substring = false).performClick()
    }
    private fun openChannelSearch() {
        if (compose.onAllNodesWithTag("library_search").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("feed_search_button").performClick()
        }
        compose.onNodeWithTag("library_search").assertIsDisplayed()
    }

    private fun dismissChannelSearch() {
        if (compose.onAllNodesWithContentDescription("关闭频道搜索").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("关闭频道搜索").performClick()
            compose.onNodeWithTag("library_search").assertDoesNotExist()
        } else {
            compose.onNodeWithContentDescription("清除搜索").performClick()
            compose.onNodeWithTag("library_search").assertIsDisplayed().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")),
            )
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val label = InstrumentationRegistry.getArguments().getString("viewport") ?: "phone"
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "cirrus-$label-$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        image.recycle()
    }
}

internal class CirrusFixture : AutoCloseable {
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    private val wav = wave(180)
    private val covers = (0..2).map(::cover)
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { runCatching { serve(socket) }; socket.close() }
            }
        }
    }
    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().bufferedReader()
        val request = input.readLine() ?: return
        val path = request.split(' ').getOrNull(1).orEmpty()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val variant = when { "evening" in path -> 1; "weekend" in path -> 2; else -> 0 }
        val coverIndex = path.substringAfter("/cover-").substringBefore('.').toIntOrNull()?.coerceIn(0, 2) ?: 0
        val detail = path.startsWith("/feed-detail")
        val channelTitle = if (detail) "声音之间｜在日常里寻找值得听见的故事" else listOf("声音之间", "晚风来信", "周末放映室")[variant]
        val description = if (detail) "把平凡的日子，过成值得听见的故事。我们聊音乐、读书、旅行，也聊那些没有标准答案的小事。每周和你一起慢下来，在一段声音里发现生活的另一种可能。欢迎戴上耳机，让陪伴从这一刻开始，听见彼此，也听见自己。" else "用于验证导入、后台播放与离线。"
        val detailItems = if (detail) (1..24).joinToString("\n") { index ->
            """<item><guid>detail-$index</guid><title>第${index.toString().padStart(2, '0')}集 · 在日常里，听见不一样的声音</title><itunes:author>声音之间工作室</itunes:author><itunes:duration>${180 + index * 15}</itunes:duration><pubDate>${java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.parse("2026-11-27T10:00:00Z").minusDays(index.toLong()))}</pubDate><enclosure url="$baseUrl/detail-$index.wav" type="audio/wav" length="${wav.size}"/></item>"""
        } else ""
        val body = if (path.startsWith("/cover-")) covers[coverIndex] else if (path.startsWith("/feed")) """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
            <title>$channelTitle</title><itunes:author>FeedTune</itunes:author><itunes:image href="$baseUrl/cover-$variant.png"/><description>$description</description>
            ${if (detail) detailItems else """
            <item><guid>test-1</guid><title>第1集 · 开始收听</title><itunes:duration>180</itunes:duration><pubDate>Thu, 26 Nov 2026 10:00:00 GMT</pubDate><enclosure url="$baseUrl/one.wav" type="audio/wav" length="${wav.size}"/></item>
            <item><guid>test-2</guid><title>第2集 · 继续前行</title><itunes:duration>180</itunes:duration><pubDate>Wed, 25 Nov 2026 10:00:00 GMT</pubDate><enclosure url="$baseUrl/two.wav" type="audio/wav" length="${wav.size}"/></item>
            <item><guid>test-3</guid><title>第3集 · 声音之间</title><itunes:duration>180</itunes:duration><enclosure url="$baseUrl/three.wav" type="audio/wav" length="${wav.size}"/></item>
            """}
            </channel></rss>
        """.trimIndent().trimStart().toByteArray() else wav
        val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()?.coerceIn(0, body.size - 1) ?: 0
        val range = headers.containsKey("range")
        val mime = if (path.startsWith("/cover-")) "image/png" else if (path.startsWith("/feed")) "application/rss+xml; charset=utf-8" else "audio/wav"
        val response = buildString {
            append(if (range) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\nContent-Length: ${body.size - start}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (range) append("Content-Range: bytes $start-${body.size - 1}/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply { write(response.toByteArray()); write(body, start, body.size - start); flush() }
    }
    override fun close() { server.close(); executor.shutdownNow() }

    private fun cover(index: Int): ByteArray {
        val image = android.graphics.Bitmap.createBitmap(480, 480, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(image)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val palettes = listOf(0xffdbcdb5.toInt() to 0xff26473f.toInt(), 0xffbcb3da.toInt() to 0xff422e55.toInt(), 0xffb8d0d8.toInt() to 0xff26465b.toInt())
        val (paper, ink) = palettes[index]
        canvas.drawColor(paper)
        paint.color = ink
        canvas.drawCircle(330f, 150f, 180f, paint)
        paint.color = paper
        canvas.drawCircle(330f, 150f, 104f, paint)
        paint.color = ink
        paint.strokeWidth = 3f
        for (line in 0..10) canvas.drawLine(0f, 250f + line * 12, 480f, 170f + line * 16, paint)
        paint.typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        paint.textSize = 46f
        canvas.drawText(listOf("BETWEEN", "EVENING", "WEEKEND")[index], 32f, 400f, paint)
        paint.textSize = 17f
        canvas.drawText("FEEDTUNE / AUDIO JOURNAL", 34f, 438f, paint)
        return java.io.ByteArrayOutputStream().use { bytes ->
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
            image.recycle()
            bytes.toByteArray()
        }
    }
    private fun wave(seconds: Int): ByteArray {
        val samples = 16000 * seconds
        val buffer = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { buffer.putShort(0) }
        return buffer.array()
    }
}
