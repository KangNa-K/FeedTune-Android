package cc.feedtune.android.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import kotlinx.coroutines.flow.Flow

/** Metadata-only cache. Paid audio stays null; library rows use a separate account-resolved locator. */
@Entity(
    tableName = "platform_catalogues",
    foreignKeys = [ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE)],
)
internal data class PlatformCatalogueEntity(
    @PrimaryKey val feedId: String,
    val podcastId: String,
    val title: String,
    val description: String,
    val author: String,
    val artworkUrl: String?,
    val declaredEpisodeCount: Int?,
    val cachedAt: Long,
)

@Entity(
    tableName = "platform_catalogue_entries",
    primaryKeys = ["feedId", "episodeId"],
    foreignKeys = [ForeignKey(entity = PlatformCatalogueEntity::class, parentColumns = ["feedId"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["feedId", "sortIndex"])],
)
internal data class PlatformCatalogueEntryEntity(
    val feedId: String,
    val episodeId: String,
    val sortIndex: Int,
    val title: String,
    val description: String,
    val artworkUrl: String?,
    val publishedAt: Long?,
    val durationSeconds: Double?,
    val isPaid: Boolean,
    val audioUrl: String?,
    val transcriptLocator: String,
) {
    fun toModel(): XiaoyuzhouCatalogueEntry {
        require(XiaoyuzhouIdentity.isId(episodeId))
        return XiaoyuzhouCatalogueEntry(episodeId, title, description, artworkUrl, publishedAt, durationSeconds,
            isPaid, if (isPaid) null else audioUrl, transcriptLocator)
    }

    companion object {
        fun from(feedId: String, position: Int, entry: XiaoyuzhouCatalogueEntry): PlatformCatalogueEntryEntity {
            require(XiaoyuzhouIdentity.isId(entry.id))
            return PlatformCatalogueEntryEntity(feedId, entry.id, position, entry.title, entry.description, entry.artworkUrl,
                entry.publishedAt, entry.durationSeconds, entry.isPaid, if (entry.isPaid) null else entry.audioUrl, entry.transcriptLocator)
        }
    }
}

internal data class PlatformCatalogueWithEntries(
    @Embedded val catalogue: PlatformCatalogueEntity,
    @Relation(parentColumn = "feedId", entityColumn = "feedId") val entries: List<PlatformCatalogueEntryEntity>,
) {
    fun toModel(): XiaoyuzhouCatalogue {
        require(XiaoyuzhouIdentity.isId(catalogue.podcastId))
        return XiaoyuzhouCatalogue(catalogue.podcastId, catalogue.title, catalogue.description, catalogue.author,
            catalogue.artworkUrl, catalogue.declaredEpisodeCount,
            entries.sortedWith(compareBy<PlatformCatalogueEntryEntity> { it.sortIndex }.thenBy { it.episodeId }).map { it.toModel() })
    }
}

@Dao
internal abstract class PlatformCatalogueDao {
    @Transaction
    @Query("SELECT * FROM platform_catalogues WHERE feedId = :feedId")
    abstract fun observe(feedId: String): Flow<PlatformCatalogueWithEntries?>

    @Transaction
    @Query("SELECT * FROM platform_catalogues WHERE feedId = :feedId")
    abstract suspend fun cached(feedId: String): PlatformCatalogueWithEntries?

    @Upsert
    abstract suspend fun upsertCatalogue(catalogue: PlatformCatalogueEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntries(entries: List<PlatformCatalogueEntryEntity>)

    @Query("DELETE FROM platform_catalogue_entries WHERE feedId = :feedId")
    abstract suspend fun deleteEntries(feedId: String)

    @Query("DELETE FROM platform_catalogues WHERE feedId = :feedId")
    abstract suspend fun delete(feedId: String)

    /** Complete-page replacement is atomic; a failed/aborted refresh preserves the previous cache. */
    @Transaction
    open suspend fun replace(catalogue: PlatformCatalogueEntity, entries: List<PlatformCatalogueEntryEntity>) {
        require(entries.all { it.feedId == catalogue.feedId && (!it.isPaid || it.audioUrl == null) })
        upsertCatalogue(catalogue)
        deleteEntries(catalogue.feedId)
        if (entries.isNotEmpty()) insertEntries(entries)
    }
}

/** Invoke from the main owner's non-destructive Room migration; register both entities and the DAO. */
internal fun migratePlatformCatalogue(db: SupportSQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS platform_catalogues (
        feedId TEXT NOT NULL, podcastId TEXT NOT NULL, title TEXT NOT NULL, description TEXT NOT NULL,
        author TEXT NOT NULL, artworkUrl TEXT, declaredEpisodeCount INTEGER, cachedAt INTEGER NOT NULL,
        PRIMARY KEY(feedId), FOREIGN KEY(feedId) REFERENCES feeds(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS platform_catalogue_entries (
        feedId TEXT NOT NULL, episodeId TEXT NOT NULL, sortIndex INTEGER NOT NULL, title TEXT NOT NULL,
        description TEXT NOT NULL, artworkUrl TEXT, publishedAt INTEGER, durationSeconds REAL,
        isPaid INTEGER NOT NULL, audioUrl TEXT, transcriptLocator TEXT NOT NULL,
        PRIMARY KEY(feedId, episodeId), FOREIGN KEY(feedId) REFERENCES platform_catalogues(feedId) ON UPDATE NO ACTION ON DELETE CASCADE)""")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_platform_catalogue_entries_feedId_sortIndex ON platform_catalogue_entries(feedId, sortIndex)")
}
