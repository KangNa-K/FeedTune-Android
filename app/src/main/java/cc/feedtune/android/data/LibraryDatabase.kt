package cc.feedtune.android.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

@Entity(tableName = "imported_playlists")
internal data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val mode: String,
    val feedIds: String,
    val episodeIds: String,
    val sortIndex: Int,
    @ColumnInfo(defaultValue = "''") val icon: String = "",
    @ColumnInfo(defaultValue = "1") val isVisible: Boolean = true,
    val artworkUrl: String? = null,
    @ColumnInfo(defaultValue = "0") val modifiedAt: Long = 0,
    val compatibilityJson: String? = null,
) {
    fun toModel() = LibraryPlaylist(id, name, PlaybackMode.valueOf(mode), strings(feedIds), strings(episodeIds), icon, isVisible, artworkUrl, modifiedAt, compatibilityJson)

    companion object {
        private fun strings(raw: String): List<String> {
            val values = JSONArray(raw)
            return (0 until values.length()).map(values::getString)
        }
        fun from(playlist: LibraryPlaylist, order: Int) = PlaylistEntity(playlist.id, playlist.name, playlist.mode.name,
            JSONArray(playlist.feedIds).toString(), JSONArray(playlist.episodeIds).toString(), order, playlist.icon, playlist.isVisible, playlist.artworkUrl, playlist.modifiedAt, playlist.compatibilityJson)
    }
}

/** Local deletion takes precedence over re-importing an older backup. Explicit RSS addition clears it. */
@Entity(tableName = "import_blocks")
internal data class ImportBlockEntity(@PrimaryKey val feedId: String)

internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS imported_playlists (id TEXT NOT NULL, name TEXT NOT NULL, mode TEXT NOT NULL, feedIds TEXT NOT NULL, episodeIds TEXT NOT NULL, sortIndex INTEGER NOT NULL, PRIMARY KEY(id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS import_blocks (feedId TEXT NOT NULL, PRIMARY KEY(feedId))")
        migrateLocalContent(db)
    }
}

internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE feeds ADD COLUMN nextPage TEXT")
        db.execSQL("ALTER TABLE feeds ADD COLUMN sourceEpisodeCount INTEGER")
        // Old imports have no cursor. Restart once and skip their saved identities.
        db.execSQL("UPDATE feeds SET nextPage = 'bili:restart' WHERE sourceUrl LIKE 'https://space.bilibili.com/%' OR sourceUrl LIKE 'http://space.bilibili.com/%'")
    }
}

@Entity(tableName = "feeds", indices = [Index(value = ["sourceUrl"], unique = true)])
internal data class FeedEntity(
    @PrimaryKey val id: String,
    val sourceUrl: String,
    val title: String,
    val description: String,
    val author: String,
    val artworkUrl: String?,
    val mode: String,
    val refreshedAt: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val nextPage: String? = null,
    val sourceEpisodeCount: Int? = null,
    val customTitle: String? = null,
    val customDescription: String? = null,
    val customArtworkUrl: String? = null,
    @ColumnInfo(defaultValue = "0") val modifiedAt: Long = 0,
    val compatibilityJson: String? = null,
) {
    fun toModel(): Feed = Feed(
        id, sourceUrl, customTitle ?: title, customDescription ?: description, author, customArtworkUrl ?: artworkUrl,
        PlaybackMode.entries.firstOrNull { it.name == mode } ?: PlaybackMode.PODCAST, refreshedAt, nextPage, sourceEpisodeCount, customTitle, customDescription, customArtworkUrl, modifiedAt, compatibilityJson,
    )

    companion object {
        fun from(feed: Feed, etag: String?, lastModified: String?): FeedEntity {
            val original = feed.compatibilityJson?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
            fun publisher(key: String, override: String?, fallback: String): String =
                if (override != null && original?.has(key) == true && !original.isNull(key)) original.optString(key, fallback) else fallback
            return FeedEntity(
                feed.id, feed.sourceUrl, publisher("title", feed.customTitle, feed.title),
                publisher("description", feed.customDescription, feed.description), feed.author,
                if (feed.customArtworkUrl != null) original?.optString("artwork_url")?.takeIf { it.isNotBlank() && it != "null" } else feed.artworkUrl,
                feed.mode.name, feed.refreshedAt, etag, lastModified, feed.nextPage, feed.sourceEpisodeCount,
                feed.customTitle, feed.customDescription, feed.customArtworkUrl, feed.modifiedAt, feed.compatibilityJson,
            )
        }
    }
}

