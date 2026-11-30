package cc.feedtune.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.ui.FeedTuneApp
import cc.feedtune.android.ui.listeningDuration
import cc.feedtune.android.ui.listeningTimeInRange
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real activity, persisted Room state and production UI; loopback RSS only, with no audio or fake playback. */
@RunWith(AndroidJUnit4::class)
class LibraryFeaturesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: LibraryFeaturesRssFixture
    private lateinit var originalSettings: AppSettings
    private var customDensityInstalled = false
    private val prefix = "LibraryFeatures-${UUID.randomUUID().toString().take(8)}"
    private val ownedPlaylistIds = mutableSetOf<String>()

    @Before fun prepare() {
        fixture = LibraryFeaturesRssFixture(prefix)
        originalSettings = app.settings.settings.value
        compose.runOnIdle { if (app.playback.state.value.isPlaying) app.playback.toggle() }
        app.settings.update { it.copy(reducedMotion = true, seedSource = SeedSource.FIXED, dockPlayer = false, resumeOnStart = false) }
        compose.waitUntil(10_000) { app.settings.settings.value.let { it.reducedMotion && !it.dockPlayer && !it.resumeOnStart } }
        runBlocking {
            PlaybackMode.entries.forEach { mode -> app.repository.importFeed(fixture.feedUrl(mode), mode) }
        }
        compose.waitUntil(15_000) {
            val feeds = app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }
            feeds.size == 3 && app.repository.library.value.episodes.count { episode -> feeds.any { it.id == episode.feedId } } == 9
        }
    }

    @After fun cleanup() {
        compose.mainClock.autoAdvance = true
        if (::fixture.isInitialized) {
            runBlocking {
                val own = app.repository.features.value.playlists.filter { it.id in ownedPlaylistIds || it.title.startsWith(prefix) }
                own.forEach { app.repository.deletePlaylist(it.id) }
                app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }.forEach { app.repository.deleteFeed(it.id) }
            }
            fixture.close()
        }
        if (::originalSettings.isInitialized) {
            app.settings.update { originalSettings }
            compose.waitUntil(10_000) { app.settings.settings.value == originalSettings }
        }
        if (customDensityInstalled) {
            compose.activityRule.scenario.recreate()
            customDensityInstalled = false
        }
    }

    @Test fun createRenameChooseReorderRemoveAndDeletePersistThroughRealUi() {
        openManager(PlaybackMode.AUDIOBOOK)
        compose.onNodeWithText("新建", substring = false).performClick()
        val initialTitle = "$prefix 手动顺序"
        compose.onNodeWithTag("playlist_name_input").performTextInput(initialTitle)
        compose.onNodeWithText("创建", substring = false).performClick()
        compose.waitUntil(10_000) { app.repository.features.value.playlists.any { it.title == initialTitle } }
        val id = app.repository.features.value.playlists.single { it.title == initialTitle }.id.also { ownedPlaylistIds += it }
        compose.onNodeWithTag("playlist_detail").assertIsDisplayed()

        val items = episodes(PlaybackMode.AUDIOBOOK) // 10, 2, 1: intentional manual order, different from numeric chapter order.
        detailClick("playlist_add_items")
        items.forEach { episode ->
            compose.onNodeWithTag("playlist_item_picker").performScrollToNode(hasTestTag("playlist_item_choice:${episode.id}"))
            compose.onNodeWithTag("playlist_item_choice:${episode.id}").performClick()
        }
        compose.onNodeWithText("保存 (3)").performClick()
        awaitOrder(id, items.map { it.id })
        detailClick("playlist_edit_order")
        compose.onNodeWithTag("playlist_edit_order").assertTextEquals("完成排序")
        compose.onNodeWithTag("playlist_detail").performScrollToNode(hasTestTag("playlist_episode:${items[0].id}"))
        compose.onNodeWithTag("playlist_move_down:${items[0].id}").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        val reordered = listOf(items[1].id, items[0].id, items[2].id)
        compose.waitUntil(10_000) {
            saved(id).episodeIds == reordered || compose.onAllNodesWithText("列表更新失败，已恢复保存的顺序。", substring = false).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("Move control did not commit the requested manual order", reordered, saved(id).episodeIds)

        // A fresh activity must read the committed order, rather than retaining a Compose-only preview.
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("playlist_detail").assertIsDisplayed()
        awaitOrder(id, reordered)
        compose.onNodeWithTag("playlist_detail").performScrollToIndex(3)
        val firstTop = compose.onNodeWithTag("playlist_episode:${items[1].id}").fetchSemanticsNode().boundsInRoot.top
        val secondTop = compose.onNodeWithTag("playlist_episode:${items[0].id}").fetchSemanticsNode().boundsInRoot.top
        assertTrue("The UI must show the persisted manual order", firstTop < secondTop)

        detailClick("playlist_rename")
        val renamed = "$prefix 已重命名"
        compose.onNodeWithTag("playlist_name_input").performTextReplacement(renamed)
        compose.onNodeWithText("保存", substring = false).performClick()
        compose.waitUntil(10_000) { saved(id).title == renamed }
        detailClick("playlist_add_items")
        compose.onNodeWithTag("playlist_item_picker").performScrollToNode(hasTestTag("playlist_item_choice:${items[0].id}"))
        compose.onNodeWithTag("playlist_item_choice:${items[0].id}").performClick()
        compose.onNodeWithText("保存 (2)").performClick()
        awaitOrder(id, listOf(items[1].id, items[2].id))
        detailClick("playlist_delete")
        compose.onNodeWithText("删除", substring = false).performClick()
        compose.waitUntil(10_000) { app.repository.features.value.playlists.none { it.id == id } }
        compose.waitForIdle()
        // This flow entered from the library overview; detail dismissal returns to that destination.
        compose.onNodeWithTag("playlist_detail").assertDoesNotExist()
        compose.onNodeWithTag("library_grid").assertIsDisplayed()
        openManager(PlaybackMode.AUDIOBOOK)
        compose.onNodeWithTag("playlist:$id").assertDoesNotExist()
        assertTrue("Deleting a list must retain its feed and episodes", items.all { episode -> app.repository.library.value.episodes.any { it.id == episode.id } })
        assertNoAudioRequests()
    }

    @Test fun modesHideOtherListsAndRejectCrossModeMembershipWithoutChangingSavedItems() {
        val ids = PlaybackMode.entries.associateWith { mode -> seedPlaylist(mode, listOf(episodes(mode).first().id)) }
        PlaybackMode.entries.forEach { mode ->
            val id = ids.getValue(mode)
            openManager(mode)
            compose.onNodeWithTag("playlist_manager").performScrollToNode(hasTestTag("playlist:$id"))
            compose.onNodeWithTag("playlist:$id").assertIsDisplayed()
            ids.filterKeys { it != mode }.values.forEach { other -> compose.onNodeWithTag("playlist:$other").assertDoesNotExist() }
            compose.onNodeWithTag("playlist:$id").performClick()
            detailClick("playlist_add_items")
            val foreignMode = PlaybackMode.entries.first { it != mode }
            val foreign = episodes(foreignMode).first()
            compose.onNodeWithTag("playlist_item_search").performTextInput(foreign.title)
            compose.onNodeWithText("没有找到相关单集。").assertIsDisplayed()
            compose.onNodeWithTag("playlist_item_choice:${foreign.id}").assertDoesNotExist()
            compose.onNodeWithText("取消", substring = false).performClick()
            val before = saved(id).episodeIds
            val failure = runCatching { runBlocking { app.repository.setPlaylistItems(id, before + foreign.id) } }.exceptionOrNull()
            assertTrue("The real repository must reject cross-mode items", failure is IllegalArgumentException)
            assertEquals(before, saved(id).episodeIds)
        }
        assertNoAudioRequests()
    }

    @Test fun cancelledDragAndConcurrentMembershipChangeCannotWriteBackAnOldOrder() {
        val items = episodes(PlaybackMode.AUDIOBOOK)
        val original = items.map { it.id }
        val id = seedPlaylist(PlaybackMode.AUDIOBOOK, original)
        openManager(PlaybackMode.AUDIOBOOK)
        compose.onNodeWithTag("playlist_manager").performScrollToNode(hasTestTag("playlist:$id"))
        compose.onNodeWithTag("playlist:$id").performClick()
        detailClick("playlist_edit_order")
        val list = compose.onNodeWithTag("playlist_detail")

        fun startPreview() {
            list.performScrollToIndex(3) // Back, header, actions, then the first episode.
            val root = list.fetchSemanticsNode().boundsInRoot
            val handle = compose.onNodeWithTag("playlist_drag:${items[0].id}").fetchSemanticsNode().boundsInRoot
            val target = compose.onNodeWithTag("playlist_drag:${items[1].id}").fetchSemanticsNode().boundsInRoot
            compose.mainClock.autoAdvance = false
            list.performTouchInput { down(Offset(handle.center.x - root.left, handle.center.y - root.top)) }
            compose.mainClock.advanceTimeBy(700)
            list.performTouchInput { moveTo(Offset(target.center.x - root.left, target.center.y - root.top)) }
            compose.mainClock.advanceTimeBy(128)
            val first = compose.onNodeWithTag("playlist_episode:${items[0].id}").fetchSemanticsNode().boundsInRoot
            val second = compose.onNodeWithTag("playlist_episode:${items[1].id}").fetchSemanticsNode().boundsInRoot
            assertTrue("A preview must move before testing cancellation", first.top > second.top)
            assertEquals("Preview movement must not write to Room", original, saved(id).episodeIds)
        }
        try {
            startPreview()
            list.performTouchInput { cancel() }
            compose.mainClock.advanceTimeBy(64)
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertEquals(original, saved(id).episodeIds)

            startPreview()
            list.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(64)
            compose.mainClock.autoAdvance = true
            awaitOrder(id, listOf(items[1].id, items[0].id, items[2].id))
            runBlocking { app.repository.setPlaylistItems(id, original) }
            awaitOrder(id, original)

            startPreview()
            val externallySaved = listOf(items[2].id, items[0].id) // A different operation also removed one member.
            runBlocking { app.repository.setPlaylistItems(id, externallySaved) }
            compose.waitUntil(10_000) { saved(id).episodeIds == externallySaved }
            compose.mainClock.advanceTimeBy(128)
            list.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(64)
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertEquals("Releasing a stale drag must preserve the newer order and removal", externallySaved, saved(id).episodeIds)
            compose.onNodeWithTag("playlist_episode:${items[1].id}").assertDoesNotExist()

            // The item picker is also a draft: saving it cannot silently undo a concurrent reorder.
            detailClick("playlist_add_items")
            // performClick dispatches the action; establish the dialog's draft before changing Room.
            compose.onNodeWithTag("playlist_item_picker").assertIsDisplayed()
            compose.onNodeWithText("保存 (2)").assertIsDisplayed().assertIsEnabled()
            assertEquals(externallySaved, saved(id).episodeIds)
            runBlocking { app.repository.setPlaylistItems(id, externallySaved.reversed()) }
            compose.waitUntil(10_000) { saved(id).episodeIds == externallySaved.reversed() }
            compose.onNodeWithText("保存 (2)").performClick()
            assertEquals("A stale picker must not overwrite the newer saved order", externallySaved.reversed(), saved(id).episodeIds)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("playlist_item_error").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("playlist_item_error").assertIsDisplayed().assertTextEquals("列表内容已更新，请取消后重新打开再选择。")
            assertEquals(externallySaved.reversed(), saved(id).episodeIds)
            compose.onNodeWithText("取消", substring = false).performClick()
        } finally {
            runCatching { list.performTouchInput { cancel() } }
            compose.mainClock.autoAdvance = true
        }
        assertNoAudioRequests()
    }

    @Test fun recordedListeningAndLongPlaylistNamesRemainUsableAtTwoTimesFontScale() {
        val episode = episodes(PlaybackMode.MUSIC).first()
        val now = System.currentTimeMillis()
        runBlocking {
            // Position is deliberately much larger than actual listening. Statistics must still show 18 seconds.
            app.repository.saveProgress(episode.id, 70_000, 90_000)
            app.repository.recordListening(episode.id, PlaybackMode.MUSIC, now - 50_000, 7_000)
            app.repository.recordListening(episode.id, PlaybackMode.MUSIC, now - 30_000, 11_000)
        }
        compose.waitUntil(10_000) { app.repository.features.value.listening.filter { it.episodeId == episode.id }.sumOf { it.listenedMs } == 18_000L }
        val observedScale = AtomicReference(0f)
        // Replace only the density around the actual app. No device settings, shell commands or mock screens.
        compose.activityRule.scenario.onActivity { activity ->
            val density = activity.resources.displayMetrics.density
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    val scale = LocalDensity.current.fontScale
                    SideEffect { observedScale.set(scale) }
                    FeedTuneApp(app.repository, app.playback, app.downloads, app.transfers)
                }
            }
        }
        customDensityInstalled = true
        compose.waitUntil(10_000) { observedScale.get() == 2f }
        selectMode(PlaybackMode.MUSIC)
        compose.onNodeWithTag("navigation_home").performClick()
        compose.onNodeWithTag("statistics_entry").assertIsDisplayed().performClick()
        compose.onNodeWithTag("statistics_page").assertIsDisplayed()
        compose.onNodeWithText("全部", substring = false).performClick()
        val records = app.repository.features.value.listening.filter { it.mode == PlaybackMode.MUSIC }
        val expected = listeningDuration(listeningTimeInRange(records, 0, System.currentTimeMillis()))
        compose.onNodeWithTag("statistics_page").performScrollToNode(hasTestTag("statistics_total"))
        compose.onNodeWithTag("statistics_total").assertTextEquals(expected)
        assertTextFits("statistics_total")
        listOf("statistics_today", "statistics_week").forEach { tag ->
            compose.onNodeWithTag("statistics_page").performScrollToNode(hasTestTag(tag))
            assertTextFits(tag)
        }
        // Recent items include this new record even when an existing user library has more than ten higher-ranked items.
        compose.onNodeWithTag("statistics_page").performScrollToNode(hasTestTag("statistics_recent:${episode.id}"))
        compose.onNodeWithTag("statistics_recent:${episode.id}").assertIsDisplayed()

        val longName = "$prefix 这是一张在大字号下仍应完整换行并且能继续操作的播放列表"
        val id = seedPlaylist(PlaybackMode.MUSIC, listOf(episode.id), longName)
        openManager(PlaybackMode.MUSIC)
        compose.onNodeWithTag("playlist_manager").performScrollToNode(hasTestTag("playlist:$id"))
        compose.onNodeWithTag("playlist:$id").performClick()
        compose.onNodeWithTag("playlist_detail").performScrollToNode(hasTestTag("playlist_title"))
        assertTextFits("playlist_title")
        detailClick("playlist_rename")
        compose.onNodeWithTag("playlist_name_input").assertIsDisplayed()
        compose.onNodeWithText("取消", substring = false).assertIsDisplayed().performClick()
        detailClick("playlist_add_items")
        compose.onNodeWithTag("playlist_item_search").assertIsDisplayed()
        compose.onNodeWithText("保存 (1)").assertIsDisplayed()
        compose.onNodeWithText("取消", substring = false).assertIsDisplayed().performClick()
        assertNoAudioRequests()
    }

    private fun openManager(mode: PlaybackMode) {
        selectMode(mode)
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("playlist_manager_entry"))
        compose.onNodeWithTag("playlist_manager_entry").performClick()
        compose.onNodeWithTag("playlist_manager").assertIsDisplayed()
    }

    private fun selectMode(mode: PlaybackMode) {
        if (compose.onAllNodesWithContentDescription("切换内容模式").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("切换内容模式").performClick()
            compose.onNode(hasText(mode.label, substring = false) and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        } else {
            compose.onNode(hasText(mode.label, substring = false) and hasClickAction()).performClick()
        }
    }

    private fun detailClick(tag: String) {
        compose.onNodeWithTag("playlist_detail").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }

    private fun episodes(mode: PlaybackMode): List<Episode> {
        val feed = app.repository.library.value.feeds.single { it.sourceUrl == fixture.feedUrl(mode) && it.mode == mode }
        val byGuid = app.repository.library.value.episodes.filter { it.feedId == feed.id }.associateBy { it.guid }
        return listOf("chapter-10", "chapter-2", "chapter-1").map { byGuid.getValue(it) }
    }

    private fun saved(id: String): LocalPlaylist = app.repository.features.value.playlists.single { it.id == id }
    private fun awaitOrder(id: String, ids: List<String>) {
        compose.waitUntil(10_000) { saved(id).episodeIds == ids }
        assertTrue("This flow exercises an episode list, not a whole-feed collection", saved(id).feedIds.isEmpty())
        compose.waitForIdle()
    }

    private fun seedPlaylist(mode: PlaybackMode, ids: List<String>, title: String = "$prefix ${mode.label}"): String {
        // Audiobook fixtures deliberately use individual chapters; whole-book collections have no episode reorder UI.
        val id = runBlocking {
            app.repository.createPlaylist(title, mode).also { id -> ownedPlaylistIds += id; app.repository.setPlaylistItems(id, ids) }
        }
        compose.waitUntil(10_000) { app.repository.features.value.playlists.any { it.id == id && it.episodeIds == ids } }
        return id
    }

    private fun assertTextFits(tag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> assertTrue(action(layouts)) }
        assertTrue("Expected text layout for $tag", layouts.isNotEmpty())
        layouts.forEach { layout ->
            assertFalse("Text must wrap without visual overflow at font scale 2: $tag " +
                "(size=${layout.size}, paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height}, " +
                "lines=${layout.lineCount}, widthOverflow=${layout.didOverflowWidth}, heightOverflow=${layout.didOverflowHeight})", layout.hasVisualOverflow)
        }
    }

    private fun assertNoAudioRequests() = assertEquals("Library feature checks must never fetch audio", 0, fixture.audioRequests.get())
}

