package cc.feedtune.android.backup

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** No network/database/SAF access. Destination must be a new, caller-owned directory. */
object BackupExporter {
    data class Options(val includeDownloads: Boolean = false, val appVersion: String = "Android", val createdAt: Long = System.currentTimeMillis())
    data class Result(val root: File, val warnings: List<String>)

    fun writeDirectory(snapshot: BackupExportSnapshot, destination: File, options: Options = Options()): Result {
        BackupValidation.ensureNotInterrupted()
        var ancestor: File? = destination.absoluteFile
        while (ancestor != null) {
            if (Files.isSymbolicLink(ancestor.toPath())) BackupValidation.fail("导出路径包含符号链接。")
            ancestor = ancestor.parentFile
        }
        if (destination.exists() || !destination.mkdir()) BackupValidation.fail("导出目标必须为新的备份目录。")
        val writer = Resources(destination)
        val now = BackupCompatibility.iso(options.createdAt)
        val warnings = linkedSetOf("账号凭证不包含在备份中。", "Android 设置、新单集移出状态及本地章节保存在可选扩展中；现有 iOS 忽略这些字段，再次导出时也不会保留。iOS 原有偏好保留用于往返。")
        val feeds = snapshot.library.feeds
        val episodes = snapshot.library.episodes
        val feedsById = feeds.associateBy { it.id }
        val feedIds = feeds.associate { it.id to (BackupCompatibility.read(it.compatibilityJson).text("id") ?: it.id) }
        val episodeIds = episodes.associate { it.id to (BackupCompatibility.read(it.compatibilityJson).text("id") ?: it.id) }
        requireUnique(feedIds.values); requireUnique(episodeIds.values)
        val feedCustomizations = JSONArray()
        val playlistCustomizations = JSONArray()
        val feedArtworkUrls = JSONObject()
        var archiveMetadata: JSONObject? = null
        val feedRows = feeds.map { feed ->
            BackupValidation.ensureNotInterrupted()
            val original = BackupCompatibility.read(feed.compatibilityJson)
            val extra = BackupCompatibility.extra(original)
            if (archiveMetadata == null) archiveMetadata = extra.optJSONObject("archiveMetadata")
            val row = BackupCompatibility.dto(feed.compatibilityJson)
            BackupFeedSource.reconcileForExport(row, feed.sourceUrl)
            val id = feedIds.getValue(feed.id)
            val changed = normalized(row.value("changed_at")) ?: maxOf(feed.refreshedAt, feed.modifiedAt).takeIf { it > 0 }?.let(BackupCompatibility::iso) ?: now
            row.put("id", id).put("source_url", row.text("source_url") ?: id).put("category", mode(feed.mode))
                .put("feed_url", feed.sourceUrl).put("description", if (feed.customDescription == null) feed.description else row.text("description") ?: feed.description)
                .put("title", if (feed.customTitle == null) feed.title else row.text("title") ?: feed.title).put("author", feed.author)
                .put("deleted_at", JSONObject.NULL)
            row.put("changed_at", laterDate(changed, maxOf(feed.refreshedAt, feed.modifiedAt)))
            val publisherArtwork = if (feed.customArtworkUrl != null) row.text("artwork_url")?.takeIf(::remote)
                else feed.artworkUrl?.takeIf(::remote) ?: row.text("artwork_url")?.takeIf(::remote)
            if (publisherArtwork != null) row.put("artwork_url", publisherArtwork) else row.remove("artwork_url")
            val custom = extra.optJSONObject("customization")?.let { JSONObject(it.toString()) } ?: JSONObject()
            custom.put("id", id).put("customTitle", feed.customTitle ?: JSONObject.NULL)
                .put("customDescription", feed.customDescription ?: JSONObject.NULL)
                .put("changedAt", laterDate(normalized(extra.optJSONObject("customization")?.value("changedAt")) ?: row.getString("changed_at"), feed.modifiedAt))
            val artwork = localFile(feed.customArtworkUrl ?: feed.artworkUrl)
            custom.remove("artworkFilename")
            if (artwork != null) custom.put("artworkFilename", writer.artwork("feed:$id", artwork))
            else if (remote(feed.customArtworkUrl)) {
                feedArtworkUrls.put(id, feed.customArtworkUrl)
                warnings += "远程自定义订阅封面只保存在 Android 扩展中；iOS 仅保留发布者封面，需在 iOS 重新选择自定义封面。"
            }
            feedCustomizations.put(custom)
            row
        }
        val details = JSONArray()
        val documents = snapshot.features.documents
        val episodeRows = episodes.map { episode ->
            BackupValidation.ensureNotInterrupted()
            val feedId = feedIds[episode.feedId] ?: BackupValidation.fail("单集缺少所属订阅，无法导出。")
            val raw = BackupCompatibility.read(episode.compatibilityJson)
            val row = BackupCompatibility.dto(episode.compatibilityJson)
            val id = episodeIds.getValue(episode.id)
            val previousChanged = normalized(row.value("changed_at")) ?: episode.changedAt.takeIf { it > 0 }?.let(BackupCompatibility::iso) ?: now
            val changed = laterDate(previousChanged, episode.changedAt)
            // Preserve original per-field dates unless the corresponding value changed on Android.
            val fields = row.optJSONObject("field_changed_at") ?: JSONObject()
            val stateFields = setOf("is_favorite", "is_saved", "playback_position", "played_at")
            for (key in stateFields) if (fields.value(key) == null) fields.put(key, previousChanged)
            var contentChanged = false
            fun set(key: String, value: Any?) {
                val encoded = value ?: JSONObject.NULL
                val before = row.value(key)
                val same = when {
                    key.endsWith("_at") -> BackupValidation.date(before) == BackupValidation.date(value)
                    before is Number && value is Number -> before.toDouble() == value.toDouble()
                    else -> (before ?: JSONObject.NULL) == encoded
                }
                if (!same) {
                    if (key in stateFields) fields.put(key, changed) else contentChanged = true
                }
                // Keep original fractional ISO strings when the millisecond projection is unchanged.
                if (same && key.endsWith("_at") && before is String) return
                row.put(key, encoded)
            }
            row.put("id", id).put("feed_id", feedId).put("identity", episode.guid)
                .put("category", mode(feedsById.getValue(episode.feedId).mode))
                .put("feed_title", feedsById.getValue(episode.feedId).title)
            set("title", episode.title); set("author", episode.author.takeIf { it.isNotEmpty() } ?: row.value("author")); set("description", episode.description)
            // Paid audio is resolved with the target device's account; only its stable eid is portable.
            val paidEpisodeId = XiaoyuzhouPaidAudio.episodeId(episode.audioUrl)
            set("xiaoyuzhou_paid_episode_id", paidEpisodeId)
            if (paidEpisodeId == null) row.remove("xiaoyuzhou_paid_episode_id")
            set("audio_url", if (paidEpisodeId != null) null else episode.audioUrl.takeIf(::remote))
            set("artwork_url", episode.artworkUrl?.takeIf(::remote) ?: row.text("artwork_url")?.takeIf(::remote))
            set("published_at", episode.publishedAt.takeIf { it != 0L }?.let(BackupCompatibility::iso))
            set("duration_seconds", episode.durationSeconds.takeUnless { it == 0.0 && row.value("duration_seconds") == null })
            set("is_favorite", episode.favorite); set("is_saved", episode.saved)
            set("playback_position", episode.positionMs / 1000.0)
            set("played_at", if (episode.played) BackupCompatibility.iso(episode.playedAt ?: episode.changedAt.takeIf { it > 0 } ?: options.createdAt) else null)
            row.put("changed_at", changed).put("field_changed_at", fields).put("deleted_at", JSONObject.NULL)
            if (contentChanged) { fields.put("content", changed); row.put("content_updated_at", changed) }
            normalizeDate(row, "content_updated_at")
            for (key in fields.keys().asSequence().toList()) normalizeDate(fields, key)
            val detail = BackupCompatibility.extra(raw).optJSONObject("details")?.let { JSONObject(it.toString()) } ?: JSONObject()
            detail.put("id", id).put("feedID", feedId).put("identity", episode.guid)
            if (!detail.has("lyricsLoadFailed")) detail.put("lyricsLoadFailed", false)
            detail.put("changedAt", laterDate(normalized(detail.value("changedAt")) ?: changed, episode.changedAt))
            val feed = feedsById.getValue(episode.feedId)
            val transcriptLocator = episode.transcriptUrl?.takeIf { locator ->
                runCatching {
                    cc.feedtune.android.accounts.XiaoyuzhouIdentity.httpUrl(locator)?.fragment == "rssmusic-transcript" &&
                        cc.feedtune.android.accounts.XiaoyuzhouIdentity.episode(episode.guid, episode.audioUrl, feed.sourceUrl, locator) != null
                }.getOrDefault(false)
            }
            if (transcriptLocator != null) detail.put("lyricsURLString", transcriptLocator)
            val document = documents[episode.id]
            if (document != null && document.cues.isNotEmpty()) writeText(detail, document, warnings, transcriptLocator)
            // iOS JSONDecoder.iso8601 Date fields accept whole seconds; Sync DTO dates are strings.
            val downloadedAt = detail.value("downloadedAt")?.let { BackupValidation.date(it) }?.let {
                java.time.Instant.ofEpochMilli(it).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
            }
            detail.remove("downloadedRelativePath"); detail.remove("downloadedAt")
            if (options.includeDownloads && !episode.localPath.isNullOrBlank()) {
                val source = localFile(episode.localPath)
                if (source == null) BackupValidation.fail("离线音频已不可用，请重新下载或关闭音频导出。")
                val name = BackupCompatibility.hash(id.toByteArray()) + "." + mediaExtension(episode, source)
                writer.copy("resources/Downloads/$name", source)
                detail.put("downloadedRelativePath", name).put("downloadedAt", downloadedAt ?: java.time.Instant.ofEpochMilli(options.createdAt).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString())
            }
            details.put(detail)
            row
        }
        // Local lists override an imported read-only representation with the same stable ID.
        val lists = snapshot.library.playlists.associateByTo(linkedMapOf()) { it.id }
        for (local in snapshot.features.playlists) lists[local.id] = LibraryPlaylist(local.id, local.title, local.mode,
            local.feedIds, local.episodeIds, local.icon, local.isVisible, local.artworkUrl, local.modifiedAt, local.compatibilityJson)
        val exportedEpisodes = episodeRows.associateBy { it.getString("id") }
        val playlistArtworkUrls = JSONObject()
        val entries = JSONArray()
        val listRows = lists.values.mapIndexed { index, list ->
            BackupValidation.ensureNotInterrupted()
            val raw = BackupCompatibility.read(list.compatibilityJson)
            val row = BackupCompatibility.dto(list.compatibilityJson)
            val extra = BackupCompatibility.extra(raw)
            val kind = if (list.feedIds.isNotEmpty()) "feed" else if (list.episodeIds.isNotEmpty()) "episode"
                else row.text("member_kind") ?: if (list.mode == PlaybackMode.MUSIC) "episode" else "feed"
            if (list.feedIds.isNotEmpty() && list.episodeIds.isNotEmpty()) BackupValidation.fail("列表混合了节目和单集，无法写入现有 iOS 格式。")
            val changed = laterDate(normalized(row.value("modified_at")) ?: list.modifiedAt.takeIf { it > 0 }?.let(BackupCompatibility::iso) ?: now, list.modifiedAt)
            row.put("id", list.id).put("name", list.name).put("mode", mode(list.mode)).put("member_kind", kind)
                .put("icon", list.icon).put("is_visible", list.isVisible).put("manual_sort_index", index)
                .put("created_at", normalized(row.value("created_at")) ?: changed).put("modified_at", changed).put("deleted_at", JSONObject.NULL)
            val previousEntries = extra.array("entries").objects()
            val targets = if (kind == "feed") list.feedIds else list.episodeIds
            targets.forEachIndexed { order, target ->
                val targetId = (if (kind == "feed") feedIds else episodeIds)[target] ?: return@forEachIndexed
                val old = previousEntries.firstOrNull { it.text(if (kind == "feed") "feed_id" else "episode_id") == targetId }
                val entry = old?.let { JSONObject(it.toString()) } ?: JSONObject()
                entry.put("id", entry.text("id") ?: UUID.nameUUIDFromBytes("${list.id}\n$kind\n$targetId".toByteArray()).toString())
                    .put("playlist_id", list.id).put("member_kind", kind).put("manual_sort_index", order)
                    .put("added_at", normalized(entry.value("added_at")) ?: changed)
                    .put("modified_at", if (old?.integer("manual_sort_index", 0) == order.toLong()) normalized(old.value("modified_at")) ?: changed else changed)
                    .put("feed_id", if (kind == "feed") targetId else exportedEpisodes.getValue(targetId).getString("feed_id"))
                    .put("episode_id", if (kind == "episode") targetId else JSONObject.NULL).put("deleted_at", JSONObject.NULL)
                entries.put(entry)
            }
            val artwork = localFile(list.artworkUrl)
            if (artwork != null) playlistCustomizations.put(JSONObject().put("id", list.id).put("changedAt", changed)
                .put("artworkFilename", writer.artwork("playlist:${list.id}", artwork)))
            else if (!list.artworkUrl.isNullOrBlank()) {
                if (!remote(list.artworkUrl)) BackupValidation.fail("列表封面不是可读取的本地文件，请重新选择封面后再导出。")
                playlistArtworkUrls.put(list.id, list.artworkUrl)
                warnings += "远程列表封面保存在 Android 扩展中；迁回 iOS 需要重新选择这些封面。"
            }
            row
        }
        val sync = JSONObject().put("version", 1).put("cursor", 0).put("server_time", now)
            .put("feeds", JSONArray(feedRows)).put("episodes", JSONArray(episodeRows))
            .put("playlists", JSONArray(listRows)).put("playlist_entries", entries)
        BackupDeletedRecords.appendToSnapshot(sync, snapshot.deletedRecordsJson)
        val statistics = statistics(snapshot, feedIds, episodeIds)
        writer.bytes(BackupValidation.STATISTICS, statistics.toString().toByteArray())
        for ((path, source) in snapshot.preservedResources) {
            // Only finalized transcript payloads are portable. No jobs/checkpoints/credentials.
            if (!path.startsWith("resources/LocalTranscripts/") || !path.endsWith(".json") || path.endsWith(".checkpoint.json") ||
                path.substringAfterLast('/') == "jobs.json") continue
            writer.copy(BackupValidation.path(path), localFile(source) ?: BackupValidation.fail("保留的逐字稿资源已丢失。"))
        }
        val manifest = JSONObject().put("archiveFormat", "cool.knj.rssmusic.library-backup").put("formatVersion", 3)
            .put("createdAt", java.time.Instant.ofEpochMilli(options.createdAt).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()).put("appVersion", options.appVersion)
            .put("snapshotData", base64(sync.toString())).put("feedCustomizations", feedCustomizations)
            .put("episodeDetails", details).put("playlistCustomizations", playlistCustomizations)
            .put("preferences", archiveMetadata?.optJSONObject("preferences") ?: JSONObject())
            .put("files", JSONArray(writer.entries.map { JSONObject().put("path", it.path).put("sha256", it.sha256).put("byteCount", it.byteCount) }))
            .put("androidExtensions", JSONObject().put("version", 1)
                .put("episodeStates", JSONArray(episodes.map { episode -> JSONObject().put("episodeId", episodeIds.getValue(episode.id))
                    .put("newEpisodesDismissedAt", episode.newEpisodesDismissedAt ?: JSONObject.NULL)
                    .put("chaptersUrl", episode.chaptersUrl ?: JSONObject.NULL) }))
                .put("feedArtworkUrls", feedArtworkUrls)
                .put("playlistArtworkUrls", playlistArtworkUrls)
                .put("settings", JSONObject(BackupAndroidSettings.remap(snapshot.androidSettingsJson, feedIds) ?: "{}")).put("documents", JSONArray(documents.values.mapNotNull {
                episodeIds[it.episodeId]?.let { id -> BackupDocuments.toAndroid(it, id) }
            })))
        archiveMetadata?.optJSONObject("appSettings")?.let { manifest.put("appSettings", it) }
        snapshot.organizationJson?.let {
            val organization = BackupOrganization.remap(it, feedIds, episodeIds)
            manifest.put("organizationData", base64(organization))
        }
        val manifestBytes = manifest.toString(2).toByteArray()
        if (manifestBytes.size.toLong() > BackupValidation.MAX_MANIFEST) {
            destination.deleteRecursively()
            BackupValidation.fail("备份清单超过 16 MiB；未生成备份。请减少逐字稿原文或列表/订阅数量后重试。")
        }
        if (manifestBytes.size > BackupValidation.MAX_BYTES - writer.total) {
            destination.deleteRecursively()
            BackupValidation.fail("备份总大小超过 2 GiB；未生成备份。")
        }
        File(destination, BackupValidation.MANIFEST).writeBytes(manifestBytes)
        // Reuse security and data validation, including statistics and every referenced resource.
        BackupPackageReader.validateDirectory(destination)
        return Result(destination, warnings.toList())
    }

