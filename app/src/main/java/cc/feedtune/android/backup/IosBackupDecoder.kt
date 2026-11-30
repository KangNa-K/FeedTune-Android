package cc.feedtune.android.backup

import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.data.FeedIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException

/** Pure decoding only: never reads an iOS path, mutates a library, or fetches a URL. */
object IosBackupDecoder {
    fun decode(manifestBytes: ByteArray): DecodedBackup {
        try {
            return decodeManifest(manifestBytes)
        } catch (error: InterruptedIOException) {
            throw error
        } catch (error: BackupFormatException) {
            throw error
        } catch (_: Exception) {
            throw BackupFormatException("iOS 备份内容无效。")
        }
    }

    private fun decodeManifest(bytes: ByteArray): DecodedBackup {
        if (bytes.size > BackupValidation.MAX_MANIFEST) BackupValidation.fail("manifest 超过 16 MiB 限制。")
        val manifest = BackupValidation.json(bytes)
        if (manifest.requiredText("archiveFormat") != "cool.knj.rssmusic.library-backup") {
            BackupValidation.fail("无法识别的 iOS 备份格式。")
        }
        val version = manifest.integer("formatVersion")
        if (version !in 1L..3L) BackupValidation.fail("不支持此备份格式版本。")
        BackupValidation.date(manifest.value("createdAt"), numericSwiftDate = false)
            ?: BackupValidation.fail("备份缺少创建日期。")
        val resources = readResources(manifest, version)
        val paths = resources.mapTo(hashSetOf()) { it.path }
        val snapshot = BackupValidation.json(BackupValidation.base64(manifest.requiredText("snapshotData")))
        if (snapshot.integer("version") != 1L) BackupValidation.fail("不支持此资料库快照版本。")
        val organization = manifest.text("organizationData")?.let {
            BackupOrganization.validate(BackupValidation.json(BackupValidation.base64(it)))
        }
        val warnings = linkedSetOf(
            "账号凭证不迁移，请在目标设备独立登录。",
            "iOS 设备设置及偏好保留用于往返导出，不自动应用到 Android 设置。",
        )
        val archiveMetadata = JSONObject().put("preferences", manifest.optJSONObject("preferences") ?: JSONObject())
        manifest.optJSONObject("appSettings")?.let { archiveMetadata.put("appSettings", it) }
        val feedRows = snapshot.array("feeds", required = true).objects()
        val episodeRows = snapshot.array("episodes", required = true).objects()
        val activeFeedIds = feedRows.filterNot { it.deleted() }.mapTo(hashSetOf()) { it.requiredText("id") }
        val activeEpisodeIds = episodeRows.filterNot { it.deleted() }.mapTo(hashSetOf()) { it.requiredText("id") }
        val feedAliases = Aliases(warnings, feedRows.filter { it.deleted() }.mapNotNullTo(hashSetOf()) {
            it.requiredText("id").takeUnless(activeFeedIds::contains)
        })
        val episodeAliases = Aliases(warnings, episodeRows.filter { it.deleted() }.mapNotNullTo(hashSetOf()) {
            it.requiredText("id").takeUnless(activeEpisodeIds::contains)
        })
        val feeds = linkedMapOf<String, Feed>()
        val episodes = linkedMapOf<String, Episode>()
        val paidEpisodeIds = hashMapOf<String, String>()
        val feedsByOldId = hashSetOf<String>()
        val episodesByOldId = hashSetOf<String>()
        for (row in feedRows.filterNot { it.deleted() }.sortedBy { BackupValidation.date(it.value("changed_at")) ?: 0 }) {
            BackupValidation.ensureNotInterrupted()
            val oldId = row.requiredText("id")
            if (!feedsByOldId.add(oldId) || feedAliases.isBlocked(oldId)) BackupValidation.fail("备份存在重复或相互冲突的订阅 ID。")
            val kind = row.text("source_kind", "rss").orEmpty().ifBlank { "rss" }
            val platform = kind != "rss"
            // iOS source_url is usually the stable sync ID, not the request URL. feed_url
            // carries the actual RSS URL, including any query needed for a later refresh.
            val candidates = BackupFeedSource.fields(platform)
            val source = BackupFeedSource.read(row, platform)
            val id = if (platform || source == null) oldId else FeedIdentity.feedId(source)
            if (platform) warnings += "已保留平台来源（source_kind 非 rss）的条目；iOS 账号凭证不会迁移，请在 Android 设置中分别登录。刷新和播放取决于平台支持与账号权限。"
            if (source == null) warnings += "部分订阅没有有效 HTTP 源地址，已保留条目，但无法通过 RSS 刷新。"
            val feed = Feed(
                id = id, sourceUrl = source.orEmpty(), title = row.requiredText("title"),
                description = row.text("description", "").orEmpty(), author = row.text("author", "").orEmpty(),
                artworkUrl = http(row.text("artwork_url")), mode = mode(row.requiredText("category")),
                refreshedAt = BackupValidation.date(row.value("changed_at")) ?: 0,
                compatibilityJson = JSONObject(row.toString()).also {
                    BackupCompatibility.extra(it).put("archiveMetadata", archiveMetadata)
                }.toString(),
            )
            if (feeds.put(id, feed) != null) warnings += "多个旧订阅映射到同一 RSS 标识，已合并并保留较新的订阅元数据。"
            feedAliases.addPrimary(oldId, id)
            feedAliases.add(id, id)
            for (key in candidates) row.text(key)?.let { feedAliases.add(it, id) }
            val legacy = row.array("legacy_feed_ids")
            for (index in 0 until legacy.length()) {
                val alias = legacy.opt(index) as? String ?: BackupValidation.fail("旧订阅标识类型无效。")
                feedAliases.add(alias, id)
            }
        }
        if (feedRows.any { it.deleted() }) warnings += "已跳过备份中的删除标记及其无效关联；不会删除 Android 现有资料库内容。"

        for (row in episodeRows.filterNot { it.deleted() }.sortedBy { BackupValidation.date(it.value("changed_at")) ?: 0 }) {
            BackupValidation.ensureNotInterrupted()
            val oldId = row.requiredText("id")
            if (!episodesByOldId.add(oldId) || episodeAliases.isBlocked(oldId)) BackupValidation.fail("备份存在重复或相互冲突的单集 ID。")
            val oldFeedId = row.requiredText("feed_id")
            val feedId = feedAliases.resolve(oldFeedId)
            if (feedId == null) {
                warnings += "已跳过找不到所属订阅或订阅关联有歧义的单集。"
                continue
            }
            val guid = row.requiredText("identity").trim()
            val id = FeedIdentity.episodeId(feedId, guid)
            paidEpisodeId(row)?.let { eid ->
                val previous = paidEpisodeIds.put(id, eid)
                if (previous != null && previous != eid) BackupValidation.fail("同一单集的付费身份相互冲突。")
            }
            val progress = row.number("playback_position")
            if (progress < 0 || progress * 1000.0 >= Long.MAX_VALUE.toDouble()) BackupValidation.fail("播放进度超出范围。")
            val duration = row.number("duration_seconds")
            if (duration < 0) BackupValidation.fail("单集时长无效。")
            val rawAudio = row.text("audio_url")
            // Never use a supplied media URL as paid audio or as proof of the portable paid identity.
            val paid = id in paidEpisodeIds
            val audio = if (paid) null else http(rawAudio)
            if (!paid && audio == null && !rawAudio.isNullOrEmpty()) warnings += "已忽略不可移植的音频地址（含 iOS 本地或绝对路径）；条目仍保留。"
            val portableRow = if (paid) JSONObject(row.toString()).put("audio_url", JSONObject.NULL)
                .put("xiaoyuzhou_paid_episode_id", paidEpisodeIds.getValue(id)) else row
            val previous = episodes[id]
            episodes[id] = Episode(
                id = id, feedId = feedId, guid = guid, title = row.requiredText("title"), audioUrl = audio.orEmpty(),
                description = row.text("description", "").orEmpty(), author = row.text("author", "").orEmpty(),
                artworkUrl = http(row.text("artwork_url")), publishedAt = BackupValidation.date(row.value("published_at")) ?: 0,
                durationSeconds = duration, favorite = row.flag("is_favorite") || previous?.favorite == true,
                saved = row.flag("is_saved") || previous?.saved == true,
                playedAt = BackupValidation.date(row.value("played_at")),
                changedAt = BackupValidation.date(row.value("changed_at")) ?: 0,
                compatibilityJson = portableRow.toString(),
                positionMs = (progress * 1000.0).toLong(), played = BackupValidation.date(row.value("played_at")) != null,
            )
            episodeAliases.addPrimary(oldId, id)
            episodeAliases.add(id, id)
            episodeAliases.add(FeedIdentity.episodeId(oldFeedId, guid), id)
        }
        if (episodeRows.any { it.deleted() }) warnings += "已跳过备份中的删除标记及其无效关联；不会删除 Android 现有资料库内容。"

        val artwork = linkedMapOf<String, String>()
        for (custom in manifest.array("feedCustomizations").objects().sortedBy {
            BackupValidation.date(it.value("changedAt"), numericSwiftDate = false) ?: 0
        }) {
            BackupValidation.ensureNotInterrupted()
            val id = feedAliases.resolve(custom.requiredText("id")) ?: continue
            val feed = feeds[id] ?: continue
            feeds[id] = feed.copy(
                title = custom.text("customTitle") ?: feed.title,
                description = custom.text("customDescription") ?: feed.description,
                customTitle = custom.text("customTitle"), customDescription = custom.text("customDescription"),
                modifiedAt = BackupValidation.date(custom.value("changedAt"), numericSwiftDate = false) ?: feed.modifiedAt,
                compatibilityJson = BackupCompatibility.read(feed.compatibilityJson).also {
                    BackupCompatibility.extra(it).put("customization", custom)
                }.toString(),
            )
            custom.text("artworkFilename")?.let { filename ->
                val path = if (safeFilename(filename)) "resources/PlaylistArtwork/$filename" else null
                if (path != null && path in paths) artwork[id] = path
                else warnings += "部分自定义封面没有安全且已声明的相对资源，已跳过；不会读取 iOS 绝对路径。"
            }

        }
        val downloads = linkedMapOf<String, String>()
        val documents = linkedMapOf<String, EpisodeDocument>()
        for (details in manifest.array("episodeDetails").objects()) {
            BackupValidation.ensureNotInterrupted()
            BackupValidation.date(details.value("downloadedAt"), numericSwiftDate = false)
            val feedId = feedAliases.resolve(details.requiredText("feedID"))
            val tupleId = feedId?.let { FeedIdentity.episodeId(it, details.requiredText("identity")) }
            val oldId = details.requiredText("id")
            val mapped = episodeAliases.resolve(oldId)
            // An ID must not override a conflicting feed/GUID tuple; never match on a bare GUID.
            val id = (mapped ?: tupleId)?.takeIf {
                !episodeAliases.isBlocked(oldId) && !episodeAliases.isAmbiguous(oldId) && it == tupleId && it in episodes
            }
            if (id == null) {
                warnings += "部分单集详情没有唯一且一致的订阅/GUID 关联，已跳过。"
                continue
            }
            details.text("downloadedRelativePath")?.let { relative ->
                val safe = try { BackupValidation.path(relative) } catch (_: BackupFormatException) { null }
                val path = safe?.let { "resources/Downloads/$it" }
                if (path != null && path in paths) downloads[id] = path
                else warnings += "部分下载没有安全且已声明的相对资源，已跳过；不会读取 iOS 绝对路径。"
            }
            val episode = episodes.getValue(id)
            val paidId = paidEpisodeIds[id]
            val transcriptId = XiaoyuzhouIdentity.pageId(details.text("lyricsURLString"), "episode")
            if (paidId != null && transcriptId != null && paidId != transcriptId)
                BackupValidation.fail("付费单集身份与逐字稿关联不一致。")
            val lyricsLocator = details.text("lyricsURLString")?.takeIf { locator ->
                cc.feedtune.android.accounts.XiaoyuzhouIdentity.httpUrl(locator)?.fragment == "rssmusic-transcript"
            }
            val validatedLocator = lyricsLocator?.takeIf { locator ->
                val feed = feedId?.let(feeds::get) ?: return@takeIf false
                val identity = runCatching {
                    cc.feedtune.android.accounts.XiaoyuzhouIdentity.episode(episode.guid, episode.audioUrl, feed.sourceUrl, locator)
                }.getOrNull()
                identity != null && (episode.transcriptUrl.isNullOrBlank() || episode.transcriptUrl == locator) && http(locator, keepFragment = true) != null
            }
            if (lyricsLocator != null && validatedLocator == null) warnings += "已忽略与单集身份不符的小宇宙逐字稿关联。"
            val musicMatch = if (feeds[episode.feedId]?.mode == PlaybackMode.MUSIC)
                cc.feedtune.android.text.MatchedMusicMetadata.parse(details.opt("lyricsText") as? String) else null
            episodes[id] = episode.copy(
                title = musicMatch?.title ?: episode.title,
                author = musicMatch?.artist ?: episode.author,
                artworkUrl = musicMatch?.artworkUrl ?: episode.artworkUrl,
                transcriptUrl = validatedLocator ?: episode.transcriptUrl,
                compatibilityJson = BackupCompatibility.read(episode.compatibilityJson).also {
                BackupCompatibility.extra(it).put("details", details)
            }.toString())
            BackupDocuments.fromDetails(id, details, warnings)?.let { documents[id] = it }
        }
        // Details are scoped by feed/GUID above. A field alone or an arbitrary audio_url is insufficient.
        for ((id, eid) in paidEpisodeIds) {
            BackupValidation.ensureNotInterrupted()
            val episode = episodes.getValue(id)
            val feed = feeds.getValue(episode.feedId)
            val guid = if (XiaoyuzhouIdentity.isId(episode.guid) && XiaoyuzhouIdentity.pageId(feed.sourceUrl, "episode") != null)
                "xiaoyuzhou:${episode.guid}" else episode.guid
            if (XiaoyuzhouIdentity.episode(guid, "", feed.sourceUrl, episode.transcriptUrl)?.id != eid)
                BackupValidation.fail("付费单集身份缺少一致的 GUID 或逐字稿关联。")
            episodes[id] = episode.copy(audioUrl = XiaoyuzhouPaidAudio.locator(eid))
        }
        var playlists = readPlaylists(snapshot, feedAliases, episodeAliases, episodes, warnings)
        val playlistArtwork = linkedMapOf<String, String>()
        for (custom in manifest.array("playlistCustomizations").objects()) {
            val id = custom.requiredText("id")
            val index = playlists.indexOfFirst { it.id == id }
            if (index < 0) continue
            val list = playlists[index]
            val raw = BackupCompatibility.read(list.compatibilityJson)
            BackupCompatibility.extra(raw).put("customization", custom)
            val filename = custom.text("artworkFilename")
            if (filename != null && safeFilename(filename) && "resources/PlaylistArtwork/$filename" in paths)
                playlistArtwork[id] = "resources/PlaylistArtwork/$filename"
            playlists = playlists.toMutableList().also { it[index] = list.copy(compatibilityJson = raw.toString()) }
        }
        var androidSettingsJson: String? = null
        val extensions = manifest.optJSONObject("androidExtensions")
        if (extensions != null && extensions.integer("version", 0) == 1L) {
            androidSettingsJson = BackupAndroidSettings.remap(extensions.optJSONObject("settings")?.toString(), feedAliases.export())
            extensions.optJSONObject("feedArtworkUrls")?.let { urls ->
                for (oldId in urls.keys()) {
                    val id = feedAliases.resolve(oldId) ?: continue
                    val url = http(urls.text(oldId)) ?: continue
                    feeds[id]?.let { feed -> feeds[id] = feed.copy(customArtworkUrl = url) }
                }
            }
            val stateIds = hashSetOf<String>()
            for (raw in extensions.array("episodeStates").objects()) {
                val id = episodeAliases.resolve(raw.requiredText("episodeId")) ?: continue
                val episode = episodes[id] ?: continue
                if (!stateIds.add(id)) BackupValidation.fail("Android 单集状态重复。")
                val dismissed = if (raw.value("newEpisodesDismissedAt") == null) null else raw.integer("newEpisodesDismissedAt").also {
                    if (it !in 0..64_092_211_200_000L) BackupValidation.fail("新单集移出时间无效。")
                }
                val chaptersUrl = raw.text("chaptersUrl")?.let(::http)
                episodes[id] = episode.copy(newEpisodesDismissedAt = dismissed, chaptersUrl = chaptersUrl ?: episode.chaptersUrl)
            }
            extensions.optJSONObject("playlistArtworkUrls")?.let { urls ->
                playlists = playlists.map { list -> list.copy(artworkUrl = http(urls.text(list.id)) ?: list.artworkUrl) }
            }
            for (raw in extensions.array("documents").objects()) {
                val id = episodeAliases.resolve(raw.requiredText("episodeId")) ?: continue
                documents[id] = BackupDocuments.fromAndroid(id, raw)
            }
        }
        return DecodedBackup(
            feeds = feeds.values.toList(), episodes = episodes.values.toList(), playlists = playlists,
            episodeDownloads = downloads, feedArtwork = artwork, resources = resources, warnings = warnings.toList(),
            documents = documents.values.toList(), organizationJson = organization,
            androidSettingsJson = androidSettingsJson, feedIdAliases = feedAliases.export(), episodeIdAliases = episodeAliases.export(), playlistArtwork = playlistArtwork,
            deletedRecordsJson = BackupDeletedRecords.fromSnapshot(snapshot),
        )
    }

