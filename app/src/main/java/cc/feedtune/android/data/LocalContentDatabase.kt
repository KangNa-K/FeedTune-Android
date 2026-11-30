package cc.feedtune.android.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import cc.feedtune.android.core.Chapter
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord

@Entity(tableName = "playlists")
internal data class LocalPlaylistEntity(@PrimaryKey val id: String, val title: String, val mode: String, val createdAt: Long,
    @ColumnInfo(defaultValue = "'[]'") val feedIds: String = "[]",
    @ColumnInfo(defaultValue = "''") val icon: String = "",
    @ColumnInfo(defaultValue = "1") val isVisible: Boolean = true,
    val artworkUrl: String? = null,
    @ColumnInfo(defaultValue = "0") val modifiedAt: Long = 0,
    val compatibilityJson: String? = null)

@Entity(tableName = "playlist_items", primaryKeys = ["playlistId", "position"], foreignKeys = [
    ForeignKey(entity = LocalPlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
], indices = [Index(value = ["playlistId", "episodeId"], unique = true), Index("episodeId")])
internal data class PlaylistItemEntity(val playlistId: String, val position: Int, val episodeId: String)

@Entity(tableName = "listening_records", indices = [Index("episodeId"), Index("startedAt")])
internal data class ListeningEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val episodeId: String,
    val mode: String, val startedAt: Long, val listenedMs: Long,
    @ColumnInfo(defaultValue = "''") val portableId: String = "",
    @ColumnInfo(defaultValue = "''") val deviceId: String = "",
    @ColumnInfo(defaultValue = "''") val sessionId: String = "",
    @ColumnInfo(defaultValue = "''") val feedId: String = "",
    @ColumnInfo(defaultValue = "''") val feedTitle: String = "")

/** Explicit provenance: local imports and each publisher resource have separate rows. */
@Entity(tableName = "document_sources", primaryKeys = ["episodeId", "kind"], foreignKeys = [
    ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
])
internal data class DocumentSourceEntity(val episodeId: String, val kind: String, val source: String, val offsetMs: Long = 0, @ColumnInfo(defaultValue = "''") val fingerprint: String = "",
    val originalContent: String? = null, val originalContentType: String? = null)

@Entity(tableName = "text_cues", primaryKeys = ["episodeId", "kind", "position"], foreignKeys = [
    ForeignKey(entity = DocumentSourceEntity::class, parentColumns = ["episodeId", "kind"],
        childColumns = ["episodeId", "kind"], onDelete = ForeignKey.CASCADE),
])
internal data class TextCueEntity(val episodeId: String, val kind: String, val position: Int,
    val text: String, val startMs: Long, val endMs: Long, val translation: String, val romanization: String, @ColumnInfo(defaultValue = "''") val speaker: String = "")

@Entity(tableName = "text_words", primaryKeys = ["episodeId", "kind", "cuePosition", "position"], foreignKeys = [
    ForeignKey(entity = TextCueEntity::class, parentColumns = ["episodeId", "kind", "position"],
        childColumns = ["episodeId", "kind", "cuePosition"], onDelete = ForeignKey.CASCADE),
])
internal data class TextWordEntity(val episodeId: String, val kind: String, val cuePosition: Int,
    val position: Int, val text: String, val startMs: Long, val endMs: Long)

@Entity(tableName = "chapters", primaryKeys = ["episodeId", "kind", "position"], foreignKeys = [
    ForeignKey(entity = DocumentSourceEntity::class, parentColumns = ["episodeId", "kind"],
        childColumns = ["episodeId", "kind"], onDelete = ForeignKey.CASCADE),
])
internal data class ChapterEntity(val episodeId: String, val kind: String, val position: Int,
    val title: String, val startMs: Long, val endMs: Long)

@Entity(tableName = "document_offsets", primaryKeys = ["episodeId", "sourceKey"], foreignKeys = [
    ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
])
internal data class DocumentOffsetEntity(val episodeId: String, val offsetMs: Long, @ColumnInfo(defaultValue = "''") val sourceKey: String = "")

@Entity(tableName = "search_history")
internal data class SearchEntity(@PrimaryKey val query: String, val usedAt: Long)

internal const val IMPORTED_TEXT = "imported_text"
internal const val IMPORTED_CHAPTERS = "imported_chapters"
internal const val PUBLISHER_TEXT = "publisher_text"
internal const val PUBLISHER_CHAPTERS = "publisher_chapters"
internal val LOCAL_CONTENT_TABLES = arrayOf("playlists", "playlist_items", "listening_records", "document_sources",
    "text_cues", "text_words", "chapters", "document_offsets", "search_history")

@Dao
internal interface LocalContentDao {
    @Query("SELECT EXISTS(SELECT 1 FROM text_cues WHERE episodeId = :episodeId)")
    suspend fun hasTextCues(episodeId: String): Boolean
    @Query("SELECT * FROM playlists ORDER BY createdAt, id") suspend fun playlists(): List<LocalPlaylistEntity>
    @Query("SELECT * FROM playlists WHERE id = :id") suspend fun playlist(id: String): LocalPlaylistEntity?
    @Insert suspend fun insertPlaylist(value: LocalPlaylistEntity)
    @Upsert suspend fun updatePlaylist(value: LocalPlaylistEntity)
    @Query("UPDATE playlists SET title = :title WHERE id = :id") suspend fun renamePlaylist(id: String, title: String)
    @Query("DELETE FROM playlists WHERE id = :id") suspend fun deletePlaylist(id: String)
    @Query("SELECT * FROM playlist_items ORDER BY playlistId, position") suspend fun playlistItems(): List<PlaylistItemEntity>
    @Query("DELETE FROM playlist_items WHERE playlistId = :id") suspend fun deletePlaylistItems(id: String)
    @Insert suspend fun insertPlaylistItems(values: List<PlaylistItemEntity>)

