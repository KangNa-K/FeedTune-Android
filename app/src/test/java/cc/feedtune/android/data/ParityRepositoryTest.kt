package cc.feedtune.android.data

import android.app.Application
import androidx.room.Room
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.backup.IosBackupDecoder
import cc.feedtune.android.backup.SyntheticIosBackup
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ParityRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var database: LibraryDatabase
    private lateinit var repository: RoomLibraryRepository
    private var response = ParsedFeed("Publisher", "Description", episodes = listOf(
        ParsedEpisode("one", "One", "https://audio.example/1.mp3", durationSeconds = 120.0)))
    private val url = "https://publisher.example/feed"
    private val feedId = FeedIdentity.feedId(url)
    private val episodeId = FeedIdentity.episodeId(feedId, "one")

    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        repository = RoomLibraryRepository(database, FeedFetcher { _, _ -> FeedResponse.Content(response, FeedValidators()) }) { 1_800_000_000_000 }
    }
    @After fun close() = repository.close()

    @Test fun refreshAndSourceChangesPreserveOverridesAndStableEpisodeIdentity(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.PODCAST)
        repository.editFeed(feedId, "My title", "My description", "https://image.example/custom.jpg", url, PlaybackMode.PODCAST)
        repository.setNewEpisodeDismissed(episodeId, true)
        response = response.copy(title = "New publisher", description = "New description")
        repository.refreshFeed(feedId)
        val row = database.libraryDao().feed(feedId)!!
        assertEquals("New publisher", row.title)
        assertEquals("My title", row.toModel().title)
        assertEquals("My description", row.toModel().description)
        assertEquals(1_800_000_000_000L, database.libraryDao().episode(episodeId)!!.newEpisodesDismissedAt)
        repository.editFeed(feedId, null, null, null, "https://publisher.example/new", PlaybackMode.AUDIOBOOK)
        assertEquals("New publisher", database.libraryDao().feed(feedId)!!.toModel().title)
        assertEquals("https://publisher.example/new", database.libraryDao().feed(feedId)!!.sourceUrl)
        assertNotNull(database.libraryDao().episode(episodeId))
        assertEquals(PlaybackMode.AUDIOBOOK, database.libraryDao().feed(feedId)!!.toModel().mode)
    }

    @Test fun rereadingOriginalBackupFillsCompatibilityWithoutOverwritingAndroidEdits(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.PODCAST)
        repository.setFavorite(episodeId, true)
        repository.saveProgress(episodeId, 30_000, 120_000)
        val incoming = Episode(episodeId, feedId, "one", "Old", "https://audio.example/1.mp3",
            saved = true, playedAt = 1_000, compatibilityJson = """{"id":"ios-episode","identity":"one","is_saved":true}""")
        val feed = database.libraryDao().feed(feedId)!!.toModel().copy(
            title = "iOS title", compatibilityJson = """{"id":"ios-feed","title":"Original publisher"}""")
        repeat(2) { repository.restoreBackup(DecodedBackup(listOf(feed), listOf(incoming), emptyList()), emptyMap()) }
        val stored = database.libraryDao().episode(episodeId)!!
        assertTrue(stored.favorite)
        assertEquals(30_000L, stored.positionMs)
        assertFalse(stored.saved)
        assertNull(stored.playedAt)
        assertTrue(stored.compatibilityJson!!.contains("ios-episode"))
        assertEquals("Publisher", database.libraryDao().feed(feedId)!!.toModel().title)
        assertTrue(database.libraryDao().feed(feedId)!!.compatibilityJson!!.contains("ios-feed"))
    }

    @Test fun importedPublisherMetadataCanBeRestoredAfterClearingCustomizations(): Unit = runBlocking {
        val feed = Feed(feedId, url, "iOS custom", description = "Custom text", customTitle = "iOS custom",
            customDescription = "Custom text", modifiedAt = 100,
            compatibilityJson = """{"id":"ios-feed","title":"Publisher","description":"Publisher description"}""")
        repository.restoreBackup(DecodedBackup(listOf(feed), emptyList(), emptyList()), emptyMap())
        assertEquals("iOS custom", database.libraryDao().feed(feedId)!!.toModel().title)
        repository.editFeed(feedId, null, null, null, url, PlaybackMode.PODCAST)
        val restored = database.libraryDao().feed(feedId)!!.toModel()
        assertEquals("Publisher", restored.title)
        assertEquals("Publisher description", restored.description)
    }

    @Test fun collectionKindsDoNotMixAndInvalidReplacementIsAtomic(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.PODCAST)
        val id = repository.createPlaylist("Collection", PlaybackMode.PODCAST)
        repository.setPlaylistFeeds(id, listOf(feedId))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.setPlaylistItems(id, listOf(episodeId)) } }
        assertEquals(listOf(feedId), database.localContentDao().readFeatures().playlists.single().feedIds)
        repository.setPlaylistFeeds(id, emptyList())
        repository.setPlaylistItems(id, listOf(episodeId))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.setPlaylistFeeds(id, listOf(feedId)) } }
        assertEquals(listOf(episodeId), database.localContentDao().readFeatures().playlists.single().episodeIds)
    }

    @Test fun deletingFeedCleansLocalAndImportedMembersAndExportsOriginalEntryTombstones(): Unit = runBlocking {
        val collections = seedPortableCollections()
        val before = exportSync("before-delete.feedtunebackup")

        repository.deleteFeed(feedId)

        assertNull(database.libraryDao().feed(feedId))
        assertNull(database.libraryDao().episode(episodeId))
        assertCollectionsKeepOnlySurvivingMembers(collections)
        val after = exportSync("after-delete.feedtunebackup")
        assertOriginalEntryTombstones(collections, before, after)
        assertFalse(after.rows("feeds").single { it.getString("id") == "ios-target-feed" }.isNull("deleted_at"))
        assertFalse(after.rows("episodes").single { it.getString("id") == "ios-target-episode" }.isNull("deleted_at"))
        assertEquals(2, after.rows("feeds").count { it.isNull("deleted_at") })
        assertEquals(2, after.rows("episodes").count { it.isNull("deleted_at") })

        // Repeating the delete must not regenerate member IDs or lose surviving collection order.
        repository.deleteFeed(feedId)
        assertCollectionsKeepOnlySurvivingMembers(collections)
        assertOriginalEntryTombstones(collections, before, exportSync("delete-again.feedtunebackup"))
    }

    @Test fun changingModeCleansOldModeCollectionsAndPreservesMatchingModeMembersAndTombstones(): Unit = runBlocking {
        val collections = seedPortableCollections()
        val before = exportSync("before-mode-change.feedtunebackup")
        val episodesBefore = database.libraryDao().allEpisodes().sortedBy { it.id }

        repository.editFeed(feedId, null, null, null, url, PlaybackMode.AUDIOBOOK)

        assertEquals(PlaybackMode.AUDIOBOOK, database.libraryDao().feed(feedId)!!.toModel().mode)
        assertEquals(episodesBefore, database.libraryDao().allEpisodes().sortedBy { it.id })
        assertCollectionsKeepOnlySurvivingMembers(collections)
        val changed = exportSync("after-mode-change.feedtunebackup")
        assertOriginalEntryTombstones(collections, before, changed)
        assertTrue(changed.rows("feeds").all { it.isNull("deleted_at") })
        assertTrue(changed.rows("episodes").all { it.isNull("deleted_at") })
        assertEquals("audiobook", changed.rows("feeds").single { it.getString("id") == "ios-target-feed" }.getString("category"))
        assertEquals("audiobook", changed.rows("episodes").single { it.getString("id") == "ios-target-episode" }.getString("category"))

        val matchingLocal = repository.createPlaylist("Book collection", PlaybackMode.AUDIOBOOK)
        repository.setPlaylistFeeds(matchingLocal, listOf(feedId))
        val matchingImported = LibraryPlaylist("imported-book-chapters", "Imported chapters", PlaybackMode.AUDIOBOOK,
            episodeIds = listOf(episodeId))
        repository.restoreBackup(DecodedBackup(listOf(database.libraryDao().feed(feedId)!!.toModel()),
            listOf(database.libraryDao().episode(episodeId)!!.toModel()), listOf(matchingImported)), emptyMap())
        val matchingBefore = exportSync("matching-mode-before.feedtunebackup")

        // Editing a source without another mode change must leave its new-mode collection members active.
        repository.editFeed(feedId, "Book title", null, null, url, PlaybackMode.AUDIOBOOK)
        assertEquals(listOf(feedId), database.localContentDao().readFeatures().playlists.single { it.id == matchingLocal }.feedIds)
        assertEquals(listOf(episodeId), database.libraryDao().playlist(matchingImported.id)!!.toModel().episodeIds)
        val matchingAfter = exportSync("matching-mode-after.feedtunebackup")
        assertOriginalEntryTombstones(collections, before, matchingAfter)
        val matchingIds = setOf(matchingLocal, matchingImported.id)
        val originalEntries = matchingBefore.rows("playlist_entries").filter { it.getString("playlist_id") in matchingIds }
        val retainedEntries = matchingAfter.rows("playlist_entries").filter { it.getString("playlist_id") in matchingIds }
        assertEquals(2, retainedEntries.size)
        assertEquals(originalEntries.map { it.getString("id") }.toSet(), retainedEntries.map { it.getString("id") }.toSet())
        assertTrue(retainedEntries.all { it.isNull("deleted_at") })
    }

    @Test fun changedTextDoesNotInheritPriorSourceCalibration(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.PODCAST)
        repository.importDocument(episodeId, "first.lrc", "[00:01]First")
        repository.setDocumentOffset(episodeId, 750)
        repository.importDocument(episodeId, "second.lrc", "[00:01]Second")
        assertEquals(0L, database.localContentDao().readFeatures().documents.getValue(episodeId).offsetMs)
        repository.importDocument(episodeId, "first.lrc", "[00:01]First")
        assertEquals(750L, database.localContentDao().readFeatures().documents.getValue(episodeId).offsetMs)
    }

    @Test fun chosenLyricsAndSongMetadataSurviveRefreshAndRejectedSelection(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.MUSIC)
        val selection = cc.feedtune.android.text.LyricsSelection(cc.feedtune.android.text.LyricsProvider.NETEASE, "123",
            "Matched song", "Matched artist", "Album", "https://image.example/match.jpg", 120.0,
            """{"segments":[{"body":"Matched words","startTime":1,"endTime":2}]}""")
        repository.applyLyricsSelection(episodeId, selection)
        repository.refreshFeed(feedId)
        val stored = database.libraryDao().episode(episodeId)!!
        assertEquals("Matched song", stored.title)
        assertEquals("Matched artist", stored.author)
        assertEquals("https://image.example/match.jpg", stored.artworkUrl)
        assertEquals("Matched words", repository.features.value.documents.getValue(episodeId).cues.single().text)
        assertThrows(java.io.IOException::class.java) { runBlocking {
            repository.applyLyricsSelection(episodeId, selection.copy(title = "Bad", transcriptJson = "invalid JSON"))
        } }
        assertEquals(stored, database.libraryDao().episode(episodeId))
        assertEquals("Matched words", repository.features.value.documents.getValue(episodeId).cues.single().text)
    }

    @Test fun repositoryExportAndRestoreRetainCollectionTextAndStatistics(): Unit = runBlocking {
        repository.importFeed(url, PlaybackMode.PODCAST)
        repository.importDocument(episodeId, "notes.lrc", "[00:01]Portable text")
        repository.setDocumentOffset(episodeId, -350)
        repository.setFavorite(episodeId, true)
        repository.recordListening(episodeId, PlaybackMode.PODCAST, 1_700_000_000_000, 10_000)
        val list = repository.createPlaylist("My podcast", PlaybackMode.PODCAST)
        repository.setPlaylistFeeds(list, listOf(feedId))
        val source = repository.exportSnapshot()
        val archive = File(temporary.root.canonicalFile, "roundtrip.feedtunebackup")
        BackupExporter.writeDirectory(source, archive)
        val prepared = BackupPackageReader.validateDirectory(archive)
        val target = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        val restored = RoomLibraryRepository(target, FeedFetcher { _, _ -> error("Restore must not fetch") })
        try {
            restored.restoreBackup(prepared.content, prepared.content.resources.associate { it.path to File(archive, it.path).canonicalPath })
            val exported = restored.exportSnapshot()
            assertEquals(1, exported.library.feeds.size)
            assertTrue(exported.library.episodes.single().favorite)
            assertEquals("Portable text", exported.features.documents.values.single().cues.single().text)
            assertEquals(-350L, exported.features.documents.values.single().offsetMs)
            assertEquals(listOf(feedId), exported.library.playlists.single().feedIds)
            assertEquals(source.features.listening.single().portableId, exported.features.listening.single().portableId)
            assertEquals(source.features.listening.single().deviceId, exported.features.listening.single().deviceId)
        } finally { restored.close() }
    }

    private data class CollectionFixture(
        val localFeedList: String,
        val localEpisodeList: String,
        val importedFeedList: String,
        val importedEpisodeList: String,
        val keptFeeds: List<String>,
        val keptEpisodes: List<String>,
    ) {
        val listIds get() = setOf(localFeedList, localEpisodeList, importedFeedList, importedEpisodeList)
    }

    /** Portable IDs differ from Room IDs; the removed member sits between two survivors in manual order. */
    private suspend fun seedPortableCollections(): CollectionFixture {
        val fixture = SyntheticIosBackup
        val sources = listOf("https://keep-b.example/feed", url, "https://keep-a.example/feed")
        val portableFeeds = listOf("ios-keep-b-feed", "ios-target-feed", "ios-keep-a-feed")
        val portableEpisodes = listOf("ios-keep-b-episode", "ios-target-episode", "ios-keep-a-episode")
        val feedList = "ios-feed-collection"
        val episodeList = "ios-episode-collection"
        val entries = portableFeeds.mapIndexed { order, id ->
            fixture.entry("ios-feed-entry-$order", feedList, episode = null, feed = id, kind = "feed", order = order)
        } + portableEpisodes.mapIndexed { order, id ->
            fixture.entry("ios-episode-entry-$order", episodeList, episode = id, feed = portableFeeds[order], order = order)
        }
        val snapshot = fixture.snapshot(
            feeds = sources.mapIndexed { index, source -> fixture.feed(portableFeeds[index], source) },
            // Repeated GUIDs in different feeds ensure removal is scoped to the affected source.
            episodes = portableEpisodes.mapIndexed { index, id -> fixture.episode(id, portableFeeds[index], "one") },
            playlists = listOf(fixture.playlist(feedList, "feed", "podcast"), fixture.playlist(episodeList, "episode", "podcast")),
            entries = entries,
        )
        val manifest = fixture.manifest(version = 1, snapshot = snapshot, resources = emptyMap())
            .put("feedCustomizations", JSONArray()).put("episodeDetails", JSONArray())
        repository.restoreBackup(IosBackupDecoder.decode(fixture.bytes(manifest)), emptyMap())
        val localFeeds = sources.map(FeedIdentity::feedId)
        val localEpisodes = localFeeds.map { FeedIdentity.episodeId(it, "one") }
        val localFeedList = repository.createPlaylist("Local feeds", PlaybackMode.PODCAST)
        repository.setPlaylistFeeds(localFeedList, localFeeds)
        val localEpisodeList = repository.createPlaylist("Local episodes", PlaybackMode.PODCAST)
        repository.setPlaylistItems(localEpisodeList, localEpisodes)
        return CollectionFixture(localFeedList, localEpisodeList, feedList, episodeList,
            listOf(localFeeds[0], localFeeds[2]), listOf(localEpisodes[0], localEpisodes[2]))
    }

    private suspend fun assertCollectionsKeepOnlySurvivingMembers(expected: CollectionFixture) {
        val local = database.localContentDao().readFeatures().playlists.associateBy { it.id }
        val imported = database.libraryDao().allPlaylists().map { it.toModel() }.associateBy { it.id }
        assertEquals(expected.keptFeeds, local.getValue(expected.localFeedList).feedIds)
        assertTrue(local.getValue(expected.localFeedList).episodeIds.isEmpty())
        assertEquals(expected.keptEpisodes, local.getValue(expected.localEpisodeList).episodeIds)
        assertTrue(local.getValue(expected.localEpisodeList).feedIds.isEmpty())
        assertEquals(expected.keptFeeds, imported.getValue(expected.importedFeedList).feedIds)
        assertTrue(imported.getValue(expected.importedFeedList).episodeIds.isEmpty())
        assertEquals(expected.keptEpisodes, imported.getValue(expected.importedEpisodeList).episodeIds)
        assertTrue(imported.getValue(expected.importedEpisodeList).feedIds.isEmpty())
    }

    private fun assertOriginalEntryTombstones(expected: CollectionFixture, before: JSONObject, after: JSONObject) {
        val oldEntries = before.rows("playlist_entries").filter { it.getString("playlist_id") in expected.listIds }
        assertEquals(12, oldEntries.size)
        val removed = oldEntries.filter {
            if (it.getString("member_kind") == "feed") it.getString("feed_id") == "ios-target-feed"
            else it.getString("episode_id") == "ios-target-episode"
        }
        assertEquals(4, removed.size)
        assertTrue(removed.any { it.getString("id") == "ios-feed-entry-1" })
        assertTrue(removed.any { it.getString("id") == "ios-episode-entry-1" })
        val entries = after.rows("playlist_entries")
        assertEquals(entries.size, entries.map { it.getString("id") }.toSet().size)
        val tombstones = entries.filterNot { it.isNull("deleted_at") }
        assertEquals(removed.map { it.getString("id") }.toSet(), tombstones.map { it.getString("id") }.toSet())
        removed.forEach { original ->
            val tombstone = tombstones.single { it.getString("id") == original.getString("id") }
            for (field in listOf("playlist_id", "member_kind", "episode_id", "added_at", "manual_sort_index")) {
                assertEquals("Removed entry must retain $field", original.opt(field), tombstone.opt(field))
            }
            if (original.getString("member_kind") == "feed" || original.getString("playlist_id") == expected.importedEpisodeList) {
                assertEquals(original.opt("feed_id"), tombstone.opt("feed_id"))
            }
            assertFalse(Instant.parse(tombstone.getString("modified_at")).isBefore(Instant.parse(original.getString("modified_at"))))
        }
        val survivors = oldEntries.filterNot { it in removed }
        assertEquals(8, survivors.size)
        survivors.forEach { original ->
            val active = entries.single { it.getString("id") == original.getString("id") }
            assertTrue(active.isNull("deleted_at"))
        }
        val lists = after.rows("playlists").filter { it.getString("id") in expected.listIds }
        assertEquals(4, lists.size)
        assertTrue(lists.all { it.isNull("deleted_at") })
    }

    private suspend fun exportSync(name: String): JSONObject {
        val directory = File(temporary.root.canonicalFile, name)
        BackupExporter.writeDirectory(repository.exportSnapshot(), directory, BackupExporter.Options(createdAt = 1_800_000_000_000L))
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        return JSONObject(String(Base64.getDecoder().decode(manifest.getString("snapshotData")), Charsets.UTF_8))
    }

    private fun JSONObject.rows(key: String): List<JSONObject> = getJSONArray(key).let { rows ->
        (0 until rows.length()).map(rows::getJSONObject)
    }
}
