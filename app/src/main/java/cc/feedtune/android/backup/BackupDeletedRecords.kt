package cc.feedtune.android.backup

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Pure JSON tombstone helpers. JSON rows use the exact Sync DTO keys from the iOS v3 snapshot. */
object BackupDeletedRecords {
    private val arrays = listOf("feeds", "episodes", "playlists", "playlist_entries")

    /** Creates feed and child-episode tombstones before the repository removes their rows. */
    fun feed(feedModel: Feed, episodes: List<Episode>, now: Long): String {
        val at = BackupCompatibility.iso(now)
        val feedId = BackupCompatibility.read(feedModel.compatibilityJson).text("id") ?: feedModel.id
        val feedRow = BackupCompatibility.dto(feedModel.compatibilityJson).apply {
            put("id", feedId)
            put("source_url", text("source_url") ?: feedId)
            put("feed_url", feedModel.sourceUrl)
            put("source_kind", text("source_kind") ?: "rss")
            put("original_source_url", text("original_source_url") ?: feedModel.sourceUrl)
            put("title", text("title") ?: feedModel.title)
            put("description", text("description") ?: feedModel.description)
            put("author", text("author") ?: feedModel.author)
            put("category", mode(feedModel.mode))
            put("changed_at", at)
            put("deleted_at", at)
        }
        val episodeRows = JSONArray()
        episodes.filter { it.feedId == feedModel.id }.forEach { episode ->
            val row = BackupCompatibility.dto(episode.compatibilityJson)
            val id = row.text("id") ?: episode.id
            row.put("id", id).put("feed_id", row.text("feed_id") ?: feedId)
                .put("identity", row.text("identity") ?: episode.guid)
                .put("feed_title", row.text("feed_title") ?: feedModel.title)
                .put("category", row.text("category") ?: mode(feedModel.mode))
                .put("title", row.text("title") ?: episode.title)
                .put("description", row.text("description") ?: episode.description)
                .put("is_favorite", row.flag("is_favorite") || episode.favorite)
                .put("is_saved", row.flag("is_saved") || episode.saved)
                .put("playback_position", row.number("playback_position", episode.positionMs / 1000.0))
                .put("changed_at", at).put("deleted_at", at)
            episodeRows.put(row)
        }
        return bundle(feeds = JSONArray().put(feedRow), episodes = episodeRows)
    }

    fun playlist(playlist: LocalPlaylist, now: Long): String = playlist(
        LibraryPlaylist(playlist.id, playlist.title, playlist.mode, playlist.feedIds, playlist.episodeIds,
            playlist.icon, playlist.isVisible, playlist.artworkUrl, playlist.modifiedAt, playlist.compatibilityJson), now)

