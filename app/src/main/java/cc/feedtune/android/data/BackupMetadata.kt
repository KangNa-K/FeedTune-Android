package cc.feedtune.android.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

/** Preserves resource provenance that cannot be losslessly represented by the Android display model. */
@Entity(tableName = "backup_metadata")
internal data class BackupMetadataEntity(@PrimaryKey val key: String, val value: String)

@Dao
internal interface BackupMetadataDao {
    @Query("SELECT * FROM backup_metadata") suspend fun all(): List<BackupMetadataEntity>
    @Query("SELECT value FROM backup_metadata WHERE `key` = :key") suspend fun value(key: String): String?
    @Upsert suspend fun put(value: BackupMetadataEntity)
}
