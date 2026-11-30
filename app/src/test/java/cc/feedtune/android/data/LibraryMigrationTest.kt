package cc.feedtune.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryMigrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var databaseName: String
    private var database: LibraryDatabase? = null
    private lateinit var legacyFeeds: List<FeedEntity>
    private lateinit var legacyEpisodes: List<EpisodeEntity>

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        databaseName = "library-v1-migration-${UUID.randomUUID()}.db"
        val downloaded = temporary.newFile("v1-offline.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        legacyFeeds = listOf(PlaybackMode.PODCAST, PlaybackMode.MUSIC).mapIndexed { index, mode ->
            val source = "https://v1-$index.example/feed.xml"
            FeedEntity.from(Feed(
                FeedIdentity.feedId(source), source, "v1 订阅 $index", "原说明 $index", "原作者 $index",
                "https://cdn.example/cover-$index.jpg", mode, 123_456L + index,
            ), "\"v1-etag-$index\"", "Tue, 14 Nov 2023 22:13:20 GMT")
        }
        legacyEpisodes = legacyFeeds.mapIndexed { index, feed -> EpisodeEntity.from(Episode(
            id = FeedIdentity.episodeId(feed.id, "same-guid"), feedId = feed.id, guid = "same-guid",
            title = "v1 单集 $index", audioUrl = "https://cdn.example/v1-$index.mp3",
            description = "单集说明 $index", author = "单集作者 $index", artworkUrl = feed.artworkUrl,
            publishedAt = 100_000L + index, durationSeconds = 100.0,
            favorite = index == 0, positionMs = if (index == 0) 98_000L else 10_000L,
            played = index == 0, localPath = if (index == 0) downloaded.canonicalPath else null,
        )) }
    }

    @After fun tearDown() {
        database?.close()
        if (::databaseName.isInitialized) context.deleteDatabase(databaseName)
    }

    @Test fun opensActualVersionOneSchemaAndPreservesFeedEpisodeAndPlaybackStateAcrossReopen() = runBlocking {
        createVersionOneDatabase()
        var migrated = openWithMigration()
        assertLegacyRows(migrated)
        val snapshot = migrated.libraryDao().observeLibrary().first().toSnapshot()
        assertEquals(legacyFeeds.map { it.toModel() }.toSet(), snapshot.feeds.toSet())
        assertEquals(legacyEpisodes.map { it.toModel() }.toSet(), snapshot.episodes.toSet())
        assertEquals(setOf(98_000L, 10_000L), snapshot.episodes.map { it.positionMs }.toSet())
        assertTrue(snapshot.episodes.single { it.feedId == legacyFeeds[0].id }.favorite)
        assertTrue(snapshot.episodes.single { it.feedId == legacyFeeds[0].id }.played)
        assertFalse(snapshot.episodes.single { it.feedId == legacyFeeds[1].id }.favorite)
        assertFalse(snapshot.episodes.single { it.feedId == legacyFeeds[1].id }.played)
        legacyEpisodes.forEach {
            assertNull(migrated.libraryDao().episode(it.id)!!.transcriptUrl)
            assertNull(migrated.libraryDao().episode(it.id)!!.chaptersUrl)
        }
        assertVersionThreeAndForeignKeys(migrated)

        migrated.close()
        database = null
        migrated = openWithMigration()
        assertLegacyRows(migrated)
        assertVersionThreeAndForeignKeys(migrated)
    }

    @Test fun migratedDatabaseSupportsImportedPlaylistsBlocksAndEveryNewLocalContentTable() = runBlocking {
        createVersionOneDatabase()
        val migrated = openWithMigration()
        val library = migrated.libraryDao()
        val local = migrated.localContentDao()
        val episodeId = legacyEpisodes[0].id
        val feedId = legacyFeeds[0].id
        assertTrue(library.observePlaylists().first().isEmpty())
        assertEquals(0, library.blocked(feedId))
        withContext(Dispatchers.IO) {
            // These names are deliberate: silently omitting a new table must fail this test.
            listOf("playlists", "playlist_items", "listening_records", "document_sources", "text_cues",
                "text_words", "chapters", "document_offsets", "search_history").forEach { table ->
                migrated.openHelper.readableDatabase.query("SELECT COUNT(*) FROM `$table`").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(0L, cursor.getLong(0))
                }
            }
        }
        val imported = LibraryPlaylist("migrated-import", "导入歌单", PlaybackMode.PODCAST,
            listOf(feedId), listOf(episodeId))
        library.insertPlaylist(PlaylistEntity.from(imported, 0))
        assertEquals(imported, library.playlist(imported.id)!!.toModel())
        assertEquals(listOf(imported), library.observePlaylists().first().map { it.toModel() })
        library.block(ImportBlockEntity(feedId))
        assertEquals(1, library.blocked(feedId))
        library.unblock(feedId)
        assertEquals(0, library.blocked(feedId))

        val playlist = LocalPlaylistEntity("migrated-local", "本地歌单", PlaybackMode.PODCAST.name, 1_000)
        val item = PlaylistItemEntity(playlist.id, 0, episodeId)
        val source = DocumentSourceEntity(episodeId, IMPORTED_TEXT, "synthetic-transcript.txt", 250)
        val cue = TextCueEntity(episodeId, source.kind, 0, "测试逐字稿", 0, 1_000, "translation", "romanization")
        val word = TextWordEntity(episodeId, source.kind, 0, 0, "测试", 0, 500)
        val chapter = ChapterEntity(episodeId, source.kind, 0, "第一章", 0, 1_000)
        val offset = DocumentOffsetEntity(episodeId, 750)
        val search = SearchEntity("迁移测试", 2_000)
        local.insertPlaylist(playlist)
        local.insertPlaylistItems(listOf(item))
        local.insertListening(ListeningEntity(episodeId = episodeId, mode = PlaybackMode.PODCAST.name,
            startedAt = 1_000, listenedMs = 5_000))
        local.insertSource(source)
        local.insertCues(listOf(cue))
        local.insertWords(listOf(word))
        local.insertChapters(listOf(chapter))
        local.saveOffset(offset)
        local.saveSearch(search)

        assertEquals(listOf(playlist), local.playlists())
        assertEquals(listOf(item), local.playlistItems())
        val listening = local.listening().single()
        assertTrue(listening.id > 0)
        assertEquals(ListeningEntity(listening.id, episodeId, PlaybackMode.PODCAST.name, 1_000, 5_000), listening)
        assertEquals(listOf(source), local.sources())
        assertEquals(listOf(cue), local.cues())
        assertEquals(listOf(word), local.words())
        assertEquals(listOf(chapter), local.chapters())
        assertEquals(listOf(offset), local.offsets())
        assertEquals(listOf(search), local.searches())
        assertLegacyRows(migrated)

        val withDocuments = legacyEpisodes[0].copy(
            transcriptUrl = "https://cdn.example/transcript.vtt", chaptersUrl = "https://cdn.example/chapters.json",
        )
        library.upsertEpisodes(listOf(withDocuments))
        assertEquals(withDocuments, library.episode(episodeId))
        assertVersionThreeAndForeignKeys(migrated)
    }

    @Test fun versionThreeKeepsExistingHistoryAndCalibrationAndRemovesOnlyHistoryCascade(): Unit = runBlocking {
        val relative = "schemas/cc.feedtune.android.data.LibraryDatabase/3.json"
        val file = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, relative), File(it, "app/$relative")) }.first { it.isFile }
        val schema = JSONObject(file.readText()).getJSONObject("database")
        val episode = legacyEpisodes.first()
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { old ->
            old.setForeignKeyConstraintsEnabled(true)
            val entities = schema.getJSONArray("entities")
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: org.json.JSONArray()
                for (position in 0 until indices.length()) old.execSQL(indices.getJSONObject(position).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (index in 0 until setup.length()) old.execSQL(setup.getString(index))
            legacyFeeds.forEach { insertVersionOneFeed(old, it) }
            legacyEpisodes.forEach { insertVersionOneEpisode(old, it) }
            old.execSQL("INSERT INTO listening_records (id, episodeId, mode, startedAt, listenedMs) VALUES (7, ?, ?, 1000, 5000)",
                arrayOf(episode.id, PlaybackMode.PODCAST.name))
            old.execSQL("INSERT INTO document_sources (episodeId, kind, source, offsetMs) VALUES (?, 'imported_text', 'local:kept.lrc', 0)", arrayOf(episode.id))
            old.execSQL("INSERT INTO text_cues (episodeId, kind, position, text, startMs, endMs, translation, romanization) VALUES (?, 'imported_text', 0, 'Kept text', 1000, 2000, '', '')", arrayOf(episode.id))
            old.execSQL("INSERT INTO document_offsets (episodeId, offsetMs) VALUES (?, 650)", arrayOf(episode.id))
            old.version = 3
        }
        val migrated = openWithMigration()
        val local = migrated.localContentDao()
        assertEquals(650L, local.readFeatures().documents.getValue(episode.id).offsetMs)
        val record = local.listening().single()
        assertEquals(7L, record.id)
        assertEquals(legacyFeeds.first().id, record.feedId)
        assertEquals(legacyFeeds.first().title, record.feedTitle)
        assertTrue(record.portableId.isNotBlank())
        migrated.libraryDao().deleteFeed(legacyFeeds.first().id)
        assertEquals(record, local.listening().single())
        assertTrue(local.cues().isEmpty())
        assertTrue(local.offsets().isEmpty())
        assertVersionThreeAndForeignKeys(migrated)
    }

    private fun createVersionOneDatabase() {
        // Read only the checked-in Room schema, never a personal library or backup.
        val schema = JSONObject(versionOneSchemaFile().readText()).getJSONObject("database")
        assertEquals(1, schema.getInt("version"))
        val entities = schema.getJSONArray("entities")
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { old ->
            old.setForeignKeyConstraintsEnabled(true)
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.getJSONArray("indices")
                for (position in 0 until indices.length()) {
                    old.execSQL(indices.getJSONObject(position).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setupQueries = schema.getJSONArray("setupQueries")
            for (index in 0 until setupQueries.length()) old.execSQL(setupQueries.getString(index))
            legacyFeeds.forEach { insertVersionOneFeed(old, it) }
            legacyEpisodes.forEach { insertVersionOneEpisode(old, it) }
            old.version = schema.getInt("version")
            assertEquals(1, old.version)
            old.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(schema.getString("identityHash"), cursor.getString(0))
            }
            old.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name IN ('imported_playlists', 'import_blocks')", null).use {
                assertEquals(0, it.count)
            }
            old.rawQuery("PRAGMA table_info(episodes)", null).use { cursor ->
                val names = mutableSetOf<String>()
                while (cursor.moveToNext()) names += cursor.getString(cursor.getColumnIndexOrThrow("name"))
                assertFalse("transcriptUrl" in names)
                assertFalse("chaptersUrl" in names)
            }
        }
    }

    private fun openWithMigration(): LibraryDatabase = Room.databaseBuilder(
        context, LibraryDatabase::class.java, databaseName,
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build().also { database = it }

    private suspend fun assertLegacyRows(migrated: LibraryDatabase) {
        val dao = migrated.libraryDao()
        assertEquals(legacyFeeds.sortedBy { it.id }, dao.allFeeds().sortedBy { it.id })
        assertEquals(legacyEpisodes.sortedBy { it.id }, dao.allEpisodes().sortedBy { it.id })
    }

    private suspend fun assertVersionThreeAndForeignKeys(migrated: LibraryDatabase) = withContext(Dispatchers.IO) {
        val sqlite = migrated.openHelper.readableDatabase
        assertEquals(4, sqlite.version)
        sqlite.query("PRAGMA foreign_keys").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }
        sqlite.query("PRAGMA foreign_key_check").use { cursor -> assertFalse(cursor.moveToFirst()) }
    }

    private fun versionOneSchemaFile(): File {
        val relative = "schemas/cc.feedtune.android.data.LibraryDatabase/1.json"
        return generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, relative), File(it, "app/$relative")) }
            .firstOrNull { it.isFile }
            ?: error("Cannot locate the checked-in Room v1 schema: $relative")
    }

    private fun insertVersionOneFeed(sqlite: SQLiteDatabase, feed: FeedEntity) {
        sqlite.execSQL("""INSERT INTO feeds
            (id, sourceUrl, title, description, author, artworkUrl, mode, refreshedAt, etag, lastModified)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", arrayOf<Any?>(
            feed.id, feed.sourceUrl, feed.title, feed.description, feed.author, feed.artworkUrl,
            feed.mode, feed.refreshedAt, feed.etag, feed.lastModified,
        ))
    }

    private fun insertVersionOneEpisode(sqlite: SQLiteDatabase, episode: EpisodeEntity) {
        // Do not use the current entity's new transcript/chapter columns to construct v1.
        sqlite.execSQL("""INSERT INTO episodes
            (id, feedId, guid, title, audioUrl, description, author, artworkUrl, publishedAt,
             durationSeconds, favorite, positionMs, played, localPath)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", arrayOf<Any?>(
            episode.id, episode.feedId, episode.guid, episode.title, episode.audioUrl, episode.description,
            episode.author, episode.artworkUrl, episode.publishedAt, episode.durationSeconds,
            if (episode.favorite) 1 else 0, episode.positionMs, if (episode.played) 1 else 0, episode.localPath,
        ))
    }
}