    /** Creates a playlist tombstone and tombstones for every known member row. */
    fun playlist(playlist: LibraryPlaylist, now: Long): String {
        val at = BackupCompatibility.iso(now)
        val raw = BackupCompatibility.read(playlist.compatibilityJson)
        val row = BackupCompatibility.dto(playlist.compatibilityJson)
        val kind = listKind(playlist)
        val listId = row.text("id") ?: playlist.id
        val changed = normalizedDate(row.value("modified_at")) ?: playlist.modifiedAt.takeIf { it > 0 }?.let(BackupCompatibility::iso) ?: at
        row.put("id", listId).put("mode", mode(playlist.mode)).put("member_kind", kind)
            .put("name", row.text("name") ?: playlist.name).put("icon", row.text("icon") ?: playlist.icon)
            .put("is_visible", row.value("is_visible")?.let { row.flag("is_visible") } ?: playlist.isVisible)
            .put("created_at", normalizedDate(row.value("created_at")) ?: changed)
            .put("modified_at", at).put("manual_sort_index", row.integer("manual_sort_index", 0))
            .put("deleted_at", at)

        val entryRows = JSONArray()
        val entries = BackupCompatibility.extra(raw).array("entries").objects()
        val kinds = (listOf(kind) + listOf("feed", "episode").filter { type ->
            if (type == "feed") playlist.feedIds.isNotEmpty() else playlist.episodeIds.isNotEmpty()
        }).distinct()
        for (memberKind in kinds) {
            val targets = if (memberKind == "feed") playlist.feedIds else playlist.episodeIds
            val seen = hashSetOf<String>()
            fun tombstone(source: JSONObject, target: String?, order: Int) {
                val oldTarget = source.text(if (memberKind == "feed") "feed_id" else "episode_id")
                val resolvedTarget = oldTarget ?: target ?: return
                val entry = JSONObject(source.toString())
                val id = entry.text("id") ?: UUID.nameUUIDFromBytes("$listId\n$memberKind\n$resolvedTarget".toByteArray()).toString()
                if (!seen.add(id)) return
                entry.put("id", id).put("playlist_id", listId).put("member_kind", memberKind)
                    .put("feed_id", if (memberKind == "feed") resolvedTarget else source.value("feed_id") ?: JSONObject.NULL)
                    .put("episode_id", if (memberKind == "episode") resolvedTarget else JSONObject.NULL)
                    .put("added_at", normalizedDate(entry.value("added_at")) ?: changed)
                    .put("modified_at", at).put("manual_sort_index", entry.integer("manual_sort_index", order.toLong()))
                    .put("deleted_at", at)
                entryRows.put(entry)
            }
            entries.filter { it.text("member_kind") == null || it.text("member_kind") == memberKind }
                .forEachIndexed { index, entry -> tombstone(entry, null, index) }
            targets.forEachIndexed { index, target ->
                val existing = entries.firstOrNull { it.text(if (memberKind == "feed") "feed_id" else "episode_id") == target }
                if (existing == null) tombstone(JSONObject(), target, index)
            }
        }
        return bundle(playlists = JSONArray().put(row), playlistEntries = entryRows)
    }

    /** Emits stable iOS entry tombstones for members removed by an edit. */
    fun removedMembers(
        playlist: LibraryPlaylist,
        removedFeedIds: Set<String>,
        removedEpisodeIds: Set<String>,
        now: Long,
        aliases: Map<String, String> = emptyMap(),
    ): String? {
        if (removedFeedIds.isEmpty() && removedEpisodeIds.isEmpty()) return null
        val raw = BackupCompatibility.read(playlist.compatibilityJson)
        val dto = BackupCompatibility.dto(playlist.compatibilityJson)
        val listId = dto.text("id") ?: playlist.id
        val changed = normalizedDate(dto.value("modified_at"))
            ?: playlist.modifiedAt.takeIf { it > 0 }?.let(BackupCompatibility::iso) ?: BackupCompatibility.iso(now)
        val at = BackupCompatibility.iso(now)
        val entries = BackupCompatibility.extra(raw).array("entries").objects()
        val output = JSONArray()
        val emitted = hashSetOf<String>()
        fun emit(kind: String, removed: Set<String>) {
            val field = if (kind == "feed") "feed_id" else "episode_id"
            removed.forEach { id ->
                val order = (if (kind == "feed") playlist.feedIds else playlist.episodeIds).indexOf(id).coerceAtLeast(0)
                val portableId = aliases[id] ?: id
                val previous = entries.firstOrNull { it.text(field) == portableId || it.text(field) == id }
                val target = previous?.text(field) ?: portableId
                val entry = previous?.let { JSONObject(it.toString()) } ?: JSONObject()
                val entryId = entry.text("id") ?: UUID.nameUUIDFromBytes("$listId\n$kind\n$target".toByteArray()).toString()
                if (!emitted.add(entryId)) return@forEach
                entry.put("id", entryId).put("playlist_id", listId).put("member_kind", kind)
                    .put("feed_id", if (kind == "feed") target else entry.value("feed_id") ?: JSONObject.NULL)
                    .put("episode_id", if (kind == "episode") target else JSONObject.NULL)
                    .put("added_at", normalizedDate(entry.value("added_at")) ?: changed)
                    .put("modified_at", at).put("manual_sort_index", entry.integer("manual_sort_index", order.toLong()))
                    .put("deleted_at", at)
                output.put(entry)
            }
        }
        emit("feed", removedFeedIds)
        emit("episode", removedEpisodeIds)
        return bundle(playlistEntries = output)
    }

