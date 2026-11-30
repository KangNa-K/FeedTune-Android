package cc.feedtune.android

import android.util.Log
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in public-provider acceptance, only on the project's dedicated emulator. */
@RunWith(AndroidJUnit4::class)
class BilibiliChannelPaginationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication

    @Test fun actualChannelCountAndScrollContinueBeyondThirtyEpisodes() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviders") == "true")
        val source = "https://space.bilibili.com/1479442448?feedtune_validation=${UUID.randomUUID()}"
        var feedId: String? = null
        try {
            runBlocking { app.repository.importFeed(source, PlaybackMode.PODCAST, "B站集数验证") }
            compose.waitUntil(120_000) { app.repository.library.value.feeds.any { it.sourceUrl == source } }
            val feed = app.repository.library.value.feeds.first { it.sourceUrl == source }
            feedId = feed.id
            val initial = app.repository.library.value.episodes.filter { it.feedId == feed.id }
            val total = requireNotNull(feed.sourceEpisodeCount)
            assertEquals(30, initial.size)
            assertTrue("Fixture channel must have more than one initial page", total > 30)
            assertTrue("The partial initial page must retain a continuation", feed.nextPage != null)

            compose.onNodeWithText("资料库").performClick()
            compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
            compose.onNodeWithTag("feed_count:${feed.id}", useUnmergedTree = true).assertTextContains("$total 集", substring = true)
            compose.onNodeWithTag("feed_loaded_count:${feed.id}", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("feed:${feed.id}").performClick()
            compose.onNodeWithTag("feed_detail_card").assertExists()
            compose.onNodeWithTag("feed_detail_count").assertTextEquals("播客 · $total 集")
            compose.onAllNodesWithText("已载入", substring = true).assertCountEquals(0)
            val initialImage = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            File(app.getExternalFilesDir(null), "bilibili-count-before-scroll.png").outputStream().use {
                initialImage.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            initialImage.recycle()

            // Scroll to the 30th saved row. The next remote page is requested by the list itself.
            val oldest = initial.minBy { it.publishedAt }
            compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${oldest.id}"))
            compose.waitUntil(60_000) {
                app.repository.library.value.episodes.count { it.feedId == feed.id } > 30
            }
            val loaded = app.repository.library.value.episodes.filter { it.feedId == feed.id }
            assertEquals("This public fixture's final page should complete the catalogue", total, loaded.size)
            assertEquals(loaded.size, loaded.map { it.id }.distinct().size)
            assertTrue(app.repository.library.value.feeds.first { it.id == feed.id }.nextPage == null)
            compose.onNodeWithTag("feed_detail_list").performScrollToIndex(0)
            compose.onNodeWithTag("feed_detail_count").assertTextContains("播客 · $total 集")
            Log.i("FeedTuneBilibiliCount", "initialLoaded=${initial.size} sourceTotal=$total afterScroll=${loaded.size}")
        } finally {
            feedId?.let { id -> runBlocking { app.repository.deleteFeed(id) } }
        }
    }
}
