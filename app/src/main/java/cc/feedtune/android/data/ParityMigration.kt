package cc.feedtune.android.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** v4 preserves all existing rows. Statistics deliberately no longer depend on subscription lifetime. */
internal val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        migrateOrganization(db)
        migratePlatformCatalogue(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS backup_metadata (`key` TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(`key`))")
        listOf("customTitle TEXT", "customDescription TEXT", "customArtworkUrl TEXT",
            "modifiedAt INTEGER NOT NULL DEFAULT 0", "compatibilityJson TEXT").forEach {
            db.execSQL("ALTER TABLE feeds ADD COLUMN $it")
        }
        listOf("saved INTEGER NOT NULL DEFAULT 0", "playedAt INTEGER", "changedAt INTEGER NOT NULL DEFAULT 0",
            "compatibilityJson TEXT", "newEpisodesDismissedAt INTEGER").forEach { db.execSQL("ALTER TABLE episodes ADD COLUMN $it") }
        val collectionFields = listOf("icon TEXT NOT NULL DEFAULT ''", "isVisible INTEGER NOT NULL DEFAULT 1",
            "artworkUrl TEXT", "modifiedAt INTEGER NOT NULL DEFAULT 0", "compatibilityJson TEXT")
        for (table in listOf("playlists", "imported_playlists")) {
            collectionFields.forEach { db.execSQL("ALTER TABLE $table ADD COLUMN $it") }
        }
        db.execSQL("ALTER TABLE playlists ADD COLUMN feedIds TEXT NOT NULL DEFAULT '[]'")
        db.execSQL("ALTER TABLE text_cues ADD COLUMN speaker TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE document_sources ADD COLUMN fingerprint TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE document_sources ADD COLUMN originalContent TEXT")
        db.execSQL("ALTER TABLE document_sources ADD COLUMN originalContentType TEXT")
        db.execSQL("""CREATE TABLE document_offsets_v4 (episodeId TEXT NOT NULL, offsetMs INTEGER NOT NULL,
            sourceKey TEXT NOT NULL DEFAULT '', PRIMARY KEY(episodeId, sourceKey),
            FOREIGN KEY(episodeId) REFERENCES episodes(id) ON DELETE CASCADE)""")
        db.execSQL("INSERT INTO document_offsets_v4 (episodeId, offsetMs, sourceKey) SELECT episodeId, offsetMs, '' FROM document_offsets")
        db.execSQL("DROP TABLE document_offsets")
        db.execSQL("ALTER TABLE document_offsets_v4 RENAME TO document_offsets")
        db.execSQL("""CREATE TABLE listening_records_v4 (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            episodeId TEXT NOT NULL, mode TEXT NOT NULL, startedAt INTEGER NOT NULL, listenedMs INTEGER NOT NULL,
            portableId TEXT NOT NULL DEFAULT '', deviceId TEXT NOT NULL DEFAULT '', sessionId TEXT NOT NULL DEFAULT '',
            feedId TEXT NOT NULL DEFAULT '', feedTitle TEXT NOT NULL DEFAULT '')""")
        db.execSQL("""INSERT INTO listening_records_v4 (id, episodeId, mode, startedAt, listenedMs, portableId, deviceId, sessionId, feedId, feedTitle)
            SELECT r.id, r.episodeId, r.mode, r.startedAt, r.listenedMs, 'android-legacy-' || r.id || '-' || r.startedAt,
                'android-legacy', 'legacy-' || r.startedAt, COALESCE(e.feedId, ''), COALESCE(f.title, '')
            FROM listening_records r LEFT JOIN episodes e ON e.id = r.episodeId LEFT JOIN feeds f ON f.id = e.feedId""")
        db.execSQL("DROP TABLE listening_records")
        db.execSQL("ALTER TABLE listening_records_v4 RENAME TO listening_records")
        db.execSQL("CREATE INDEX index_listening_records_episodeId ON listening_records(episodeId)")
        db.execSQL("CREATE INDEX index_listening_records_startedAt ON listening_records(startedAt)")
    }
}
