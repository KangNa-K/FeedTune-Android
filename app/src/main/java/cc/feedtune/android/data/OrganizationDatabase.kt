package cc.feedtune.android.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase

/** No content FKs: orphan associations and tombstones must survive deletion and backup round trips. */
@Entity(tableName = "organization_tags")
internal data class OrganizationTagEntity(
    @PrimaryKey val id: String,
    val name: String,
    val modeRaw: String,
    val itemIDs: String,
    val isPinned: Boolean,
    val modifiedAt: Double,
    val deletedAt: Double?,
)

@Entity(tableName = "organization_smart_lists")
internal data class OrganizationSmartListEntity(
    @PrimaryKey val id: String,
    val name: String,
    val modeRaw: String,
    val rules: String,
    val modifiedAt: Double,
    val deletedAt: Double?,
)

@Dao
internal interface OrganizationDao {
    @Query("SELECT * FROM organization_tags ORDER BY id") suspend fun tags(): List<OrganizationTagEntity>
    @Query("SELECT * FROM organization_smart_lists ORDER BY id") suspend fun smartLists(): List<OrganizationSmartListEntity>
    @Upsert suspend fun saveTags(values: List<OrganizationTagEntity>)
    @Upsert suspend fun saveSmartLists(values: List<OrganizationSmartListEntity>)
}

/** Call from the owning MIGRATION_3_4; register both entities and organizationDao() in LibraryDatabase. */
internal fun migrateOrganization(db: SupportSQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS organization_tags (id TEXT NOT NULL, name TEXT NOT NULL, modeRaw TEXT NOT NULL, itemIDs TEXT NOT NULL, isPinned INTEGER NOT NULL, modifiedAt REAL NOT NULL, deletedAt REAL, PRIMARY KEY(id))")
    db.execSQL("CREATE TABLE IF NOT EXISTS organization_smart_lists (id TEXT NOT NULL, name TEXT NOT NULL, modeRaw TEXT NOT NULL, rules TEXT NOT NULL, modifiedAt REAL NOT NULL, deletedAt REAL, PRIMARY KEY(id))")
}
