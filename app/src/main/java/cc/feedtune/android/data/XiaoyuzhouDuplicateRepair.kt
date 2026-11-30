package cc.feedtune.android.data

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Feed
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Repair already-saved page/RSS aliases only inside an explicitly native Xiaoyuzhou channel. */
internal suspend fun repairXiaoyuzhouDuplicates(database: LibraryDatabase, feed: Feed) {
    if (!feed.isNativeXiaoyuzhouChannel()) return
    try {
        database.withTransaction {
            val library = database.libraryDao()
            val storedFeed = library.feed(feed.id)?.toModel() ?: return@withTransaction
            if (storedFeed.sourceUrl != feed.sourceUrl || !storedFeed.isNativeXiaoyuzhouChannel()) return@withTransaction
            val aliases = linkedMapOf<String, String>()
            for (group in xiaoyuzhouDuplicateGroups(library.episodes(feed.id))) {
                val nativeIDs = group.associateWith {
                    xiaoyuzhouEpisodeId(storedFeed, it.guid, it.audioUrl, it.transcriptUrl)
                }
                val ids = nativeIDs.values.filterNotNull().toSet()
                if (ids.size != 1) continue
                // A rejected/conflicting native identity must not be treated as an unknown RSS alias.
                if (nativeIDs.any { (row, id) ->
                        id == null && hasXiaoyuzhouEpisodeEvidence(row.guid, row.audioUrl, row.transcriptUrl)
                    }) continue
                if (group.size > 2 && nativeIDs.values.count { it == null } > 1) continue
                val eid = ids.single()
                val canonical = group.filter { nativeIDs[it] != null }.minWithOrNull(
                    compareBy<EpisodeEntity> { if (it.guid == eid) 0 else 1 }.thenBy { it.id },
                ) ?: continue
                val ordered = listOf(canonical) + group.filter { it.id != canonical.id }.sortedBy { it.id }
                library.upsertEpisodes(listOf(mergeXiaoyuzhouDuplicateState(ordered)))
                ordered.drop(1).forEach { aliases[it.id] = canonical.id }
            }
            if (aliases.isEmpty()) return@withTransaction

            val local = database.localContentDao()
            for ((playlistID, items) in local.playlistItems().groupBy { it.playlistId }) {
                if (items.none { it.episodeId in aliases }) continue
                val remapped = items.map { aliases[it.episodeId] ?: it.episodeId }.distinct()
                local.deletePlaylistItems(playlistID)
                local.insertPlaylistItems(remapped.mapIndexed { index, id -> PlaylistItemEntity(playlistID, index, id) })
            }
            for (playlist in library.allPlaylists()) {
                val remapped = remapXiaoyuzhouIDs(playlist.episodeIds, aliases)
                if (remapped != playlist.episodeIds) library.savePlaylist(playlist.copy(episodeIds = remapped))
            }
            val organization = database.organizationDao()
            val tagAliases = aliases.mapKeys { "episode:${it.key}" }.mapValues { "episode:${it.value}" }
            val tags = organization.tags().mapNotNull { tag ->
                val remapped = remapXiaoyuzhouIDs(tag.itemIDs, tagAliases)
                if (remapped == tag.itemIDs) null else tag.copy(itemIDs = remapped)
            }
            if (tags.isNotEmpty()) organization.saveTags(tags)
            // Smart-list rules reference feed IDs, not episode IDs. Their rules and tombstones stay intact.
            val sql = database.openHelper.writableDatabase
            for ((alias, canonical) in aliases) {
                sql.execSQL("UPDATE listening_records SET episodeId = ? WHERE episodeId = ?", arrayOf(canonical, alias))
                moveXiaoyuzhouDocuments(sql, canonical, alias)
                sql.execSQL("DELETE FROM episodes WHERE id = ? AND feedId = ?", arrayOf(alias, feed.id))
            }
        }
    } catch (_: JSONException) {
        // The transaction has rolled back. Corrupt reference JSON must not block library startup.
    }
}

private fun Feed.isNativeXiaoyuzhouChannel(): Boolean =
    XiaoyuzhouIdentity.pageId(sourceUrl, "podcast") != null ||
        XiaoyuzhouIdentity.pageId(sourceUrl, "episode") != null