    /** Caller owns output. A single named package wrapper is accepted by our reader and unzip tools. */
    fun writeZip(directory: File, output: OutputStream) {
        val validated = BackupPackageReader.validateDirectory(directory)
        val wrapper = directory.name.takeIf { it.endsWith(".feedtunebackup") && '/' !in it && '\\' !in it }
            ?: "FeedTune.feedtunebackup"
        ZipOutputStream(object : java.io.FilterOutputStream(output) { override fun close() { flush() } }).use { zip ->
            for (path in listOf(BackupValidation.MANIFEST) + validated.content.resources.map { it.path }.sorted()) {
                BackupValidation.ensureNotInterrupted()
                zip.putNextEntry(ZipEntry("$wrapper/$path"))
                File(validated.root, path).inputStream().use { input -> copy(input, zip) }
                zip.closeEntry()
            }
        }
    }

    fun writeOpml(snapshot: BackupExportSnapshot, output: OutputStream) {
        fun escape(raw: String) = raw.filter { !it.isISOControl() || it == '\n' || it == '\t' || it == '\r' }
            .replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&apos;")
        fun write(text: String) { BackupValidation.ensureNotInterrupted(); output.write(text.toByteArray()) }
        write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"2.0\"><head><title>FeedTune</title></head><body>\n")
        for (mode in PlaybackMode.entries) {
            write("<outline text=\"${escape(mode.label)}\">\n")
            for (feed in snapshot.library.feeds.filter { it.mode == mode }) {
                if (!remote(feed.sourceUrl)) continue
                val source = BackupCompatibility.dto(feed.compatibilityJson)
                BackupFeedSource.reconcileForExport(source, feed.sourceUrl)
                val kind = source.text("source_kind") ?: BackupFeedSource.kind(feed.sourceUrl)
                if (kind != "rss") continue // OPML carries refreshable RSS, not a platform webpage pretending to be RSS.
                write("<outline type=\"rss\" text=\"${escape(feed.title)}\" title=\"${escape(feed.title)}\" xmlUrl=\"${escape(feed.sourceUrl)}\"/>\n")
            }
            write("</outline>\n")
        }
        write("</body></opml>\n")
    }

    private fun writeText(detail: JSONObject, document: EpisodeDocument, warnings: MutableSet<String>, transcriptLocator: String?) {
        val originalText = detail.text("lyricsText")
        val type = detail.text("loadedLyricsContentType") ?: detail.text("lyricsContentType")
        val original = originalText?.let { runCatching { BackupDocuments.parse(document.episodeId, it, type, document.source) }.getOrNull() }
        if (!originalText.isNullOrBlank() && original == null && document.source == "iOS 本地逐字稿") {
            warnings += "无法解析的 iOS 原文保持原样；可读的本地逐字稿保存在独立资源及 Android 扩展中。"
            return
        }
        val preservedSource = document.originalContent?.takeIf { it.isNotBlank() }?.let { text ->
            val sourceType = document.originalContentType
            val parsed = runCatching { BackupDocuments.parse(document.episodeId, text, sourceType, document.source) }.getOrNull()
            parsed?.takeIf { sameDisplayContent(it, document) }?.let { text to sourceType }
        }
        val unchanged = preservedSource != null || original != null && original.cues == document.cues
        val text = preservedSource?.first ?: if (original != null && original.cues == document.cues) originalText!! else BackupDocuments.iosText(document)
        val newType = if (preservedSource != null) preservedSource.second else if (original != null && original.cues == document.cues) type
            else if (document.cues.all { it.startMs < 0 }) "text/plain" else "application/json"
        detail.put("lyricsText", text).put("lyricsContentType", newType ?: JSONObject.NULL)
            .put("loadedLyricsContentType", newType ?: JSONObject.NULL)
        if (!unchanged) {
            detail.remove("lyricsURLString"); detail.remove("fallbackLyricsURLString"); detail.remove("fallbackLyricsContentType")
            detail.put("lyricsSource", "local").put("lyricsLoadFailed", false).remove("lyricsMatchError")
        }
        // A validated platform identity remains useful after replacing the displayed text.
        // Set it before deriving the timing fingerprint, which includes the source URL.
        if (transcriptLocator != null) detail.put("lyricsURLString", transcriptLocator)
        val baseline = if (unchanged) BackupDocuments.fromDetails(document.episodeId, detail, linkedSetOf()) else null
        if (baseline == null || baseline.offsetMs != document.offsetMs) {
            detail.put("lyricsTimingOffset", document.offsetMs / 1000.0)
                .put("lyricsTimingSourceFingerprint", BackupCompatibility.fingerprint(text, detail.text("lyricsURLString"), newType))
        }
        if (document.chapters.isNotEmpty()) warnings += "本地章节保存在 Android 扩展中；现有 iOS 备份协议不能导入这些本地章节。"
    }

    private fun sameDisplayContent(left: EpisodeDocument, right: EpisodeDocument): Boolean =
        left.cues.size == right.cues.size && left.cues.indices.all { index ->
            val a = left.cues[index]; val b = right.cues[index]
            a.text == b.text && a.startMs == b.startMs && a.endMs == b.endMs &&
                a.translation == b.translation && a.romanization == b.romanization && a.speaker == b.speaker &&
                meaningfulWords(a) == meaningfulWords(b)
        }

    // The reader synthesizes one whole-line token for untimed words in transcript JSON.
    // Treat only that representation as equivalent to no words; real token edits must export.
    private fun meaningfulWords(cue: TextCue): List<TimedWord> = cue.words.takeUnless { words ->
        words.size == 1 && words.single().let { it.text == cue.text && it.startMs == cue.startMs && it.endMs == cue.endMs }
    }.orEmpty()

    private fun statistics(snapshot: BackupExportSnapshot, feeds: Map<String, String>, episodes: Map<String, String>): JSONArray {
        val originals = snapshot.listeningJson?.let { BackupValidation.jsonValue(it.toByteArray()) as? JSONArray }
            ?.objects()?.associateBy { it.requiredText("id") }.orEmpty()
        val episodeIndex = snapshot.library.episodes.associateBy { it.id }
        val feedIndex = snapshot.library.feeds.associateBy { it.id }
        val result = JSONArray()
        val seen = hashSetOf<String>()
        for (record in snapshot.features.listening) {
            BackupValidation.ensureNotInterrupted()
            val id = record.portableId.ifBlank { UUID.nameUUIDFromBytes("android:${record.deviceId}:${record.id}:${record.episodeId}:${record.startedAt}".toByteArray()).toString() }
            if (!seen.add(id)) BackupValidation.fail("收听统计 ID 重复，无法导出。")
            if (record.startedAt < 0 || record.listenedMs !in 1..86_400_000 || record.startedAt > Long.MAX_VALUE - record.listenedMs)
                BackupValidation.fail("收听统计时长无效，无法导出。")
            val original = originals[id]?.takeIf {
                BackupValidation.date(it.value("start")) == record.startedAt &&
                    (it.number("seconds") * 1000).toLong().coerceAtLeast(1) == record.listenedMs
            }
            val row = original?.let { JSONObject(it.toString()) } ?: JSONObject().put("id", id)
                .put("start", BackupCompatibility.swift(record.startedAt))
                .put("end", BackupCompatibility.swift(record.startedAt + record.listenedMs)).put("seconds", record.listenedMs / 1000.0)
            // Default Swift Date decoding requires numeric 2001-epoch seconds in the statistics resource.
            for (key in listOf("start", "end")) if (row.value(key) is String) {
                val date = java.time.OffsetDateTime.parse(row.getString(key)).toInstant()
                row.put(key, date.epochSecond - 978_307_200.0 + date.nano / 1_000_000_000.0)
            }
            val episode = episodeIndex[record.episodeId]
            val feedId = record.feedId.ifBlank { episode?.feedId.orEmpty() }
            row.put("deviceID", record.deviceId.ifBlank { "feedtune-android" }).put("sessionID", record.sessionId.ifBlank { "android:$id" })
                .put("feedID", feeds[feedId] ?: original?.text("feedID") ?: feedId.ifBlank { "unknown:$id" })
                .put("episodeID", episodes[record.episodeId] ?: original?.text("episodeID") ?: record.episodeId)
                .put("feedTitle", record.feedTitle.ifBlank { feedIndex[feedId]?.title.orEmpty() })
                .put("mode", mode(record.mode))
            result.put(row)
        }
        return result
    }

    private class Resources(private val root: File) {
        val entries = mutableListOf<BackupResource>()
        var total = 0L; private set
        fun bytes(path: String, bytes: ByteArray) = add(path) { output, digest -> output.write(bytes); digest.update(bytes); bytes.size.toLong() }
        fun copy(path: String, source: File) = add(path) { output, digest ->
            if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(source.toPath())) BackupValidation.fail("导出资源不是普通文件。")
            val expected = source.length()
            if (expected > BackupValidation.MAX_BYTES - total) BackupValidation.fail("备份资源超过 2 GiB。")
            val size = source.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    BackupValidation.ensureNotInterrupted()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > expected - copied) BackupValidation.fail("导出时资源发生变化。")
                    output.write(buffer, 0, count); digest.update(buffer, 0, count); copied += count
                }
                copied
            }
            if (size != expected) BackupValidation.fail("导出时资源发生变化。")
            size
        }
        fun artwork(identity: String, file: File): String {
            val extension = file.extension.lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "avif") } ?: "jpg"
            val filename = BackupCompatibility.hash(identity.toByteArray()) + ".$extension"
            copy("resources/PlaylistArtwork/$filename", file)
            return filename
        }
        private fun add(path: String, write: (OutputStream, MessageDigest) -> Long) {
            BackupValidation.ensureNotInterrupted(); BackupValidation.path(path)
            if (entries.any { it.path == path } || entries.size >= BackupValidation.MAX_FILES - 10) BackupValidation.fail("导出资源重复或数量超过上限。")
            val file = File(root, path)
            if (!file.parentFile!!.exists() && !file.parentFile!!.mkdirs()) BackupValidation.fail("无法创建导出资源目录。")
            val digest = MessageDigest.getInstance("SHA-256")
            val size = file.outputStream().use { write(it, digest) }
            if (size > BackupValidation.MAX_BYTES - total) BackupValidation.fail("备份资源超过 2 GiB。")
            total += size
            entries += BackupResource(path, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }, size)
        }
    }

    private fun copy(input: java.io.InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) { BackupValidation.ensureNotInterrupted(); val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count) }
    }
    private fun base64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun mode(mode: PlaybackMode): String = mode.name.lowercase(java.util.Locale.ROOT)
    private fun remote(value: String?): Boolean = value?.let { runCatching { val uri = java.net.URI(it); uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() }.getOrDefault(false) } == true
    private fun localFile(value: String?): File? = value?.takeIf { it.isNotBlank() }?.let {
        if (it.startsWith("/")) File(it) else if (it.startsWith("file:")) runCatching { File(java.net.URI(it)) }.getOrNull() else null
    }?.takeIf { it.isFile }
    private fun normalized(value: Any?): String? = BackupValidation.date(value)?.let { if (value is String) value else BackupCompatibility.iso(it) }
    private fun normalizeDate(row: JSONObject, key: String) { normalized(row.value(key))?.let { row.put(key, it) } }
    private fun laterDate(original: String, androidTime: Long): String = if ((BackupValidation.date(original) ?: 0) >= androidTime) original else BackupCompatibility.iso(androidTime)
    private fun requireUnique(ids: Collection<String>) { if (ids.toSet().size != ids.size) BackupValidation.fail("资料库包含重复的可移植 ID，无法导出。") }
    private fun mediaExtension(episode: Episode, file: File): String = listOf(file.extension,
        episode.audioUrl.substringBefore('?').substringAfterLast('.', "")).firstOrNull {
        it.lowercase() in setOf("mp3", "mp4", "m4a", "aac", "ogg", "opus", "flac", "wav")
    }?.lowercase() ?: "mp3"
}