    private fun readResources(manifest: JSONObject, version: Long): List<BackupResource> {
        val seen = hashSetOf<String>()
        var total = 0L
        val resources = manifest.array("files", required = true).objects().map { row ->
            BackupValidation.ensureNotInterrupted()
            val path = BackupValidation.path(row.requiredText("path"))
            if (!path.startsWith("resources/") || !seen.add(path)) BackupValidation.fail("资源路径无效或重复。")
            val count = row.integer("byteCount")
            if (count < 0 || count > BackupValidation.MAX_BYTES - total) BackupValidation.fail("资源总大小超过 2 GiB 限制。")
            total += count
            val hash = row.requiredText("sha256")
            if (!hash.matches(Regex("[0-9a-fA-F]{64}"))) BackupValidation.fail("资源 SHA-256 格式无效。")
            if ((path == "resources/ListeningStatistics" || path.startsWith("resources/ListeningStatistics/")) &&
                (version < 2 || path != BackupValidation.STATISTICS)
            ) BackupValidation.fail("收听统计资源路径或版本无效。")
            BackupResource(path, hash.lowercase(), count)
        }
        if (resources.size + 1 > BackupValidation.MAX_FILES) BackupValidation.fail("备份文件数超过 10000 限制。")
        if (version >= 2 && BackupValidation.STATISTICS !in seen) BackupValidation.fail("v2/v3 备份缺少收听统计资源声明。")
        return resources
    }

