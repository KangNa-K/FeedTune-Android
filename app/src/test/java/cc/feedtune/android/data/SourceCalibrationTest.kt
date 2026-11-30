package cc.feedtune.android.data

import android.app.Application
import androidx.room.Room
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class SourceCalibrationTest {
    @Test fun sameFilenameAndLineTextWithDifferentWordTimingsKeepsIndependentCalibration(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        val repository = RoomLibraryRepository(database, FeedFetcher { _, _ -> error("No network") })
        try {
            val feed = Feed("feed", "https://publisher.example/rss", "Podcast")
            val episode = Episode("episode", feed.id, "one", "Episode", "https://cdn.example/audio.mp3")
            database.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
            database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
            val first = """{"segments":[{"body":"two words","startTime":1,"endTime":3,"words":[{"body":"two","startTime":1,"endTime":2},{"body":"words","startTime":2,"endTime":3}]}]}"""
            val second = first.replace("\"endTime\":2", "\"endTime\":1.5")
            repository.importDocument(episode.id, "same.json", first)
            repository.setDocumentOffset(episode.id, 350)
            repository.importDocument(episode.id, "same.json", second)
            assertEquals(0L, repository.features.value.documents.getValue(episode.id).offsetMs)
            repository.setDocumentOffset(episode.id, -200)
            repository.importDocument(episode.id, "same.json", first)
            assertEquals(350L, repository.features.value.documents.getValue(episode.id).offsetMs)
            repository.importDocument(episode.id, "same.json", second)
            assertEquals(-200L, repository.features.value.documents.getValue(episode.id).offsetMs)
        } finally { repository.close() }
    }
}