    private fun listKind(playlist: LibraryPlaylist): String {
        if (playlist.episodeIds.isNotEmpty() && playlist.feedIds.isEmpty()) return "episode"
        if (playlist.feedIds.isNotEmpty()) return "feed"
        return BackupCompatibility.dto(playlist.compatibilityJson).text("member_kind")
            ?.takeIf { it in setOf("feed", "episode") }
            ?: if (playlist.mode == PlaybackMode.MUSIC) "episode" else "feed"
    }

    /** Explicit subscribe may revive a deleted source while retaining its portable identity. */
    fun revivedFeed(recordsJson: String?, sourceUrl: String, now: Long): String? {
        if (recordsJson.isNullOrBlank()) return null
        fun canonical(raw: String?): String? = raw?.let {
            runCatching { cc.feedtune.android.data.FeedIdentity.canonicalSubscriptionSource(it) }.getOrNull()
        }
        val expected = canonical(sourceUrl) ?: return null
        val matches = BackupValidation.json(recordsJson.toByteArray()).array("feeds").objects().filter {
            canonical(it.text("feed_url")) == expected || canonical(it.text("original_source_url")) == expected
        }
        val newest = matches.maxByOrNull { BackupValidation.date(it.value("deleted_at")) ?: 0 } ?: return null
        return JSONObject(newest.toString()).put("deleted_at", JSONObject.NULL)
            .put("changed_at", BackupCompatibility.iso(now)).toString()
    }

    fun revivedEpisode(recordsJson: String?, portableFeedId: String, identity: String, now: Long): String? {
        return revivedEpisodes(recordsJson, portableFeedId, now)[identity]
    }

    /** Parse deletion history once per feed refresh, rather than once for every new episode. */
    fun revivedEpisodes(recordsJson: String?, portableFeedId: String, now: Long): Map<String, String> {
        if (recordsJson.isNullOrBlank()) return emptyMap()
        val newest = linkedMapOf<String, JSONObject>()
        for (row in BackupValidation.json(recordsJson.toByteArray()).array("episodes").objects()) {
            if (row.text("feed_id") != portableFeedId) continue
            val identity = row.text("identity") ?: continue
            val previous = newest[identity]
            if (previous == null || (BackupValidation.date(row.value("deleted_at")) ?: 0) >=
                (BackupValidation.date(previous.value("deleted_at")) ?: 0)) newest[identity] = row
        }
        return newest.mapValues { (_, row) -> JSONObject(row.toString()).put("deleted_at", JSONObject.NULL)
            .put("changed_at", BackupCompatibility.iso(now)).toString() }
    }

    /** Local playlist deletions prevent an old archive from recreating those identities. */
    fun deletedPlaylistIds(recordsJson: String?): Set<String> {
        if (recordsJson.isNullOrBlank()) return emptySet()
        return BackupValidation.json(recordsJson.toByteArray()).array("playlists").objects()
            .mapTo(hashSetOf()) { it.requiredText("id") }
    }

    /** Keeps the newest deletion per identity while merging existing and newly removed records. */
    fun merge(existingJson: String?, additionalJson: String?): String? {
        if (existingJson.isNullOrBlank() && additionalJson.isNullOrBlank()) return null
        val merged = arrays.associateWith { linkedMapOf<String, JSONObject>() }
        for (raw in listOfNotNull(existingJson, additionalJson).filter(String::isNotBlank)) {
            val source = BackupValidation.json(raw.toByteArray())
            if (source.integer("version") != 1L) BackupValidation.fail("删除记录版本不受支持。")
            for (key in arrays) for (row in source.array(key).objects()) {
                validate(key, row)
                val id = row.requiredText("id")
                val rows = merged.getValue(key)
                val old = rows[id]
                if (old == null || (BackupValidation.date(row.value("deleted_at")) ?: 0) >=
                    (BackupValidation.date(old.value("deleted_at")) ?: 0)) rows[id] = JSONObject(row.toString())
            }
        }
        return JSONObject().put("version", 1).also { root ->
            arrays.forEach { key -> root.put(key, JSONArray(merged.getValue(key).values)) }
        }.toString()
    }

