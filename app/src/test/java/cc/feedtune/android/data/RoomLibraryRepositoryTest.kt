package cc.feedtune.android.data

import android.content.Context
import androidx.room.Room
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.BilibiliChargeMetadata
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.isBilibiliChargeExclusive
import cc.feedtune.android.core.isPaid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class RoomLibraryRepositoryTest {
    private lateinit var context: Context
    private lateinit var database: LibraryDatabase
    private lateinit var fetcher: FakeFetcher
    private lateinit var repository: RoomLibraryRepository
    private var clock = 100L

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        fetcher = FakeFetcher()
        repository = RoomLibraryRepository(database, fetcher) { clock }
    }

    @After fun tearDown() {
        repository.close()
    }

    private fun content(title: String = "节目", vararg guids: String = arrayOf("one")): FeedResponse.Content =
        FeedResponse.Content(ParsedFeed(title, episodes = guids.map {
            ParsedEpisode(it, "单集 $it", "https://cdn.example/$it.mp3", durationSeconds = 100.0)
        }), FeedValidators("\"version-1\"", "Tue, 14 Nov 2023 22:13:20 GMT"))

    private suspend fun awaitSnapshot(predicate: (LibrarySnapshot) -> Boolean): LibrarySnapshot =
        withTimeout(10_000) { repository.library.first(predicate) }

    @Test fun bilibiliChargeRefreshAndPagesMergeExplicitValuesWithoutLosingUserStateOrUnknownFields() = runBlocking {
        val source = "https://space.bilibili.com/123"
        val video = "https://www.bilibili.com/video/BV1xx411c7mD"
        fun entry(value: Boolean?, title: String, guid: String = "BV1xx411c7mD:p1") = ParsedEpisode(
            guid, title, video, durationSeconds = 100.0, bilibiliChargeExclusive = value)
        fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry(true, "初次充电视频")), nextPage = "bili:restart"), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val original = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
        assertTrue(original.isBilibiliChargeExclusive)
        assertFalse(original.isPaid)
        val raw = JSONObject(original.compatibilityJson!!).put("id", "portable-charge-episode")
            .put("future_episode_data", JSONObject().put("revision", 7).put("opaque", "keep"))
        database.libraryDao().upsertEpisodes(listOf(database.libraryDao().episode(original.id)!!.copy(
            compatibilityJson = raw.toString(), saved = true)))
        val offline = java.io.File(context.cacheDir, "charge-${UUID.randomUUID()}.mp3").apply { writeText("audio") }
        try {
            repository.setFavorite(original.id, true)
            repository.saveProgress(original.id, 23_000, 100_000)
            repository.setDownloadedFile(original.id, offline.absolutePath)
            suspend fun assertState(marked: Boolean, title: String) {
                val stored = database.libraryDao().episodes(original.feedId).single().toModel()
                assertEquals(original.id, stored.id)
                assertEquals(original.guid, stored.guid)
                assertEquals(title, stored.title)
                assertEquals(marked, stored.isBilibiliChargeExclusive)
                assertTrue(stored.favorite); assertTrue(stored.saved)
                assertEquals(23_000L, stored.positionMs)
                assertEquals(offline.canonicalPath, stored.localPath)
                val metadata = JSONObject(stored.compatibilityJson!!)
                assertEquals(marked, metadata.get(BilibiliChargeMetadata.KEY))
                assertEquals("portable-charge-episode", metadata.getString("id"))
                assertEquals("keep", metadata.getJSONObject("future_episode_data").getString("opaque"))
                assertEquals(7, metadata.getJSONObject("future_episode_data").getInt("revision"))
            }
            for ((value, title) in listOf(null to "来源未提供", false to "明确普通", null to "继续保留普通")) {
                fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry(value, title)), nextPage = "bili:restart"), FeedValidators())
                repository.refreshFeed(original.feedId)
                assertState(title == "来源未提供", title)
            }
            // A list and a later page can use different GUID forms for the same stable video.
            fetcher.more = ParsedFeed("频道", episodes = listOf(entry(true, "分页明确充电", "BV1xx411c7mD:456")), nextPage = "next")
            assertEquals(0, repository.loadMore(original.feedId))
            assertState(true, "分页明确充电")
            fetcher.more = ParsedFeed("频道", episodes = listOf(entry(null, "分页保留充电")), nextPage = "next")
            assertEquals(0, repository.loadMore(original.feedId))
            assertState(true, "分页保留充电")
            fetcher.more = ParsedFeed("频道", episodes = listOf(entry(false, "分页明确普通")))
            assertEquals(0, repository.loadMore(original.feedId))
            assertState(false, "分页明确普通")
            assertFalse(awaitSnapshot { it.episodes.singleOrNull()?.title == "分页明确普通" }.episodes.single().isBilibiliChargeExclusive)
        } finally { offline.delete() }
    }

    @Test fun bilibiliChargeMetadataPersistsAcrossDatabaseReopensWithoutNetwork() = runBlocking {
        repository.close()
        val name = "bilibili-charge-${UUID.randomUUID()}.db"
        try {
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            val entry = ParsedEpisode("BV1xx411c7mD:p1", "充电视频", "https://www.bilibili.com/video/BV1xx411c7mD",
                durationSeconds = 100.0, bilibiliChargeExclusive = true)
            fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry)), FeedValidators())
            repository.importFeed("https://space.bilibili.com/123", PlaybackMode.PODCAST)
            val original = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
            repository.setFavorite(original.id, true)
            repository.saveProgress(original.id, 17_000, 100_000)
            for (marked in listOf(true, false)) {
                if (!marked) {
                    fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry.copy(bilibiliChargeExclusive = false))), FeedValidators())
                    repository.refreshFeed(original.feedId)
                }
                val expected = database.libraryDao().episode(original.id)!!.toModel()
                val requestCount = fetcher.requests.size
                repository.close()
                database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
                repository = RoomLibraryRepository(database, fetcher)
                val reopened = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
                assertEquals(expected, reopened)
                assertEquals(marked, reopened.isBilibiliChargeExclusive)
                assertTrue(reopened.favorite)
                assertEquals(17_000L, reopened.positionMs)
                assertEquals(requestCount, fetcher.requests.size)
            }
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun revivedBilibiliCompatibilityMergesOnlyExplicitChargeValues() = runBlocking {
        for ((index, value) in listOf(null, true, false).withIndex()) {
            val source = "https://space.bilibili.com/${123 + index}"
            val entry = ParsedEpisode("BV1xx411c7mD:p1", "充电视频", "https://www.bilibili.com/video/BV1xx411c7mD",
                bilibiliChargeExclusive = true)
            fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry)), FeedValidators())
            repository.importFeed(source, PlaybackMode.PODCAST)
            val feedId = FeedIdentity.feedId(source)
            val stored = database.libraryDao().episodes(feedId).single()
            val raw = JSONObject(stored.compatibilityJson!!).put("id", "portable-revived-$index")
                .put("future_episode_data", JSONObject().put("opaque", "preserved"))
            database.libraryDao().upsertEpisodes(listOf(stored.copy(compatibilityJson = raw.toString())))
            repository.deleteFeed(feedId)
            fetcher.next = FeedResponse.Content(ParsedFeed("频道", episodes = listOf(entry.copy(bilibiliChargeExclusive = value))), FeedValidators())
            repository.importFeed(source, PlaybackMode.PODCAST)
            val revived = database.libraryDao().episodes(feedId).single().toModel()
            assertEquals(stored.id, revived.id)
            assertEquals(value != false, revived.isBilibiliChargeExclusive)
            val metadata = JSONObject(revived.compatibilityJson!!)
            assertEquals(value ?: true, metadata.get(BilibiliChargeMetadata.KEY))
            assertEquals("portable-revived-$index", metadata.getString("id"))
            assertEquals("preserved", metadata.getJSONObject("future_episode_data").getString("opaque"))
            assertTrue(metadata.isNull("deleted_at"))
        }
    }

    @Test fun importAndRefreshMaterializePaidEpisodesAndPreserveFavoritesAndProgress() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val eid = "66c0594c0ed65f2e6940fb6f"
        val paid = cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry(eid, "付费单集", "", null, null, null,
            true, "https://audio.example/unsafe-preview.mp3", "https://www.xiaoyuzhoufm.com/episode/$eid")
        val catalogue = cc.feedtune.android.accounts.XiaoyuzhouCatalogue(pid, "节目", "", "", null, 2, listOf(paid))
        fetcher.next = content().let { it.copy(feed = it.feed.copy(xiaoyuzhouCatalogue = catalogue)) }
        repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/$pid", PlaybackMode.PODCAST)
        val imported = awaitSnapshot { it.feeds.size == 1 && it.episodes.size == 2 }
        val feed = imported.feeds.single()
        assertEquals("付费单集", database.platformCatalogueDao().cached(feed.id)!!.toModel().entries.single().title)
        assertNull(database.platformCatalogueDao().cached(feed.id)!!.entries.single().audioUrl)
        val paidEpisode = imported.episodes.single { it.isPaid }
        val freeEpisode = imported.episodes.single { !it.isPaid }
        repository.setFavorite(paidEpisode.id, true)
        repository.saveProgress(paidEpisode.id, 45_000, 240_000)
        repository.setFavorite(freeEpisode.id, true)
        fetcher.next = content().let { it.copy(feed = it.feed.copy(
            xiaoyuzhouCatalogue = catalogue.copy(entries = listOf(paid.copy(title = "付费更新"))))) }
        repository.refreshFeed(feed.id)
        val refreshed = awaitSnapshot { snapshot -> snapshot.episodes.any { it.title == "付费更新" } }
        assertEquals(setOf("单集 one", "付费更新"), refreshed.episodes.map { it.title }.toSet())
        assertTrue(refreshed.episodes.all { it.favorite })
        assertEquals(45_000L, refreshed.episodes.single { it.isPaid }.positionMs)
        assertEquals(XiaoyuzhouPaidAudio.locator(eid), refreshed.episodes.single { it.isPaid }.audioUrl)
        assertEquals("付费更新", database.platformCatalogueDao().cached(feed.id)!!.entries.single().title)
    }

    @Test fun paidOnlyShowIsAddedWithAStableAccountResolvedEpisode() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val eid = "66c0594c0ed65f2e6940fb6f"
        val catalogue = cc.feedtune.android.accounts.XiaoyuzhouCatalogue(pid, "付费节目", "", "", null, 1, listOf(
            cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry(eid, "付费专享", "", null, null, null, true, null,
                "https://www.xiaoyuzhoufm.com/episode/$eid")))
        fetcher.next = FeedResponse.Content(ParsedFeed("付费节目", sourceEpisodeCount = 1,
            xiaoyuzhouCatalogue = catalogue), FeedValidators())
        val result = repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/$pid", PlaybackMode.PODCAST)
        assertEquals(1, result.episodeCount)
        val snapshot = awaitSnapshot { it.feeds.size == 1 && it.episodes.size == 1 }
        assertTrue(snapshot.episodes.single().isPaid)
        assertEquals("xiaoyuzhou:$eid", snapshot.episodes.single().guid)
        assertEquals(XiaoyuzhouPaidAudio.locator(eid), snapshot.episodes.single().audioUrl)
        assertTrue(database.platformCatalogueDao().cached(snapshot.feeds.single().id)!!.toModel().containsPaidEpisodes)
    }

    @Test fun historyPagesMergePaidMetadataAndPreserveListeningStateAndFrontier() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val paidId = "66c0594c0ed65f2e6940fb6f"
        val paid = cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry(paidId, "后续付费单集", "", null, null,
            null, true, null, "https://www.xiaoyuzhoufm.com/episode/$paidId")
        val catalogue = cc.feedtune.android.accounts.XiaoyuzhouCatalogue(pid, "节目", "", "", null, 100, listOf(paid))
        fetcher.next = content().let { it.copy(feed = it.feed.copy(nextPage = XIAOYUZHOU_HISTORY_START, sourceEpisodeCount = 100)) }
        repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/$pid", PlaybackMode.PODCAST)
        val imported = awaitSnapshot { it.episodes.size == 1 }
        val feed = imported.feeds.single()
        val episode = imported.episodes.single()
        repository.setFavorite(episode.id, true)
        repository.saveProgress(episode.id, 25_000, 100_000)
        fetcher.more = (content("节目", "one", "two").feed).copy(
            nextPage = "xyz:history:1", sourceEpisodeCount = 100, xiaoyuzhouCatalogue = catalogue)
        assertEquals(2, repository.loadMore(feed.id))
        assertEquals(setOf("one"), fetcher.known)
        val merged = awaitSnapshot { it.episodes.size == 3 && it.feeds.single().nextPage == "xyz:history:1" }
        assertTrue(merged.episodes.single { it.id == episode.id }.favorite)
        assertEquals(25_000L, merged.episodes.single { it.id == episode.id }.positionMs)
        assertEquals("后续付费单集", database.platformCatalogueDao().cached(feed.id)!!.entries.single().title)
        assertEquals(XiaoyuzhouPaidAudio.locator(paidId), merged.episodes.single { it.isPaid }.audioUrl)
        // A newest-items refresh retains the frontier of the older pages.
        repository.refreshFeed(feed.id)
        assertEquals("xyz:history:1", database.libraryDao().feed(feed.id)!!.nextPage)
        fetcher.more = ParsedFeed("节目", episodes = listOf(ParsedEpisode("three", "第三集", "https://cdn.example/3.mp3")))
        assertEquals(1, repository.loadMore(feed.id))
        assertNull(database.libraryDao().feed(feed.id)!!.nextPage)
    }

    @Test fun freeAndPaidEpisodesShareTheNormalLibraryPublicationOrder() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val paidId = "66c0594c0ed65f2e6940fb6f"
        val paid = XiaoyuzhouCatalogueEntry(paidId, "中间的付费集", "", null, 2_000L, 240.0, true,
            "https://audio.example/preview.mp3", XiaoyuzhouIdentity.Episode(paidId).transcriptLocator)
        fetcher.next = FeedResponse.Content(ParsedFeed("混合节目", episodes = listOf(
            ParsedEpisode("old-free", "较早免费集", "https://audio.example/old.mp3", publishedAt = 1_000L),
            ParsedEpisode("new-free", "最新免费集", "https://audio.example/new.mp3", publishedAt = 3_000L),
        ), xiaoyuzhouCatalogue = XiaoyuzhouCatalogue(pid, "混合节目", "", "作者", null, 3, listOf(paid))), FeedValidators())
        val imported = repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/$pid", PlaybackMode.PODCAST)
        assertEquals(3, imported.episodeCount)
        val snapshot = awaitSnapshot { it.episodes.size == 3 }
        assertEquals(listOf("new-free", "xiaoyuzhou:$paidId", "old-free"), snapshot.episodes.map { it.guid })
        assertEquals(listOf(false, true, false), snapshot.episodes.map { it.isPaid })
        assertEquals("作者", snapshot.episodes.single { it.isPaid }.author)
        assertFalse(snapshot.toString().contains("https://audio.example/preview.mp3"))
    }

    @Test fun refreshAndHistoryWithoutCatalogueCannotReplacePaidLocatorOrFullListeningStateWithPreview() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val eid = "66c0594c0ed65f2e6940fb6f"
        val locator = XiaoyuzhouIdentity.Episode(eid).transcriptLocator
        val paid = XiaoyuzhouCatalogueEntry(eid, "完整付费集", "完整简介", null, 2_000L, 240.0, true, null, locator)
        fetcher.next = FeedResponse.Content(ParsedFeed("节目", nextPage = XIAOYUZHOU_HISTORY_START,
            xiaoyuzhouCatalogue = XiaoyuzhouCatalogue(pid, "节目", "", "", null, 10, listOf(paid))), FeedValidators())
        repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/$pid", PlaybackMode.PODCAST)
        val original = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
        repository.setFavorite(original.id, true)
        repository.saveProgress(original.id, 95_000, 240_000)
        val offline = java.io.File(context.cacheDir, "paid-offline-${UUID.randomUUID()}.mp3").apply { writeText("audio") }
        try {
            repository.setDownloadedFile(original.id, offline.absolutePath)
            val before = database.libraryDao().episode(original.id)!!
            val preview = ParsedEpisode(eid, "公开试听标题", "https://audio.example/preview.mp3?token=public",
                publishedAt = 2_000L, durationSeconds = 30.0)
            fetcher.next = FeedResponse.Content(ParsedFeed("节目", episodes = listOf(preview)), FeedValidators())
            repository.refreshFeed(original.feedId)
            assertEquals(before.copy(title = preview.title), database.libraryDao().episodes(original.feedId).single())

            // RSS history may use a different GUID and only its transcript proves the same episode.
            fetcher.more = ParsedFeed("节目", episodes = listOf(
                preview.copy(guid = "publisher-alias", title = "历史试听标题",
                    transcriptUrl = "https://www.xiaoyuzhoufm.com/episode/$eid"),
                ParsedEpisode("older-free", "更早免费集", "https://audio.example/older.mp3", publishedAt = 1_000L),
            ))
            assertEquals(1, repository.loadMore(original.feedId))
            val after = database.libraryDao().episode(original.id)!!
            assertEquals(before.copy(title = "历史试听标题"), after)
            assertEquals(2, database.libraryDao().episodeCount(original.feedId))
            val snapshot = awaitSnapshot { it.episodes.size == 2 }
            assertFalse(snapshot.episodes.single { it.isPaid }.played)
            assertEquals(95_000L, snapshot.episodes.single { it.isPaid }.positionMs)
            assertEquals(240.0, snapshot.episodes.single { it.isPaid }.durationSeconds, 0.0)
            assertFalse(snapshot.toString().contains(preview.audioUrl))
            assertFalse(repository.exportSnapshot().toString().contains(preview.audioUrl))
        } finally {
            offline.delete()
        }
    }

    @Test fun startupRepairsCachedPaidEpisodesBeforePublishingLibraryAndReopenIsIdempotent() = runBlocking {
        repository.close()
        val name = "legacy-paid-${UUID.randomUUID()}.db"
        val pid = "5e2839ca418a84a0462431b7"
        val oldEid = "66c0594c0ed65f2e6940fb6f"
        val newEid = "222222222222222222222222"
        val legacyFeed = Feed("legacy-paid", "https://www.xiaoyuzhoufm.com/podcast/$pid", "已有目录")
        val offline = java.io.File(context.cacheDir, "legacy-paid-${UUID.randomUUID()}.mp3").apply { writeText("audio") }
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        database.libraryDao().insertFeed(FeedEntity.from(legacyFeed, null, null))
        val legacy = Episode("preserved-local-id", legacyFeed.id, "old-publisher-guid", "旧试听", "https://audio.example/old-preview.mp3",
            favorite = true, positionMs = 20_000, localPath = offline.absolutePath, durationSeconds = 100.0,
            transcriptUrl = XiaoyuzhouIdentity.Episode(oldEid).transcriptLocator, saved = true,
            changedAt = 321L, compatibilityJson = "{\"legacy\":true}", newEpisodesDismissedAt = 654L)
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(legacy), EpisodeEntity.from(
            Episode("free", legacyFeed.id, "free", "普通单集", "https://audio.example/free.mp3", publishedAt = 3_000L))))
        val entries = listOf(
            XiaoyuzhouCatalogueEntry(oldEid, "已有付费集", "简介", null, 2_000L, 240.0, true, null,
                XiaoyuzhouIdentity.Episode(oldEid).transcriptLocator),
            XiaoyuzhouCatalogueEntry(newEid, "仅有缓存的付费集", "", null, 1_000L, 180.0, true, null,
                XiaoyuzhouIdentity.Episode(newEid).transcriptLocator),
        )
        database.platformCatalogueDao().replace(PlatformCatalogueEntity(legacyFeed.id, pid, legacyFeed.title, "", "作者", null, 3, clock),
            entries.mapIndexed { index, entry -> PlatformCatalogueEntryEntity.from(legacyFeed.id, index, entry) })
        // Simulate a prior app process that persisted only metadata, with no materialization.
        database.close()
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        repository = RoomLibraryRepository(database, fetcher)
        try {
            val repaired = awaitSnapshot { it.feeds.isNotEmpty() }
            assertEquals(3, repaired.episodes.size)
            assertEquals(listOf("free", "xiaoyuzhou:$oldEid", "xiaoyuzhou:$newEid"), repaired.episodes.map { it.guid })
            val restored = repaired.episodes.single { it.guid == "xiaoyuzhou:$oldEid" }
            assertEquals(legacy.copy(guid = "xiaoyuzhou:$oldEid", title = entries.first().title,
                audioUrl = XiaoyuzhouPaidAudio.locator(oldEid), description = "简介", author = "作者",
                publishedAt = 2_000L, durationSeconds = 240.0), restored)
            assertEquals(FeedIdentity.episodeId(legacyFeed.id, "xiaoyuzhou:$newEid"),
                repaired.episodes.single { it.guid == "xiaoyuzhou:$newEid" }.id)
            assertTrue(fetcher.requests.isEmpty())
            repository.close()
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            assertEquals(repaired.episodes, awaitSnapshot { it.feeds.isNotEmpty() }.episodes)
            assertEquals(3, database.libraryDao().episodeCount(legacyFeed.id))
            assertTrue(fetcher.requests.isEmpty())
        } finally {
            repository.close()
            context.deleteDatabase(name)
            offline.delete()
        }
    }

    @Test fun historyFailureKeepsTheOriginalCursorAndPlayableContent() = runBlocking {
        fetcher.next = content().let { it.copy(feed = it.feed.copy(nextPage = XIAOYUZHOU_HISTORY_START)) }
        repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7", PlaybackMode.PODCAST)
        val imported = awaitSnapshot { it.episodes.size == 1 }
        fetcher.moreFailure = IOException("offline")
        assertTrue(runCatching { repository.loadMore(imported.feeds.single().id) }.exceptionOrNull() is IOException)
        assertEquals(XIAOYUZHOU_HISTORY_START, database.libraryDao().feed(imported.feeds.single().id)!!.nextPage)
        assertEquals(1, database.libraryDao().episodeCount(imported.feeds.single().id))
    }

    @Test fun historyPaginationSkipsSavedGuidAliasesAndReachesOlderEpisodesAfterRestart() = runBlocking {
        val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        fun entry(index: Int, guid: String) = ParsedEpisode(guid, "第 $index 集",
            "https://audio.example/$index.mp3", durationSeconds = 100.0)
        val saved = (1..45).map { entry(it, "saved-$it") }
        fetcher.next = FeedResponse.Content(ParsedFeed("节目", episodes = saved,
            nextPage = XIAOYUZHOU_HISTORY_START, sourceEpisodeCount = 78), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId(source)
        val savedId = FeedIdentity.episodeId(feedId, "saved-30")
        repository.setFavorite(savedId, true)
        repository.saveProgress(savedId, 12_345, 100_000)
        var historyRequests = 0
        fun newPagination() = XiaoyuzhouPagination(history = {
            historyRequests++
            // The current page contains 15 native IDs; RSS aliases the next 30 saved items.
            ParsedFeed("节目", episodes = saved.take(15) + (16..78).map { entry(it, "rss-$it") },
                sourceEpisodeCount = 78)
        })
        fetcher.pagination = newPagination()

        assertEquals(30, repository.loadMore(feedId))
        assertEquals(75, database.libraryDao().episodeCount(feedId))
        assertEquals("xyz:history:1", database.libraryDao().feed(feedId)!!.nextPage)
        // A new process has only the persisted cursor, GUIDs and audio URLs.
        fetcher.pagination = newPagination()
        assertEquals(3, repository.loadMore(feedId))
        assertEquals(2, historyRequests)
        assertNull(database.libraryDao().feed(feedId)!!.nextPage)
        assertEquals(0, repository.loadMore(feedId))
        val stored = database.libraryDao().episodes(feedId)
        assertEquals((saved.map { it.guid } + (46..78).map { "rss-$it" }).toSet(), stored.map { it.guid }.toSet())
        assertEquals(78, stored.size)
        assertEquals(12_345L, stored.single { it.id == savedId }.positionMs)
        assertTrue(stored.single { it.id == savedId }.favorite)
    }

    @Test fun existingSubscriptionsAcquireACursorOnceWithoutNetworkingOrReseedingCompletedHistory() = runBlocking {
        repository.close()
        val name = "legacy-xiaoyuzhou-${UUID.randomUUID()}.db"
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        val legacy = cc.feedtune.android.core.Feed("legacy", "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7",
            "旧订阅", sourceEpisodeCount = 100)
        database.libraryDao().insertFeed(FeedEntity.from(legacy, null, null))
        repository = RoomLibraryRepository(database, fetcher)
        try {
            val repaired = awaitSnapshot { it.feeds.singleOrNull()?.nextPage == XIAOYUZHOU_HISTORY_START }
            assertEquals("legacy", repaired.feeds.single().id)
            assertTrue(fetcher.requests.isEmpty())
            fetcher.more = ParsedFeed("旧订阅")
            repository.loadMore(legacy.id)
            awaitSnapshot { it.feeds.singleOrNull()?.nextPage == null }
            repository.close()
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            val reopened = awaitSnapshot { it.feeds.size == 1 }
            assertNull(reopened.feeds.single().nextPage)
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun startsEmptyAndImportIsIdempotentWithoutAutomaticSubscriptions() = runBlocking {
        assertEquals(LibrarySnapshot(), repository.library.value)
        fetcher.next = content()
        val imported = repository.importFeed("https://example.com/feed#fragment", PlaybackMode.MUSIC)
        val duplicate = repository.importFeed("HTTPS://EXAMPLE.COM:443/feed", PlaybackMode.PODCAST)
        assertFalse(imported.alreadyExists)
        assertTrue(duplicate.alreadyExists)
        assertEquals(1, duplicate.episodeCount)
        assertEquals(1, fetcher.requests.size)
        val snapshot = awaitSnapshot { it.episodes.size == 1 }
        assertEquals(PlaybackMode.MUSIC, snapshot.feeds.single().mode)
    }

    @Test fun restoredPlatformChannelsAcquireHistoryCursorsAfterStartupWithoutNetworkRequests() = runBlocking {
        // Restoring a backup happens after the old one-time startup repair has already run.
        database.backupMetadataDao().put(BackupMetadataEntity("repair:xiaoyuzhou-pagination-v1", "1"))
        val feeds = listOf(
            cc.feedtune.android.core.Feed("ios-bilibili", "https://space.bilibili.com/123456", "B 站频道"),
            cc.feedtune.android.core.Feed("ios-xiaoyuzhou", "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7", "小宇宙频道"),
        )
        val episodes = feeds.map { feed ->
            cc.feedtune.android.core.Episode(FeedIdentity.episodeId(feed.id, "saved"), feed.id,
                "saved", "已经收听的单集", "https://audio.example/saved.mp3", positionMs = 42_000, favorite = true)
        }
        repository.restoreBackup(cc.feedtune.android.backup.DecodedBackup(feeds, episodes, emptyList()), emptyMap())
        assertEquals("bili:restart", database.libraryDao().feed(feeds[0].id)!!.nextPage)
        assertEquals(XIAOYUZHOU_HISTORY_START, database.libraryDao().feed(feeds[1].id)!!.nextPage)
        assertTrue(fetcher.requests.isEmpty())
        assertEquals(0, fetcher.avatarRequests)
        for (episode in episodes) {
            val stored = database.libraryDao().episode(episode.id)!!
            assertEquals(42_000L, stored.positionMs)
            assertTrue(stored.favorite)
        }
        fetcher.more = ParsedFeed("历史内容", episodes = listOf(ParsedEpisode("older", "更早的单集", "https://audio.example/older.mp3")))
        feeds.forEach { feed ->
            assertEquals(1, repository.loadMore(feed.id))
            assertNull(database.libraryDao().feed(feed.id)!!.nextPage)
        }
        // Re-reading the same archive must not reopen a completed history scan.
        repository.restoreBackup(cc.feedtune.android.backup.DecodedBackup(feeds, episodes, emptyList()), emptyMap())
        feeds.forEach { assertNull(database.libraryDao().feed(it.id)!!.nextPage) }
    }

    @Test fun existingBilibiliChannelsRecoverMissingCursorsOnceAndCompletedHistoryStaysComplete() = runBlocking {
        repository.close()
        val name = "legacy-bilibili-${UUID.randomUUID()}.db"
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        val legacy = cc.feedtune.android.core.Feed("ios-bilibili", "https://space.bilibili.com/123456", "迁入的频道")
        database.libraryDao().insertFeed(FeedEntity.from(legacy, null, null))
        database.backupMetadataDao().put(BackupMetadataEntity("repair:xiaoyuzhou-pagination-v1", "1"))
        repository = RoomLibraryRepository(database, fetcher)
        try {
            awaitSnapshot { it.feeds.singleOrNull()?.nextPage == "bili:restart" }
            assertTrue(fetcher.requests.isEmpty())
            fetcher.more = ParsedFeed("频道")
            repository.loadMore(legacy.id)
            awaitSnapshot { it.feeds.singleOrNull()?.nextPage == null }
            repository.close()
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            assertNull(awaitSnapshot { it.feeds.size == 1 }.feeds.single().nextPage)
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun restoringCompleteChannelsAndSingleVideosDoesNotInventHistoryPages() = runBlocking {
        val channels = listOf(
            cc.feedtune.android.core.Feed("complete-bili", "https://space.bilibili.com/123456", "完整频道", sourceEpisodeCount = 1),
            cc.feedtune.android.core.Feed("complete-xyz", "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7", "完整节目", sourceEpisodeCount = 1),
            cc.feedtune.android.core.Feed("video", "https://www.bilibili.com/video/BV1xx411c7mD", "单个视频"),
            cc.feedtune.android.core.Feed("rss", "https://publisher.example/feed.xml", "RSS"),
        )
        val episodes = channels.map { cc.feedtune.android.core.Episode("${it.id}-one", it.id, "one", "已保存", "https://audio.example/one.mp3") }
        repository.restoreBackup(cc.feedtune.android.backup.DecodedBackup(channels, episodes, emptyList()), emptyMap())
        channels.forEach { assertNull(database.libraryDao().feed(it.id)!!.nextPage) }
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun importUsesTheDirectFetchPathAndRefreshStillLoadsHistory() = runBlocking {
        repository.close()
        database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val calls = mutableListOf<String>()
        repository = RoomLibraryRepository(database, object : FeedFetcher {
            override suspend fun fetchForImport(sourceUrl: String, titleHint: String?): FeedResponse {
                calls += "import"
                assertEquals("OPML 标题", titleHint)
                return content("公开目录", "one")
            }

            override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse {
                calls += "refresh"
                return content("补全目录", "one", "older")
            }
        })
        val url = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        repository.importFeed(url, PlaybackMode.PODCAST, "OPML 标题")
        val initial = awaitSnapshot { it.episodes.size == 1 }
        val episode = initial.episodes.single()
        repository.setFavorite(episode.id, true)
        repository.saveProgress(episode.id, 12_345, 100_000)
        repository.refreshFeed(initial.feeds.single().id)
        val refreshed = awaitSnapshot { it.episodes.size == 2 }
        assertEquals(listOf("import", "refresh"), calls)
        assertEquals("补全目录", refreshed.feeds.single().title)
        val original = refreshed.episodes.single { it.id == episode.id }
        assertTrue(original.favorite)
        assertEquals(12_345L, original.positionMs)
    }

    @Test fun neteaseFragmentSourceIsPreservedAndDeduplicatedByPlatformRoute() = runBlocking {
        fetcher.next = content("网易云节目", "program-1")
        val first = repository.importFeed("https://music.163.com/#/djradio?id=981473429", PlaybackMode.MUSIC)
        val duplicate = repository.importFeed(
            "https://music.163.com/#/radio?app_version=9.6.25&id=981473429&dlt=0846",
            PlaybackMode.PODCAST,
        )

        assertEquals("netease:radio:981473429", database.libraryDao().allFeeds().single().id)
        assertEquals("https://music.163.com/#/radio?id=981473429", database.libraryDao().allFeeds().single().sourceUrl)
        assertEquals("https://music.163.com/#/radio?id=981473429", fetcher.requests.single().first)
        assertTrue(first.title == "网易云节目")
        assertTrue(duplicate.alreadyExists)
        assertEquals(1, fetcher.requests.size)
    }

    @Test fun resolvedShortPlaylistIsStoredAsItsLongSourceAndDeduplicatesOtherShareLinks() = runBlocking {
        fetcher.next = content("真得听", "netease:track:1488258201")
        fetcher.resolvedSource = "https://music.163.com/m/playlist?app_version=9.6.32&id=13964403714&userid=341026673"
        repository.importFeed("https://163cn.tv/bmdrwWkJ", PlaybackMode.MUSIC)
        val first = database.libraryDao().allFeeds().single()
        val song = database.libraryDao().episodes(first.id).single()
        repository.setFavorite(song.id, true)
        repository.saveProgress(song.id, 12_345, 100_000)
        fetcher.resolvedSource = null
        val duplicate = repository.importFeed("https://music.163.com/#/playlist?id=13964403714", PlaybackMode.MUSIC)
        assertTrue(duplicate.alreadyExists)
        assertEquals("netease:playlist:13964403714", first.id)
        assertEquals("https://music.163.com/#/playlist?id=13964403714", first.sourceUrl)
        assertEquals(1, database.libraryDao().allFeeds().size)
        assertEquals(1, fetcher.requests.size)
        val kept = database.libraryDao().episodes(first.id).single()
        assertTrue(kept.favorite)
        assertEquals(12_345L, kept.positionMs)
        repository.refreshFeed(first.id)
        assertEquals(first.sourceUrl, fetcher.requests.last().first)
    }

    @Test fun xiaoyuzhouPageAndHistoryGuidChangesPreserveSavedIdentityAndListeningState() = runBlocking {
        val audios = listOf(
            "https://media.xyzcdn.net/5e2839ca418a84a0462431b7/000000000000000000000001.m4a",
            "https://audio.example.com/generic.mp3?signature=exact",
        )
        for ((index, audio) in audios.withIndex()) {
            for (historyFirst in listOf(false, true)) {
                val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7?case=$index-$historyFirst"
                val firstGuid = if (historyFirst) "directory-guid" else "000000000000000000000001"
                val nextGuid = if (historyFirst) "000000000000000000000001" else "directory-guid"
                fun response(guid: String) = FeedResponse.Content(ParsedFeed("节目", episodes = listOf(
                    ParsedEpisode(guid, "标题", audio, durationSeconds = 100.0),
                )), FeedValidators())
                fetcher.next = response(firstGuid)
                repository.importFeed(source, PlaybackMode.PODCAST)
                val feedId = FeedIdentity.feedId(source)
                val episodeId = FeedIdentity.episodeId(feedId, firstGuid)
                repository.setFavorite(episodeId, true)
                repository.saveProgress(episodeId, 12_345, 100_000)

                fetcher.next = response(nextGuid)
                repository.refreshFeed(feedId)
                repository.refreshFeed(feedId)
                val stored = database.libraryDao().episodes(feedId).single()

                assertEquals(episodeId, stored.id)
                assertEquals(firstGuid, stored.guid)
                assertTrue(stored.favorite)
                assertEquals(12_345L, stored.positionMs)
                assertFalse(stored.played)
                assertEquals(audio, stored.audioUrl)
            }
        }
    }

    @Test fun ordinaryRssEpisodesWithDifferentGuidsAreNotMergedByAudio() = runBlocking {
        val source = "https://example.com/feed"
        fun response(guid: String) = FeedResponse.Content(ParsedFeed("节目", episodes = listOf(
            ParsedEpisode(guid, "标题", "https://audio.example.com/shared.mp3"),
        )), FeedValidators())
        fetcher.next = response("one")
        repository.importFeed(source, PlaybackMode.PODCAST)
        fetcher.next = response("two")

        repository.refreshFeed(FeedIdentity.feedId(source))

        assertEquals(setOf("one", "two"), database.libraryDao().episodes(FeedIdentity.feedId(source)).map { it.guid }.toSet())
    }

    @Test fun verifiedHistoryAliasesOutsideThePageWindowKeepTheSavedEpisodeAndState() = runBlocking {
        val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        val eid = "6b03ca2b77e5b18a33315ae2"
        val title = "文艺复兴！GGMM们的古早网络流行语，羞耻考古进行中！"
        val published = FeedValues.date("2026-11-23T12:00:00Z")
        val page = ParsedEpisode(eid, title, "https://media.xyzcdn.net/5e2839ca418a84a0462431b7/opaque-key.m4a",
            publishedAt = published, durationSeconds = 4265.0)
        fetcher.next = FeedResponse.Content(ParsedFeed("节目", episodes = listOf(page), nextPage = XIAOYUZHOU_HISTORY_START), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId(source)
        val id = FeedIdentity.episodeId(feedId, eid)
        repository.setFavorite(id, true)
        repository.saveProgress(id, 12_345, 4_265_000)
        fetcher.more = ParsedFeed("节目", episodes = listOf(
            page.copy(guid = "xmly_track_1034845624", audioUrl = "https://audio.xmcdn.com/publisher.m4a"),
            page.copy(guid = "older", publishedAt = published - 7 * 86_400_000L, audioUrl = "https://audio.xmcdn.com/older.m4a"),
        ))

        assertEquals(1, repository.loadMore(feedId))
        val stored = database.libraryDao().episodes(feedId)
        assertEquals(2, stored.size)
        val original = stored.single { it.id == id }
        assertEquals(eid, original.guid)
        assertTrue(original.favorite)
        assertEquals(12_345L, original.positionMs)
    }

    @Test fun startupRepairsAlreadySavedPublisherDuplicatesBeforePublishingTheLibrary() = runBlocking {
        repository.close()
        val name = "xz-duplicate-${UUID.randomUUID()}.db"
        val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        val feed = Feed("old-channel", source, "凹凸电波")
        val original = Episode("old-native-id", feed.id, "6b03ca2b77e5b18a33315ae2", "同一集",
            "https://media.xyzcdn.net/show/opaque.m4a", publishedAt = 1_000, durationSeconds = 100.0)
        val seeded = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        seeded.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
        seeded.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(original), EpisodeEntity.from(original.copy(
            id = "old-rss-id", guid = "xmly_track_1034845624", audioUrl = "https://audio.xmcdn.com/different.m4a",
            favorite = true, positionMs = 12_345, changedAt = 100))))
        seeded.close()
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
        repository = RoomLibraryRepository(database, fetcher) { clock }
        try {
            val snapshot = awaitSnapshot { it.feeds.isNotEmpty() }
            assertEquals(1, snapshot.episodes.size)
            assertEquals(original.id, snapshot.episodes.single().id)
            assertTrue(snapshot.episodes.single().favorite)
            assertEquals(12_345L, snapshot.episodes.single().positionMs)
            assertTrue(fetcher.requests.isEmpty())
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun sameGuidInDifferentFeedsAndDeleteCascadeStayIsolated() = runBlocking {
        fetcher.next = content()
        repository.importFeed("https://one.example/feed", PlaybackMode.PODCAST)
        repository.importFeed("https://two.example/feed", PlaybackMode.AUDIOBOOK)
        val snapshot = awaitSnapshot { it.episodes.size == 2 }
        assertNotEquals(snapshot.episodes[0].id, snapshot.episodes[1].id)
        val deleted = FeedIdentity.feedId("https://one.example/feed")
        repository.deleteFeed(deleted)
        val remaining = awaitSnapshot { it.feeds.size == 1 && it.episodes.size == 1 }
        assertEquals(PlaybackMode.AUDIOBOOK, remaining.feeds.single().mode)
        assertTrue(database.libraryDao().episodes(deleted).isEmpty())
    }

    @Test fun queryOrderVariantsDeduplicateAndRenewedLocalTokenUpdatesOnlyRequestUrl() = runBlocking {
        fetcher.next = content()
        repository.importFeed("https://example.com/feed/?z=2&a=1", PlaybackMode.MUSIC)
        val duplicate = repository.importFeed("https://example.com/feed?a=1&z=2", PlaybackMode.PODCAST)
        assertTrue(duplicate.alreadyExists)
        assertEquals(1, fetcher.requests.size)
        repository.importFeed("https://example.com/api/feed/123.xml?token=old", PlaybackMode.PODCAST)
        val tokenDuplicate = repository.importFeed("https://example.com/api/feed/123.xml?token=new", PlaybackMode.PODCAST)
        assertTrue(tokenDuplicate.alreadyExists)
        assertEquals(2, fetcher.requests.size)
        val localFeed = database.libraryDao().feed("/api/feed/123.xml")!!
        assertEquals("https://example.com/api/feed/123.xml?token=new", localFeed.sourceUrl)
        assertNull(localFeed.etag)
        assertEquals(1, database.libraryDao().episodeCount(localFeed.id))
    }

    @Test fun credentialsAreRejectedBeforeAnyNetworkOrDatabaseWrite() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.importFeed("https://user:secret@example.com/feed", PlaybackMode.PODCAST) }
        }
        assertTrue(fetcher.requests.isEmpty())
        assertEquals(LibrarySnapshot(), repository.library.value)
    }

    @Test fun importingEditedUrlReusesStableFeedIdentityAndRetainsLocalEdits() = runBlocking {
        fetcher.next = content("Publisher", "one", "two")
        val original = "https://example.com/original"
        val edited = "https://example.com/edited"
        repository.importFeed(original, PlaybackMode.PODCAST)
        val id = FeedIdentity.feedId(original)
        val episodeId = FeedIdentity.episodeId(id, "one")
        repository.setFavorite(episodeId, true)
        repository.editFeed(id, "Custom title", "Custom description", null, edited, PlaybackMode.MUSIC)
        val saved = database.libraryDao().feed(id)

        val duplicate = repository.importFeed(edited, PlaybackMode.AUDIOBOOK)

        assertTrue(duplicate.alreadyExists)
        assertEquals(2, duplicate.episodeCount)
        assertEquals(1, fetcher.requests.size)
        assertEquals(listOf(saved), database.libraryDao().allFeeds())
        assertTrue(database.libraryDao().episode(episodeId)!!.favorite)
        assertNull(database.libraryDao().feed(FeedIdentity.feedId(edited)))
    }

    @Test fun importRechecksEditedSourceUrlAfterTheNetworkRequest() = runBlocking {
        fetcher.next = content("Publisher")
        val original = "https://example.com/original"
        val edited = "https://example.com/edited"
        repository.importFeed(original, PlaybackMode.PODCAST)
        val id = FeedIdentity.feedId(original)
        fetcher.started = CompletableDeferred()
        fetcher.release = CompletableDeferred()
        val importing = async(Dispatchers.IO) { repository.importFeed(edited, PlaybackMode.MUSIC) }
        withTimeout(10_000) { fetcher.started!!.await() }
        repository.editFeed(id, "Edited during fetch", null, null, edited, PlaybackMode.PODCAST)
        fetcher.release!!.complete(Unit)

        val duplicate = importing.await()

        assertTrue(duplicate.alreadyExists)
        assertEquals(1, duplicate.episodeCount)
        assertEquals(2, fetcher.requests.size)
        assertEquals(id, database.libraryDao().allFeeds().single().id)
        assertEquals("Edited during fetch", database.libraryDao().feed(id)!!.customTitle)
    }

    @Test fun editedSourceStillDeduplicatesEquivalentUrlVariantsAndLocalTokens() = runBlocking {
        fetcher.next = content("Publisher", "one", "two")
        val cases = listOf(
            "https://example.com/edited/?z=2&a=1" to "https://example.com/edited?a=1&z=2",
            "https://example.com/api/feed/123.xml?token=old" to "https://example.com/api/feed/123.xml?token=new",
        )
        cases.forEachIndexed { index, (edited, equivalent) ->
            val original = "https://original-$index.example/feed"
            repository.importFeed(original, PlaybackMode.PODCAST)
            val id = FeedIdentity.feedId(original)
            repository.editFeed(id, "Android title $index", null, null, edited, PlaybackMode.MUSIC)
            val requests = fetcher.requests.size

            val duplicate = repository.importFeed(equivalent, PlaybackMode.AUDIOBOOK)

            assertTrue(duplicate.alreadyExists)
            assertEquals(2, duplicate.episodeCount)
            assertEquals(requests, fetcher.requests.size)
            val saved = database.libraryDao().feed(id)!!
            assertEquals(equivalent, saved.sourceUrl)
            assertEquals("Android title $index", saved.customTitle)
            assertEquals(PlaybackMode.MUSIC.name, saved.mode)
            assertNull(database.libraryDao().feed(FeedIdentity.feedId(equivalent)))
        }
        assertEquals(2, database.libraryDao().allFeeds().size)
    }

    @Test fun importRechecksEquivalentEditedSourceAfterTheNetworkRequest() = runBlocking {
        fetcher.next = content("Publisher")
        val original = "https://example.com/original"
        val edited = "https://example.com/edited/?z=2&a=1"
        val equivalent = "https://example.com/edited?a=1&z=2"
        repository.importFeed(original, PlaybackMode.PODCAST)
        val id = FeedIdentity.feedId(original)
        fetcher.started = CompletableDeferred()
        fetcher.release = CompletableDeferred()
        val importing = async(Dispatchers.IO) { repository.importFeed(equivalent, PlaybackMode.MUSIC) }
        withTimeout(10_000) { fetcher.started!!.await() }
        repository.editFeed(id, "Edited during fetch", null, null, edited, PlaybackMode.PODCAST)
        fetcher.release!!.complete(Unit)

        assertTrue(importing.await().alreadyExists)
        assertEquals(id, database.libraryDao().allFeeds().single().id)
        assertEquals(equivalent, database.libraryDao().feed(id)!!.sourceUrl)
        assertEquals("Edited during fetch", database.libraryDao().feed(id)!!.customTitle)
    }

    @Test fun manualCompletionUpdatesOnlyTheSelectedEpisodeAndCanResetPlayback() = runBlocking {
        fetcher.next = content("节目", "one", "two")
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val before = awaitSnapshot { it.episodes.size == 2 }
        val target = before.episodes.first()
        val other = before.episodes.last()
        repository.setFavorite(target.id, true)
        repository.setPlayed(target.id, true)
        val completed = awaitSnapshot { it.episodes.first { episode -> episode.id == target.id }.played }
        assertEquals(100_000L, completed.episodes.first { it.id == target.id }.positionMs)
        assertTrue(completed.episodes.first { it.id == target.id }.favorite)
        assertEquals(other, completed.episodes.first { it.id == other.id })
        assertTrue(database.libraryDao().episode(target.id)!!.played)
        repository.setPlayed(target.id, false)
        val reset = awaitSnapshot { !it.episodes.first { episode -> episode.id == target.id }.played }
        assertEquals(0L, reset.episodes.first { it.id == target.id }.positionMs)
        assertTrue(reset.episodes.first { it.id == target.id }.favorite)
    }

    @Test fun manualCompletionSurvivesPeriodicPlaybackCheckpointsUntilExplicitSeek() = runBlocking {
        fetcher.next = content("节目", "one")
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val episode = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
        repository.setPlayed(episode.id, true)
        repository.savePlaybackProgress(episode.id, 5_000, 100_000)
        assertTrue(database.libraryDao().episode(episode.id)!!.played)
        assertEquals(100_000L, database.libraryDao().episode(episode.id)!!.positionMs)
        repository.saveProgress(episode.id, 10_000, 100_000)
        assertFalse(database.libraryDao().episode(episode.id)!!.played)
        repository.savePlaybackProgress(episode.id, 15_000, 100_000)
        assertEquals(15_000L, database.libraryDao().episode(episode.id)!!.positionMs)
    }

    @Test fun manualCompletionWithoutDurationSurvivesRefreshAndLaterDurationDiscovery() = runBlocking {
        fun response(duration: Double) = FeedResponse.Content(ParsedFeed("节目", episodes = listOf(
            ParsedEpisode("one", "单集", "https://cdn.example/one.mp3", durationSeconds = duration),
        )), FeedValidators())
        fetcher.next = response(0.0)
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val initial = awaitSnapshot { it.episodes.size == 1 }
        val target = initial.episodes.single()
        repository.setPlayed(target.id, true)
        awaitSnapshot { it.episodes.single().played }
        repository.refreshFeed(target.feedId)
        assertTrue(database.libraryDao().episode(target.id)!!.played)
        assertEquals(0.0, database.libraryDao().episode(target.id)!!.durationSeconds, 0.0)
        fetcher.next = response(120.0)
        repository.refreshFeed(target.feedId)
        val discovered = awaitSnapshot { it.episodes.single().durationSeconds == 120.0 }
        assertTrue(discovered.episodes.single().played)
        assertEquals(120_000L, discovered.episodes.single().positionMs)
        repository.setPlayed(target.id, false)
        awaitSnapshot { !it.episodes.single().played }
        repository.refreshFeed(target.feedId)
        assertFalse(database.libraryDao().episode(target.id)!!.played)
    }

    @Test fun refreshUsesLatestUserEditsRetainsMissingEpisodesAndDoesNotReplaceParent() = runBlocking {
        fetcher.next = content("Old", "one", "older")
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId("https://example.com/feed")
        val episodeId = FeedIdentity.episodeId(feedId, "one")
        val localFile = java.io.File(context.cacheDir, "one-${UUID.randomUUID()}.mp3").apply { writeText("audio") }
        try {
            fetcher.next = content("New", "one", "new")
            fetcher.started = CompletableDeferred()
            fetcher.release = CompletableDeferred()
            val refresh = async(Dispatchers.IO) { repository.refreshFeed(feedId) }
            withTimeout(10_000) { fetcher.started!!.await() }
            repository.setFavorite(episodeId, true)
            repository.saveProgress(episodeId, 98_000, 100_000)
            repository.setDownloadedFile(episodeId, localFile.absolutePath)
            clock = 200L
            fetcher.release!!.complete(Unit)
            refresh.await()
            val snapshot = awaitSnapshot { it.feeds.single().title == "New" && it.episodes.size == 3 }
            val refreshed = snapshot.episodes.single { it.id == episodeId }
            assertTrue(refreshed.favorite)
            assertEquals(98_000L, refreshed.positionMs)
            assertTrue(refreshed.played)
            assertEquals(localFile.canonicalPath, refreshed.localPath)
            assertEquals(200L, snapshot.feeds.single().refreshedAt)
            assertEquals("\"version-1\"", fetcher.requests.last().second.etag)
        } finally {
            localFile.delete()
        }
    }

    @Test fun networkAndMergeFailuresLeaveDatabaseUntouched() = runBlocking {
        fetcher.next = content("Original")
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val before = awaitSnapshot { it.episodes.size == 1 }
        val feedId = before.feeds.single().id
        fetcher.failure = IOException("offline")
        assertThrows(IOException::class.java) { runBlocking { repository.refreshFeed(feedId) } }
        assertEquals("Original", database.libraryDao().feed(feedId)!!.title)
        fetcher.failure = null
        fetcher.next = content("Should rollback", "")
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.refreshFeed(feedId) } }
        assertEquals("Original", database.libraryDao().feed(feedId)!!.title)
        assertEquals(1, database.libraryDao().episodeCount(feedId))
        assertEquals(before.episodes.single().id, database.libraryDao().episodes(feedId).single().id)
    }

    @Test fun completeRefreshRemovesMissingEpisodesAndRetainsLocalState() = runBlocking {
        val source = "https://example.com/feed"
        fetcher.next = content("Original", "still-present", "removed", "favorite", "listened", "playlist")
        repository.importFeed(source, PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId(source)
        val episodeId: (String) -> String = { FeedIdentity.episodeId(feedId, it) }
        repository.setFavorite(episodeId("favorite"), true)
        repository.recordListening(episodeId("listened"), PlaybackMode.PODCAST, 1, 10_000)
        val playlist = repository.createPlaylist("收藏单集", PlaybackMode.PODCAST)
        repository.setPlaylistItems(playlist, listOf(episodeId("playlist")))

        fetcher.next = content("Updated", "still-present", "new").let { it.copy(feed = it.feed.copy(isCompleteSnapshot = true)) }
        repository.refreshFeed(feedId)
        val current = awaitSnapshot { it.feeds.singleOrNull()?.title == "Updated" }
        assertEquals(setOf("still-present", "new", "favorite", "listened", "playlist"), current.episodes.map { it.guid }.toSet())
        assertEquals(episodeId("still-present"), current.episodes.single { it.guid == "still-present" }.id)
        assertNull(database.libraryDao().episode(episodeId("removed")))

        fetcher.next = FeedResponse.Content(ParsedFeed("Empty", isCompleteSnapshot = true), FeedValidators())
        repository.refreshFeed(feedId)
        assertEquals(setOf("favorite", "listened", "playlist"), database.libraryDao().episodes(feedId).map { it.guid }.toSet())
        assertEquals("Empty", database.libraryDao().feed(feedId)?.title)
    }

    @Test fun firstRefreshOfOlderLibraryRevalidatesWithoutUsingOldConditionalHeaders() = runBlocking {
        val source = "https://example.com/feed.xml"
        val id = FeedIdentity.feedId(source)
        val old = Episode(FeedIdentity.episodeId(id, "removed"), id, "removed", "Removed", "https://cdn.example/old.mp3")
        database.libraryDao().insertFeed(FeedEntity.from(Feed(id, source, "Old"), "\"version-1\"", "yesterday"))
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(old)))
        fetcher.next = FeedResponse.Content(ParsedFeed("Updated", isCompleteSnapshot = true), FeedValidators("\"version-2\""))

        repository.refreshFeed(id)
        assertEquals(FeedValidators(), fetcher.requests.single().second)
        assertNull(database.libraryDao().episode(old.id))

        fetcher.next = FeedResponse.NotModified(FeedValidators())
        repository.refreshFeed(id)
        assertEquals(FeedValidators("\"version-2\""), fetcher.requests.last().second)
        assertEquals("Updated", database.libraryDao().feed(id)?.title)
    }

    @Test fun completeXiaoyuzhouRefreshDropsMissingPaidEpisodesFromBothLibraryAndCache() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val source = "https://www.xiaoyuzhoufm.com/podcast/$pid"
        val firstId = "66c0594c0ed65f2e6940fb6e"
        val removedId = "66c0594c0ed65f2e6940fb6f"
        fun paid(id: String) = XiaoyuzhouCatalogueEntry(id, id, "", null, null, null, true, null,
            "https://www.xiaoyuzhoufm.com/episode/$id")
        val directory = XiaoyuzhouCatalogue(pid, "节目", "", "", null, 2, listOf(paid(firstId), paid(removedId)))
        fetcher.next = FeedResponse.Content(directory.playableFeed(), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val before = awaitSnapshot { it.episodes.size == 2 }
        val feedId = before.feeds.single().id

        val complete = directory.copy(declaredEpisodeCount = 1, entries = listOf(paid(firstId)))
        fetcher.next = FeedResponse.Content(complete.playableFeed().copy(isCompleteSnapshot = true), FeedValidators())
        repository.refreshFeed(feedId)
        assertEquals(firstId, database.platformCatalogueDao().cached(feedId)!!.entries.single().episodeId)
        assertEquals(firstId, XiaoyuzhouPaidAudio.episodeId(database.libraryDao().episodes(feedId).single().audioUrl))
    }

    @Test fun repairOldBilibiliThumbnailPreservesLibraryAndSkipsAlreadyCorrectAvatars() = runBlocking {
        val source = "https://space.bilibili.com/123456"
        val videoCover = "https://i0.hdslb.com/bfs/archive/video.jpg"
        val avatar = "https://i0.hdslb.com/bfs/face/avatar.jpg"
        fetcher.next = FeedResponse.Content(ParsedFeed("我的频道", artworkUrl = videoCover,
            episodes = listOf(ParsedEpisode("one", "视频", "https://www.bilibili.com/video/BV1xx411c7mD?cid=11",
                artworkUrl = videoCover))), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId(source)
        val episodeId = FeedIdentity.episodeId(feedId, "one")
        repository.setFavorite(episodeId, true)
        repository.saveProgress(episodeId, 42_000, 100_000)
        val beforeEpisode = database.libraryDao().episode(episodeId)
        fetcher.avatar = avatar
        fetcher.channelCount = 68
        assertEquals(1, repository.repairChannelMetadata())
        assertEquals(avatar, database.libraryDao().feed(feedId)!!.artworkUrl)
        assertEquals("我的频道", database.libraryDao().feed(feedId)!!.title)
        assertEquals(beforeEpisode, database.libraryDao().episode(episodeId))
        assertEquals(68, database.libraryDao().feed(feedId)!!.sourceEpisodeCount)
        assertEquals(0, repository.repairChannelMetadata())
        assertEquals(1, fetcher.avatarRequests)
        assertEquals(1, fetcher.requests.size)

        // A transient profile failure returns no replacement; refresh retains the avatar.
        fetcher.next = FeedResponse.Content(ParsedFeed("我的频道", episodes = emptyList()), FeedValidators())
        repository.refreshFeed(feedId)
        assertEquals(avatar, database.libraryDao().feed(feedId)!!.artworkUrl)
        assertEquals(beforeEpisode, database.libraryDao().episode(episodeId))
    }

    @Test fun missingCountIsRepairedEvenWithCorrectOrLocalAvatarWithoutChangingEpisodesOrCursor() = runBlocking {
        for ((index, avatar) in listOf("https://i0.hdslb.com/bfs/face/avatar.jpg", "file:///saved/avatar.jpg").withIndex()) {
            val source = "https://space.bilibili.com/${123456 + index}"
            fetcher.next = FeedResponse.Content(ParsedFeed("频道 $index", artworkUrl = avatar,
                episodes = listOf(ParsedEpisode("saved-$index", "节目", "https://example.com/audio.mp3",
                    artworkUrl = "https://i0.hdslb.com/bfs/archive/video.jpg")),
                nextPage = "older-page"), FeedValidators())
            repository.importFeed(source, PlaybackMode.PODCAST)
            val feedId = FeedIdentity.feedId(source)
            val episodeId = FeedIdentity.episodeId(feedId, "saved-$index")
            repository.setFavorite(episodeId, true)
            repository.saveProgress(episodeId, 21_000, 60_000)
            val before = database.libraryDao().episode(episodeId)
            fetcher.avatar = "https://i0.hdslb.com/replacement.jpg"
            fetcher.channelCount = 143
            assertEquals(1, repository.repairChannelMetadata())
            val repaired = database.libraryDao().feed(feedId)!!
            assertEquals(143, repaired.sourceEpisodeCount)
            assertEquals(avatar, repaired.artworkUrl)
            assertEquals("older-page", repaired.nextPage)
            assertEquals(before, database.libraryDao().episode(episodeId))
            assertEquals(index + 1, fetcher.requests.size)
        }
        assertEquals(0, repository.repairChannelMetadata())
    }

    @Test fun repairsOldXiaoyuzhouLinkTotalsWithoutChangingSavedEpisodesOrCustomArtwork() = runBlocking {
        for (route in listOf("podcast", "episode")) {
            val source = "https://www.xiaoyuzhoufm.com/$route/66c0594c0ed65f2e6940fb6e"
            fetcher.next = FeedResponse.Content(ParsedFeed("我的小宇宙节目", artworkUrl = "file:///saved/cover.jpg",
                episodes = listOf(ParsedEpisode("saved", "节目", "https://audio.example/saved.mp3"))), FeedValidators())
            repository.importFeed(source, PlaybackMode.PODCAST)
            val feedId = FeedIdentity.feedId(source)
            val episodeId = FeedIdentity.episodeId(feedId, "saved")
            repository.setFavorite(episodeId, true)
            repository.saveProgress(episodeId, 45_000, 100_000)
            val before = database.libraryDao().episode(episodeId)
            val requests = fetcher.requests.size
            fetcher.channelCount = 100
            fetcher.avatar = "https://images.example/official.jpg"

            assertEquals(1, repository.repairChannelMetadata())
            val repaired = database.libraryDao().feed(feedId)!!
            assertEquals(100, repaired.sourceEpisodeCount)
            assertEquals("file:///saved/cover.jpg", repaired.artworkUrl)
            assertEquals(before, database.libraryDao().episode(episodeId))
            assertEquals(requests, fetcher.requests.size)
        }
        assertEquals(0, repository.repairChannelMetadata())

        // A later normal refresh updates the source total, while retaining local episode state.
        val feedId = FeedIdentity.feedId("https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6e")
        fetcher.next = FeedResponse.Content(ParsedFeed("我的小宇宙节目", sourceEpisodeCount = 101), FeedValidators())
        repository.refreshFeed(feedId)
        assertEquals(101, database.libraryDao().feed(feedId)!!.sourceEpisodeCount)
        assertTrue(database.libraryDao().episodes(feedId).single().favorite)
    }

    @Test fun repairsMissingXiaoyuzhouDescriptionWithoutReplacingCustomTextOrEpisodeState() = runBlocking {
        val source = "https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6e"
        fetcher.next = FeedResponse.Content(ParsedFeed("旧频道", sourceEpisodeCount = 100,
            episodes = listOf(ParsedEpisode("saved", "节目", "https://audio.example/saved.mp3"))), FeedValidators())
        repository.importFeed(source, PlaybackMode.PODCAST)
        val feedId = FeedIdentity.feedId(source)
        val episodeId = FeedIdentity.episodeId(feedId, "saved")
        repository.setFavorite(episodeId, true)
        repository.saveProgress(episodeId, 42_000, 100_000)
        val beforeEpisode = database.libraryDao().episode(episodeId)
        fetcher.channelDescription = "从小宇宙页面补回的频道简介"

        assertEquals(1, repository.repairChannelMetadata())
        assertEquals("从小宇宙页面补回的频道简介", database.libraryDao().feed(feedId)!!.description)
        assertEquals(beforeEpisode, database.libraryDao().episode(episodeId))
        assertEquals(0, repository.repairChannelMetadata())

        val customSource = "https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb70"
        fetcher.next = FeedResponse.Content(ParsedFeed("自定义频道", sourceEpisodeCount = 100), FeedValidators())
        repository.importFeed(customSource, PlaybackMode.PODCAST)
        val customFeedId = FeedIdentity.feedId(customSource)
        repository.editFeed(customFeedId, null, "我自己的简介", null, customSource, PlaybackMode.PODCAST)
        assertEquals(0, repository.repairChannelMetadata())
        assertEquals("我自己的简介", database.libraryDao().feed(customFeedId)!!.toModel().description)
    }

    @Test fun failedXiaoyuzhouCountRepairCanRetryAndDoesNotRepairOrdinaryRss() = runBlocking {
        val source = "https://xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6e"
        fetcher.next = content()
        repository.importFeed(source, PlaybackMode.PODCAST)
        repository.importFeed("https://example.com/rss", PlaybackMode.PODCAST)
        fetcher.metadataFailure = IOException("offline")
        assertEquals(0, repository.repairChannelMetadata())
        assertNull(database.libraryDao().feed(FeedIdentity.feedId(source))!!.sourceEpisodeCount)
        fetcher.metadataFailure = null
        fetcher.channelCount = 100
        assertEquals(1, repository.repairChannelMetadata())
        assertNull(database.libraryDao().feed(FeedIdentity.feedId("https://example.com/rss"))!!.sourceEpisodeCount)
    }

    @Test fun notModifiedPreservesMetadataAndContentButUpdatesRefreshTimestamp() = runBlocking {
        fetcher.next = content()
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val before = awaitSnapshot { it.episodes.size == 1 }
        val feedId = before.feeds.single().id
        clock = 300L
        fetcher.next = FeedResponse.NotModified(FeedValidators())
        repository.refreshFeed(feedId)
        val after = awaitSnapshot { it.feeds.single().refreshedAt == 300L }
        assertEquals(before.episodes, after.episodes)
        assertEquals("\"version-1\"", database.libraryDao().feed(feedId)!!.etag)
        fetcher.next = FeedResponse.Content(ParsedFeed("New without validators"), FeedValidators())
        repository.refreshFeed(feedId)
        assertNull(database.libraryDao().feed(feedId)!!.etag)
        assertEquals(1, database.libraryDao().episodeCount(feedId))
    }

    @Test fun progressRewindAndInvalidDownloadDoNotOverwriteOtherState() = runBlocking {
        fetcher.next = content()
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val episode = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
        repository.setFavorite(episode.id, true)
        repository.saveProgress(episode.id, 99_000, 100_000)
        assertTrue(database.libraryDao().episode(episode.id)!!.played)
        repository.saveProgress(episode.id, 10_000, 0)
        val saved = database.libraryDao().episode(episode.id)!!
        assertFalse(saved.played)
        assertEquals(100.0, saved.durationSeconds, 0.0)
        assertTrue(saved.favorite)
        assertThrows(IOException::class.java) {
            runBlocking { repository.setDownloadedFile(episode.id, "/definitely/missing/audio.mp3") }
        }
        assertNull(database.libraryDao().episode(episode.id)!!.localPath)
    }

    @Test fun missingDownloadedFileIsNotExposedAsOfflineAfterNextSnapshot() = runBlocking {
        fetcher.next = content()
        repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
        val episode = awaitSnapshot { it.episodes.size == 1 }.episodes.single()
        val file = java.io.File(context.cacheDir, "download-${UUID.randomUUID()}").apply { writeText("complete") }
        repository.setDownloadedFile(episode.id, file.absolutePath)
        awaitSnapshot { it.episodes.single().localPath != null }
        assertTrue(file.delete())
        repository.setFavorite(episode.id, true)
        val refreshed = awaitSnapshot { it.episodes.single().favorite }
        assertNull(refreshed.episodes.single().localPath)
        repository.setDownloadedFile(episode.id, null)
        assertNull(database.libraryDao().episode(episode.id)!!.localPath)
    }

    @Test fun onDiskLibraryRestoresThroughAsynchronousFlowWithoutNetwork() = runBlocking {
        repository.close()
        val name = "library-test-${UUID.randomUUID()}.db"
        try {
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            fetcher.next = content()
            repository.importFeed("https://example.com/feed", PlaybackMode.AUDIOBOOK)
            val imported = awaitSnapshot { it.episodes.size == 1 }
            repository.setFavorite(imported.episodes.single().id, true)
            repository.saveProgress(imported.episodes.single().id, 55_000, 100_000)
            repository.close()
            val requestsBeforeReopen = fetcher.requests.size
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            val restored = awaitSnapshot { it.episodes.size == 1 && it.episodes.single().favorite }
            assertEquals(55_000L, restored.episodes.single().positionMs)
            assertEquals(PlaybackMode.AUDIOBOOK, restored.feeds.single().mode)
            assertEquals(requestsBeforeReopen, fetcher.requests.size)
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun manualCompletionIsRestoredAfterClosingAndReopeningTheDatabase() = runBlocking {
        repository.close()
        val name = "manual-completion-${UUID.randomUUID()}.db"
        try {
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            fetcher.next = content("节目", "one", "two")
            repository.importFeed("https://example.com/feed", PlaybackMode.PODCAST)
            val imported = awaitSnapshot { it.episodes.size == 2 }
            val target = imported.episodes.first()
            repository.setPlayed(target.id, true)
            repository.close()
            val requests = fetcher.requests.size
            database = Room.databaseBuilder(context, LibraryDatabase::class.java, name).build()
            repository = RoomLibraryRepository(database, fetcher)
            val restored = awaitSnapshot { it.episodes.size == 2 }
            assertTrue(restored.episodes.first { it.id == target.id }.played)
            assertEquals(100_000L, restored.episodes.first { it.id == target.id }.positionMs)
            assertFalse(restored.episodes.first { it.id != target.id }.played)
            assertEquals(requests, fetcher.requests.size)
        } finally {
            repository.close()
            context.deleteDatabase(name)
        }
    }

    private class FakeFetcher : FeedFetcher {
        var resolvedSource: String? = null
        override suspend fun resolveSourceUrl(sourceUrl: String): String = resolvedSource ?: sourceUrl
        var next: FeedResponse = FeedResponse.Content(ParsedFeed("Empty"), FeedValidators())
        var failure: IOException? = null
        var started: CompletableDeferred<Unit>? = null
        var release: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<Pair<String, FeedValidators>>()
        var avatar: String? = null
        var avatarRequests = 0
        var channelCount: Int? = null
        var channelDescription = ""
        var metadataFailure: IOException? = null
        var more: ParsedFeed? = null
        var moreFailure: IOException? = null
        var known: Set<String> = emptySet()
        var pagination: XiaoyuzhouPagination? = null

        override suspend fun loadMore(
            sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
            existingEpisodes: List<Episode>,
        ): ParsedFeed? = pagination?.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls, existingEpisodes)
            ?: loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)

        override suspend fun loadMore(
            sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
        ): ParsedFeed? = pagination?.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)
            ?: loadMore(sourceUrl, nextPage, existingGuids)

        override suspend fun loadMore(sourceUrl: String, nextPage: String, existingGuids: Set<String>): ParsedFeed? {
            known = existingGuids
            moreFailure?.let { throw it }
            return more
        }

        override suspend fun channelMetadata(sourceUrl: String): ChannelMetadata? {
            metadataFailure?.let { throw it }
            return ChannelMetadata(channelArtwork(sourceUrl), channelCount, channelDescription)
        }

        override suspend fun channelArtwork(sourceUrl: String): String? {
            avatarRequests++
            return avatar
        }

        override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse {
            requests += sourceUrl to validators
            val response = next
            started?.complete(Unit)
            release?.await()
            failure?.let { throw it }
            return response
        }
    }
}
