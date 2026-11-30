package cc.feedtune.android.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.isPaid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlatformCatalogueRepositoryTest {
    private val pid = "abcdef0123456789abcdef01"
    private val otherPid = "111111111111111111111111"
    private val freeId = "0123456789abcdef01234567"
    private val paidId = "222222222222222222222222"
    private val feed = Feed("catalogue-feed", "https://www.xiaoyuzhoufm.com/podcast/$pid", "节目")
    private lateinit var context: Context
    private lateinit var database: LibraryDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repository: RoomPlatformCatalogueRepository
    private val databaseName = "catalogue-${UUID.randomUUID()}.db"
    private var clock = 1_800_000_000_000L

    @Before fun setup() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        openDatabase()
        database.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
    }

    @After fun teardown() {
        scope.cancel()
        database.close()
        context.deleteDatabase(databaseName)
    }

    private fun openDatabase() {
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, databaseName).build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repository = RoomPlatformCatalogueRepository(database, scope) { clock }
    }

    private fun catalogue(title: String = "完整目录") = XiaoyuzhouCatalogue(pid, title, "介绍", "作者", null, 2, listOf(
        XiaoyuzhouCatalogueEntry(freeId, "免费单集", "正文", null, clock, 120.0, false,
            "https://audio.example/full.mp3", XiaoyuzhouIdentity.Episode(freeId).transcriptLocator),
        // Persistence also enforces preview isolation if a caller supplies unsafe metadata.
        XiaoyuzhouCatalogueEntry(paidId, "付费单集", "简介", null, clock, 240.0, true,
            "https://audio.example/preview.mp3", XiaoyuzhouIdentity.Episode(paidId).transcriptLocator),
    ))

    private suspend fun awaitState(target: Feed = feed, predicate: (PlatformCatalogueState) -> Boolean): PlatformCatalogueState =
        withTimeout(10_000) { repository.state(target).first { it.initialized && predicate(it) } }

    @Test fun publicBatchPreservesOlderPaidMetadataAndCacheSurvivesReopen() = runBlocking {
        repository.load(feed) { AccountContentOutcome.Available(catalogue()) }
        val library = database.libraryDao()
        val episode = library.episodes(feed.id).single()
        library.setFavorite(episode.id, true, clock)
        library.saveProgress(episode.id, 45_000, 240.0, false, clock)
        val saved = library.episode(episode.id)
        repository.mergePublic(feed, catalogue().copy(entries = listOf(catalogue().entries.first())))
        assertEquals(saved, library.episode(episode.id))
        assertTrue(awaitState { it.catalogue != null }.catalogue!!.containsPaidEpisodes)
        scope.cancel(); database.close(); openDatabase()
        val cached = awaitState { it.catalogue != null }.catalogue!!
        assertEquals(2, cached.entries.size)
        assertNull(cached.entries.single { it.isPaid }.audioUrl)
        assertEquals(saved, database.libraryDao().episode(episode.id))
    }

    @Test fun publicBatchRejectsChangedSourcesAndMismatchedShows() = runBlocking {
        repository.mergePublic(feed.copy(sourceUrl = "https://example.com/changed"), catalogue())
        repository.mergePublic(feed, catalogue().copy(id = otherPid))
        assertNull(database.platformCatalogueDao().cached(feed.id))
    }

    @Test fun paidSharedEpisodeResolvesItsVerifiedCachedProgramme() = runBlocking {
        val shared = feed.copy(id = "shared-feed", sourceUrl = "https://www.xiaoyuzhoufm.com/episode/$paidId")
        database.libraryDao().insertFeed(FeedEntity.from(shared, null, null))
        repository.mergePublic(shared, catalogue().copy(entries = listOf(catalogue().entries.first())))
        assertNull(repository.resolvedPodcastId(shared))
        repository.mergePublic(shared, catalogue())
        assertEquals(pid, repository.resolvedPodcastId(shared))
        val state = withTimeout(10_000) { repository.state(shared, pid).first { it.initialized && it.catalogue != null } }
        assertTrue(state.catalogue!!.containsPaidEpisodes)
    }

    @Test fun cacheAndPaidLibraryLocatorSurviveDatabaseReopenWithoutPreviewAudio() = runBlocking {
        repository.load(feed) { requested ->
            assertEquals(pid, requested)
            AccountContentOutcome.Available(catalogue())
        }
        val rows = database.platformCatalogueDao().cached(feed.id)!!
        assertNull(rows.entries.single { it.isPaid }.audioUrl)
        val episode = database.libraryDao().episodes(feed.id).single().toModel()
        assertEquals(FeedIdentity.episodeId(feed.id, "xiaoyuzhou:$paidId"), episode.id)
        assertEquals("xiaoyuzhou:$paidId", episode.guid)
        assertEquals(XiaoyuzhouPaidAudio.locator(paidId), episode.audioUrl)
        assertTrue(episode.isPaid)
        scope.cancel()
        database.close()
        openDatabase()
        val restored = awaitState { it.catalogue != null }
        val restoredCatalogue = requireNotNull(restored.catalogue)
        assertEquals(clock, restored.cachedAt)
        assertEquals(listOf(freeId, paidId), restoredCatalogue.entries.map { it.id })
        assertNull(restoredCatalogue.entries.single { it.isPaid }.audioUrl)
        assertEquals("https://www.xiaoyuzhoufm.com/episode/$paidId", restoredCatalogue.entries.last().officialUrl)
        assertFalse(restored.loading)
        assertNull(restored.issue)
        assertEquals(episode, database.libraryDao().episodes(feed.id).single().toModel())
    }

    @Test fun publicCacheAndPaidLibraryRowsCommitAndRollBackTogether() = runBlocking {
        try {
            database.withTransaction {
                repository.mergePublic(feed, catalogue())
                assertNotNull(database.platformCatalogueDao().cached(feed.id))
                assertEquals(XiaoyuzhouPaidAudio.locator(paidId), database.libraryDao().episodes(feed.id).single().audioUrl)
                throw IOException("abort import")
            }
        } catch (_: IOException) { }
        assertNull(database.platformCatalogueDao().cached(feed.id))
        assertTrue(database.libraryDao().episodes(feed.id).isEmpty())
        repository.mergePublic(feed, catalogue())
        assertEquals(1, database.libraryDao().episodeCount(feed.id))
        assertNull(database.platformCatalogueDao().cached(feed.id)!!.entries.single { it.isPaid }.audioUrl)
    }

    @Test fun publicAndAccountMergesReuseLegacyGuidOrTranscriptIdentityAndPreserveUserData() = runBlocking {
        val paid = catalogue().entries.single { it.isPaid }
        val identities = listOf(
            paidId to null,
            paid.guid to null,
            paid.officialUrl to null,
            "publisher-guid" to paid.transcriptLocator,
            "old-rss-guid" to paid.officialUrl,
        )
        for ((index, identity) in identities.withIndex()) {
            val target = feed.copy(id = "legacy-$index", sourceUrl = "${feed.sourceUrl}?legacy=$index")
            database.libraryDao().insertFeed(FeedEntity.from(target, null, null))
            val before = Episode("saved-id-$index", target.id, identity.first, "旧单集", "https://audio.example/old-preview.mp3",
                author = "旧作者", durationSeconds = 100.0, favorite = true, positionMs = 99_000, played = true,
                localPath = "/saved/offline-$index.mp3", transcriptUrl = identity.second,
                chaptersUrl = "https://publisher.example/chapters.json", saved = true, playedAt = 123L,
                changedAt = 456L, compatibilityJson = "{\"preserved\":true}", newEpisodesDismissedAt = 789L)
            database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(before)))
            repository.mergePublic(target, catalogue())
            val expected = before.copy(guid = paid.guid, title = paid.title, audioUrl = XiaoyuzhouPaidAudio.locator(paidId),
                description = paid.description, author = catalogue().author, publishedAt = paid.publishedAt!!,
                durationSeconds = paid.durationSeconds!!, transcriptUrl = paid.transcriptLocator)
            assertEquals(expected, database.libraryDao().episodes(target.id).single().toModel())
            // Account refresh reads current user state and never replaces rows with default flags.
            database.libraryDao().setFavorite(before.id, false, 987L)
            repository.load(target) { AccountContentOutcome.Available(catalogue()) }
            assertEquals(expected.copy(favorite = false, changedAt = 987L),
                database.libraryDao().episodes(target.id).single().toModel())
        }
    }

    @Test fun paidSignedFullAudioAndPreviewNeverPersistInCacheOrLibrary() = runBlocking {
        for (audio in listOf("https://audio.example/full.mp3?token=private", "https://audio.example/preview.mp3")) {
            val remote = catalogue().copy(entries = catalogue().entries.map { if (it.isPaid) it.copy(audioUrl = audio) else it })
            repository.mergePublic(feed, remote)
            repository.load(feed) { AccountContentOutcome.Available(remote) }
            val cached = database.platformCatalogueDao().cached(feed.id)!!
            val episode = database.libraryDao().episodes(feed.id).single()
            assertNull(cached.entries.single { it.isPaid }.audioUrl)
            assertEquals(XiaoyuzhouPaidAudio.locator(paidId), episode.audioUrl)
            assertFalse(cached.toString().contains(audio))
            assertFalse(episode.toString().contains(audio))
        }
    }

    @Test fun accountMergeKeepsUserEditsMadeWhileTheRequestIsInFlight() = runBlocking {
        repository.mergePublic(feed, catalogue())
        val library = database.libraryDao()
        val episode = library.episodes(feed.id).single()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.IO) {
            repository.load(feed) {
                entered.complete(Unit)
                release.await()
                AccountContentOutcome.Available(catalogue("鉴权更新"))
            }
        }
        withTimeout(10_000) { entered.await() }
        library.setFavorite(episode.id, true, clock)
        library.saveProgress(episode.id, 60_000, 240.0, false, clock)
        library.setDownloadedFile(episode.id, "/saved/paid.mp3")
        val saved = library.episode(episode.id)
        release.complete(Unit)
        pending.await()
        assertEquals(saved, library.episodes(feed.id).single())
    }

    @Test fun cachedPaidRepairSkipsRetargetedSourcesAndRevokedRssAssociations() = runBlocking {
        val remote = catalogue()
        val rows = remote.entries.mapIndexed { index, entry -> PlatformCatalogueEntryEntity.from(feed.id, index, entry) }
        database.platformCatalogueDao().replace(PlatformCatalogueEntity(feed.id, otherPid, remote.title, remote.description,
            remote.author, remote.artworkUrl, remote.declaredEpisodeCount, clock), rows)
        val rss = linkedRss()
        database.platformCatalogueDao().replace(PlatformCatalogueEntity(rss.id, pid, remote.title, remote.description,
            remote.author, remote.artworkUrl, remote.declaredEpisodeCount, clock),
            remote.entries.mapIndexed { index, entry -> PlatformCatalogueEntryEntity.from(rss.id, index, entry) })
        repository.associations.clear(rss)
        repository.materializeCachedPaidEpisodes()
        assertTrue(database.libraryDao().episodes(feed.id).isEmpty())
        assertEquals(listOf("publisher-guid"), database.libraryDao().episodes(rss.id).map { it.guid })
    }

    @Test fun typedFailuresKeepCachedDataAndSuccessfulRetryClearsError() = runBlocking {
        repository.load(feed) { AccountContentOutcome.Available(catalogue()) }
        val failures = listOf(
            AccountContentOutcome.LoginRequired to PlatformCatalogueProblem.LOGIN_REQUIRED,
            AccountContentOutcome.Forbidden to PlatformCatalogueProblem.FORBIDDEN,
            AccountContentOutcome.RateLimited(60) to PlatformCatalogueProblem.RATE_LIMITED,
            AccountContentOutcome.NetworkFailure to PlatformCatalogueProblem.NETWORK,
            AccountContentOutcome.InvalidResponse to PlatformCatalogueProblem.INVALID_RESPONSE,
        )
        failures.forEach { (outcome, problem) ->
            repository.load(feed) { outcome }
            val failed = awaitState { !it.loading && it.issue?.problem == problem }
            assertEquals("完整目录", failed.catalogue!!.title)
            assertEquals(clock, failed.cachedAt)
            if (problem == PlatformCatalogueProblem.RATE_LIMITED) assertEquals(60L, failed.issue!!.retryAfterSeconds)
        }
        clock++
        repository.load(feed) { AccountContentOutcome.Available(catalogue("已更新")) }
        val refreshed = awaitState { !it.loading && it.issue == null && it.catalogue?.title == "已更新" }
        assertEquals(clock, refreshed.cachedAt)
    }

    @Test fun failedReplacementRollsBackHeaderAndAllEntries() = runBlocking {
        repository.load(feed) { AccountContentOutcome.Available(catalogue()) }
        val dao = database.platformCatalogueDao()
        val before = dao.cached(feed.id)!!
        val row = before.entries.first()
        try {
            dao.replace(before.catalogue.copy(title = "不应保存"), listOf(row, row))
            fail("Duplicate primary keys must abort the entire replacement")
        } catch (_: android.database.sqlite.SQLiteConstraintException) { }
        val after = dao.cached(feed.id)!!
        assertEquals(before.catalogue, after.catalogue)
        assertEquals(before.entries.sortedBy { it.episodeId }, after.entries.sortedBy { it.episodeId })
    }

    @Test fun sourceChangeDuringRequestCannotMisassociateCachedRows() = runBlocking {
        repository.load(feed) { AccountContentOutcome.Available(catalogue()) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.IO) {
            repository.load(feed) {
                entered.complete(Unit)
                release.await()
                AccountContentOutcome.Available(catalogue("过期响应"))
            }
        }
        withTimeout(10_000) { entered.await() }
        val edited = feed.copy(sourceUrl = "https://www.xiaoyuzhoufm.com/podcast/$otherPid")
        database.libraryDao().updateFeed(FeedEntity.from(edited, null, null))
        release.complete(Unit)
        pending.await()
        awaitState { !it.loading && it.issue?.problem == PlatformCatalogueProblem.FEED_CHANGED }
        assertEquals("完整目录", database.platformCatalogueDao().cached(feed.id)!!.catalogue.title)
        assertNull(awaitState(edited) { true }.catalogue)
        database.libraryDao().deleteFeed(feed.id)
        assertNull(database.platformCatalogueDao().cached(feed.id))
    }

    @Test fun concurrentLoadIsSingleFlightAndCancellationReleasesRetry() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.IO) {
            repository.load(feed) {
                entered.complete(Unit)
                release.await()
                AccountContentOutcome.Available(catalogue())
            }
        }
        withTimeout(10_000) { entered.await() }
        repository.load(feed) { error("Concurrent duplicate fetch must not run") }
        pending.cancelAndJoin()
        assertNull(database.platformCatalogueDao().cached(feed.id))
        repository.load(feed) { AccountContentOutcome.Available(catalogue("取消后重试")) }
        awaitState { !it.loading && it.issue == null && it.catalogue?.title == "取消后重试" }
    }

    private suspend fun linkedRss(): Feed {
        val rss = Feed("linked-rss", "https://rss.example/feed.xml?token=private", "旧 RSS")
        database.libraryDao().insertFeed(FeedEntity.from(rss, null, null))
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(Episode("local", rss.id, "publisher-guid", "本地", "https://audio.example/full.mp3"))))
        val preview = repository.associations.preview(rss, feed.sourceUrl) { AccountContentOutcome.Available(catalogue()) }
        repository.associations.confirm(rss, (preview as XiaoyuzhouAssociationPreviewOutcome.Ready).preview)
        return rss
    }

    @Test fun linkedRssLoadsWithExplicitPidButSpoofedSourceAndUnconfirmedPidNeverFetch() = runBlocking {
        val rss = linkedRss()
        assertEquals(pid, repository.resolvedPodcastId(rss))
        repository.load(rss, otherPid) { error("Unconfirmed PID must not fetch") }
        repository.load(rss.copy(sourceUrl = feed.sourceUrl), pid) { error("Fake native source must not fetch") }
        assertNull(database.platformCatalogueDao().cached(rss.id))
        repository.load(rss, pid) { AccountContentOutcome.Available(catalogue()) }
        val state = withTimeout(10_000) { repository.state(rss, pid).first { it.catalogue != null } }
        assertEquals(pid, state.catalogue!!.id)
        assertEquals(rss.sourceUrl, database.libraryDao().feed(rss.id)!!.sourceUrl)
        scope.cancel(); database.close(); openDatabase()
        assertEquals(pid, repository.resolvedPodcastId(rss))
        val restored = withTimeout(10_000) { repository.state(rss, pid).first { it.catalogue != null } }
        assertNull(restored.catalogue!!.entries.single { it.isPaid }.audioUrl)
    }

    @Test fun unlinkHidesAlreadyObservedLinkedCacheAndRejectsInFlightWrite() = runBlocking {
        val rss = linkedRss()
        repository.load(rss, pid) { AccountContentOutcome.Available(catalogue()) }
        val stream = repository.state(rss, pid)
        // Keep the same collector active across the metadata change.
        val observed = CompletableDeferred<Unit>()
        val hidden = async(Dispatchers.IO) {
            withTimeout(10_000) { stream.first { state ->
                if (state.catalogue != null) observed.complete(Unit)
                observed.isCompleted && state.initialized && state.catalogue == null
            } }
        }
        withTimeout(10_000) { observed.await() }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.IO) { repository.load(rss, pid) {
            entered.complete(Unit); release.await(); AccountContentOutcome.Available(catalogue("过期关联响应"))
        } }
        withTimeout(10_000) { entered.await() }
        repository.associations.clear(rss)
        hidden.await()
        assertNull(repository.resolvedPodcastId(rss))
        release.complete(Unit); pending.await()
        assertEquals("完整目录", database.platformCatalogueDao().cached(rss.id)!!.catalogue.title)
        val changed = withTimeout(10_000) { stream.first { !it.loading && it.issue?.problem == PlatformCatalogueProblem.FEED_CHANGED } }
        assertNull(changed.catalogue)
        repository.load(rss, pid) { error("Unlinked PID must not fetch") }
    }

    @Test fun unlinkAndRelinkSamePidWhileFetchingInvalidatesOldRevision() = runBlocking {
        val rss = linkedRss()
        repository.load(rss, pid) {
            repository.associations.clear(rss)
            val ready = repository.associations.preview(rss, feed.sourceUrl) { AccountContentOutcome.Available(catalogue()) }
                as XiaoyuzhouAssociationPreviewOutcome.Ready
            repository.associations.confirm(rss, ready.preview)
            AccountContentOutcome.Available(catalogue("旧修订"))
        }
        assertNull(database.platformCatalogueDao().cached(rss.id))
        val failed = withTimeout(10_000) { repository.state(rss, pid).first { it.issue?.problem == PlatformCatalogueProblem.FEED_CHANGED } }
        assertNull(failed.catalogue)
    }
}
