package cc.feedtune.android

import android.util.Log
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.LibraryDatabase
import cc.feedtune.android.data.MIGRATION_1_2
import cc.feedtune.android.data.MIGRATION_2_3
import cc.feedtune.android.data.OkHttpFeedFetcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in live acceptance; only its uniquely identified temporary subscription is changed. */
@RunWith(AndroidJUnit4::class)
class XiaoyuzhouChannelCountTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication

    @Test fun actualPodcastTotalRepairsLegacyPartialSubscriptionAndAppearsInChannelUi() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviders") == "true")
        val source = "https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6e?feedtune_validation=${UUID.randomUUID()}"
        var feedId: String? = null
        try {
            runBlocking { app.repository.importFeed(source, PlaybackMode.PODCAST) }
            compose.waitUntil(120_000) { app.repository.library.value.feeds.any { it.sourceUrl == source } }
            val imported = app.repository.library.value.feeds.first { it.sourceUrl == source }
            feedId = imported.id
            val total = requireNotNull(imported.sourceEpisodeCount)
            assertTrue("The real podcast should contain more than its 15 page episodes", total > 15)
            val episode = app.repository.library.value.episodes.first { it.feedId == imported.id }
            val shareCount = runBlocking {
                OkHttpFeedFetcher().channelMetadata("https://www.xiaoyuzhoufm.com/episode/${episode.guid}")!!.sourceEpisodeCount
            }
            assertEquals("Episode sharing must read the podcast's full total", total, shareCount)
            runBlocking {
                app.repository.setFavorite(episode.id, true)
                app.repository.saveProgress(episode.id, 42_000, 100_000)
            }

            // Recreate an old partial import: 15 real rows, no total. Never change another feed.
            val database = Room.databaseBuilder(app, LibraryDatabase::class.java, "feedtune-library.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
            val retained = runBlocking {
                try {
                    val dao = database.libraryDao()
                    val ids = dao.episodes(imported.id).sortedByDescending { it.id == episode.id }.take(15).map { it.id }
                    val placeholders = ids.joinToString(",") { "?" }
                    database.openHelper.writableDatabase.execSQL(
                        "DELETE FROM episodes WHERE feedId = ? AND id NOT IN ($placeholders)",
                        (listOf(imported.id) + ids).toTypedArray(),
                    )
                    dao.updateFeed(dao.feed(imported.id)!!.copy(sourceEpisodeCount = null))
                    assertEquals(15, dao.episodeCount(imported.id))
                    dao.episodes(imported.id).associateBy { it.id }
                } finally { database.close() }
            }

            runBlocking { app.repository.repairChannelMetadata() }
            compose.waitUntil(60_000) {
                app.repository.library.value.feeds.first { it.id == imported.id }.sourceEpisodeCount == total &&
                    app.repository.library.value.episodes.count { it.feedId == imported.id } == 15
            }
            val saved = app.repository.library.value.episodes.filter { it.feedId == imported.id }
            assertEquals(retained.mapValues { it.value.toModel() }, saved.associateBy { it.id })
            compose.onNodeWithText("资料库").performClick()
            compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${imported.id}"))
            compose.onNodeWithTag("feed_count:${imported.id}", useUnmergedTree = true).assertTextContains("$total 集", substring = true)
            compose.onNodeWithTag("feed:${imported.id}").performClick()
            compose.onNodeWithTag("feed_detail_count").assertTextEquals("播客 · $total 集")
            compose.onAllNodesWithText("已载入", substring = true).assertCountEquals(0)
            val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            File(app.getExternalFilesDir(null), "xiaoyuzhou-total-count.png").outputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            image.recycle()
            Log.i("FeedTuneXiaoyuzhouCount", "sourceTotal=$total savedEpisodes=${saved.size} episodeShareTotal=$shareCount favoriteAndProgressPreserved=true")
        } finally {
            feedId?.let { runBlocking { app.repository.deleteFeed(it) } }
        }
    }
}
