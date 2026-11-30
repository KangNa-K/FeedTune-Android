package cc.feedtune.android.data

import android.content.Context
import android.net.Uri
import androidx.room.Room
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.backup.BackupRestoreResult
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.backup.IosBackupDecoder
import cc.feedtune.android.backup.SyntheticIosBackup
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BackupRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var database: LibraryDatabase
    private lateinit var dao: LibraryDao
    private lateinit var fetcher: FakeFetcher
    private lateinit var repository: RoomLibraryRepository
    private lateinit var assetDirectory: File

    @Before fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        dao = database.libraryDao()
        fetcher = FakeFetcher()
        assetDirectory = temporary.newFolder("restored_resources")
        repository = RoomLibraryRepository(database, fetcher, importAssetDirectory = assetDirectory) { 500L }
    }

    @After fun tearDown() {
        if (::repository.isInitialized) repository.close()
    }

    @Test fun newRowsKeepFeedAndPlaylistIdentityAndMapEpisodeMembersInOrder() = runBlocking {
        val podcast = feed("podcast")
        val music = feed("music", PlaybackMode.MUSIC)
        val first = episode(podcast, "shared-guid", "backup-podcast-one").copy(
            favorite = true, positionMs = 98_000, played = true,
        )
        val second = episode(podcast, "second-guid", "backup-podcast-two")
        val song = episode(music, "shared-guid", "backup-music-one")
        val orphan = first.copy(id = "orphan", feedId = "missing-feed")
        val firstId = FeedIdentity.episodeId(podcast.id, first.guid)
        val secondId = FeedIdentity.episodeId(podcast.id, second.guid)
        val songId = FeedIdentity.episodeId(music.id, song.guid)
        val artwork = audioFile("cover.bin")
        val download = audioFile("episode.mp3")
        val mixedMembers = LibraryPlaylist(
            "playlist-podcast", "手动顺序", PlaybackMode.PODCAST,
            feedIds = listOf(podcast.id, music.id, podcast.id, "missing-feed"),
            episodeIds = listOf(second.id, first.id, second.id, song.id, orphan.id, "missing-episode"),
        )
        val musicList = LibraryPlaylist(
            "playlist-music", "音乐", PlaybackMode.MUSIC,
            feedIds = listOf(music.id, podcast.id), episodeIds = listOf(song.id, first.id),
        )
        val content = DecodedBackup(
            feeds = listOf(podcast, music), episodes = listOf(first, second, song, orphan),
            playlists = listOf(mixedMembers, musicList),
            episodeDownloads = mapOf(first.id to "resources/Downloads/one.mp3"),
            feedArtwork = mapOf(podcast.id to "resources/PlaylistArtwork/cover.bin"),
        )

        assertEquals(BackupRestoreResult(2, 3, 2, 0), repository.restoreBackup(content, mapOf(
            "resources/Downloads/one.mp3" to download.absolutePath,
            "resources/PlaylistArtwork/cover.bin" to artwork.absolutePath,
        )))

        val restoredPodcast = dao.feed(podcast.id)!!.toModel()
        assertEquals(podcast, restoredPodcast.copy(artworkUrl = podcast.artworkUrl, customArtworkUrl = podcast.customArtworkUrl))
        val artworkUri = Uri.parse(requireNotNull(restoredPodcast.artworkUrl))
        assertEquals("file", artworkUri.scheme)
        val restoredArtwork = File(requireNotNull(artworkUri.path)).canonicalFile
        assertEquals(artwork.canonicalFile, restoredArtwork)
        assertTrue(restoredArtwork.isFile)
        assertEquals(music, dao.feed(music.id)!!.toModel())
        assertEquals(first.copy(id = firstId, localPath = download.canonicalPath), dao.episode(firstId)!!.toModel())
        assertEquals(second.copy(id = secondId), dao.episode(secondId)!!.toModel())
        assertEquals(song.copy(id = songId), dao.episode(songId)!!.toModel())
        assertNotEquals(firstId, songId)
        assertNull(dao.episode(first.id))
        assertNull(dao.episode(orphan.id))
        val expectedLists = listOf(
            mixedMembers.copy(feedIds = listOf(podcast.id), episodeIds = listOf(secondId, firstId)),
            musicList.copy(feedIds = listOf(music.id), episodeIds = listOf(songId)),
        )
        assertEquals(expectedLists, dao.observePlaylists().first().map { it.toModel() })
        val snapshot = awaitSnapshot { it.feeds.size == 2 && it.episodes.size == 3 && it.playlists == expectedLists }
        assertEquals(setOf(firstId, secondId, songId), snapshot.episodes.map { it.id }.toSet())
        assertEquals(download.canonicalPath, snapshot.episodes.single { it.id == firstId }.localPath)
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun sourceUrlAndGuidAliasesMapToExistingAndroidRowsWithoutReplacingThem() = runBlocking {
        val incomingFeed = feed("aliases")
        val localFeed = incomingFeed.copy(id = "legacy-android-feed", title = "Android 订阅标题")
        val incoming = episode(incomingFeed, "one", "backup-episode-one")
        val existing = incoming.copy(
            id = "legacy-android-episode", feedId = localFeed.id, title = "Android 单集标题",
            favorite = true, positionMs = 67_000, played = true,
        )
        val added = episode(incomingFeed, "two", "backup-episode-two")
        val list = LibraryPlaylist("aliases-list", "映射成员", PlaybackMode.PODCAST,
            listOf(incomingFeed.id), listOf(added.id, incoming.id))
        val savedFeed = FeedEntity.from(localFeed, "android-etag", "android-last-modified")
        dao.insertFeed(savedFeed)
        dao.upsertEpisodes(listOf(EpisodeEntity.from(existing)))

        val result = repository.restoreBackup(DecodedBackup(
            listOf(incomingFeed), listOf(incoming, added), listOf(list),
        ), emptyMap())

        val addedId = FeedIdentity.episodeId(localFeed.id, added.guid)
        assertEquals(BackupRestoreResult(0, 1, 1, 0), result)
        assertEquals(listOf(savedFeed), dao.allFeeds())
        assertEquals(existing, dao.episode(existing.id)!!.toModel())
        assertEquals(added.copy(id = addedId, feedId = localFeed.id), dao.episode(addedId)!!.toModel())
        assertNull(dao.episode(FeedIdentity.episodeId(incomingFeed.id, incoming.guid)))
        assertNull(dao.feed(incomingFeed.id))
        assertEquals(list.copy(feedIds = listOf(localFeed.id), episodeIds = listOf(addedId, existing.id)),
            dao.playlist(list.id)!!.toModel())
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun restoredCustomCoverSurvivesCleanupAndIsRemovedAfterItsFeedIsDeleted() = runBlocking {
        val feed = feed("custom-cover")
        val cover = File(assetDirectory, "cover.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val unused = File(assetDirectory, "unused.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val outside = audioFile("outside.jpg")
        val path = "resources/PlaylistArtwork/cover.jpg"
        repository.restoreBackup(DecodedBackup(listOf(feed), emptyList(), emptyList(),
            feedArtwork = mapOf(feed.id to path)), mapOf(path to cover.absolutePath))

        repository.removeUnusedBackupAssets(listOf(cover, unused, outside))

        assertEquals(Uri.fromFile(cover.canonicalFile).toString(), dao.feed(feed.id)!!.customArtworkUrl)
        assertTrue("The successful-import cleanup must keep the restored custom cover", cover.isFile)
        assertFalse(unused.exists())
        assertTrue("Cleanup must stay inside restored_resources", outside.isFile)
        repository.deleteFeed(feed.id)
        assertFalse("Deleting the last reference must release the custom cover", cover.exists())
    }

    @Test fun deletingFeedKeepsRestoredCoverStillUsedByALocalPlaylist() = runBlocking {
        val feed = feed("shared-cover")
        val cover = File(assetDirectory, "shared.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val path = "resources/PlaylistArtwork/shared.jpg"
        repository.restoreBackup(DecodedBackup(listOf(feed), emptyList(), emptyList(),
            feedArtwork = mapOf(feed.id to path)), mapOf(path to cover.absolutePath))
        database.localContentDao().insertPlaylist(LocalPlaylistEntity("local", "Local", PlaybackMode.PODCAST.name,
            100, artworkUrl = Uri.fromFile(cover).toString()))

        repository.deleteFeed(feed.id)

        assertTrue(cover.isFile)
        repository.deletePlaylist("local")
        repository.removeUnusedBackupAssets(listOf(cover))
        assertFalse(cover.exists())
    }

    @Test fun deletingPlaylistBlocksRepeatedOldBackupWithoutResurrectingItsMembers() = runBlocking {
        val feed = feed("deleted-playlist")
        val episode = episode(feed, "one", "backup-one")
        val playlist = LibraryPlaylist("deleted-list", "Old list", PlaybackMode.PODCAST,
            episodeIds = listOf(episode.id))
        val backup = DecodedBackup(listOf(feed), listOf(episode), listOf(playlist))
        repository.restoreBackup(backup, emptyMap())
        repository.deletePlaylist(playlist.id)

        repeat(2) {
            assertEquals(BackupRestoreResult(0, 0, 0, 0), repository.restoreBackup(backup, emptyMap()))
            assertNull(dao.playlist(playlist.id))
            assertNull(database.localContentDao().playlist(playlist.id))
        }
        val exported = exportSync("deleted-playlist.feedtunebackup")
        val row = exported.getJSONArray("playlists").getJSONObject(0)
        assertEquals(playlist.id, row.getString("id"))
        assertFalse(row.isNull("deleted_at"))
        assertEquals(1, exported.getJSONArray("playlist_entries").length())
    }

    @Test fun restorePreservesAnExistingLocalPlaylistAndItsDeletionAfterward() = runBlocking {
        val id = repository.createPlaylist("Android edit", PlaybackMode.MUSIC)
        val backup = DecodedBackup(emptyList(), emptyList(),
            listOf(LibraryPlaylist(id, "Older title", PlaybackMode.MUSIC)))

        assertEquals(0, repository.restoreBackup(backup, emptyMap()).playlistsAdded)
        assertNull(dao.playlist(id))
        assertEquals("Android edit", database.localContentDao().playlist(id)!!.title)
        repository.deletePlaylist(id)
        assertEquals(0, repository.restoreBackup(backup, emptyMap()).playlistsAdded)
        assertNull(dao.playlist(id))
        assertNull(database.localContentDao().playlist(id))
    }

    @Test fun incomingPlaylistTombstonesNeverDeleteActiveAndroidLists() = runBlocking {
        val active = LibraryPlaylist("active", "Android title", PlaybackMode.PODCAST)
        repository.restoreBackup(DecodedBackup(emptyList(), emptyList(), listOf(active)), emptyMap())
        val removed = cc.feedtune.android.backup.BackupDeletedRecords.playlist(active, 600)
        val additional = LibraryPlaylist("additional", "Additional", PlaybackMode.PODCAST)
        val backup = DecodedBackup(emptyList(), emptyList(), listOf(additional), deletedRecordsJson = removed)

        assertEquals(1, repository.restoreBackup(backup, emptyMap()).playlistsAdded)
        assertEquals(active, dao.playlist(active.id)!!.toModel())
        assertEquals(additional, dao.playlist(additional.id)!!.toModel())
        assertEquals(0, repository.restoreBackup(backup, emptyMap()).playlistsAdded)
        assertEquals(active, dao.playlist(active.id)!!.toModel())
    }

    @Test fun repeatedRestoreIsIdempotentAndPreservesAndroidTitlesFavoritesProgressAndPlaylist() = runBlocking {
        val feed = feed("repeat")
        val first = episode(feed, "one", "backup-one")
        val second = episode(feed, "two", "backup-two").copy(favorite = true, positionMs = 98_000, played = true)
        val playlist = LibraryPlaylist("repeat-list", "原歌单", PlaybackMode.PODCAST,
            listOf(feed.id), listOf(second.id, first.id))
        val backup = DecodedBackup(listOf(feed), listOf(first, second), listOf(playlist))
        assertEquals(BackupRestoreResult(1, 2, 1, 0), repository.restoreBackup(backup, emptyMap()))
        val firstId = FeedIdentity.episodeId(feed.id, first.guid)
        val secondId = FeedIdentity.episodeId(feed.id, second.guid)
        dao.updateFeed(dao.feed(feed.id)!!.copy(title = "Android 修改的订阅名", mode = PlaybackMode.AUDIOBOOK.name))
        dao.upsertEpisodes(listOf(dao.episode(firstId)!!.copy(title = "Android 修改的单集名")))
        repository.setFavorite(firstId, true)
        repository.saveProgress(firstId, 98_000, 100_000)
        repository.setFavorite(secondId, false)
        repository.saveProgress(secondId, 10_000, 100_000)
        val savedFeeds = dao.allFeeds()
        val savedEpisodes = dao.allEpisodes().sortedBy { it.id }
        val savedPlaylists = dao.observePlaylists().first()
        val olderBackup = backup.copy(
            feeds = listOf(feed.copy(title = "备份订阅名")),
            playlists = listOf(playlist.copy(name = "备份重命名", feedIds = emptyList(), episodeIds = emptyList())),
        )

        repeat(2) {
            assertEquals(BackupRestoreResult(0, 0, 0, 0), repository.restoreBackup(olderBackup, emptyMap()))
            assertEquals(savedFeeds, dao.allFeeds())
            assertEquals(savedEpisodes, dao.allEpisodes().sortedBy { it.id })
            assertEquals(savedPlaylists, dao.observePlaylists().first())
        }
        val snapshot = awaitSnapshot {
            it.feeds.singleOrNull()?.title == "Android 修改的订阅名" &&
                it.episodes.singleOrNull { row -> row.id == firstId }?.favorite == true &&
                it.episodes.singleOrNull { row -> row.id == secondId }?.positionMs == 10_000L
        }
        assertTrue(snapshot.episodes.single { it.id == firstId }.played)
        assertFalse(snapshot.episodes.single { it.id == secondId }.favorite)
        assertFalse(snapshot.episodes.single { it.id == secondId }.played)
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun restoresMissingOfflineFilesButKeepsReadableAndroidDownloadsAndAllOtherColumns() = runBlocking {
        val feed = feed("downloads")
        val deletedFile = audioFile("deleted.mp3")
        assertTrue(deletedFile.delete())
        val readable = audioFile("android-download.mp3")
        val incoming = listOf("null", "missing", "readable").map { episode(feed, it, "backup-$it") }
        val local = incoming.mapIndexed { index, episode -> episode.copy(
            id = FeedIdentity.episodeId(feed.id, episode.guid), title = "Android ${episode.guid}",
            favorite = true, positionMs = 42_000, played = true,
            localPath = listOf(null, deletedFile.absolutePath, readable.canonicalPath)[index],
        ) }
        dao.insertFeed(FeedEntity.from(feed, null, null))
        dao.upsertEpisodes(local.map { EpisodeEntity.from(it) })
        val replacements = incoming.associate { it.id to audioFile("restored-${it.guid}.mp3") }
        val backup = DecodedBackup(listOf(feed), incoming, emptyList(),
            episodeDownloads = incoming.associate { it.id to "resources/Downloads/${it.guid}.mp3" })
        val resources = incoming.associate {
            "resources/Downloads/${it.guid}.mp3" to replacements.getValue(it.id).absolutePath
        }

        repeat(2) {
            assertEquals(BackupRestoreResult(0, 0, 0, 0), repository.restoreBackup(backup, resources))
            local.forEachIndexed { index, episode ->
                val path = if (index == 2) readable.canonicalPath else replacements.getValue(incoming[index].id).canonicalPath
                assertEquals(episode.copy(localPath = path), dao.episode(episode.id)!!.toModel())
            }
        }
        assertEquals(3, awaitSnapshot { it.episodes.size == 3 && it.episodes.all { row -> row.localPath != null } }.episodes.size)
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun deleteBlocksOldBackupUntilExplicitRssImportClearsTheBlock() = runBlocking {
        val feed = feed("deleted")
        val first = episode(feed, "one", "backup-one")
        val second = episode(feed, "two", "backup-two")
        val playlist = LibraryPlaylist("deleted-list", "已删来源", PlaybackMode.PODCAST,
            listOf(feed.id), listOf(first.id, second.id))
        val backup = DecodedBackup(listOf(feed), listOf(first, second), listOf(playlist))
        repository.restoreBackup(backup, emptyMap())
        repository.deleteFeed(feed.id)
        assertEquals(1, dao.blocked(feed.id))

        repeat(2) {
            assertEquals(BackupRestoreResult(0, 0, 0, 1), repository.restoreBackup(backup, emptyMap()))
            assertTrue(dao.allFeeds().isEmpty())
            assertTrue(dao.allEpisodes().isEmpty())
            assertEquals(1, dao.blocked(feed.id))
        }
        val deletedSnapshot = awaitSnapshot { it.feeds.isEmpty() && it.episodes.isEmpty() && it.playlists.size == 1 }
        val removedMembers = deletedSnapshot.playlists.single()
        assertEquals(playlist.id, removedMembers.id)
        assertEquals(playlist.name, removedMembers.name)
        assertEquals(playlist.mode, removedMembers.mode)
        assertTrue(removedMembers.feedIds.isEmpty())
        assertTrue(removedMembers.episodeIds.isEmpty())
        assertTrue(removedMembers.modifiedAt >= playlist.modifiedAt)
        assertTrue(fetcher.requests.isEmpty())

        fetcher.next = FeedResponse.Content(ParsedFeed("显式 RSS 导入", episodes = listOf(
            ParsedEpisode(first.guid, "RSS 单集标题", first.audioUrl, durationSeconds = 100.0),
        )), FeedValidators())
        val imported = repository.importFeed(feed.sourceUrl, PlaybackMode.PODCAST)
        assertFalse(imported.alreadyExists)
        assertEquals(0, dao.blocked(feed.id))
        assertEquals(BackupRestoreResult(0, 1, 0, 0), repository.restoreBackup(backup, emptyMap()))
        assertEquals("显式 RSS 导入", dao.feed(feed.id)!!.title)
        assertEquals("RSS 单集标题", dao.episode(FeedIdentity.episodeId(feed.id, first.guid))!!.title)
        assertEquals(2, dao.episodeCount(feed.id))
        val restored = awaitSnapshot {
            it.feeds.singleOrNull()?.title == "显式 RSS 导入" && it.episodes.size == 2 &&
                it.playlists.singleOrNull()?.let { list -> list.feedIds.isEmpty() && list.episodeIds.isEmpty() } == true
        }
        // Explicitly resubscribing revives the source, not the collection members removed on this device.
        assertEquals(playlist.id, restored.playlists.single().id)
        assertEquals(playlist.name, restored.playlists.single().name)
        assertEquals(playlist.mode, restored.playlists.single().mode)
        assertTrue(dao.playlist(playlist.id)!!.toModel().feedIds.isEmpty())
        assertTrue(dao.playlist(playlist.id)!!.toModel().episodeIds.isEmpty())
        assertEquals(listOf(feed.sourceUrl), fetcher.requests)
    }

    @Test fun explicitRssReimportRevivesOriginalIosPortableIdsWithoutExportingActiveTombstones(): Unit = runBlocking {
        val fixture = SyntheticIosBackup
        val source = "https://revived.example/feed.xml"
        val portableFeed = "ios-original-feed"
        val portableEpisode = "ios-original-episode"
        val missingEpisode = "ios-not-yet-refetched-episode"
        val snapshot = fixture.snapshot(
            feeds = listOf(fixture.feed(portableFeed, source)),
            episodes = listOf(fixture.episode(portableEpisode, portableFeed, "one"),
                fixture.episode(missingEpisode, portableFeed, "two")),
        )
        val original = fixture.manifest(version = 1, snapshot = snapshot, resources = emptyMap())
            .put("feedCustomizations", org.json.JSONArray()).put("episodeDetails", org.json.JSONArray())
        val decoded = IosBackupDecoder.decode(fixture.bytes(original))
        val localFeedId = FeedIdentity.feedId(source)
        val localEpisodeId = FeedIdentity.episodeId(localFeedId, "one")
        assertNotEquals(portableFeed, localFeedId)
        assertNotEquals(portableEpisode, localEpisodeId)
        assertEquals(BackupRestoreResult(1, 2, 0, 0), repository.restoreBackup(decoded, emptyMap()))

        repository.deleteFeed(localFeedId)
        val deleted = exportSync("deleted-ios-identities.feedtunebackup")
        assertEquals(portableFeed, deleted.getJSONArray("feeds").getJSONObject(0).getString("id"))
        assertFalse(deleted.getJSONArray("feeds").getJSONObject(0).isNull("deleted_at"))
        val deletedEpisodes = deleted.getJSONArray("episodes")
        assertEquals(setOf(portableEpisode, missingEpisode), (0 until deletedEpisodes.length())
            .map { deletedEpisodes.getJSONObject(it).getString("id") }.toSet())
        assertTrue((0 until deletedEpisodes.length()).all { !deletedEpisodes.getJSONObject(it).isNull("deleted_at") })

        // A blocked old backup must not resurrect anything; only an explicit subscription can do so.
        assertEquals(BackupRestoreResult(0, 0, 0, 1), repository.restoreBackup(decoded, emptyMap()))
        fetcher.next = FeedResponse.Content(ParsedFeed("Refetched publisher", episodes = listOf(
            ParsedEpisode("one", "Fresh episode", "https://cdn.example/new-one.mp3", durationSeconds = 120.0),
        )), FeedValidators())
        assertFalse(repository.importFeed(source, PlaybackMode.PODCAST).alreadyExists)
        assertEquals(0, dao.blocked(localFeedId))
        assertEquals("Fresh episode", dao.episode(localEpisodeId)!!.title)

        repeat(2) { index ->
            val name = "revived-ios-identities-$index.feedtunebackup"
            val exported = exportSync(name)
            val feedRow = exported.getJSONArray("feeds").getJSONObject(0)
            assertEquals(1, exported.getJSONArray("feeds").length())
            assertEquals(portableFeed, feedRow.getString("id"))
            assertEquals(source, feedRow.getString("feed_url"))
            assertEquals("Refetched publisher", feedRow.getString("title"))
            assertTrue(feedRow.isNull("deleted_at"))
            val rows = exported.getJSONArray("episodes")
            assertEquals(2, rows.length())
            val byId = (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("id") }
            assertEquals(setOf(portableEpisode, missingEpisode), byId.keys)
            val active = byId.getValue(portableEpisode)
            assertEquals(portableFeed, active.getString("feed_id"))
            assertEquals("one", active.getString("identity"))
            assertEquals("Fresh episode", active.getString("title"))
            assertTrue(active.isNull("deleted_at"))
            assertFalse(byId.getValue(missingEpisode).isNull("deleted_at"))

            val validated = BackupPackageReader.validateDirectory(File(temporary.root.canonicalFile, name)).content
            assertEquals(listOf(localFeedId), validated.feeds.map { it.id })
            assertEquals(listOf(localEpisodeId), validated.episodes.map { it.id })
        }
        assertEquals(listOf(source), fetcher.requests)
    }

    @Test fun deletingFeedMatchedBySourceUrlAlsoBlocksItsOlderBackupIdentity() = runBlocking {
        val incomingFeed = feed("deleted-alias")
        val localFeed = incomingFeed.copy(id = "legacy-android-feed")
        val incomingEpisode = episode(incomingFeed, "one", "backup-alias-episode")
        val backup = DecodedBackup(listOf(incomingFeed), listOf(incomingEpisode), emptyList())
        dao.insertFeed(FeedEntity.from(localFeed, null, null))
        assertEquals(BackupRestoreResult(0, 1, 0, 0), repository.restoreBackup(backup, emptyMap()))
        assertEquals(localFeed.id, dao.allEpisodes().single().feedId)

        repository.deleteFeed(localFeed.id)

        // The previous URL match must not lose the deletion when the incoming ID differs.
        assertEquals(BackupRestoreResult(0, 0, 0, 1), repository.restoreBackup(backup, emptyMap()))
        assertTrue(dao.allFeeds().isEmpty())
        assertTrue(dao.allEpisodes().isEmpty())
        assertTrue(fetcher.requests.isEmpty())
    }

    @Test fun invalidOfflinePathRollsBackEarlierFeedEpisodeAndDownloadWrites() = runBlocking {
        val existingFeed = feed("rollback-existing")
        val old = episode(existingFeed, "existing", "unused-backup-id").copy(
            id = FeedIdentity.episodeId(existingFeed.id, "existing"), favorite = true, positionMs = 28_000,
        )
        val existingList = LibraryPlaylist("existing-list", "Android 歌单", PlaybackMode.PODCAST,
            listOf(existingFeed.id), listOf(old.id))
        val blockedId = feed("unrelated-deleted").id
        dao.insertFeed(FeedEntity.from(existingFeed, "kept-etag", "kept-last-modified"))
        dao.upsertEpisodes(listOf(EpisodeEntity.from(old)))
        dao.insertPlaylist(PlaylistEntity.from(existingList, 7))
        dao.block(ImportBlockEntity(blockedId))
        val newFeed = feed("rollback-new")
        val patch = old.copy(id = "backup-patch", title = "备份标题", favorite = false, positionMs = 0)
        val inserted = episode(newFeed, "inserted-first", "backup-inserted")
        val invalid = episode(newFeed, "invalid-last", "backup-invalid")
        val backup = DecodedBackup(
            listOf(newFeed, existingFeed), listOf(patch, inserted, invalid),
            listOf(existingList.copy(name = "不应替换"), existingList.copy(id = "new-list")),
            episodeDownloads = mapOf(patch.id to "patch", inserted.id to "inserted", invalid.id to "invalid"),
        )
        val valid = audioFile("valid.mp3")
        val missing = File(temporary.root, "never-created.mp3")
        val empty = temporary.newFile("empty.mp3")
        val directory = temporary.newFolder("not-a-file")
        val feedsBefore = dao.allFeeds()
        val episodesBefore = dao.allEpisodes()
        val playlistsBefore = dao.observePlaylists().first()

        listOf("relative.mp3", missing.absolutePath, empty.absolutePath, directory.absolutePath).forEach { invalidPath ->
            assertThrows(IOException::class.java) {
                runBlocking { repository.restoreBackup(backup, mapOf(
                    "patch" to valid.absolutePath, "inserted" to valid.absolutePath, "invalid" to invalidPath,
                )) }
            }
            assertEquals(feedsBefore, dao.allFeeds())
            assertEquals(episodesBefore, dao.allEpisodes())
            assertEquals(playlistsBefore, dao.observePlaylists().first())
            assertNull(dao.feed(newFeed.id))
            assertNull(dao.episode(FeedIdentity.episodeId(newFeed.id, inserted.guid)))
            assertNull(dao.playlist("new-list"))
            assertNull(dao.episode(old.id)!!.localPath)
            assertEquals(1, dao.blocked(blockedId))
            assertTrue(valid.isFile)
        }
        assertTrue(fetcher.requests.isEmpty())
    }

    private fun feed(name: String, mode: PlaybackMode = PlaybackMode.PODCAST): Feed {
        val source = "https://$name.example/feed.xml"
        return Feed(FeedIdentity.feedId(source), source, "备份 $name", mode = mode, refreshedAt = 100)
    }

    private fun episode(feed: Feed, guid: String, backupId: String): Episode = Episode(
        backupId, feed.id, guid, "备份单集 $guid", "https://cdn.example/$guid.mp3", durationSeconds = 100.0,
    )

    private fun audioFile(name: String): File = temporary.newFile(name).apply { writeBytes(byteArrayOf(1, 2, 3)) }

    private suspend fun exportSync(name: String): JSONObject {
        val directory = File(temporary.root.canonicalFile, name)
        BackupExporter.writeDirectory(repository.exportSnapshot(), directory, BackupExporter.Options(createdAt = 1_800_000_000_000L))
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        return JSONObject(String(Base64.getDecoder().decode(manifest.getString("snapshotData")), Charsets.UTF_8))
    }

    private suspend fun awaitSnapshot(predicate: (LibrarySnapshot) -> Boolean): LibrarySnapshot =
        withTimeout(10_000) { repository.library.first(predicate) }

    private class FakeFetcher : FeedFetcher {
        var next: FeedResponse? = null
        val requests = mutableListOf<String>()

        override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse {
            requests += sourceUrl
            return checkNotNull(next) { "Backup restore must not fetch RSS" }
        }
    }
}
