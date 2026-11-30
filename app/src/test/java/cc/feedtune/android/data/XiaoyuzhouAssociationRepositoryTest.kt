package cc.feedtune.android.data

import android.content.Context
import androidx.room.Room
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import kotlinx.coroutines.runBlocking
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
class XiaoyuzhouAssociationRepositoryTest {
    private val pid = "abcdef0123456789abcdef01"
    private val eid = "0123456789abcdef01234567"
    private val officialUrl = "https://www.xiaoyuzhoufm.com/podcast/$pid"
    private val feed = Feed("rss-feed", "https://rss.example/feed.xml?token=private-rss", "旧 RSS")
    private val episode = Episode("local-episode", feed.id, "rss-guid", "本地标题", "https://audio.example/full.mp3?signature=private-audio")
    private lateinit var context: Context
    private lateinit var database: LibraryDatabase
    private lateinit var repository: RoomXiaoyuzhouAssociationRepository
    private val databaseName = "association-${UUID.randomUUID()}.db"

    @Before fun setup() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        openDatabase()
        database.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode)))
    }
    @After fun teardown() { database.close(); context.deleteDatabase(databaseName) }
    private fun openDatabase() {
        database = Room.databaseBuilder(context, LibraryDatabase::class.java, databaseName).build()
        repository = RoomXiaoyuzhouAssociationRepository(database) { 1_800_000_000_000L }
    }
    private fun catalogue() = XiaoyuzhouCatalogue(pid, "官方节目", "", "", null, 1, listOf(
        XiaoyuzhouCatalogueEntry(eid, "官方标题", "", null, null, null, false, episode.audioUrl,
            XiaoyuzhouIdentity.Episode(eid, "media-hint").transcriptLocator),
    ))
    private suspend fun preview(target: RoomXiaoyuzhouAssociationRepository = repository): XiaoyuzhouAssociationPreview =
        (target.preview(feed, officialUrl) { requested ->
            assertEquals(pid, requested)
            AccountContentOutcome.Available(catalogue())
        } as XiaoyuzhouAssociationPreviewOutcome.Ready).preview

    @Test fun previewDoesNotWriteAndConfirmationPersistsWithoutChangingAnySourceFields() = runBlocking {
        val ready = preview()
        assertTrue(database.backupMetadataDao().all().isEmpty())
        assertNull(repository.transcriptSource(episode.id))
        assertEquals(1, repository.confirm(feed, ready))
        assertEquals(FeedEntity.from(feed, null, null), database.libraryDao().feed(feed.id))
        assertEquals(EpisodeEntity.from(episode), database.libraryDao().episode(episode.id))
        val stored = database.backupMetadataDao().all().single()
        assertFalse(stored.value.contains("private-rss"))
        assertFalse(stored.value.contains("private-audio"))
        assertFalse(stored.value.contains("media-hint"))
        database.close()
        openDatabase()
        assertEquals(pid, repository.linkedPodcast(feed)!!.podcastId)
        val source = repository.transcriptSource(episode.id)!!
        assertEquals(feed.sourceUrl, source.feedUrl)
        assertEquals(episode.guid, source.identity)
        assertEquals(eid, XiaoyuzhouIdentity.episode(source.identity, source.audioUrl, source.feedUrl, source.transcriptUrl)!!.id)
    }

    @Test fun invalidUrlsNeverFetchAndAuthenticationFailurePreservesConfirmedAssociation() = runBlocking {
        repository.confirm(feed, preview())
        val before = database.backupMetadataDao().all()
        for (url in listOf("http://www.xiaoyuzhoufm.com/podcast/$pid", "https://xiaoyuzhoufm.com.evil.test/podcast/$pid",
            "https://user:password@www.xiaoyuzhoufm.com/podcast/$pid", "https://www.xiaoyuzhoufm.com/episode/$eid")) {
            assertEquals(XiaoyuzhouAssociationPreviewOutcome.InvalidUrl, repository.preview(feed, url) { error("Invalid URL must not fetch") })
        }
        val login = repository.preview(feed, officialUrl) { AccountContentOutcome.LoginRequired } as XiaoyuzhouAssociationPreviewOutcome.Failed
        assertEquals(PlatformCatalogueProblem.LOGIN_REQUIRED, login.issue.problem)
        assertEquals(before, database.backupMetadataDao().all())
        assertNotNull(repository.transcriptSource(episode.id))
    }

    @Test fun progressChangesArePreservedButChangedAudioInvalidatesSavedProof() = runBlocking {
        val ready = preview()
        val changed = EpisodeEntity.from(episode).copy(favorite = true, positionMs = 9000, played = true)
        database.libraryDao().upsertEpisodes(listOf(changed))
        repository.confirm(feed, ready)
        assertEquals(changed, database.libraryDao().episode(episode.id))
        assertNotNull(repository.transcriptSource(episode.id))
        database.libraryDao().upsertEpisodes(listOf(changed.copy(audioUrl = episode.audioUrl + "&changed=1")))
        assertNull(repository.transcriptSource(episode.id))
    }

    @Test fun stalePreviewAndNewDuplicateAudioCannotBeConfirmed() = runBlocking {
        val ready = preview()
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode.copy(id = "duplicate", guid = "different-guid"))))
        try { repository.confirm(feed, ready); fail("New audio ambiguity must invalidate the preview") }
        catch (_: IOException) { }
        assertTrue(database.backupMetadataDao().all().isEmpty())
    }

    @Test fun sourceChangeRejectsConfirmationAndInvalidatesExistingMapping() = runBlocking {
        repository.confirm(feed, preview())
        val ready = preview()
        val retargeted = feed.copy(sourceUrl = "https://other.example/rss")
        database.libraryDao().updateFeed(FeedEntity.from(retargeted, null, null))
        try { repository.confirm(feed, ready); fail("Changed feed URL must invalidate the preview") }
        catch (_: IOException) { }
        assertNull(repository.transcriptSource(episode.id))
        assertNull(repository.linkedPodcast(retargeted))
    }

    @Test fun unlinkTombstoneInvalidatesOtherInstancePreviewAndNeverRemovesPublisherContent() = runBlocking {
        val source = DocumentSourceEntity(episode.id, PUBLISHER_TEXT, "https://publisher.example/cached.json")
        val cue = TextCueEntity(episode.id, PUBLISHER_TEXT, 0, "已缓存正文", 0, 1000, "", "")
        database.localContentDao().insertSource(source)
        database.localContentDao().insertCues(listOf(cue))
        repository.confirm(feed, preview())
        val other = RoomXiaoyuzhouAssociationRepository(database)
        val ready = preview(other)
        repository.clear(feed)
        assertNull(repository.transcriptSource(episode.id))
        assertNull(repository.linkedPodcast(feed))
        try { other.confirm(feed, ready); fail("Unlink must invalidate another instance's prior preview") }
        catch (_: IOException) { }
        assertEquals(EpisodeEntity.from(episode), database.libraryDao().episode(episode.id))
        assertEquals(listOf(source), database.localContentDao().sources())
        assertEquals(listOf(cue), database.localContentDao().cues())
        assertTrue(database.backupMetadataDao().all().single().value.contains("\"cleared\":true"))
    }

    @Test fun malformedMetadataAndDeletedFeedCannotResolveAnEpisode() = runBlocking {
        repository.confirm(feed, preview())
        val stored = database.backupMetadataDao().all().single()
        database.backupMetadataDao().put(stored.copy(value = "{broken"))
        assertNull(repository.transcriptSource(episode.id))
        database.libraryDao().deleteFeed(feed.id)
        assertNull(repository.transcriptSource(episode.id))
    }

    @Test fun bulkExportReturnsOnlyPublicValidatedLocatorsWithoutChangingRows() = runBlocking {
        repository.confirm(feed, preview())
        val metadata = database.backupMetadataDao().all()
        val locators = repository.validatedTranscriptLocators(listOf(feed), listOf(episode))
        assertEquals(mapOf(episode.id to "https://www.xiaoyuzhoufm.com/episode/$eid#rssmusic-transcript"), locators)
        assertFalse(locators.toString().contains("private"))
        assertFalse(locators.toString().contains("Fingerprint"))
        assertEquals(EpisodeEntity.from(episode), database.libraryDao().episode(episode.id))
        assertEquals(metadata, database.backupMetadataDao().all())
        repository.clear(feed)
        assertTrue(repository.validatedTranscriptLocators(listOf(feed), listOf(episode)).isEmpty())
    }

    @Test fun bulkExportRejectsStaleSnapshotFieldsDuplicatesAndNewPublisherText() = runBlocking {
        repository.confirm(feed, preview())
        for (stale in listOf(episode.copy(audioUrl = episode.audioUrl + "&different=1"), episode.copy(guid = "changed"),
            episode.copy(transcriptUrl = "https://publisher.example/transcript.json"))) {
            assertTrue(repository.validatedTranscriptLocators(listOf(feed), listOf(stale)).isEmpty())
        }
        assertTrue(repository.validatedTranscriptLocators(listOf(feed.copy(sourceUrl = "https://other.example/rss")), listOf(episode)).isEmpty())
        assertTrue(repository.validatedTranscriptLocators(listOf(feed), listOf(episode, episode.copy(id = "copy", guid = "other"))).isEmpty())
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode.copy(transcriptUrl = "https://publisher.example/new.txt"))))
        assertNull(repository.transcriptSource(episode.id))
        assertTrue(repository.validatedTranscriptLocators(listOf(feed), listOf(episode)).isEmpty())
    }

    @Test fun transcriptFingerprintIsStoredDecodedAndRejectsTextChangesAfterConfirmation() = runBlocking {
        repository.confirm(feed, preview())
        val stored = database.backupMetadataDao().all().single()
        val json = org.json.JSONObject(stored.value)
        assertEquals(XiaoyuzhouRssAssociationMatcher.fingerprint(""), json.getJSONArray("matches").getJSONObject(0).getString("transcriptFingerprint"))
        assertNotNull(repository.transcriptSource(episode.id))
        database.libraryDao().upsertEpisodes(listOf(EpisodeEntity.from(episode.copy(transcriptUrl = XiaoyuzhouIdentity.Episode(eid).transcriptLocator))))
        assertNull(repository.transcriptSource(episode.id))
        // v1 records written before the optional fingerprint addition retain conservative conflict checks.
        json.getJSONArray("matches").getJSONObject(0).remove("transcriptFingerprint")
        database.backupMetadataDao().put(stored.copy(value = json.toString()))
        assertNotNull(repository.transcriptSource(episode.id))
    }
}
