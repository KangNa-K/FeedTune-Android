package cc.feedtune.android.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Hand-authored format fixtures only. No device backup, account data or credentials. */
internal object SyntheticIosBackup {
    const val DATE = "2026-11-26T08:09:10.125Z"
    const val AUDIO = "resources/Downloads/show/track.mp3"
    const val COVER = "resources/PlaylistArtwork/cover.jpg"
    const val SOURCE = "https://one.example.invalid/feed.xml?revision=2"

    fun snapshot(
        feeds: List<JSONObject> = listOf(feed()), episodes: List<JSONObject> = listOf(episode()),
        playlists: List<JSONObject> = emptyList(), entries: List<JSONObject> = emptyList(),
    ): JSONObject = JSONObject().put("version", 1).put("cursor", 0).put("server_time", DATE)
        .put("feeds", JSONArray(feeds)).put("episodes", JSONArray(episodes))
        .put("playlists", JSONArray(playlists)).put("playlist_entries", JSONArray(entries))

    fun feed(id: String = "old-feed", source: String = SOURCE, category: String = "podcast"): JSONObject = JSONObject()
        .put("id", id).put("source_url", id).put("feed_url", source).put("source_kind", "rss")
        .put("original_source_url", source).put("title", "合成订阅").put("description", "合成简介")
        .put("category", category).put("changed_at", DATE)

    fun episode(id: String = "old-episode", feed: String = "old-feed", guid: String = "shared-guid"): JSONObject = JSONObject()
        .put("id", id).put("feed_id", feed).put("identity", guid).put("title", "合成单集")
        .put("category", "podcast").put("description", "合成单集简介").put("audio_url", "https://cdn.example.invalid/track.mp3")
        .put("published_at", DATE).put("duration_seconds", 120.5).put("is_favorite", false).put("is_saved", true)
        .put("playback_position", 12.345).put("played_at", DATE).put("changed_at", DATE)

    fun playlist(id: String = "songs", kind: String = "episode", mode: String = "music", order: Int = 0): JSONObject = JSONObject()
        .put("id", id).put("name", "合成歌单").put("member_kind", kind).put("mode", mode).put("icon", "music.note")
        .put("is_visible", true).put("created_at", DATE).put("modified_at", DATE).put("manual_sort_index", order)

    fun entry(
        id: String, playlist: String = "songs", episode: String? = "old-episode", feed: String? = null,
        kind: String = "episode", order: Int = 0,
    ): JSONObject = JSONObject().put("id", id).put("playlist_id", playlist).put("member_kind", kind)
        .put("episode_id", episode ?: JSONObject.NULL).put("feed_id", feed ?: JSONObject.NULL)
        .put("added_at", DATE).put("modified_at", DATE).put("manual_sort_index", order)

    fun details(id: String = "old-episode", feed: String = "old-feed", guid: String = "shared-guid"): JSONObject = JSONObject()
        .put("id", id).put("feedID", feed).put("identity", guid).put("lyricsLoadFailed", false)
        .put("lyricsText", "合成歌词").put("downloadedRelativePath", "show/track.mp3").put("downloadedAt", DATE)

    fun resources(version: Int = 3): LinkedHashMap<String, ByteArray> = linkedMapOf(
        AUDIO to "synthetic audio".toByteArray(), COVER to "synthetic cover".toByteArray(),
    ).apply { if (version >= 2) put(BackupValidation.STATISTICS, "[]".toByteArray()) }

    fun manifest(
        version: Int = 3, snapshot: JSONObject = snapshot(), resources: Map<String, ByteArray> = resources(version),
    ): JSONObject = JSONObject().put("archiveFormat", "cool.knj.rssmusic.library-backup").put("formatVersion", version)
        .put("createdAt", "2026-11-26T08:09:10Z").put("appVersion", "synthetic-1")
        .put("snapshotData", Base64.getEncoder().encodeToString(snapshot.toString().toByteArray()))
        .put("feedCustomizations", JSONArray().put(JSONObject().put("id", "old-feed").put("customTitle", "我的标题")
            .put("customDescription", "我的简介").put("artworkFilename", "cover.jpg").put("changedAt", DATE)))
        .put("episodeDetails", JSONArray().put(details())).put("playlistCustomizations", JSONArray())
        .put("preferences", JSONObject().put("home.layout", JSONObject().put("type", "string").put("value", "grid")))
        .put("appSettings", JSONObject().put("hasCompletedOnboarding", true).put("allowsCellularDownloads", false))
        .put("files", JSONArray(resources.map { (path, bytes) -> JSONObject().put("path", path)
            .put("byteCount", bytes.size).put("sha256", sha256(bytes)) }))

    fun bytes(json: JSONObject): ByteArray = json.toString().toByteArray(Charsets.UTF_8)
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    fun directory(root: File, manifest: JSONObject = manifest(), resources: Map<String, ByteArray> = resources()): File {
        root.mkdirs()
        File(root, BackupValidation.MANIFEST).writeBytes(bytes(manifest))
        resources.forEach { (path, data) -> File(root, path).apply { parentFile!!.mkdirs(); writeBytes(data) } }
        return root
    }

    fun zip(
        manifest: JSONObject = manifest(), resources: Map<String, ByteArray> = resources(), wrapper: String = "",
        extra: Map<String, ByteArray> = emptyMap(),
    ): ByteArray = zipEntries(linkedMapOf<String, ByteArray>().apply {
        put(wrapper + BackupValidation.MANIFEST, bytes(manifest))
        resources.forEach { (path, bytes) -> put(wrapper + path, bytes) }
        putAll(extra)
    })

    fun zipEntries(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    /** Equal-length mutations patch both headers, since ZipOutputStream forbids duplicate names. */
    fun renameZipEntry(zip: ByteArray, before: String, after: String): ByteArray {
        require(before.toByteArray().size == after.toByteArray().size)
        val old = before.toByteArray()
        val new = after.toByteArray()
        return zip.copyOf().apply {
            for (index in 0..size - old.size) {
                if (old.indices.all { this[index + it] == old[it] }) new.copyInto(this, index)
            }
        }
    }

    fun centralOffset(bytes: ByteArray): Int = (0..bytes.size - 4).first { index ->
        bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() &&
            bytes[index + 2] == 1.toByte() && bytes[index + 3] == 2.toByte()
    }
}
