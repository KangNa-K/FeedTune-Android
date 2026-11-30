package cc.feedtune.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarHost
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.EpisodePlaybackFilter
import cc.feedtune.android.settings.LibraryLayoutStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class FeedHistoryPaginationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val feed = Feed("pagination-ui", "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7",
        "小宇宙历史分页", nextPage = "xyz:history:0", sourceEpisodeCount = 28)
    private fun episodes(start: Int, end: Int) = (start..end).map {
        Episode("history-$it", feed.id, "history-$it", "第 $it 集历史内容", "https://audio.example/$it.mp3")
    }

    private fun show(state: MutableStateFlow<LibrarySnapshot>, onMore: suspend () -> Int, query: String = "",
        filter: EpisodePlaybackFilter = EpisodePlaybackFilter.ALL) {
        val app = compose.activity.application as FeedTuneApplication
        val channel = state.value.feeds.single()
        LibraryLayoutStore.get(compose.activity).update(channel.mode) {
            it.copy(feedPlaybackFilters = it.feedPlaybackFilters + (channel.id to filter))
        }
        val repository = object : LibraryRepository by app.repository {
            override val library = state
            override suspend fun refreshFeed(feedId: String) = Unit
            override suspend fun loadMore(feedId: String): Int = onMore()
        }
        compose.setContent {
            CompositionLocalProvider(LocalAppSettings provides AppSettings(reducedMotion = true),
                LocalContentRepository provides app.repository,
                LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = true)) {
                FeedTuneTheme {
                    val snapshot by state.collectAsState()
                    val scope = rememberCoroutineScope()
                    val snackbar = remember { SnackbarHostState() }
                    val controller = remember { LibraryUiController(repository, scope, snackbar) }
                    Box(Modifier.fillMaxSize()) {
                        FeedDetailScreen(snapshot.feeds.single(), snapshot.episodes, query, emptySet(),
                            app.playback, app.downloads, controller, null, null)
                        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
        compose.waitForIdle()
        if (compose.onAllNodesWithTag("feed_detail_pager").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("feed_detail_pager").performTouchInput { swipeUp() }
        }
        compose.onNodeWithTag("feed_detail_list").assertIsDisplayed()
    }

    private fun scrollUntil(condition: () -> Boolean) {
        repeat(20) {
            if (condition()) return
            compose.onNodeWithTag("feed_detail_list").performTouchInput { swipeUp() }
            compose.waitForIdle()
        }
        assertTrue("Expected pagination after scrolling to the bottom", condition())
    }

    @Test fun scrollingAutomaticallyAppendsSuccessivePagesAndRemovesFooterAtTheEnd() {
        val state = MutableStateFlow(LibrarySnapshot(listOf(feed), episodes(1, 12)))
        val attempts = AtomicInteger()
        show(state, onMore = {
            val page = attempts.incrementAndGet()
            val added = if (page == 1) episodes(13, 20) else episodes(21, 28)
            state.value = state.value.copy(feeds = listOf(feed.copy(nextPage = if (page == 1) "xyz:history:1" else null)),
                episodes = state.value.episodes + added)
            added.size
        })
        scrollUntil { attempts.get() >= 1 }
        // A fling may already reveal the next footer before this assertion runs.
        assertTrue(state.value.episodes.size >= 20)
        scrollUntil { attempts.get() >= 2 }
        assertEquals(28, state.value.episodes.size)
        assertEquals(2, attempts.get())
        compose.onNodeWithTag("feed_load_more").assertDoesNotExist()
        capture("successive-pages-loaded")
    }

    @Test fun failedPageDoesNotLoopAndManualRetryStillWorks() {
        val state = MutableStateFlow(LibrarySnapshot(listOf(feed), episodes(1, 12)))
        val attempts = AtomicInteger()
        show(state, onMore = {
            if (attempts.incrementAndGet() == 1) {
                throw IOException("测试网络不可用")
            }
            state.value = state.value.copy(feeds = listOf(feed.copy(nextPage = null)), episodes = episodes(1, 28))
            16
        })
        scrollUntil { attempts.get() == 1 }
        repeat(3) { compose.onNodeWithTag("feed_detail_list").performTouchInput { swipeUp() } }
        assertEquals(1, attempts.get())
        capture("failed-page-manual-retry")
        // Let the transient error snackbar finish before tapping the footer beneath it.
        compose.mainClock.advanceTimeBy(6_000)
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("feed_load_more"))
        compose.onNodeWithTag("feed_load_more").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { attempts.get() == 2 }
        assertEquals(28, state.value.episodes.size)
    }

    @Test fun searchResultsDoNotAutomaticallyLoadUnrelatedHistory() {
        val state = MutableStateFlow(LibrarySnapshot(listOf(feed), episodes(1, 12)))
        val attempts = AtomicInteger()
        show(state, onMore = { attempts.incrementAndGet() }, query = "第 12 集")
        repeat(3) { compose.onNodeWithTag("feed_detail_list").performTouchInput { swipeUp() } }
        compose.onNodeWithTag("feed_load_more").assertIsDisplayed()
        assertEquals(0, attempts.get())
    }

    @Test fun xiaoyuzhouPrefetchesBeforeTheLoadMoreButtonIsVisible() =
        assertPrefetchBeforeFooter(feed)

    @Test fun bilibiliPrefetchesBeforeTheLoadMoreButtonIsVisible() =
        assertPrefetchBeforeFooter(feed.copy(sourceUrl = "https://space.bilibili.com/123456", nextPage = "bili:restart"))

    @Test fun unplayedFilterStillAutomaticallyLoadsOlderEpisodes() {
        val state = MutableStateFlow(LibrarySnapshot(listOf(feed), episodes(1, 12)))
        val attempts = AtomicInteger()
        show(state, onMore = {
            attempts.incrementAndGet()
            state.value = state.value.copy(feeds = listOf(feed.copy(nextPage = null)), episodes = episodes(1, 28))
            16
        }, filter = EpisodePlaybackFilter.UNPLAYED)
        scrollUntil { attempts.get() == 1 }
        assertEquals(28, state.value.episodes.size)
    }

    @Test fun nonDefaultSortStillAutomaticallyLoadsOlderEpisodes() {
        val state = MutableStateFlow(LibrarySnapshot(listOf(feed), episodes(1, 30)))
        val attempts = AtomicInteger()
        show(state, onMore = {
            attempts.incrementAndGet()
            state.value = state.value.copy(feeds = listOf(feed.copy(nextPage = null)), episodes = episodes(1, 40))
            10
        })
        compose.onNodeWithTag("feed_sort_menu").performClick()
        compose.onNodeWithTag("feed_sort:OLDEST").performClick()
        scrollUntil { attempts.get() == 1 }
        assertEquals(40, state.value.episodes.size)
    }

    private fun assertPrefetchBeforeFooter(channel: Feed) {
        val state = MutableStateFlow(LibrarySnapshot(listOf(channel.copy(sourceEpisodeCount = 100)), episodes(1, 60)))
        val attempts = AtomicInteger()
        show(state, onMore = {
            attempts.incrementAndGet()
            // Keep the page in flight so the test can observe the viewport that triggered prefetch.
            awaitCancellation()
        })
        repeat(100) {
            if (attempts.get() == 0) {
                compose.onNodeWithTag("feed_detail_list").performTouchInput {
                    swipe(start = center.copy(y = height * .7f), end = center.copy(y = height * .5f), durationMillis = 500)
                }
                compose.waitForIdle()
            }
        }
        assertEquals(1, attempts.get())
        compose.onNodeWithTag("feed_load_more").assertIsNotDisplayed()
        capture(if (channel.sourceUrl.contains("bilibili")) "bilibili-prefetch-before-footer" else "xiaoyuzhou-prefetch-before-footer")
    }

    private fun capture(name: String) {
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val directory = File(compose.activity.getExternalFilesDir(null), "history-pagination-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
}