    private fun readPlaylists(
        snapshot: JSONObject, feeds: Aliases, episodes: Aliases, episodeModels: Map<String, Episode>, warnings: MutableSet<String>,
    ): List<LibraryPlaylist> {
        val allLists = snapshot.array("playlists", required = true).objects()
        val allEntries = snapshot.array("playlist_entries", required = true).objects()
        if (allLists.any { it.deleted() } || allEntries.any { it.deleted() }) {
            warnings += "已跳过备份中的删除标记及其无效关联；不会删除 Android 现有资料库内容。"
        }
        val listIds = hashSetOf<String>()
        val entryIds = hashSetOf<String>()
        val entries = allEntries.filterNot { it.deleted() }.onEach {
            if (!entryIds.add(it.requiredText("id"))) BackupValidation.fail("备份存在重复歌单成员 ID。")
        }.sortedWith(compareBy<JSONObject> { it.integer("manual_sort_index", 0) }
            .thenBy { BackupValidation.date(it.value("added_at")) ?: 0 }
            .thenBy { it.requiredText("id") }).groupBy { it.requiredText("playlist_id") }
        val result = allLists.filterNot { it.deleted() }.sortedWith(compareBy<JSONObject> { it.integer("manual_sort_index", 0) }
            .thenBy { BackupValidation.date(it.value("created_at")) ?: 0 }
            .thenBy { it.requiredText("id") }).map { row ->
            BackupValidation.ensureNotInterrupted()
            val id = row.requiredText("id")
            if (!listIds.add(id)) BackupValidation.fail("备份存在重复歌单 ID。")
            val kind = row.requiredText("member_kind")
            if (kind !in setOf("feed", "episode")) BackupValidation.fail("歌单成员类型无效。")
            val feedIds = mutableListOf<String>()
            val episodeIds = mutableListOf<String>()
            for (entry in entries[id].orEmpty()) {
                BackupValidation.ensureNotInterrupted()
                val entryKind = entry.requiredText("member_kind")
                val target = when (entryKind) {
                    "feed" -> entry.text("feed_id")?.let(feeds::resolve)
                    "episode" -> entry.text("episode_id")?.let(episodes::resolve)?.takeIf { episodeId ->
                        entry.text("feed_id")?.let { feeds.resolve(it) == episodeModels[episodeId]?.feedId } ?: true
                    }
                    else -> null
                }
                if (target == null || entryKind != kind) {
                    warnings += "已跳过无目标、删除目标、歧义或类型不一致的歌单成员；不会用其他字段猜测关联。"
                    continue
                }
                if (entryKind == "feed") feedIds += target else episodeIds += target
            }
            LibraryPlaylist(
                id, row.requiredText("name"), mode(row.requiredText("mode")), feedIds, episodeIds,
                icon = row.text("icon", "").orEmpty(), isVisible = if (row.value("is_visible") == null) true else row.flag("is_visible"),
                modifiedAt = BackupValidation.date(row.value("modified_at")) ?: 0,
                compatibilityJson = JSONObject(row.toString()).also {
                    BackupCompatibility.extra(it).put("entries", JSONArray(entries[id].orEmpty()))
                }.toString(),
            )
        }
        if (entries.keys.any { it !in listIds }) warnings += "已跳过所属歌单不存在或已删除的成员。"
        return result
    }