@Entity(
    tableName = "episodes",
    foreignKeys = [ForeignKey(
        entity = FeedEntity::class,
        parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["feedId", "guid"], unique = true)],
)
internal data class EpisodeEntity(
    @PrimaryKey val id: String,
    val feedId: String,
    val guid: String,
    val title: String,
    val audioUrl: String,
    val description: String,
    val author: String,
    val artworkUrl: String?,
    val publishedAt: Long,
    val durationSeconds: Double,
    val favorite: Boolean,
    val positionMs: Long,
    val played: Boolean,
    val localPath: String?,
    val transcriptUrl: String? = null,
    val chaptersUrl: String? = null,
    @ColumnInfo(defaultValue = "0") val saved: Boolean = false,
    val playedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val changedAt: Long = 0,
    val compatibilityJson: String? = null,
    val newEpisodesDismissedAt: Long? = null,
) {
    fun toModel(checkFile: Boolean = false): Episode = Episode(
        id, feedId, guid, title, audioUrl, description, author, artworkUrl, publishedAt,
        durationSeconds, favorite, positionMs, played,
        if (checkFile) DownloadedFiles.readablePath(localPath) else localPath,
        transcriptUrl, chaptersUrl, saved, playedAt, changedAt, compatibilityJson, newEpisodesDismissedAt,
    )

    companion object {
        fun from(episode: Episode): EpisodeEntity = EpisodeEntity(
            episode.id, episode.feedId, episode.guid, episode.title, episode.audioUrl,
            episode.description, episode.author, episode.artworkUrl, episode.publishedAt,
            episode.durationSeconds, episode.favorite, episode.positionMs, episode.played, episode.localPath,
            episode.transcriptUrl, episode.chaptersUrl, episode.saved, episode.playedAt, episode.changedAt, episode.compatibilityJson, episode.newEpisodesDismissedAt,
        )
    }
}

internal data class FeedWithEpisodes(
    @Embedded val feed: FeedEntity,
    @Relation(parentColumn = "id", entityColumn = "feedId") val episodes: List<EpisodeEntity>,
)

internal fun List<FeedWithEpisodes>.toSnapshot(): LibrarySnapshot = LibrarySnapshot(
    feeds = map { it.feed.toModel() },
    episodes = flatMap { it.episodes }.map { it.toModel(checkFile = true) }
        .sortedWith(compareByDescending<Episode> { it.publishedAt }.thenBy { it.id }),
)

