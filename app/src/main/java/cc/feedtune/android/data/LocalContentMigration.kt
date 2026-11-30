package cc.feedtune.android.data

import androidx.sqlite.db.SupportSQLiteDatabase

/** Additive v1 → v2 statements; existing subscription, progress and download rows stay intact. */
internal fun migrateLocalContent(db: SupportSQLiteDatabase) {
    db.execSQL("ALTER TABLE episodes ADD COLUMN transcriptUrl TEXT")
    db.execSQL("ALTER TABLE episodes ADD COLUMN chaptersUrl TEXT")
    db.execSQL("CREATE TABLE IF NOT EXISTS playlists (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, mode TEXT NOT NULL, createdAt INTEGER NOT NULL)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS playlist_items (playlistId TEXT NOT NULL, position INTEGER NOT NULL, episodeId TEXT NOT NULL,
        PRIMARY KEY(playlistId, position), FOREIGN KEY(playlistId) REFERENCES playlists(id) ON DELETE CASCADE,
        FOREIGN KEY(episodeId) REFERENCES episodes(id) ON DELETE CASCADE)""")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_playlist_items_playlistId_episodeId ON playlist_items(playlistId, episodeId)")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_playlist_items_episodeId ON playlist_items(episodeId)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS listening_records (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, episodeId TEXT NOT NULL,
        mode TEXT NOT NULL, startedAt INTEGER NOT NULL, listenedMs INTEGER NOT NULL,
        FOREIGN KEY(episodeId) REFERENCES episodes(id) ON DELETE CASCADE)""")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_listening_records_episodeId ON listening_records(episodeId)")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_listening_records_startedAt ON listening_records(startedAt)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS document_sources (episodeId TEXT NOT NULL, kind TEXT NOT NULL, source TEXT NOT NULL,
        offsetMs INTEGER NOT NULL, PRIMARY KEY(episodeId, kind), FOREIGN KEY(episodeId) REFERENCES episodes(id) ON DELETE CASCADE)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS text_cues (episodeId TEXT NOT NULL, kind TEXT NOT NULL, position INTEGER NOT NULL,
        text TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, translation TEXT NOT NULL, romanization TEXT NOT NULL,
        PRIMARY KEY(episodeId, kind, position), FOREIGN KEY(episodeId, kind) REFERENCES document_sources(episodeId, kind) ON DELETE CASCADE)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS text_words (episodeId TEXT NOT NULL, kind TEXT NOT NULL, cuePosition INTEGER NOT NULL,
        position INTEGER NOT NULL, text TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL,
        PRIMARY KEY(episodeId, kind, cuePosition, position),
        FOREIGN KEY(episodeId, kind, cuePosition) REFERENCES text_cues(episodeId, kind, position) ON DELETE CASCADE)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS chapters (episodeId TEXT NOT NULL, kind TEXT NOT NULL, position INTEGER NOT NULL,
        title TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, PRIMARY KEY(episodeId, kind, position),
        FOREIGN KEY(episodeId, kind) REFERENCES document_sources(episodeId, kind) ON DELETE CASCADE)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS document_offsets (episodeId TEXT NOT NULL PRIMARY KEY, offsetMs INTEGER NOT NULL,
        FOREIGN KEY(episodeId) REFERENCES episodes(id) ON DELETE CASCADE)""")
    db.execSQL("CREATE TABLE IF NOT EXISTS search_history (query TEXT NOT NULL PRIMARY KEY, usedAt INTEGER NOT NULL)")
}
