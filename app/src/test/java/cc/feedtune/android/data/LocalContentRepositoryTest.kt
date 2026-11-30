package cc.feedtune.android.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.AccountResponse
import cc.feedtune.android.accounts.AccountStorage
import cc.feedtune.android.accounts.AccountTranscriptClient
import cc.feedtune.android.accounts.AccountTransport
import cc.feedtune.android.accounts.PlatformAccountStore
import cc.feedtune.android.accounts.PlatformContentResponse
import cc.feedtune.android.accounts.PlatformContentTransport
import cc.feedtune.android.accounts.XiaoyuzhouAccount
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouContentBudget
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.accounts.XiaoyuzhouLoginClient
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.text.DocumentParseException
import cc.feedtune.android.text.DocumentResourceException
import cc.feedtune.android.text.PublisherDocumentFetcher
import cc.feedtune.android.text.PublisherResource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LocalContentRepositoryTest {
    private lateinit var context: Context
    private lateinit var database: LibraryDatabase
    private lateinit var repository: RoomLibraryRepository
    private val music = Feed("music", "https://music.example/rss", "音乐", mode = PlaybackMode.MUSIC)
    private val podcast = Feed("podcast", "https://podcast.example/rss", "播客")
    private val one = Episode("one", "music", "same", "一", "https://cdn.example/1.mp3",
        transcriptUrl = "https://cdn.example/transcript.vtt", chaptersUrl = "https://cdn.example/chapters.json")
    private val two = Episode("two", "music", "two", "二", "https://cdn.example/2.mp3")
    private val other = Episode("other", "podcast", "same", "另一个订阅的相同 GUID", "https://cdn.example/3.mp3")
    private val xiaoyuzhouPid = "abcdef0123456789abcdef01"
    private val xiaoyuzhouEid = "0123456789abcdef01234567"
    private var feedResponse: FeedResponse? = null
    private val fetcher = FeedFetcher { _, _ -> checkNotNull(feedResponse) { "Local content operations must not fetch RSS" } }

    @Before fun setUp() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        repository = RoomLibraryRepository(database, fetcher) { 1_000_000L }
        seed()
    }

    @After fun tearDown() { repository.close() }

    private suspend fun seed() {
        database.withTransaction {
            val dao = database.libraryDao()
            dao.insertFeed(FeedEntity.from(music, null, null))
            dao.insertFeed(FeedEntity.from(podcast, null, null))
            dao.upsertEpisodes(listOf(one, two, other).map(EpisodeEntity::from))
        }
    }

    private suspend fun await(predicate: (LocalFeatures) -> Boolean): LocalFeatures =
        withTimeout(10_000) { repository.features.first(predicate) }

    private suspend fun configureXiaoyuzhou(
        scope: CoroutineScope,
        loggedIn: Boolean = true,
        transport: AccountTransport = AccountTransport { request ->
            val json = when (request.url.encodedPath) {
                "/v1/episode/get" -> """{"data":{"eid":"$xiaoyuzhouEid","transcriptMediaId":"media"}}"""
                "/v1/episode-transcript/get" -> """{"data":{"transcriptUrl":"https://media.xyzcdn.net/transcript.json"}}"""
                else -> error("Unexpected account request: ${request.url.encodedPath}")
            }
            AccountResponse(200, Headers.headersOf(), JSONObject(json))
        },
        resources: PlatformContentTransport = PlatformContentTransport {
            PlatformContentResponse(200, """[{"text":"Account text","startMs":1000}]""".toByteArray())
        },
    ): PlatformAccountStore {
        val storage = object : AccountStorage {
            private var value: String? = null
            override fun read() = value
            override fun write(value: String) { this.value = value }
        }
        val accounts = PlatformAccountStore(storage, scope, xiaoyuzhouClient = XiaoyuzhouLoginClient(transport),
            transcriptClient = AccountTranscriptClient(transport, resources, XiaoyuzhouContentBudget(0)))
        accounts.awaitLoaded()
        if (loggedIn) accounts.saveXiaoyuzhou(XiaoyuzhouAccount("access", "refresh", "device"))
        repository.configurePlatformAccounts(accounts)
        return accounts
    }

    private suspend fun linkedRssEpisode(): Episode {
        val episode = other.copy(audioUrl = "https://audio.example/full.mp3", chaptersUrl = "https://podcast.example/chapters.json")
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
        val catalogue = XiaoyuzhouCatalogue(xiaoyuzhouPid, "官方节目", "", "", null, 1, listOf(
            XiaoyuzhouCatalogueEntry(xiaoyuzhouEid, "官方单集", "", null, null, null, false, episode.audioUrl,
                XiaoyuzhouIdentity.Episode(xiaoyuzhouEid).transcriptLocator),
        ))
        val ready = repository.catalogue.associations.preview(podcast, catalogue.officialUrl) {
            AccountContentOutcome.Available(catalogue)
        } as XiaoyuzhouAssociationPreviewOutcome.Ready
        assertEquals(1, repository.catalogue.associations.confirm(podcast, ready.preview))
        return episode
    }

    @Test fun playlistOrderModeIsolationAndFailedReplacementsAreAtomic(): Unit = runBlocking {
        val id = repository.createPlaylist("  喜欢的歌  ", PlaybackMode.MUSIC)
        val podcastId = repository.createPlaylist("播客", PlaybackMode.PODCAST)
        repository.setPlaylistItems(id, listOf(two.id, one.id))
        repository.setPlaylistItems(podcastId, listOf(other.id))
        var state = await { it.playlists.size == 2 && it.playlists.sumOf { list -> list.episodeIds.size } == 3 }
        assertEquals("喜欢的歌", state.playlists.single { it.id == id }.title)
        assertEquals(listOf(two.id, one.id), state.playlists.single { it.id == id }.episodeIds)
        assertTrue(withTimeout(10_000) { repository.library.first { it.episodes.size == 3 } }.playlists.isEmpty())
        listOf(listOf(one.id, other.id), listOf(one.id, "missing"), listOf(one.id, one.id)).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.setPlaylistItems(id, invalid) } }
            assertEquals(listOf(two.id, one.id), database.localContentDao().playlistItems().filter { it.playlistId == id }.map { it.episodeId })
        }
        repository.setPlaylistItems(id, listOf(one.id, two.id))
        repository.renamePlaylist(id, "新名称")
        state = await { it.playlists.any { list -> list.id == id && list.title == "新名称" && list.episodeIds == listOf(one.id, two.id) } }
        assertEquals(listOf(other.id), state.playlists.single { it.id == podcastId }.episodeIds)
        repository.deletePlaylist(id)
        assertEquals(podcastId, await { it.playlists.size == 1 }.playlists.single().id)
    }

    @Test fun databaseWritesAndFeedCascadesDriveFeaturesWithoutManualStateUpdates() = runBlocking {
        val id = repository.createPlaylist("Songs", PlaybackMode.MUSIC)
        repository.setPlaylistItems(id, listOf(one.id, two.id))
        repository.importDocument(one.id, "a.lrc", "[00:01]one")
        repository.recordListening(one.id, PlaybackMode.MUSIC, 900_000, 10_000)
        await { it.documents.containsKey(one.id) && it.listening.size == 1 }
        database.localContentDao().saveSearch(SearchEntity("direct DAO write", 2_000_000))
        await { it.searches == listOf("direct DAO write") }
        database.libraryDao().deleteFeed(music.id)
        val state = await { it.documents.isEmpty() && it.listening.size == 1 && it.playlists.single().episodeIds.isEmpty() }
        assertEquals(listOf("direct DAO write"), state.searches)
        assertEquals(music.id, state.listening.single().feedId)
        assertEquals(music.title, state.listening.single().feedTitle)
        assertEquals(10_000L, state.listening.single().listenedMs)
        assertTrue(database.localContentDao().sources().isEmpty())
        assertTrue(database.localContentDao().cues().isEmpty())
    }

    @Test fun listeningUsesOnlySuppliedDurationAndRejectsInvalidOrCrossModeValues(): Unit = runBlocking {
        repository.saveProgress(one.id, 90_000, 100_000)
        assertTrue(database.localContentDao().listening().isEmpty())
        repository.recordListening(one.id, PlaybackMode.MUSIC, 900_000, 12_345)
        assertEquals(12_345L, await { it.listening.size == 1 }.listening.single().listenedMs)
        repository.recordListening(one.id, PlaybackMode.MUSIC, 900_000, 0)
        listOf(-1L to 100L, 900_000L to -1L, 0L to 86_400_001L,
            0L to Long.MAX_VALUE).forEach { (start, duration) ->
            assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.recordListening(one.id, PlaybackMode.MUSIC, start, duration) } }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.recordListening(one.id, PlaybackMode.PODCAST, 900_000, 100) } }
        assertEquals(1, database.localContentDao().listening().size)
        repository.clearListening()
        await { it.listening.isEmpty() }
    }

    @Test fun listeningPreservesElapsedTimeAcrossSmallSkewAndSystemClockRollback() = runBlocking {
        repository.recordListening(one.id, PlaybackMode.MUSIC, 999_001, 1_000)
        repository.recordListening(one.id, PlaybackMode.MUSIC, 4_600_000, 30_000)
        val records = database.localContentDao().listening()
        assertEquals(listOf(999_000L, 970_000L), records.map { it.startedAt })
        assertEquals(listOf(1_000L, 30_000L), records.map { it.listenedMs })
        assertTrue(records.all { it.startedAt + it.listenedMs <= 1_000_000 })
    }

    @Test fun publisherRefreshPreservesImportedWordsOffsetAndEpisodeIdentity() = runBlocking {
        val requested = mutableListOf<String>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            requested += url
            if (url.endsWith(".json")) PublisherResource("""{"chapters":[{"startTime":0,"title":"Intro"}]}""", "application/json", url)
            else PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nPublisher", "text/vtt", "https://redirect.example/current.vtt")
        }
        repository.importDocument(one.id, "my.lrc", "[offset:25]\n[00:01]<00:01>My <00:01.500>words<00:02>")
        repository.importDocument(other.id, "other.txt", "Other feed text")
        repository.setDocumentOffset(one.id, -500)
        repository.loadPublisherDocument(one.id)
        val state = await { it.documents[one.id]?.chapters?.size == 1 && it.documents[other.id]?.cues?.size == 1 }
        val document = state.documents.getValue(one.id)
        assertEquals("My words", document.cues.single().text)
        assertEquals(2, document.cues.single().words.size)
        assertEquals(-500L, document.offsetMs)
        assertEquals("local:my.lrc", document.source)
        assertEquals("Other feed text", state.documents.getValue(other.id).cues.single().text)
        assertEquals(listOf(one.transcriptUrl, one.chaptersUrl), requested)
        val published = database.localContentDao().sources().single { it.kind == PUBLISHER_TEXT }
        assertEquals(one.transcriptUrl, published.source)
        assertEquals(3, database.localContentDao().sources().count { it.episodeId == one.id })
    }

    @Test fun publicRssTranscriptWithXiaoyuzhouTrackingLoadsWithoutLogin() = runBlocking {
        configureXiaoyuzhou(this, loggedIn = false, transport = AccountTransport { error("Public text must not request an account API") })
        val episode = other.copy(
            audioUrl = "https://dts-api.xiaoyuzhoufm.com/track/$xiaoyuzhouPid/$xiaoyuzhouEid/audio.mp3",
            transcriptUrl = "https://publisher.example/transcript.vtt",
        )
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
        val requested = mutableListOf<String>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            requested += url
            PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nPublic RSS text", "text/vtt", url)
        }

        repository.loadPublisherDocument(episode.id)

        assertEquals(listOf(episode.transcriptUrl), requested)
        assertEquals("Public RSS text", repository.features.value.documents.getValue(episode.id).cues.single().text)
        assertEquals(episode.transcriptUrl, database.localContentDao().sources().single().source)
        assertEquals(EpisodeEntity.from(episode), database.libraryDao().episode(episode.id))
    }

    @Test fun publicRssTranscriptWithXiaoyuzhouTrackingNeverRequestsAccountTextEvenWhenLoggedIn() = runBlocking {
        configureXiaoyuzhou(this, transport = AccountTransport { error("Declared publisher text must take priority") })
        val episode = other.copy(
            audioUrl = "https://dts-api.xiaoyuzhoufm.com/track/$xiaoyuzhouPid/$xiaoyuzhouEid/audio.mp3",
            // A marker on a foreign URL is still a publisher resource, not a platform locator.
            transcriptUrl = "https://publisher.example/transcript.vtt#rssmusic-transcript",
        )
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            assertEquals(episode.transcriptUrl, url)
            PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nPublisher wins", "text/vtt", url)
        }

        repository.loadPublisherDocument(episode.id)

        assertEquals("Publisher wins", repository.features.value.documents.getValue(episode.id).cues.single().text)
        assertEquals(episode.transcriptUrl, database.localContentDao().sources().single().source)
    }

    @Test fun linkedXiaoyuzhouTextAndRssChaptersCommitTogetherPreservingImportedText() = runBlocking {
        val episode = linkedRssEpisode()
        configureXiaoyuzhou(this)
        repository.importDocument(episode.id, "mine.lrc", "[00:01]My imported text")
        repository.setDocumentOffset(episode.id, 250)
        val requested = mutableListOf<String>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            requested += url
            PublisherResource("""{"chapters":[{"startTime":0,"title":"RSS chapter"}]}""", "application/json", url)
        }

        repository.loadPublisherDocument(episode.id)

        assertEquals(listOf(episode.chaptersUrl), requested)
        val document = repository.features.value.documents.getValue(episode.id)
        assertEquals("My imported text", document.cues.single().text)
        assertEquals("local:mine.lrc", document.source)
        assertEquals(250L, document.offsetMs)
        assertEquals("RSS chapter", document.chapters.single().title)
        val sources = database.localContentDao().sources().associateBy { it.kind }
        assertEquals(XiaoyuzhouIdentity.Episode(xiaoyuzhouEid, "media").transcriptLocator, sources.getValue(PUBLISHER_TEXT).source)
        assertEquals(episode.chaptersUrl, sources.getValue(PUBLISHER_CHAPTERS).source)
        assertEquals("Account text", database.localContentDao().cues().single { it.kind == PUBLISHER_TEXT }.text)
        assertEquals(EpisodeEntity.from(episode), database.libraryDao().episode(episode.id))
    }

    @Test fun nativeXiaoyuzhouTextWithLocatorOrWithoutResourceUrlsLoadsThroughAccountClient() = runBlocking {
        configureXiaoyuzhou(this)
        repository.publisherFetcher = PublisherDocumentFetcher { error("Platform locator must not be fetched as public HTML") }
        for (episode in listOf(
            other.copy(transcriptUrl = XiaoyuzhouIdentity.Episode(xiaoyuzhouEid).transcriptLocator),
            other.copy(transcriptUrl = "https://xiaoyuzhoufm.com/episode/$xiaoyuzhouEid?mediaId=media#rssmusic-transcript"),
            other.copy(guid = "xiaoyuzhou:$xiaoyuzhouEid"),
        )) {
            database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))

            repository.loadPublisherDocument(episode.id)

            assertEquals("Account text", repository.features.value.documents.getValue(episode.id).cues.single().text)
            assertEquals(listOf(PUBLISHER_TEXT), database.localContentDao().sources().map { it.kind })
        }
    }

    @Test fun manualTranscriptRetryIsIndependentOfBrokenChapterResourceAndRefreshesSavedPlatformText() = runBlocking {
        val episode = linkedRssEpisode()
        var text = "First transcript"
        var downloads = 0
        configureXiaoyuzhou(this, resources = PlatformContentTransport {
            downloads++
            PlatformContentResponse(200, """[{"text":"$text","startMs":1000}]""".toByteArray())
        })
        repository.publisherFetcher = PublisherDocumentFetcher { error("Matching transcript must not request RSS chapters") }
        repository.importDocument(episode.id, "chapters.json", """{"chapters":[{"startTime":0,"title":"My chapter"}]}""")
        repository.matchXiaoyuzhouTranscript(episode.id)
        assertEquals("First transcript", repository.features.value.documents.getValue(episode.id).cues.single().text)
        text = "Fresh transcript"
        repository.matchXiaoyuzhouTranscript(episode.id)
        val document = repository.features.value.documents.getValue(episode.id)
        assertEquals(2, downloads)
        assertEquals("Fresh transcript", document.cues.single().text)
        assertEquals("My chapter", document.chapters.single().title)
    }

    @Test fun automaticTranscriptLoadsOnceWithoutReplacingImportsOrRequestingChapters() = runBlocking {
        val episode = linkedRssEpisode()
        var downloads = 0
        configureXiaoyuzhou(this, resources = PlatformContentTransport {
            downloads++
            PlatformContentResponse(200, """[{"text":"Automatic transcript","startMs":1000}]""".toByteArray())
        })
        repository.publisherFetcher = PublisherDocumentFetcher { error("Automatic transcript must not request chapters") }
        repository.loadAutomaticTranscript(episode.id)
        repository.loadAutomaticTranscript(episode.id)
        assertEquals(1, downloads)
        assertEquals("Automatic transcript", repository.features.value.documents.getValue(episode.id).cues.single().text)
        repository.importDocument(episode.id, "mine.lrc", "[00:01]My text")
        repository.loadAutomaticTranscript(episode.id)
        assertEquals(1, downloads)
        assertEquals("My text", repository.features.value.documents.getValue(episode.id).cues.single().text)
    }

    @Test fun failedManualTranscriptRetryPreservesPreviousTextAndAllowsAnotherAttempt() = runBlocking {
        val episode = linkedRssEpisode()
        var fail = false
        configureXiaoyuzhou(this, resources = PlatformContentTransport {
            if (fail) throw java.io.IOException("offline")
            PlatformContentResponse(200, """[{"text":"Kept transcript","startMs":1000}]""".toByteArray())
        })
        repository.matchXiaoyuzhouTranscript(episode.id)
        val before = repository.features.value
        fail = true
        val error = assertThrows(DocumentResourceException::class.java) { runBlocking { repository.matchXiaoyuzhouTranscript(episode.id) } }
        assertTrue(error.message!!.contains("网络"))
        assertEquals(before, repository.features.value)
        fail = false
        repository.matchXiaoyuzhouTranscript(episode.id)
        assertEquals("Kept transcript", repository.features.value.documents.getValue(episode.id).cues.single().text)
    }

    @Test fun xiaoyuzhouTextIsNotReplacedWhenRssChaptersFail() = runBlocking {
        val episode = linkedRssEpisode()
        var body = "Original account text"
        var downloads = 0
        configureXiaoyuzhou(this, resources = PlatformContentTransport {
            downloads++
            PlatformContentResponse(200, """[{"text":"$body","startMs":1000}]""".toByteArray())
        })
        var failChapters = false
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            if (failChapters) throw DocumentResourceException("chapter request failed")
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Original chapter"}]}""", "application/json", url)
        }
        repository.loadPublisherDocument(episode.id)
        repository.setDocumentOffset(episode.id, 125)
        val beforeSources = database.localContentDao().sources()
        val beforeFeatures = repository.features.value
        body = "Replacement must not commit"
        failChapters = true

        val error = assertThrows(DocumentResourceException::class.java) { runBlocking { repository.loadPublisherDocument(episode.id) } }

        assertTrue(error.message!!.contains("章节"))
        assertEquals(2, downloads)
        assertEquals(beforeSources, database.localContentDao().sources())
        assertEquals(beforeFeatures, database.withTransaction { database.localContentDao().readFeatures() })
    }

    @Test fun accountTranscriptWithoutUsableCuesPreservesExistingTextAndChapters() = runBlocking {
        val episode = linkedRssEpisode()
        var startMs = 1000L
        configureXiaoyuzhou(this, resources = PlatformContentTransport {
            PlatformContentResponse(200, """[{"text":"Account text","startMs":$startMs}]""".toByteArray())
        })
        var chapterRequests = 0
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            chapterRequests++
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Kept chapter"}]}""", "application/json", url)
        }
        repository.loadPublisherDocument(episode.id)
        val beforeSources = database.localContentDao().sources()
        val beforeFeatures = repository.features.value
        // The account client accepts this finite timestamp, but it is outside the document timeline limit.
        startMs = 40_000_000_000L

        assertThrows(DocumentParseException::class.java) { runBlocking { repository.loadPublisherDocument(episode.id) } }

        assertEquals(1, chapterRequests)
        assertEquals(beforeSources, database.localContentDao().sources())
        assertEquals(beforeFeatures, database.withTransaction { database.localContentDao().readFeatures() })
    }

    @Test fun clearingPublisherCacheWhileRssChaptersLoadRejectsPendingAccountText() = runBlocking {
        val episode = linkedRssEpisode()
        configureXiaoyuzhou(this)
        repository.importDocument(one.id, "kept.txt", "Kept import")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            started.complete(Unit)
            release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Late chapter"}]}""", "application/json", url)
        }
        val pending = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        repository.clearPublisherDocuments()
        release.complete(Unit)

        val error = pending.await()
        assertTrue(error is DocumentResourceException && error.message!!.contains("缓存已清除"))
        assertTrue(database.localContentDao().sources().all { it.kind == IMPORTED_TEXT })
        assertFalse(repository.features.value.documents.containsKey(episode.id))
        assertEquals("Kept import", repository.features.value.documents.getValue(one.id).cues.single().text)
    }

    @Test fun changingRssChaptersUrlWhileLoadingRejectsPendingAccountText() = runBlocking {
        val episode = linkedRssEpisode()
        configureXiaoyuzhou(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            started.complete(Unit)
            release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Stale chapter"}]}""", "application/json", url)
        }
        val pending = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        val changed = episode.copy(chaptersUrl = "https://podcast.example/new-chapters.json")
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(changed)))
        release.complete(Unit)

        val error = pending.await()
        assertTrue(error is DocumentResourceException && error.message!!.contains("资源地址已更新"))
        assertTrue(database.localContentDao().sources().isEmpty())
        assertEquals(EpisodeEntity.from(changed), database.libraryDao().episode(episode.id))
    }

    @Test fun unlinkingRssAssociationWhileChaptersLoadRejectsPendingAccountText() = runBlocking {
        val episode = linkedRssEpisode()
        configureXiaoyuzhou(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            started.complete(Unit)
            release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Stale chapter"}]}""", "application/json", url)
        }
        val pending = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        repository.catalogue.associations.clear(podcast)
        release.complete(Unit)

        val error = pending.await()
        assertTrue(error is DocumentResourceException && error.message!!.contains("关联已改变"))
        assertTrue(database.localContentDao().sources().isEmpty())
    }

    @Test fun changingFeedSourceWhileRssChaptersLoadRejectsPendingAccountText() = runBlocking {
        val episode = linkedRssEpisode()
        configureXiaoyuzhou(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            started.complete(Unit)
            release.await()
            PublisherResource("""{"chapters":[{"startTime":0,"title":"Stale chapter"}]}""", "application/json", url)
        }
        val pending = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(episode.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        database.libraryDao().updateFeed(FeedEntity.from(podcast.copy(sourceUrl = "https://podcast.example/new-rss"), null, null))
        release.complete(Unit)

        val error = pending.await()
        assertTrue(error is DocumentResourceException && error.message!!.contains("来源已改变"))
        assertTrue(database.localContentDao().sources().isEmpty())
    }

    @Test fun rssRefreshPersistsMetadataAndKeepsImportedTextOnStableGuidIdentity() = runBlocking {
        val url = "https://fresh.example/rss"
        val id = FeedIdentity.episodeId(FeedIdentity.feedId(url), "opaque-guid")
        val entry = ParsedEpisode("opaque-guid", "Original", "https://audio.example/old.mp3",
            transcriptUrl = "https://text.example/old.vtt", chaptersUrl = "https://text.example/old.json")
        feedResponse = FeedResponse.Content(ParsedFeed("Fresh", episodes = listOf(entry)), FeedValidators())
        repository.importFeed(url, PlaybackMode.MUSIC)
        assertEquals(entry.transcriptUrl, database.libraryDao().episode(id)!!.transcriptUrl)
        assertEquals(entry.chaptersUrl, database.libraryDao().episode(id)!!.chaptersUrl)
        repository.importDocument(id, "kept.txt", "My imported words")
        feedResponse = FeedResponse.Content(ParsedFeed("Updated", episodes = listOf(entry.copy(
            title = "Changed title", audioUrl = "https://audio.example/new.mp3",
            transcriptUrl = "https://text.example/new.vtt", chaptersUrl = "https://text.example/new.json"))), FeedValidators())
        repository.refreshFeed(FeedIdentity.feedId(url))
        val stored = database.libraryDao().episode(id)!!
        assertEquals("https://text.example/new.vtt", stored.transcriptUrl)
        assertEquals("https://text.example/new.json", stored.chaptersUrl)
        val text = await { it.documents[id]?.cues?.singleOrNull()?.text == "My imported words" }.documents.getValue(id)
        assertEquals("local:kept.txt", text.source)
        assertEquals(1, database.libraryDao().episodes(FeedIdentity.feedId(url)).size)
    }

    @Test fun publisherResourceFailureAndUrlChangeLeavePreviousDocumentsUntouched() = runBlocking {
        var fail = false
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            if (url.endsWith("json")) {
                if (fail) throw DocumentResourceException("HTTP 404 resource expired")
                PublisherResource("""{"chapters":[{"startTime":0}]}""", "application/json", url)
            } else PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nOriginal", "text/vtt", url)
        }
        repository.loadPublisherDocument(one.id)
        val before = await { it.documents[one.id]?.cues?.singleOrNull()?.text == "Original" }.documents.getValue(one.id)
        fail = true
        val error = assertThrows(DocumentResourceException::class.java) { runBlocking { repository.loadPublisherDocument(one.id) } }
        assertTrue(error.message!!.contains("章节"))
        assertEquals(before, database.withTransaction { database.localContentDao().readFeatures() }.documents.getValue(one.id))
        assertThrows(DocumentResourceException::class.java) { runBlocking { repository.loadPublisherDocument(two.id) } }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            entered.complete(Unit)
            release.await()
            if (url.endsWith("json")) PublisherResource("""{"chapters":[{"startTime":0}]}""", "application/json", url)
            else PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nChanged", "text/vtt", url)
        }
        val loading = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(one.id) }.exceptionOrNull() }
        withTimeout(10_000) { entered.await() }
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(one.copy(transcriptUrl = "https://new.example/x.vtt"))))
        release.complete(Unit)
        val failure = loading.await()
        assertTrue(failure is DocumentResourceException)
        assertTrue(failure!!.message!!.contains("资源地址已更新"))
        assertEquals(before, database.withTransaction { database.localContentDao().readFeatures() }.documents.getValue(one.id))
    }

    @Test fun publisherLoadAndDocumentEditsPublishFeaturesBeforeReturning() = runBlocking {
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            if (url.endsWith("json")) PublisherResource("""{"chapters":[{"startTime":0,"title":"Intro"}]}""", "application/json", url)
            else PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nLoaded immediately", "text/vtt", url)
        }
        // Do not await the flow: these are the UI's immediate reads after a successful method call.
        repeat(5) {
            repository.loadPublisherDocument(one.id)
            val loaded = repository.features.value.documents.getValue(one.id)
            assertEquals("Loaded immediately", loaded.cues.single().text)
            assertEquals("Intro", loaded.chapters.single().title)
            repository.clearPublisherDocuments()
            assertFalse(repository.features.value.documents.containsKey(one.id))
        }
        repository.importDocument(one.id, "local.txt", "Imported immediately")
        assertEquals("Imported immediately", repository.features.value.documents.getValue(one.id).cues.single().text)
        repository.setDocumentOffset(one.id, 125)
        assertEquals(125L, repository.features.value.documents.getValue(one.id).offsetMs)
    }

    @Test fun clearingPublisherCachePreservesImportsOffsetsAndAllPlaybackAndLibraryState() = runBlocking {
        database.libraryDao().upsertEpisodes(listOf(one, two).map { episode -> EpisodeEntity.from(episode.copy(
            transcriptUrl = "https://cdn.example/${episode.id}.lrc", chaptersUrl = "https://cdn.example/${episode.id}.json")) })
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            if (url.endsWith("json")) PublisherResource("""{"chapters":[{"startTime":0,"title":"Publisher chapter"}]}""", "application/json", url)
            else PublisherResource("[00:01]<00:01>Publisher <00:01.500>words<00:02>", "text/lrc", url)
        }
        repository.importDocument(one.id, "mine.lrc", "[offset:75]\n[00:01]<00:01>My <00:01.500>words<00:02>")
        repository.importDocument(one.id, "mine.json", """{"chapters":[{"startTime":0,"title":"My chapter"}]}""")
        repository.importDocument(other.id, "untouched.lrc", "[offset:75]\n[00:01]Other imported text")
        repository.setDocumentOffset(one.id, -500)
        repository.setDocumentOffset(two.id, 350)
        repository.saveProgress(one.id, 98_000, 100_000)
        repository.setFavorite(one.id, true)
        repository.recordListening(one.id, PlaybackMode.MUSIC, 900_000, 20_000)
        val playlist = repository.createPlaylist("Kept playlist", PlaybackMode.MUSIC)
        repository.setPlaylistItems(playlist, listOf(two.id, one.id))
        repository.saveSearch("Kept search")
        repository.loadPublisherDocument(one.id)
        repository.loadPublisherDocument(two.id)
        val before = repository.features.value
        val episodesBefore = database.libraryDao().allEpisodes().associateBy { it.id }
        val offsetsBefore = database.localContentDao().offsets().associateBy { it.episodeId }
        assertEquals(4, database.localContentDao().sources().count { it.kind in setOf(PUBLISHER_TEXT, PUBLISHER_CHAPTERS) })
        assertEquals(2, before.documents.getValue(two.id).cues.single().words.size)

        repository.clearPublisherDocuments()
        val after = repository.features.value
        assertEquals(before.documents.getValue(one.id), after.documents.getValue(one.id))
        assertEquals(before.documents.getValue(other.id), after.documents.getValue(other.id))
        assertEquals(75L, after.documents.getValue(other.id).offsetMs)
        val cleared = after.documents.getValue(two.id)
        assertTrue(cleared.cues.isEmpty() && cleared.chapters.isEmpty())
        assertEquals("", cleared.source)
        // Calibration belongs to the removed text source; it is inactive until that source returns.
        assertEquals(0L, cleared.offsetMs)
        assertEquals(before.copy(documents = after.documents), after)
        assertEquals(episodesBefore, database.libraryDao().allEpisodes().associateBy { it.id })
        assertEquals(offsetsBefore, database.localContentDao().offsets().associateBy { it.episodeId })
        assertTrue(database.localContentDao().sources().all { it.kind in setOf(IMPORTED_TEXT, IMPORTED_CHAPTERS) })
        assertTrue(database.localContentDao().cues().all { it.kind == IMPORTED_TEXT })
        assertTrue(database.localContentDao().words().all { it.kind == IMPORTED_TEXT })
        assertTrue(database.localContentDao().chapters().all { it.kind == IMPORTED_CHAPTERS })
        repository.clearPublisherDocuments()
        assertEquals(after, repository.features.value)
        repository.loadPublisherDocument(two.id)
        assertEquals("Publisher words", repository.features.value.documents.getValue(two.id).cues.single().text)
        assertEquals(350L, repository.features.value.documents.getValue(two.id).offsetMs)
    }

    @Test fun clearingPublisherCachePreventsAnEarlierDownloadFromRestoringIt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.publisherFetcher = PublisherDocumentFetcher { url ->
            started.complete(Unit)
            release.await()
            if (url.endsWith("json")) PublisherResource("""{"chapters":[{"startTime":0}]}""", "application/json", url)
            else PublisherResource("WEBVTT\n\n00:01.000 --> 00:02.000\nOld request", "text/vtt", url)
        }
        repository.importDocument(other.id, "kept.txt", "Imported content")
        val loading = async(Dispatchers.IO) { runCatching { repository.loadPublisherDocument(one.id) }.exceptionOrNull() }
        withTimeout(10_000) { started.await() }
        repository.clearPublisherDocuments()
        release.complete(Unit)
        val failure = loading.await()
        assertTrue(failure is DocumentResourceException)
        assertTrue(failure!!.message!!.contains("缓存已清除"))
        assertFalse(repository.features.value.documents.containsKey(one.id))
        assertEquals("Imported content", repository.features.value.documents.getValue(other.id).cues.single().text)
        assertTrue(database.localContentDao().sources().all { it.kind == IMPORTED_TEXT })
    }

    @Test fun searchHistoryIsUniqueRecentBoundedAndClearableEvenWithFixedClock(): Unit = runBlocking {
        repository.saveSearch("   ")
        for (i in 0..51) repository.saveSearch("query$i")
        repository.saveSearch(" query4 ")
        val searches = await { it.searches.size == 50 && it.searches.first() == "query4" }.searches
        assertEquals(50, searches.distinct().size)
        assertFalse(searches.contains("query0"))
        assertEquals("query51", searches[1])
        repository.clearSearches()
        await { it.searches.isEmpty() }
    }

    @Test fun allLocalFeaturesRestoreOnDiskWithoutNetworking() = runBlocking {
        repository.close()
        val name = "local-features-${UUID.randomUUID()}.db"
        try {
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build()
            repository = RoomLibraryRepository(database, fetcher) { 1_000_000 }
            seed()
            val playlist = repository.createPlaylist("Saved", PlaybackMode.MUSIC)
            repository.setPlaylistItems(playlist, listOf(two.id, one.id))
            repository.importDocument(one.id, "words.lrc", "[offset:30]\n[00:01]<00:01>A<00:01.500>B<00:02>")
            repository.importDocument(one.id, "chapters.json", """{"chapters":[{"startTime":0,"title":"Local chapter"}]}""")
            repository.setDocumentOffset(one.id, 750)
            repository.recordListening(one.id, PlaybackMode.MUSIC, 900_000, 10_000)
            repository.saveSearch("Saved search")
            val before = await { it.searches.isNotEmpty() && it.listening.isNotEmpty() && it.documents[one.id]?.offsetMs == 750L }
            repository.close()
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build()
            repository = RoomLibraryRepository(database, fetcher)
            assertEquals(before, await { it.searches.isNotEmpty() && it.documents.containsKey(one.id) })
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }
}