private class LibraryFeaturesRssFixture(private val prefix: String) : AutoCloseable {
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    val audioRequests = AtomicInteger()
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    fun feedUrl(mode: PlaybackMode): String = "$baseUrl/feeds/${mode.name}.xml"

    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { socket.use { runCatching { serve(it) } } }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine()?.split(' ')?.getOrNull(1).orEmpty()
        while (true) { val line = input.readLine() ?: break; if (line.isBlank()) break }
        val mode = PlaybackMode.entries.firstOrNull { path == "/feeds/${it.name}.xml" }
        val body = if (mode == null) {
            audioRequests.incrementAndGet()
            ByteArray(0)
        } else buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><rss version=\"2.0\"><channel>")
            append("<title>$prefix ${mode.label} RSS</title><description>Minimal real RSS fixture</description>")
            listOf(10, 2, 1).forEach { chapter ->
                append("<item><guid>chapter-$chapter</guid><title>第${chapter}集 · $prefix ${mode.label}</title>")
                append("<enclosure url=\"$baseUrl/audio/${mode.name}/$chapter.mp3\" type=\"audio/mpeg\" length=\"1\"/></item>")
            }
            append("</channel></rss>")
        }.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 ${if (mode == null) "404 Not Found" else "200 OK"}\r\nContent-Type: application/rss+xml; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(body); flush() }
    }

    override fun close() { server.close(); executor.shutdownNow() }
}
