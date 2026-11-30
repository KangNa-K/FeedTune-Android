package cc.feedtune.android.data

import androidx.room.Room
import cc.feedtune.android.accounts.AccountResponse
import cc.feedtune.android.accounts.AccountTransport
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.text.DocumentResourceException
import cc.feedtune.android.text.PublisherDocumentFetcher
import cc.feedtune.android.text.PublisherResource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlaybackChaptersRepositoryTest {
    private lateinit var database: LibraryDatabase
    private lateinit var repository: RoomLocalContentRepository
    private lateinit var scope: CoroutineScope
    private val episode = Episode("episode", "feed", "guid", "凹凸电波", "https://example.com/audio.mp3",
        description = "00:00 开场\n00:30 主题\n02:00 超出时长", durationSeconds = 60.0)

    @Before fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repository = RoomLocalContentRepository(database, scope) { 1_000_000 }
        database.libraryDao().insertFeed(FeedEntity.from(Feed("feed", "https://example.com/rss", "节目"), null, null))
        store(episode)
        repository.publisherFetcher = PublisherDocumentFetcher { error("must not fetch transcripts") }
    }

    @After fun tearDown() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        database.close()
    }
    private suspend fun store(value: Episode) = database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(value)))
    private fun chapters() = repository.features.value.documents[episode.id]?.chapters.orEmpty()

    @Test fun showNoteOnlyPodcastLoadsWithoutResourceUrlsAndBeforeAnyManualTextRequest() = runBlocking {
        repository.loadChapters(episode.id)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
        assertEquals(listOf(0L, 30_000L), chapters().map { it.startMs })
        assertEquals(listOf(30_000L, 60_000L), chapters().map { it.endMs })
        assertTrue(repository.features.value.documents.getValue(episode.id).cues.isEmpty())
    }

    @Test fun chapterLookupIgnoresUnusableTranscriptAndPreservesImportedTextAndOffset() = runBlocking {
        store(episode.copy(transcriptUrl = "https://example.com/broken-transcript.vtt"))
        repository.importDocument(episode.id, "mine.lrc", "[00:01]本地文本")
        repository.setDocumentOffset(episode.id, 350)
        repository.loadChapters(episode.id)
        val document = repository.features.value.documents.getValue(episode.id)
        assertEquals("本地文本", document.cues.single().text)
        assertEquals(350L, document.offsetMs)
        assertEquals(2, document.chapters.size)
    }

    @Test fun unknownDurationIsReparsedWhenPlayerResolvesDuration() = runBlocking {
        store(episode.copy(durationSeconds = 0.0))
        repository.loadChapters(episode.id, 0)
        assertTrue(chapters().isEmpty())
        repository.loadChapters(episode.id, 180_000)
        assertEquals(listOf("开场", "主题", "超出时长"), chapters().map { it.title })
        repository.loadChapters(episode.id, 30_000)
        assertEquals(listOf("开场"), chapters().map { it.title })
    }

    @Test fun importedChaptersAlwaysWinAndClearingPublisherCacheKeepsImports() = runBlocking {
        repository.importDocument(episode.id, "mine.json", """{"chapters":[{"startTime":5,"title":"自定义章节"}]}""")
        repository.loadChapters(episode.id)
        assertEquals("自定义章节", chapters().single().title)
        repository.clearPublisherDocuments()
        assertEquals("自定义章节", chapters().single().title)
    }

    @Test fun descriptionIsVisibleWhileRemoteChaptersArePendingThenUrlChaptersWin() = runBlocking {
        val url = "https://example.com/chapters.json"
        store(episode.copy(chaptersUrl = url))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher {
            assertEquals(url, it)
            started.complete(Unit)
            release.await()
            PublisherResource("""{"chapters":[{"startTime":10,"title":"原生章节"}]}""", "application/json", it)
        }
        val loading = async(Dispatchers.IO) { repository.loadChapters(episode.id) }
        withTimeout(10_000) { started.await() }
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
        release.complete(Unit)
        loading.await()
        assertEquals("原生章节", chapters().single().title)
        repository.publisherFetcher = PublisherDocumentFetcher { error("cached native chapters must be reused") }
        repository.loadChapters(episode.id)
        assertEquals("原生章节", chapters().single().title)
    }

    @Test fun remoteFailureLeavesDescriptionChaptersAvailable() = runBlocking {
        store(episode.copy(chaptersUrl = "https://example.com/offline.json"))
        repository.publisherFetcher = PublisherDocumentFetcher { throw DocumentResourceException("offline") }
        val failure = runCatching { repository.loadChapters(episode.id) }.exceptionOrNull()
        assertTrue(failure is DocumentResourceException)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
    }

    @Test fun bilibiliNativeChaptersOverrideDescriptionWithoutRequestingTranscript() = runBlocking {
        store(episode.copy(audioUrl = "https://www.bilibili.com/video/BV1xx411c7mD?cid=22"))
        repository.chapterClient = BilibiliChapterClient(AccountTransport {
            assertEquals("/x/player/v2", it.url.encodedPath)
            AccountResponse(200, Headers.headersOf(), JSONObject("""{"code":0,"data":{"view_points":[
                {"type":1,"from":0,"content":"高光"},{"type":2,"from":10,"content":"B站原生章节"}]}}"""))
        })
        repository.loadChapters(episode.id)
        assertEquals("B站原生章节", chapters().single().title)
        assertEquals(10_000L, chapters().single().startMs)
    }

    @Test fun emptyBilibiliResponseRetainsDescriptionTimeline() = runBlocking {
        store(episode.copy(audioUrl = "https://www.bilibili.com/video/BV1xx411c7mD?cid=22"))
        repository.chapterClient = BilibiliChapterClient(AccountTransport {
            AccountResponse(200, Headers.headersOf(), JSONObject("""{"code":0,"data":{"view_points":[]}}"""))
        })
        repository.loadChapters(episode.id)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
    }

    @Test fun descriptionRefreshRemovesObsoleteMarkers() = runBlocking {
        repository.loadChapters(episode.id)
        store(episode.copy(description = "00:10 修订章节"))
        repository.loadChapters(episode.id)
        assertEquals("修订章节", chapters().single().title)
        store(episode.copy(description = "新版简介没有时间轴"))
        repository.loadChapters(episode.id)
        assertTrue(chapters().isEmpty())
    }

    @Test fun clearingPublisherCacheRejectsPendingRemoteResult() = runBlocking {
        store(episode.copy(chaptersUrl = "https://example.com/chapters.json"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher {
            started.complete(Unit); release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"过期章节"}]}""", "application/json", it)
        }
        val loading = async(Dispatchers.IO) { runCatching { repository.loadChapters(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        repository.clearPublisherDocuments()
        release.complete(Unit)
        assertTrue(loading.await() is DocumentResourceException)
        assertTrue(chapters().isEmpty())
    }

    @Test fun sourceChangeDuringLookupRejectsOldChapters() = runBlocking {
        store(episode.copy(chaptersUrl = "https://example.com/chapters.json"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher {
            started.complete(Unit); release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"过期章节"}]}""", "application/json", it)
        }
        val loading = async(Dispatchers.IO) { runCatching { repository.loadChapters(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        store(episode.copy(description = "00:10 更新后的时间轴"))
        release.complete(Unit)
        assertTrue(loading.await() is DocumentResourceException)
        assertFalse(chapters().any { it.title == "过期章节" })
    }

    @Test fun manualPublisherLoadAlsoAcceptsDescriptionWithoutUrls() = runBlocking {
        repository.loadPublisherDocument(episode.id)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
    }

    @Test fun shortNativeSummaryIsSupplementedFromPublicEpisodeNotesWithoutLoginOrTranscriptRequest() = runBlocking {
        val eid = "0123456789abcdef01234567"
        store(episode.copy(guid = "xiaoyuzhou:$eid", description = "本地只有简短摘要"))
        repository.episodeNotesClient = XiaoyuzhouEpisodeClient(PlatformHttpTransport { url, headers ->
            assertEquals("https://www.xiaoyuzhoufm.com/episode/$eid", url)
            assertFalse(headers.keys.any { it.contains("token", true) || it.equals("Cookie", true) })
            val html = """<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"episode":{"eid":"$eid","shownotes":"<p>00:00 开场</p><p>00:30 主题</p>","duration":60}}}}</script>"""
            PlatformHttpResponse(200, url, html.toByteArray())
        })
        repository.loadChapters(episode.id)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
        assertTrue(repository.features.value.documents.getValue(episode.id).cues.isEmpty())
    }

    @Test fun publicNotesWithoutTimelineDoNotInventChaptersEvenWhenEpisodeHasTranscript() = runBlocking {
        val eid = "0123456789abcdef01234567"
        store(episode.copy(guid = "xiaoyuzhou:$eid", description = "欢迎收听"))
        repository.episodeNotesClient = XiaoyuzhouEpisodeClient(PlatformHttpTransport { url, _ ->
            val html = """<script id="__NEXT_DATA__">{"props":{"pageProps":{"episode":{"eid":"$eid","shownotes":"<p>本期主播与节目介绍</p>","duration":4265,"isTranscriptEnabled":true}}}}</script>"""
            PlatformHttpResponse(200, url, html.toByteArray())
        })
        repository.loadChapters(episode.id)
        assertTrue(chapters().isEmpty())
    }

    @Test fun existingDescriptionTimelineDoesNotNeedPublicNetworkLookup() = runBlocking {
        store(episode.copy(guid = "xiaoyuzhou:0123456789abcdef01234567"))
        repository.episodeNotesClient = XiaoyuzhouEpisodeClient(PlatformHttpTransport { _, _ -> error("Local chapters must be enough") })
        repository.loadChapters(episode.id)
        assertEquals(listOf("开场", "主题"), chapters().map { it.title })
    }
}
