package cc.feedtune.android.data

import androidx.room.withTransaction
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.accounts.XiaoyuzhouTranscriptSource
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.text.DocumentParseException
import cc.feedtune.android.text.DescriptionChapterParser
import cc.feedtune.android.text.DocumentResourceException
import cc.feedtune.android.text.MAX_OFFSET_MS
import cc.feedtune.android.text.OkHttpPublisherDocumentFetcher
import cc.feedtune.android.text.ParsedDocument
import cc.feedtune.android.text.PublisherDocumentFetcher
import cc.feedtune.android.text.TextDocumentParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class RoomLocalContentRepository(
    private val database: LibraryDatabase,
    scope: CoroutineScope,
    private val now: () -> Long,
) : LocalContentRepository {
    private val dao = database.localContentDao()
    private val library = database.libraryDao()
    private val state = MutableStateFlow(LocalFeatures())
    override val features: StateFlow<LocalFeatures> = state.asStateFlow()
    internal var platformAccounts: cc.feedtune.android.accounts.PlatformAccountStore? = null
    internal var chapterClient: BilibiliChapterClient = BilibiliChapterClient()
    internal var publisherFetcher: PublisherDocumentFetcher = OkHttpPublisherDocumentFetcher()
    internal var episodeNotesClient = XiaoyuzhouEpisodeClient()
    private val xiaoyuzhouAssociations = RoomXiaoyuzhouAssociationRepository(database, now)
    private val publisherLocks = ConcurrentHashMap<String, Mutex>()
    private val publicationLock = Mutex()
    private val publisherCacheLock = Mutex()
    private var publisherCacheGeneration = 0L

    init {
        scope.launch {
            database.invalidationTracker.createFlow(*LOCAL_CONTENT_TABLES, "imported_playlists")
                .collect { publishFeatures() }
        }
    }

    override suspend fun createPlaylist(title: String, mode: PlaybackMode): String = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        dao.insertPlaylist(LocalPlaylistEntity(id, playlistTitle(title), mode.name, now().coerceAtLeast(0)))
        publishFeatures()
        id
    }

    override suspend fun renamePlaylist(id: String, title: String): Unit = withContext(Dispatchers.IO) {
        val checked = playlistTitle(title)
        database.withTransaction {
            val local = dao.playlist(id)
            if (local != null) dao.updatePlaylist(local.copy(title = checked, modifiedAt = now()))
            else {
                val imported = requireNotNull(library.playlist(id)) { "播放列表不存在，请刷新后重试" }
                library.savePlaylist(imported.copy(name = checked, modifiedAt = now()))
            }
        }
        publishFeatures()
    }

    override suspend fun deletePlaylist(id: String): Unit = withContext(Dispatchers.IO) {
        database.withTransaction {
            val local = dao.readFeatures().playlists.firstOrNull { it.id == id }
            val removed = if (local != null) cc.feedtune.android.backup.BackupDeletedRecords.playlist(local, now())
                else library.playlist(id)?.toModel()?.let { cc.feedtune.android.backup.BackupDeletedRecords.playlist(it, now()) }
            if (removed != null) {
                val metadata = database.backupMetadataDao()
                metadata.put(BackupMetadataEntity("deletedRecords", cc.feedtune.android.backup.BackupDeletedRecords.merge(metadata.value("deletedRecords"), removed)!!))
            }
            dao.deletePlaylist(id); library.deletePlaylist(id)
        }
        publishFeatures()
    }

    override suspend fun setPlaylistItems(id: String, episodeIds: List<String>): Unit = withContext(Dispatchers.IO) {
        require(episodeIds.size <= 20_000) { "单个播放列表最多支持 20000 项" }
        require(episodeIds.distinct().size == episodeIds.size) { "播放列表不能包含重复单集" }
        database.withTransaction {
            val local = dao.playlist(id)
            val imported = if (local == null) library.playlist(id) else null
            val mode = requireNotNull(local?.mode ?: imported?.mode) { "播放列表不存在，请刷新后重试" }
            val feedIds = jsonStrings(local?.feedIds ?: imported?.feedIds ?: "[]")
            require(episodeIds.isEmpty() || feedIds.isEmpty()) { "节目或书籍集合不能混入单集，请新建单集列表" }
            tombstoneRemovedMembers(local, imported, feedIds, episodeIds)
            val modes = library.allFeeds().associate { it.id to it.mode }
            val episodes = library.allEpisodes().associateBy { it.id }
            for (episodeId in episodeIds) {
                val episode = requireNotNull(episodes[episodeId]) { "单集不存在，请刷新播放列表" }
                require(modes[episode.feedId] == mode) { "播放列表只能包含同一模式的单集" }
            }
            if (local != null) {
                dao.updatePlaylist(local.copy(modifiedAt = now()))
                dao.deletePlaylistItems(id)
                if (episodeIds.isNotEmpty()) dao.insertPlaylistItems(episodeIds.mapIndexed { position, episodeId -> PlaylistItemEntity(id, position, episodeId) })
            } else library.savePlaylist(requireNotNull(imported).copy(episodeIds = org.json.JSONArray(episodeIds).toString(), modifiedAt = now()))
        }
        publishFeatures()
    }

    override suspend fun setPlaylistFeeds(id: String, feedIds: List<String>): Unit = withContext(Dispatchers.IO) {
        require(feedIds.size <= 20_000 && feedIds.distinct().size == feedIds.size) { "集合过大或存在重复成员" }
        database.withTransaction {
            val local = dao.playlist(id)
            val imported = if (local == null) library.playlist(id) else null
            val mode = requireNotNull(local?.mode ?: imported?.mode) { "集合不存在" }
            require(mode != PlaybackMode.MUSIC.name) { "音乐列表使用歌曲成员" }
            val episodeIds = if (local != null) dao.playlistItems().filter { it.playlistId == id }.map { it.episodeId }
                else jsonStrings(requireNotNull(imported).episodeIds)
            require(feedIds.isEmpty() || episodeIds.isEmpty()) { "单集列表不能混入节目或书籍，请新建集合" }
            tombstoneRemovedMembers(local, imported, feedIds, episodeIds)
            for (feedId in feedIds) require(library.feed(feedId)?.mode == mode) { "集合只能包含同模式的节目或书籍" }
            if (local != null) dao.updatePlaylist(local.copy(feedIds = org.json.JSONArray(feedIds).toString(), modifiedAt = now()))
            else library.savePlaylist(requireNotNull(imported).copy(feedIds = org.json.JSONArray(feedIds).toString(), modifiedAt = now()))
        }
        publishFeatures()
    }

    override suspend fun updatePlaylist(playlist: cc.feedtune.android.core.LocalPlaylist): Unit = withContext(Dispatchers.IO) {
        val title = playlistTitle(playlist.title)
        require(playlist.icon.length <= 100) { "图标名称过长" }
        database.withTransaction {
            val existing = dao.playlist(playlist.id)
            if (existing != null) {
                playlist.artworkUrl?.takeIf { it.isNotBlank() && it != existing.artworkUrl }?.let { FeedIdentity.checkedUrl(it) }
                dao.updatePlaylist(existing.copy(title = title, icon = playlist.icon, isVisible = playlist.isVisible,
                    artworkUrl = playlist.artworkUrl, modifiedAt = now()))
            }
            else {
                val imported = requireNotNull(library.playlist(playlist.id)) { "集合不存在" }
                playlist.artworkUrl?.takeIf { it.isNotBlank() && it != imported.artworkUrl }?.let { FeedIdentity.checkedUrl(it) }
                library.savePlaylist(imported.copy(name = title, icon = playlist.icon, isVisible = playlist.isVisible,
                    artworkUrl = playlist.artworkUrl, modifiedAt = now()))
            }
        }
        publishFeatures()
    }

    override suspend fun recordListening(episodeId: String, mode: PlaybackMode, startedAt: Long, listenedMs: Long): Unit = withContext(Dispatchers.IO) {
        val adjustedStart = ListeningRules.startedAt(startedAt, listenedMs, now())
        database.withTransaction {
            val episode = requireNotNull(library.episode(episodeId)) { "无法记录收听：单集已删除" }
            require(library.feed(episode.feedId)?.mode == mode.name) { "收听记录模式与单集不一致" }
            val metadata = database.backupMetadataDao()
            val deviceId = metadata.value("androidDeviceId") ?: UUID.randomUUID().toString().also {
                metadata.put(BackupMetadataEntity("androidDeviceId", it))
            }
            // Playback checkpoints/seeks never create records. Zero-duration service ticks are ignored.
            if (listenedMs > 0) dao.insertListening(ListeningEntity(episodeId = episodeId, mode = mode.name,
                startedAt = adjustedStart, listenedMs = listenedMs, portableId = UUID.randomUUID().toString(),
                deviceId = deviceId, sessionId = UUID.randomUUID().toString(), feedId = episode.feedId,
                feedTitle = library.feed(episode.feedId)?.toModel()?.title.orEmpty()))
        }
    }

    override suspend fun clearListening(): Unit = withContext(Dispatchers.IO) { dao.clearListening() }

    override suspend fun importDocument(episodeId: String, filename: String, content: String): Unit = withContext(Dispatchers.IO) {
        val name = filename.substringAfterLast('/').substringAfterLast('\\').trim()
        require(name.isNotEmpty() && name.length <= 255 && name.none { it.isISOControl() }) { "请选择有效的文本文件名（最长 255 字符）" }
        val parsed = TextDocumentParser.parse(name, content)
        database.withTransaction {
            requireNotNull(library.episode(episodeId)) { "无法导入文本：单集已删除" }
            val kind = if (parsed.chapters.isNotEmpty()) IMPORTED_CHAPTERS else IMPORTED_TEXT
            replaceDocument(episodeId, kind, "local:$name", parsed)
        }
        publishFeatures()
    }

    override suspend fun loadPublisherDocument(episodeId: String): Unit = withContext(Dispatchers.IO) {
        publisherLocks.getOrPut(episodeId) { Mutex() }.withLock {
            val generation = publisherCacheLock.withLock { publisherCacheGeneration }
            val before = library.episode(episodeId) ?: throw DocumentResourceException("无法加载发布方文本：单集已删除")
            val feed = library.feed(before.feedId)
            // Resolve only the declared URL here: tracking audio is not evidence that this text is an account resource.
            val hasPublisherTranscript = !before.transcriptUrl.isNullOrBlank() &&
                XiaoyuzhouIdentity.episode("", "", transcriptUrl = before.transcriptUrl) == null
            val accountSource = (if (hasPublisherTranscript) null else xiaoyuzhouAssociations.transcriptSource(episodeId))
                ?: XiaoyuzhouTranscriptSource(before.guid, before.audioUrl, feed?.sourceUrl, before.transcriptUrl)
            val hasExplicitAssociation = accountSource.transcriptUrl != before.transcriptUrl
            val accounts = platformAccounts
            val isAccountTranscript = !hasPublisherTranscript && accounts != null && XiaoyuzhouIdentity.episode(
                accountSource.identity, accountSource.audioUrl, accountSource.feedUrl, accountSource.transcriptUrl,
            ) != null
            val nativeVideo = BilibiliChapterSource.fromUrl(before.audioUrl)
            val descriptionChapters = DescriptionChapterParser.parse(before.description,
                (before.durationSeconds.takeIf { it.isFinite() && it > 0 }?.times(1000))?.toLong() ?: 0)
            val descriptionDocument = descriptionChapters.takeIf { it.isNotEmpty() }?.let {
                DESCRIPTION_CHAPTER_SOURCE to ParsedDocument(chapters = it)
            }
            if (!isAccountTranscript && before.transcriptUrl.isNullOrBlank() && before.chaptersUrl.isNullOrBlank() && nativeVideo == null && descriptionDocument == null) {
                throw DocumentResourceException("该单集未提供字幕或章节资源，请刷新订阅或导入本地文件")
            }
            suspend fun load(url: String?, chapters: Boolean): Pair<String, ParsedDocument>? {
                if (url.isNullOrBlank()) return null
                val label = if (chapters) "章节" else "字幕"
                try {
                    val resource = publisherFetcher.fetch(url)
                    val parsed = TextDocumentParser.parse(if (chapters) "chapters.json" else resource.finalUrl,
                        resource.content, resource.contentType)
                    if (chapters && parsed.chapters.isEmpty() || !chapters && parsed.cues.isEmpty()) {
                        throw DocumentParseException("$label 资源不包含有效$label")
                    }
                    // Store the declared URL as identity, not a rotating CDN redirect target.
                    return url to parsed
                } catch (exception: DocumentParseException) {
                    throw DocumentResourceException("发布方$label 格式无效：${exception.message}", exception)
                } catch (exception: java.io.IOException) {
                    throw DocumentResourceException("加载发布方$label 失败：${exception.message}", exception)
                }
            }
            // All resources must succeed before any cached publisher content is replaced.
            val text = if (isAccountTranscript) {
                when (val outcome = requireNotNull(accounts).transcript(accountSource)) {
                    is AccountContentOutcome.Available -> {
                        val parsed = TextDocumentParser.parse("xiaoyuzhou.json", outcome.value.json, "application/json")
                        if (parsed.cues.isEmpty()) throw DocumentResourceException("小宇宙逐字稿不包含有效字幕，已保留现有文本")
                        outcome.value.locator to parsed
                    }
                    AccountContentOutcome.Absent -> throw DocumentResourceException("小宇宙确认该单集暂无逐字稿，已保留现有文本")
                    AccountContentOutcome.LoginRequired -> throw DocumentResourceException("请在设置中登录小宇宙后重试，已保留现有文本")
                    AccountContentOutcome.Forbidden -> throw DocumentResourceException("当前账号没有逐字稿权限或需要验证，已保留现有文本")
                    is AccountContentOutcome.RateLimited -> throw DocumentResourceException("小宇宙请求过于频繁，请稍后重试，已保留现有文本")
                    AccountContentOutcome.NetworkFailure -> throw DocumentResourceException("小宇宙网络请求失败，请重试，已保留现有文本")
                    AccountContentOutcome.InvalidResponse -> throw DocumentResourceException("小宇宙返回格式无效，请稍后重试，已保留现有文本")
                    AccountContentOutcome.UnrecognizedSource -> throw DocumentResourceException("缺少可靠的小宇宙单集关联，请从官方单集地址重新添加")
                }
            } else load(before.transcriptUrl, false)
            val chapters = if (before.chaptersUrl.isNullOrBlank() && nativeVideo != null) {
                val rows = chapterClient.chapters(nativeVideo)
                if (rows.isEmpty() && text == null && descriptionDocument == null) throw DocumentResourceException("B 站暂无原生章节，已保留现有文本")
                if (rows.isEmpty()) descriptionDocument else before.audioUrl to ParsedDocument(chapters = rows.map {
                    cc.feedtune.android.core.Chapter(it.title, it.startMs)
                })
            } else load(before.chaptersUrl, true) ?: descriptionDocument
            currentCoroutineContext().ensureActive()
            publisherCacheLock.withLock {
                if (generation != publisherCacheGeneration) {
                    throw DocumentResourceException("加载期间发布方文本缓存已清除，请重新加载")
                }
                database.withTransaction {
                    val current = library.episode(episodeId) ?: throw DocumentResourceException("加载期间单集已删除，请刷新后重试")
                    if (before.transcriptUrl != current.transcriptUrl || before.chaptersUrl != current.chaptersUrl ||
                        before.audioUrl != current.audioUrl || before.guid != current.guid || before.description != current.description) {
                        throw DocumentResourceException("加载期间发布方资源地址已更新，请重试")
                    }
                    if (isAccountTranscript) {
                        if (library.feed(current.feedId)?.sourceUrl != feed?.sourceUrl) {
                            throw DocumentResourceException("单集来源已改变，请重试")
                        }
                        if (hasExplicitAssociation && xiaoyuzhouAssociations.transcriptSource(episodeId)?.transcriptUrl != accountSource.transcriptUrl) {
                            throw DocumentResourceException("小宇宙关联已改变，请重新加载")
                        }
                    }
                    if (text == null) dao.deleteSource(episodeId, PUBLISHER_TEXT)
                    if (chapters == null) dao.deleteSource(episodeId, PUBLISHER_CHAPTERS)
                    text?.let { replaceDocument(episodeId, PUBLISHER_TEXT, it.first, it.second) }
                    chapters?.let { replaceDocument(episodeId, PUBLISHER_CHAPTERS, it.first, it.second) }
                }
            }
            publishFeatures()
        }
    }

    override suspend fun matchXiaoyuzhouTranscript(episodeId: String) = loadXiaoyuzhouTranscript(episodeId, automatic = false)

    override suspend fun loadAutomaticTranscript(episodeId: String) = loadXiaoyuzhouTranscript(episodeId, automatic = true)

    private suspend fun loadXiaoyuzhouTranscript(episodeId: String, automatic: Boolean): Unit = withContext(Dispatchers.IO) {
        publisherLocks.getOrPut(episodeId) { Mutex() }.withLock {
            val generation = publisherCacheLock.withLock { publisherCacheGeneration }
            val before = library.episode(episodeId) ?: throw DocumentResourceException("单集已删除，请刷新后重试")
            val feed = library.feed(before.feedId)
            if (automatic && (feed?.mode != PlaybackMode.PODCAST.name || dao.hasTextCues(episodeId))) return@withLock
            val source = xiaoyuzhouAssociations.transcriptSource(episodeId)
                ?: XiaoyuzhouTranscriptSource(before.guid, before.audioUrl, feed?.sourceUrl, before.transcriptUrl)
            if (XiaoyuzhouIdentity.episode(source.identity, source.audioUrl, source.feedUrl, source.transcriptUrl) == null) {
                if (automatic) return@withLock
                throw DocumentResourceException("缺少可靠的小宇宙单集关联，请先在节目详情中关联小宇宙")
            }
            val accounts = platformAccounts ?: throw DocumentResourceException("请在设置中登录小宇宙后重试")
            val transcript = when (val outcome = accounts.transcript(source)) {
                is AccountContentOutcome.Available -> outcome.value
                AccountContentOutcome.Absent -> throw DocumentResourceException("小宇宙确认该单集暂无逐字稿，已保留现有文本")
                AccountContentOutcome.LoginRequired -> throw DocumentResourceException("请在设置中登录小宇宙后重试，已保留现有文本")
                AccountContentOutcome.Forbidden -> throw DocumentResourceException("当前账号没有逐字稿权限或需要验证，已保留现有文本")
                is AccountContentOutcome.RateLimited -> throw DocumentResourceException("小宇宙请求过于频繁，请稍后重试，已保留现有文本")
                AccountContentOutcome.NetworkFailure -> throw DocumentResourceException("小宇宙网络请求失败，请重试，已保留现有文本")
                AccountContentOutcome.InvalidResponse -> throw DocumentResourceException("小宇宙返回格式无效，请稍后重试，已保留现有文本")
                AccountContentOutcome.UnrecognizedSource -> throw DocumentResourceException("缺少可靠的小宇宙单集关联，请先在节目详情中关联小宇宙")
            }
            val parsed = TextDocumentParser.parse("xiaoyuzhou.json", transcript.json, "application/json")
            if (parsed.cues.isEmpty()) throw DocumentResourceException("小宇宙逐字稿不包含有效字幕，已保留现有文本")
            currentCoroutineContext().ensureActive()
            publisherCacheLock.withLock {
                if (generation != publisherCacheGeneration) throw DocumentResourceException("加载期间文本缓存已清除，请重新匹配")
                database.withTransaction {
                    val current = library.episode(episodeId) ?: throw DocumentResourceException("加载期间单集已删除")
                    val currentSource = xiaoyuzhouAssociations.transcriptSource(episodeId)
                        ?: XiaoyuzhouTranscriptSource(current.guid, current.audioUrl, library.feed(current.feedId)?.sourceUrl, current.transcriptUrl)
                    if (currentSource != source) throw DocumentResourceException("小宇宙单集来源已改变，请重新匹配")
                    // Importing while a request is pending must still win over automatic content.
                    if (!automatic || !dao.hasTextCues(episodeId)) {
                        replaceDocument(episodeId, PUBLISHER_TEXT, transcript.locator, parsed)
                    }
                }
            }
            publishFeatures()
        }
    }

    override suspend fun loadChapters(episodeId: String, durationMs: Long): Unit = withContext(Dispatchers.IO) {
        publisherLocks.getOrPut(episodeId) { Mutex() }.withLock {
            val generation = publisherCacheLock.withLock { publisherCacheGeneration }
            val before = library.episode(episodeId) ?: throw DocumentResourceException("无法加载章节：单集已删除")
            val feed = library.feed(before.feedId)
            val nativeVideo = BilibiliChapterSource.fromUrl(before.audioUrl)
            val nativeSource = before.chaptersUrl?.takeIf { it.isNotBlank() }
                ?: before.audioUrl.takeIf { nativeVideo != null }
            val metadataDuration = before.durationSeconds.takeIf { it.isFinite() && it > 0 }?.times(1000)?.toLong() ?: 0
            val fallback = ParsedDocument(chapters = DescriptionChapterParser.parse(before.description,
                durationMs.takeIf { it > 0 } ?: metadataDuration))
            val source = if (nativeSource == null && fallback.chapters.isEmpty()) {
                xiaoyuzhouAssociations.transcriptSource(episodeId)
                    ?: XiaoyuzhouTranscriptSource(before.guid, before.audioUrl, feed?.sourceUrl, before.transcriptUrl)
            } else null
            val publicEpisode = source?.let { XiaoyuzhouIdentity.episode(it.identity, it.audioUrl, it.feedUrl, it.transcriptUrl) }
            val remoteSource = nativeSource ?: publicEpisode?.officialUrl

            suspend fun commit(documentSource: String, parsed: ParsedDocument) {
                currentCoroutineContext().ensureActive()
                publisherCacheLock.withLock {
                    if (generation != publisherCacheGeneration) throw DocumentResourceException("加载期间发布方章节缓存已清除，请重试")
                    database.withTransaction {
                        val current = library.episode(episodeId) ?: throw DocumentResourceException("加载期间单集已删除")
                        if (before.audioUrl != current.audioUrl || before.chaptersUrl != current.chaptersUrl ||
                            before.description != current.description || before.guid != current.guid ||
                            before.feedId != current.feedId || library.feed(current.feedId)?.sourceUrl != feed?.sourceUrl) {
                            throw DocumentResourceException("加载期间章节来源已更新，请重试")
                        }
                        if (publicEpisode != null) {
                            val latestSource = xiaoyuzhouAssociations.transcriptSource(episodeId)
                                ?: XiaoyuzhouTranscriptSource(current.guid, current.audioUrl, feed?.sourceUrl, current.transcriptUrl)
                            if (latestSource != source) throw DocumentResourceException("小宇宙单集关联已改变，请重试")
                        }
                        if (parsed.chapters.isEmpty()) dao.deleteSource(episodeId, PUBLISHER_CHAPTERS)
                        else replaceDocument(episodeId, PUBLISHER_CHAPTERS, documentSource, parsed)
                    }
                }
                publishFeatures()
            }

            // Reuse successfully cached native/URL chapters. Description chapters are refreshed from current metadata.
            val cached = dao.sources().firstOrNull { it.episodeId == episodeId && it.kind == PUBLISHER_CHAPTERS }
            if (remoteSource != null && cached?.source == remoteSource) return@withLock

            // Publish before the network request; neither a slow chapter URL nor account transcript failures hide this.
            commit(DESCRIPTION_CHAPTER_SOURCE, fallback)
            if (remoteSource != null) {
                val parsed = if (!before.chaptersUrl.isNullOrBlank()) {
                    val resource = publisherFetcher.fetch(remoteSource)
                    TextDocumentParser.parse("chapters.json", resource.content, resource.contentType).also {
                        if (it.chapters.isEmpty()) throw DocumentResourceException("发布方章节资源不包含有效章节")
                    }
                } else if (publicEpisode != null) {
                    val notes = episodeNotesClient.notes(publicEpisode.id)
                    ParsedDocument(chapters = DescriptionChapterParser.parse(notes.description,
                        durationMs.takeIf { it > 0 } ?: metadataDuration.takeIf { it > 0 } ?: notes.durationMs))
                } else ParsedDocument(chapters = chapterClient.chapters(requireNotNull(nativeVideo)).map {
                    cc.feedtune.android.core.Chapter(it.title, it.startMs)
                })
                if (parsed.chapters.isNotEmpty()) commit(remoteSource, parsed)
            }
        }
    }

    override suspend fun clearPublisherDocuments(): Unit = withContext(Dispatchers.IO) {
        publisherCacheLock.withLock {
            database.withTransaction { dao.clearPublisherSources() }
            // A download started before the clear must not silently repopulate the cache afterward.
            publisherCacheGeneration++
        }
        publishFeatures()
    }

    override suspend fun setDocumentOffset(episodeId: String, offsetMs: Long): Unit = withContext(Dispatchers.IO) {
        require(offsetMs in -MAX_OFFSET_MS..MAX_OFFSET_MS) { "文本偏移量不能超过正负 24 小时" }
        database.withTransaction {
            requireNotNull(library.episode(episodeId)) { "无法保存文本偏移：单集已删除" }
            val source = dao.sources().filter { it.episodeId == episodeId }.let { rows ->
                rows.firstOrNull { it.kind == IMPORTED_TEXT } ?: rows.firstOrNull { it.kind == PUBLISHER_TEXT }
            }
            dao.saveOffset(DocumentOffsetEntity(episodeId, offsetMs, source?.fingerprint.orEmpty()))
        }
        publishFeatures()
    }

    override suspend fun saveSearch(query: String): Unit = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext
        require(trimmed.length <= 500 && trimmed.none { it.isISOControl() }) { "搜索词包含无效字符或超过 500 字符" }
        database.withTransaction {
            val last = dao.latestSearchTime() ?: -1
            val timestamp = maxOf(now().coerceAtLeast(0), if (last < Long.MAX_VALUE) last + 1 else last)
            dao.saveSearch(SearchEntity(trimmed, timestamp))
            dao.trimSearches()
        }
    }

    override suspend fun clearSearches(): Unit = withContext(Dispatchers.IO) { dao.clearSearches() }

    /** Serialize reads and publication so an older invalidation snapshot cannot overwrite a completed call. */
    internal suspend fun publishFeatures() {
        publicationLock.withLock {
            state.value = database.withTransaction {
                val features = dao.readFeatures()
                val localIds = features.playlists.map { it.id }.toSet()
                val imported = library.allPlaylists().filter { it.id !in localIds }.map { entity ->
                    val p = entity.toModel()
                    cc.feedtune.android.core.LocalPlaylist(p.id, p.name, p.mode, p.episodeIds, p.feedIds,
                        p.icon, p.isVisible, p.artworkUrl, p.modifiedAt, p.compatibilityJson)
                }
                features.copy(playlists = features.playlists + imported)
            }
        }
    }

    private fun playlistTitle(title: String): String = title.trim().also {
        require(it.isNotEmpty() && it.length <= 200 && it.none { char -> char.isISOControl() }) { "播放列表名称不能为空、包含控制字符或超过 200 字符" }
    }

    private suspend fun tombstoneRemovedMembers(
        local: LocalPlaylistEntity?, imported: PlaylistEntity?, nextFeedIds: List<String>, nextEpisodeIds: List<String>,
    ) {
        val current = local?.let { LibraryPlaylist(it.id, it.title, PlaybackMode.valueOf(it.mode),
            jsonStrings(it.feedIds), dao.playlistItems().filter { item -> item.playlistId == it.id }.map { item -> item.episodeId },
            it.icon, it.isVisible, it.artworkUrl, it.modifiedAt, it.compatibilityJson) } ?: imported?.toModel() ?: return
        val removedFeeds = current.feedIds.toSet() - nextFeedIds.toSet()
        val removedEpisodes = current.episodeIds.toSet() - nextEpisodeIds.toSet()
        if (removedFeeds.isEmpty() && removedEpisodes.isEmpty()) return
        val aliases = buildMap {
            library.allFeeds().forEach { entity ->
                val id = entity.toModel().id
                val portable = cc.feedtune.android.backup.BackupCompatibility.read(entity.compatibilityJson).optString("id", id)
                if (portable.isNotBlank()) put(id, portable)
            }
            library.allEpisodes().forEach { entity ->
                val id = entity.id
                val portable = cc.feedtune.android.backup.BackupCompatibility.read(entity.compatibilityJson).optString("id", id)
                if (portable.isNotBlank()) put(id, portable)
            }
        }
        val removed = cc.feedtune.android.backup.BackupDeletedRecords.removedMembers(
            current, removedFeeds, removedEpisodes, now(), aliases,
        ) ?: return
        val metadata = database.backupMetadataDao()
        metadata.put(BackupMetadataEntity("deletedRecords", cc.feedtune.android.backup.BackupDeletedRecords.merge(
            metadata.value("deletedRecords"), removed,
        )!!))
    }

    /** Called within the owning feed transaction so collection edits and feed changes commit together. */
    internal suspend fun removeCollectionMembers(feedIds: Set<String>, episodeIds: Set<String>, exceptMode: String? = null) {
        dao.playlists().filter { it.mode != exceptMode }.forEach { list ->
            val beforeFeeds = jsonStrings(list.feedIds)
            val beforeEpisodes = dao.playlistItems().filter { it.playlistId == list.id }.map { it.episodeId }
            val feeds = beforeFeeds.filterNot { it in feedIds }
            val episodes = beforeEpisodes.filterNot { it in episodeIds }
            if (feeds != beforeFeeds || episodes != beforeEpisodes) {
                tombstoneRemovedMembers(list, null, feeds, episodes)
                dao.updatePlaylist(list.copy(feedIds = org.json.JSONArray(feeds).toString(), modifiedAt = now()))
                dao.deletePlaylistItems(list.id)
                if (episodes.isNotEmpty()) dao.insertPlaylistItems(episodes.mapIndexed { index, id -> PlaylistItemEntity(list.id, index, id) })
            }
        }
        library.allPlaylists().filter { it.mode != exceptMode }.forEach { list ->
            val beforeFeeds = jsonStrings(list.feedIds)
            val beforeEpisodes = jsonStrings(list.episodeIds)
            val feeds = beforeFeeds.filterNot { it in feedIds }
            val episodes = beforeEpisodes.filterNot { it in episodeIds }
            if (feeds != beforeFeeds || episodes != beforeEpisodes) {
                tombstoneRemovedMembers(null, list, feeds, episodes)
                library.savePlaylist(list.copy(feedIds = org.json.JSONArray(feeds).toString(), episodeIds = org.json.JSONArray(episodes).toString(), modifiedAt = now()))
            }
        }
    }

    internal suspend fun replaceDocument(episodeId: String, kind: String, source: String, parsed: ParsedDocument) {
        val previous = dao.sources().firstOrNull { it.episodeId == episodeId && it.kind == kind }
        val legacy = dao.offsets().firstOrNull { it.episodeId == episodeId && it.sourceKey.isEmpty() }
        val identity = org.json.JSONObject().put("source", source)
            .put("original", parsed.originalContent ?: org.json.JSONObject.NULL)
            .put("mime", parsed.originalContentType ?: org.json.JSONObject.NULL)
            .put("cues", org.json.JSONArray(parsed.cues.map { cue -> org.json.JSONArray(listOf(
                cue.text, cue.startMs, cue.endMs, cue.translation, cue.romanization, cue.speaker,
                org.json.JSONArray(cue.words.map { org.json.JSONArray(listOf(it.text, it.startMs, it.endMs)) }),
            )) })).toString()
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(
            identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (kind.endsWith("text") && legacy != null) {
            val key = if (previous != null) previous.fingerprint.ifEmpty {
                val oldCues = dao.cues().filter { it.episodeId == episodeId && it.kind == kind }
                java.security.MessageDigest.getInstance("SHA-256").digest(
                    (previous.source + "\n" + oldCues.joinToString("\n") { "${it.startMs}:${it.endMs}:${it.text}" }).toByteArray())
                    .joinToString("") { "%02x".format(it) }
            } else fingerprint
            dao.saveOffset(DocumentOffsetEntity(episodeId, legacy.offsetMs, key))
            dao.deleteLegacyOffset(episodeId)
        }
        dao.deleteSource(episodeId, kind)
        dao.insertSource(DocumentSourceEntity(episodeId, kind, source, parsed.offsetMs, fingerprint,
            parsed.originalContent, parsed.originalContentType))
        if (parsed.cues.isNotEmpty()) {
            dao.insertCues(parsed.cues.mapIndexed { index, cue -> TextCueEntity(episodeId, kind, index, cue.text, cue.startMs, cue.endMs, cue.translation, cue.romanization, cue.speaker) })
            val words = parsed.cues.flatMapIndexed { cueIndex, cue -> cue.words.mapIndexed { index, word ->
                TextWordEntity(episodeId, kind, cueIndex, index, word.text, word.startMs, word.endMs)
            } }
            if (words.isNotEmpty()) dao.insertWords(words)
        }
        if (parsed.chapters.isNotEmpty()) dao.insertChapters(parsed.chapters.mapIndexed { index, chapter ->
            ChapterEntity(episodeId, kind, index, chapter.title, chapter.startMs, chapter.endMs)
        })
    }
}

private const val DESCRIPTION_CHAPTER_SOURCE = "publisher:description"