@Dao
internal interface LibraryDao {
    @Query("SELECT * FROM imported_playlists ORDER BY sortIndex, id")
    fun observePlaylists(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM imported_playlists ORDER BY sortIndex, id")
    suspend fun allPlaylists(): List<PlaylistEntity>

    @Query("SELECT * FROM imported_playlists WHERE id = :id")
    suspend fun playlist(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlaylist(playlist: PlaylistEntity)

    @Upsert
    suspend fun savePlaylist(playlist: PlaylistEntity)

    @Query("DELETE FROM imported_playlists WHERE id = :id")
    suspend fun deletePlaylist(id: String)

    @Query("SELECT COUNT(*) FROM import_blocks WHERE feedId = :id")
    suspend fun blocked(id: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun block(block: ImportBlockEntity)

    @Query("DELETE FROM import_blocks WHERE feedId = :id")
    suspend fun unblock(id: String)

    @Query("SELECT * FROM feeds WHERE sourceUrl = :url LIMIT 1")
    suspend fun feedByUrl(url: String): FeedEntity?

    @Query("SELECT * FROM feeds")
    suspend fun allFeeds(): List<FeedEntity>

    @Query("SELECT * FROM episodes")
    suspend fun allEpisodes(): List<EpisodeEntity>

    @Query("SELECT * FROM episodes WHERE feedId = :feedId AND guid = :guid LIMIT 1")
    suspend fun episodeByGuid(feedId: String, guid: String): EpisodeEntity?
    @Transaction
    @Query("SELECT * FROM feeds ORDER BY title COLLATE NOCASE, id")
    fun observeLibrary(): Flow<List<FeedWithEpisodes>>

    @Query("SELECT * FROM feeds WHERE id = :id")
    suspend fun feed(id: String): FeedEntity?

    @Query("SELECT * FROM episodes WHERE feedId = :feedId")
    suspend fun episodes(feedId: String): List<EpisodeEntity>

    @Query("SELECT COUNT(*) FROM episodes WHERE feedId = :feedId")
    suspend fun episodeCount(feedId: String): Int

    @Query("SELECT * FROM episodes WHERE id = :id")
    suspend fun episode(id: String): EpisodeEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertFeed(feed: FeedEntity)

    // Never REPLACE a parent row: SQLite REPLACE would cascade-delete its children.
    @Update
    suspend fun updateFeed(feed: FeedEntity)

    @Upsert
    suspend fun upsertEpisodes(episodes: List<EpisodeEntity>)

    @Query("""SELECT * FROM episodes WHERE feedId = :feedId
        AND favorite = 0 AND saved = 0 AND played = 0 AND positionMs = 0 AND playedAt IS NULL AND localPath IS NULL
        AND NOT EXISTS (SELECT 1 FROM playlist_items WHERE episodeId = episodes.id)
        AND NOT EXISTS (SELECT 1 FROM listening_records WHERE episodeId = episodes.id)
        AND NOT EXISTS (SELECT 1 FROM document_sources WHERE episodeId = episodes.id AND kind IN ('imported_text', 'imported_chapters'))
        AND NOT EXISTS (SELECT 1 FROM document_offsets WHERE episodeId = episodes.id)""")
    suspend fun episodesWithoutLocalState(feedId: String): List<EpisodeEntity>

    @Delete
    suspend fun deleteEpisodes(episodes: List<EpisodeEntity>)

    @Query("DELETE FROM feeds WHERE id = :id")
    suspend fun deleteFeed(id: String)

    @Query("UPDATE episodes SET favorite = :favorite, changedAt = :changedAt WHERE id = :id AND favorite != :favorite")
    suspend fun setFavorite(id: String, favorite: Boolean, changedAt: Long = System.currentTimeMillis())

    @Query("UPDATE episodes SET newEpisodesDismissedAt = :dismissedAt WHERE id = :id")
    suspend fun setNewEpisodeDismissed(id: String, dismissedAt: Long?)

    @Query("""UPDATE episodes SET positionMs = :position, durationSeconds = :duration, played = :played, playedAt = CASE WHEN :played THEN COALESCE(playedAt, :changedAt) ELSE NULL END, changedAt = :changedAt
        WHERE id = :id AND (positionMs != :position OR durationSeconds != :duration OR played != :played)""")
    suspend fun saveProgress(id: String, position: Long, duration: Double, played: Boolean, changedAt: Long = System.currentTimeMillis())

    @Query("UPDATE episodes SET localPath = :path WHERE id = :id AND localPath IS NOT :path")
    suspend fun setDownloadedFile(id: String, path: String?)
}

@Database(entities = [FeedEntity::class, EpisodeEntity::class, PlaylistEntity::class, ImportBlockEntity::class,
    LocalPlaylistEntity::class, PlaylistItemEntity::class, ListeningEntity::class, DocumentSourceEntity::class,
    TextCueEntity::class, TextWordEntity::class, ChapterEntity::class, DocumentOffsetEntity::class,
    SearchEntity::class, OrganizationTagEntity::class, OrganizationSmartListEntity::class, BackupMetadataEntity::class,
    PlatformCatalogueEntity::class, PlatformCatalogueEntryEntity::class], version = 4, exportSchema = true)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao
    abstract fun localContentDao(): LocalContentDao
    abstract fun organizationDao(): OrganizationDao
    abstract fun backupMetadataDao(): BackupMetadataDao
    abstract fun platformCatalogueDao(): PlatformCatalogueDao
}
