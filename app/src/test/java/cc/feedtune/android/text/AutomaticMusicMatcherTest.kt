package cc.feedtune.android.text

import android.app.Application
import androidx.room.Room
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class AutomaticMusicMatcherTest {
    private fun <T> withRepository(block: suspend CoroutineScope.(RoomLibraryRepository, String) -> T): T = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        val repository = RoomLibraryRepository(database, FeedFetcher { _, _ -> FeedResponse.Content(
            ParsedFeed("上传者歌单", episodes = listOf(ParsedEpisode("song", "【官方MV】《海月》", "https://audio.example/song.mp3",
                author = "上传者", durationSeconds = 200.0, transcriptUrl = "https://publisher.example/song.lrc"))), FeedValidators()) })
        try {
            repository.importFeed("https://music.example/feed", PlaybackMode.MUSIC)
            val id = withTimeout(5_000) { repository.library.first { it.episodes.isNotEmpty() }.episodes.single().id }
            block(repository, id)
        } finally { repository.close() }
    }

    private fun client(onSearch: suspend () -> Unit = {}): LyricsSearchClient = LyricsSearchClient(PublicMetadataTransport { request ->
        when (request.url.encodedPath) {
            "/soso/fcgi-bin/search_for_qq_cp" -> {
                onSearch()
                MetadataHttpResponse(200, """{"code":0,"data":{"song":{"list":[{"songmid":"MID1","songname":"海月","interval":200,"albummid":"ALBUM","singer":[{"name":"真正歌手"}]}]}}}""")
            }
            "/lyric/fcgi-bin/fcg_query_lyric_new.fcg" -> MetadataHttpResponse(200, """{"code":0,"lyric":"[00:01]海与月\n[00:03]下一行"}""")
            "/api/search/get/web" -> MetadataHttpResponse(200, """{"code":200,"result":{"songCount":0}}""")
            else -> error(request.url.toString())
        }
    })

    @Test fun automaticMatchUpdatesIdentityLyricsAndCoverOnceAndSurvivesPublisherRefresh(): Unit = withRepository { repository, id ->
        val searches = AtomicInteger()
        val matcher = AutomaticMusicMatcher(repository, client { searches.incrementAndGet() })
        val original = repository.committedLibrary().episodes.single()
        matcher.match(listOf(original, original))
        val changed = repository.committedLibrary().episodes.single()
        assertEquals("海月", changed.title)
        assertEquals("真正歌手", changed.author)
        assertTrue(changed.artworkUrl!!.contains("ALBUM"))
        assertEquals(original.audioUrl, changed.audioUrl)
        assertEquals(listOf("海与月", "下一行"), repository.features.value.documents.getValue(id).cues.map { it.text })
        val details = JSONObject(changed.compatibilityJson!!).getJSONObject("_feedtuneBackup").getJSONObject("details")
        assertEquals("automatic", details.getString("lyricsSource"))
        matcher.match(listOf(original))
        assertEquals(1, searches.get())
        repository.refreshFeed(changed.feedId)
        assertEquals("海月", repository.committedLibrary().episodes.single().title)
    }

    @Test fun inFlightAutomaticMatchCannotReplaceManuallyChosenLyrics(): Unit = withRepository { repository, id ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val matcher = AutomaticMusicMatcher(repository, client { entered.complete(Unit); release.await() })
        val original = repository.committedLibrary().episodes.single()
        val pending = async { matcher.match(listOf(original)) }
        withTimeout(5_000) { entered.await() }
        repository.applyLyricsSelection(id, LyricsSelection(LyricsProvider.NETEASE, "manual", "手选歌曲", "手选歌手", "", null, 200.0,
            """{"segments":[{"body":"手选歌词","startTime":1,"endTime":3}]}"""))
        release.complete(Unit)
        pending.await()
        assertEquals("手选歌曲", repository.committedLibrary().episodes.single().title)
        assertEquals("手选歌词", repository.features.value.documents.getValue(id).cues.single().text)
    }

    @Test fun localImportedTextIsNeverOverwrittenByAutomaticMatching(): Unit = withRepository { repository, id ->
        repository.importDocument(id, "mine.lrc", "[00:01]自己导入的歌词")
        val matcher = AutomaticMusicMatcher(repository, LyricsSearchClient(PublicMetadataTransport { error("Must not search") }))
        matcher.match(repository.committedLibrary().episodes)
        assertEquals("【官方MV】《海月》", repository.committedLibrary().episodes.single().title)
        assertEquals("自己导入的歌词", repository.features.value.documents.getValue(id).cues.single().text)
    }

    @Test fun publisherLyricsArrivingDuringSearchCanRetryWithoutReplacingTheirTiming(): Unit = withRepository { repository, id ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val searches = AtomicInteger()
        val matcher = AutomaticMusicMatcher(repository, client {
            if (searches.incrementAndGet() == 1) { entered.complete(Unit); release.await() }
        })
        val pending = async { matcher.match(repository.committedLibrary().episodes) }
        withTimeout(5000) { entered.await() }
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            PublisherResource("[00:04]发布方原有歌词\n[00:09]保留时间轴", "text/lrc", url)
        }
        repository.loadPublisherDocument(id)
        repository.setDocumentOffset(id, 650)
        val before = repository.features.value.documents.getValue(id)
        release.complete(Unit)
        pending.await()
        assertEquals("【官方MV】《海月》", repository.committedLibrary().episodes.single().title)

        matcher.match(repository.committedLibrary().episodes)

        assertEquals(2, searches.get())
        assertEquals("海月", repository.committedLibrary().episodes.single().title)
        val after = repository.features.value.documents.getValue(id)
        assertEquals(before.cues, after.cues)
        assertEquals(before.offsetMs, after.offsetMs)
        assertEquals(before.originalContent, MatchedMusicMetadata.parse(after.originalContent)!!.originalLyrics)
    }
}