    private fun mode(raw: String): PlaybackMode = when (raw) {
        "podcast" -> PlaybackMode.PODCAST
        "music" -> PlaybackMode.MUSIC
        "audiobook" -> PlaybackMode.AUDIOBOOK
        else -> BackupValidation.fail("不支持此播放模式。")
    }

    private fun paidEpisodeId(row: JSONObject): String? = row.text("xiaoyuzhou_paid_episode_id")?.also { eid ->
        try { XiaoyuzhouPaidAudio.locator(eid) }
        catch (_: IllegalArgumentException) { BackupValidation.fail("付费单集身份字段无效。") }
    }

    private fun http(raw: String?, keepFragment: Boolean = false): String? = raw?.let {
        try { if (keepFragment) FeedIdentity.checkedUrl(it).toString() else FeedIdentity.canonicalSource(it) }
        catch (_: IllegalArgumentException) { null }
    }

    private fun safeFilename(value: String): Boolean = value.isNotEmpty() && '/' !in value &&
        try { BackupValidation.path(value); true } catch (_: BackupFormatException) { false }

    private class Aliases(private val warnings: MutableSet<String>, private val blocked: Set<String>) {
        private val primary = hashMapOf<String, String>()
        private val mappings = hashMapOf<String, MutableSet<String>>()
        fun addPrimary(old: String, new: String) { primary[old] = new }
        fun add(old: String, new: String) { if (old.isNotBlank()) mappings.getOrPut(old) { linkedSetOf() }.add(new) }
        fun export(): Map<String, String> = (primary.keys + mappings.keys).mapNotNull { old ->
            resolve(old)?.let { old to it }
        }.toMap()
        fun isBlocked(old: String): Boolean = old in blocked
        fun isAmbiguous(old: String): Boolean = old !in primary && (mappings[old]?.size ?: 0) > 1
        fun resolve(old: String): String? {
            if (isBlocked(old)) return null
            // A declared row ID outranks someone else's legacy or source-URL alias.
            primary[old]?.let { return it }
            val targets = mappings[old] ?: return null
            if (targets.size != 1) warnings += "部分旧 ID 对应多个条目，歧义关联已跳过。"
            return targets.singleOrNull()
        }
    }
}