private fun mergeXiaoyuzhouDuplicateState(rows: List<EpisodeEntity>): EpisodeEntity {
    val canonical = rows.first()
    val progressOrder = compareBy<EpisodeEntity> { it.changedAt }.thenBy { it.positionMs }
        .thenBy { it.played }.thenBy { it.playedAt ?: 0 }
    val progress = rows.filter {
        it.changedAt > 0 && (it.positionMs > 0 || it.played || it.playedAt != null)
    }.maxWithOrNull(progressOrder) ?: rows.maxWithOrNull(
        compareBy<EpisodeEntity> { it.positionMs }.thenBy { it.played }.thenBy { it.playedAt ?: 0 },
    )!!
    fun firstText(value: (EpisodeEntity) -> String?): String? = rows.firstNotNullOfOrNull { value(it)?.takeIf(String::isNotBlank) }
    return canonical.copy(
        description = rows.filter { it.description.isNotBlank() }.maxByOrNull { it.description.length }?.description
            ?: canonical.description,
        author = firstText { it.author }.orEmpty(),
        artworkUrl = firstText { it.artworkUrl },
        favorite = rows.any { it.favorite },
        saved = rows.any { it.saved },
        positionMs = progress.positionMs,
        played = progress.played,
        playedAt = if (progress.played) progress.playedAt ?: rows.mapNotNull { it.playedAt }.maxOrNull() else null,
        changedAt = rows.maxOf { it.changedAt },
        localPath = rows.firstNotNullOfOrNull { DownloadedFiles.readablePath(it.localPath) } ?: firstText { it.localPath },
        transcriptUrl = firstText { it.transcriptUrl },
        chaptersUrl = firstText { it.chaptersUrl },
        compatibilityJson = mergeXiaoyuzhouCompatibility(rows.mapNotNull { it.compatibilityJson?.takeIf(String::isNotBlank) }),
        newEpisodesDismissedAt = rows.mapNotNull { it.newEpisodesDismissedAt }.maxOrNull(),
    )
}

/** Preserve canonical values and fill absent fields, including unknown nested backup metadata. */
private fun mergeXiaoyuzhouCompatibility(values: List<String>): String? {
    val first = values.firstOrNull() ?: return null
    if (values.size == 1) return first
    val result = runCatching { JSONObject(first) }.getOrNull() ?: return first
    fun fill(target: JSONObject, other: JSONObject) {
        for (key in other.keys()) {
            val old = target.opt(key)
            val extra = other.opt(key)
            if (!target.has(key) || target.isNull(key)) target.put(key, extra)
            else if (old is JSONObject && extra is JSONObject) fill(old, extra)
        }
    }
    for (value in values.drop(1)) runCatching { JSONObject(value) }.getOrNull()?.let { fill(result, it) }
    return result.toString()
}

/** Rewrite exact IDs only; malformed membership JSON aborts the transaction instead of losing references. */
private fun remapXiaoyuzhouIDs(raw: String, aliases: Map<String, String>): String {
    val input = JSONArray(raw)
    val ids = (0 until input.length()).map { input.getString(it) }
    if (ids.none { it in aliases }) return raw
    return JSONArray(ids.map { aliases[it] ?: it }.distinct()).toString()
}

private fun moveXiaoyuzhouDocuments(sql: SupportSQLiteDatabase, canonical: String, alias: String) {
    fun sources(id: String): Map<String, Pair<String, String>> = sql.query(
        "SELECT kind, source, fingerprint FROM document_sources WHERE episodeId = ?", arrayOf(id),
    ).use { cursor ->
        buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1) to cursor.getString(2)) }
    }
    val before = sources(canonical)
    val incoming = sources(alias)
    fun copyKind(table: String, columns: String, kind: String) {
        sql.execSQL(
            "INSERT INTO $table (episodeId, $columns) SELECT ?, $columns FROM $table WHERE episodeId = ? AND kind = ?",
            arrayOf(canonical, alias, kind),
        )
    }
    for (kind in incoming.keys - before.keys) {
        copyKind("document_sources", "kind, source, offsetMs, fingerprint, originalContent, originalContentType", kind)
        copyKind("text_cues", "kind, position, text, startMs, endMs, translation, romanization, speaker", kind)
        copyKind("text_words", "kind, cuePosition, position, text, startMs, endMs", kind)
        copyKind("chapters", "kind, position, title, startMs, endMs", kind)
    }
    // Fingerprinted offsets cannot affect a different retained document. Canonical wins key collisions.
    sql.execSQL(
        """INSERT OR IGNORE INTO document_offsets (episodeId, offsetMs, sourceKey)
            SELECT ?, offsetMs, sourceKey FROM document_offsets WHERE episodeId = ? AND sourceKey != ''""",
        arrayOf(canonical, alias),
    )
    val oldText = before[IMPORTED_TEXT] ?: before[PUBLISHER_TEXT]
    val aliasText = incoming[IMPORTED_TEXT] ?: incoming[PUBLISHER_TEXT]
    // Do not apply an alias document's legacy/global offset to a different canonical document.
    val legacyKey = when {
        oldText == null || oldText == aliasText -> ""
        aliasText != null && aliasText.second.isNotBlank() -> aliasText.second
        else -> null
    }
    if (legacyKey != null) sql.execSQL(
        """INSERT OR IGNORE INTO document_offsets (episodeId, offsetMs, sourceKey)
            SELECT ?, offsetMs, ? FROM document_offsets WHERE episodeId = ? AND sourceKey = ''""",
        arrayOf(canonical, legacyKey, alias),
    )
}
