package cc.feedtune.android.data

import androidx.room.Room
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ListeningHistorySurvivalTest {
    private lateinit var db: LibraryDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    @Test fun deletingAFeedKeepsPortableListeningHistoryAndIdentitySnapshot() = runBlocking {
        val source = "https://history.example/feed.xml"
        val feed = Feed(FeedIdentity.feedId(source), source, "已退订节目", mode = PlaybackMode.PODCAST)
        val episode = Episode(FeedIdentity.episodeId(feed.id, "episode-guid"), feed.id, "episode-guid", "历史单集", "https://history.example/audio.mp3")
        db.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
        db.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
        db.localContentDao().insertListening(ListeningEntity(
            episodeId = episode.id, mode = PlaybackMode.PODCAST.name, startedAt = 1_000,
            listenedMs = 30_000, portableId = "ios-session-record", deviceId = "device",
            sessionId = "session", feedId = feed.id, feedTitle = feed.title,
        ))

        db.libraryDao().deleteFeed(feed.id)

        val retained = db.localContentDao().listening().single()
        assertEquals("ios-session-record", retained.portableId)
        assertEquals(feed.id, retained.feedId)
        assertEquals("已退订节目", retained.feedTitle)
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
    }
}