    @Query("SELECT * FROM listening_records ORDER BY startedAt DESC, id DESC") suspend fun listening(): List<ListeningEntity>
    @Insert suspend fun insertListening(value: ListeningEntity)
    @Query("SELECT COUNT(*) FROM listening_records WHERE portableId = :id") suspend fun hasListening(id: String): Int
    @Query("DELETE FROM listening_records") suspend fun clearListening()

    @Query("SELECT * FROM document_sources ORDER BY episodeId, kind") suspend fun sources(): List<DocumentSourceEntity>
    @Query("SELECT COUNT(*) FROM text_cues WHERE episodeId = :episodeId")
    suspend fun textCueCount(episodeId: String): Int
    @Query("UPDATE document_sources SET originalContent = :content, originalContentType = 'application/json' WHERE episodeId = :episodeId AND kind = :kind")
    suspend fun attachMusicIdentity(episodeId: String, kind: String, content: String)
    @Query("DELETE FROM document_sources WHERE episodeId = :episodeId AND kind = :kind")
    suspend fun deleteSource(episodeId: String, kind: String)
    @Query("DELETE FROM document_sources WHERE kind IN ('publisher_text', 'publisher_chapters')")
    suspend fun clearPublisherSources()
    @Insert suspend fun insertSource(value: DocumentSourceEntity)
    @Query("SELECT * FROM text_cues ORDER BY episodeId, kind, position") suspend fun cues(): List<TextCueEntity>
    @Insert suspend fun insertCues(values: List<TextCueEntity>)
    @Query("SELECT * FROM text_words ORDER BY episodeId, kind, cuePosition, position") suspend fun words(): List<TextWordEntity>
    @Insert suspend fun insertWords(values: List<TextWordEntity>)
    @Query("SELECT * FROM chapters ORDER BY episodeId, kind, position") suspend fun chapters(): List<ChapterEntity>
    @Insert suspend fun insertChapters(values: List<ChapterEntity>)
    @Query("SELECT * FROM document_offsets") suspend fun offsets(): List<DocumentOffsetEntity>
    @Upsert suspend fun saveOffset(value: DocumentOffsetEntity)
    @Query("DELETE FROM document_offsets WHERE episodeId = :id AND sourceKey = ''") suspend fun deleteLegacyOffset(id: String)

    @Query("SELECT * FROM search_history ORDER BY usedAt DESC, query") suspend fun searches(): List<SearchEntity>
    @Query("SELECT MAX(usedAt) FROM search_history") suspend fun latestSearchTime(): Long?
    @Upsert suspend fun saveSearch(value: SearchEntity)
    @Query("DELETE FROM search_history WHERE query NOT IN (SELECT query FROM search_history ORDER BY usedAt DESC, query LIMIT 50)")
    suspend fun trimSearches()
    @Query("DELETE FROM search_history") suspend fun clearSearches()
}

/** Caller uses a Room transaction so a flow emission never exposes a partly replaced document/list. */
internal suspend fun LocalContentDao.readFeatures(): LocalFeatures {
    val items = playlistItems().groupBy { it.playlistId }
    val playlists = playlists().map { LocalPlaylist(it.id, it.title, PlaybackMode.valueOf(it.mode),
        items[it.id].orEmpty().map { item -> item.episodeId },
        jsonStrings(it.feedIds), it.icon, it.isVisible, it.artworkUrl, it.modifiedAt, it.compatibilityJson) }
    val listening = listening().map { ListeningRecord(it.id, it.episodeId, PlaybackMode.valueOf(it.mode), it.startedAt, it.listenedMs, it.portableId, it.deviceId, it.sessionId, it.feedId, it.feedTitle) }
    val words = words().groupBy { Triple(it.episodeId, it.kind, it.cuePosition) }
    val cues = cues().groupBy { it.episodeId to it.kind }
    val chapters = chapters().groupBy { it.episodeId to it.kind }
    val offsets = offsets().groupBy { it.episodeId }
    val sources = sources().groupBy { it.episodeId }
    val documents = (sources.keys + offsets.keys).associateWith { id ->
        val available = sources[id].orEmpty().associateBy { it.kind }
        val textSource = available[IMPORTED_TEXT] ?: available[PUBLISHER_TEXT]
        val chapterSource = available[IMPORTED_CHAPTERS] ?: available[PUBLISHER_CHAPTERS]
        val text = cues[id to textSource?.kind].orEmpty().map { cue ->
            TextCue(cue.text, cue.startMs, cue.endMs,
                words[Triple(id, cue.kind, cue.position)].orEmpty().map { TimedWord(it.text, it.startMs, it.endMs) },
                cue.translation, cue.romanization, speaker = cue.speaker)
        }
        EpisodeDocument(id, text, chapters[id to chapterSource?.kind].orEmpty().map { Chapter(it.title, it.startMs, it.endMs) },
            offsets[id]?.firstOrNull { it.sourceKey == textSource?.fingerprint }?.offsetMs
                ?: offsets[id]?.firstOrNull { it.sourceKey.isEmpty() }?.offsetMs ?: textSource?.offsetMs ?: 0, textSource?.source ?: chapterSource?.source.orEmpty(),
            textSource?.originalContent, textSource?.originalContentType)
    }
    return LocalFeatures(playlists, listening, documents, searches().map { it.query })
}

internal fun jsonStrings(value: String): List<String> = org.json.JSONArray(value).let { array ->
    (0 until array.length()).map { array.getString(it) }
}