    /** Extracts every explicit tombstone skipped by additive restore. */
    fun fromSnapshot(snapshot: JSONObject): String? {
        val deleted = arrays.associateWith { key ->
            JSONArray(snapshot.array(key).objects().filter(JSONObject::deleted).also { rows ->
                rows.forEach { validate(key, it) }
            })
        }
        val any = deleted.values.any { it.length() > 0 }
        if (!any) return null
        return JSONObject().put("version", 1).also { root -> deleted.forEach(root::put) }.toString()
    }

    /** Appends inactive identities to a SyncSnapshot. Existing active rows always win. */
    fun appendToSnapshot(snapshot: JSONObject, deletedRecordsJson: String?) {
        if (deletedRecordsJson.isNullOrBlank()) return
        val records = BackupValidation.json(deletedRecordsJson.toByteArray())
        if (records.integer("version") != 1L) BackupValidation.fail("删除记录版本不受支持。")
        for (key in arrays) {
            val target = snapshot.optJSONArray(key) ?: JSONArray().also { snapshot.put(key, it) }
            val activeIds = target.objects().filterNot(JSONObject::deleted).mapTo(hashSetOf()) { it.requiredText("id") }
            val emitted = target.objects().mapTo(hashSetOf()) { it.requiredText("id") }
            for (row in records.array(key).objects()) {
                validate(key, row)
                val id = row.requiredText("id")
                if (id !in activeIds && emitted.add(id)) target.put(JSONObject(row.toString()))
            }
        }
    }

    private fun bundle(
        feeds: JSONArray = JSONArray(), episodes: JSONArray = JSONArray(), playlists: JSONArray = JSONArray(),
        playlistEntries: JSONArray = JSONArray(),
    ): String = JSONObject().put("version", 1).put("feeds", feeds).put("episodes", episodes)
        .put("playlists", playlists).put("playlist_entries", playlistEntries).toString()

    private fun validate(array: String, row: JSONObject) {
        row.requiredText("id")
        val deletedAt = row.requiredText("deleted_at")
        val changedAt = when (array) {
            "feeds", "episodes" -> row.requiredText("changed_at")
            "playlists" -> row.requiredText("modified_at")
            else -> row.requiredText("modified_at")
        }
        BackupValidation.date(deletedAt, numericSwiftDate = false) ?: BackupValidation.fail("刪除时间无效。")
        BackupValidation.date(changedAt, numericSwiftDate = false) ?: BackupValidation.fail("删除记录修改时间无效。")
        when (array) {
            "feeds" -> {
                row.requiredText("source_url"); row.requiredText("title"); row.requiredText("category"); row.requiredText("feed_url")
            }
            "episodes" -> {
                row.requiredText("feed_id"); row.requiredText("identity"); row.requiredText("category"); row.requiredText("title")
                row.text("description"); row.flag("is_favorite"); row.flag("is_saved"); row.number("playback_position")
            }
            "playlists" -> {
                row.requiredText("mode"); row.requiredText("member_kind").also { if (it !in setOf("feed", "episode")) BackupValidation.fail("删除列表成员类型无效。") }
                row.requiredText("name"); row.text("icon"); row.flag("is_visible")
                BackupValidation.date(row.requiredText("created_at"), numericSwiftDate = false)
                row.integer("manual_sort_index")
            }
            "playlist_entries" -> {
                row.requiredText("playlist_id")
                val kind = row.requiredText("member_kind")
                if (kind == "feed") row.requiredText("feed_id")
                else if (kind == "episode") row.requiredText("episode_id")
                else BackupValidation.fail("删除列表成员类型无效。")
                BackupValidation.date(row.requiredText("added_at"), numericSwiftDate = false)
                row.integer("manual_sort_index")
            }
        }
    }

    private fun normalizedDate(value: Any?): String? = BackupValidation.date(value)?.let { if (value is String) value else BackupCompatibility.iso(it) }
    private fun mode(value: PlaybackMode): String = value.name.lowercase(java.util.Locale.ROOT)
}
