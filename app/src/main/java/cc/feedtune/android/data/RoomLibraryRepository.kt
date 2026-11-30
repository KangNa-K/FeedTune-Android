package cc.feedtune.android.data

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import cc.feedtune.android.core.BilibiliChargeMetadata
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.ImportResult
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.backup.BackupRestoreResult
import cc.feedtune.android.backup.DecodedBackup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class RoomLibraryRepository internal constructor(
    private val database: LibraryDatabase,
    private val fetcher: FeedFetcher,
    private val importAssetDirectory: File? = null,
    private val now: () -> Long = System::currentTimeMillis,
) : LibraryRepository, LocalContentRepository, cc.feedtune.android.text.LyricsSelectionPersistence {
    constructor(context: Context, bilibiliCookie: () -> String? = { null }) : this(
        Room.databaseBuilder(context.applicationContext, LibraryDatabase::class.java, "feedtune-library.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build(),
        OkHttpFeedFetcher(bilibiliCookie = bilibiliCookie),
        importAssetDirectory = File(context.filesDir, "restored_resources"),
    )

    private val dao = database.libraryDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val organization: cc.feedtune.android.core.OrganizationActions = RoomOrganizationRepository(database, scope, now)
    internal val catalogue = RoomPlatformCatalogueRepository(database, scope, now)
    private val localContent = RoomLocalContentRepository(database, scope, now)
    override val features: StateFlow<LocalFeatures> = localContent.features
    internal var publisherFetcher: cc.feedtune.android.text.PublisherDocumentFetcher
        get() = localContent.publisherFetcher
        set(value) { localContent.publisherFetcher = value }
    internal fun configurePlatformAccounts(accounts: cc.feedtune.android.accounts.PlatformAccountStore) {
        localContent.platformAccounts = accounts
        localContent.chapterClient = BilibiliChapterClient(cookieProvider = accounts::bilibiliCookie)
        fetcher.configureXiaoyuzhouCatalogueLoader { podcastId ->
            when (val result = accounts.catalogue(podcastId)) {
                is cc.feedtune.android.accounts.AccountContentOutcome.Available -> result.value.playableFeed()
                cc.feedtune.android.accounts.AccountContentOutcome.LoginRequired ->
                    throw IOException("加载小宇宙完整节目目录需要先登录小宇宙账号")
                cc.feedtune.android.accounts.AccountContentOutcome.Forbidden ->
                    throw IOException("小宇宙账号当前无法访问此节目目录，请检查账号权限或稍后重试")
                is cc.feedtune.android.accounts.AccountContentOutcome.RateLimited ->
                    throw IOException("小宇宙请求过于频繁，请稍后重试")
                cc.feedtune.android.accounts.AccountContentOutcome.NetworkFailure ->
                    throw IOException("无法连接小宇宙节目目录，请检查网络后重试")
                cc.feedtune.android.accounts.AccountContentOutcome.InvalidResponse ->
                    throw IOException("小宇宙返回的节目目录无效，请稍后重试")
                cc.feedtune.android.accounts.AccountContentOutcome.UnrecognizedSource,
                cc.feedtune.android.accounts.AccountContentOutcome.Absent ->
                    throw IOException("小宇宙没有返回此节目的完整目录")
            }
        }
    }
    // Source operations serialize with delete, while progress/favorite edits remain independent.
    private val sourceLocks = ConcurrentHashMap<String, Mutex>()
    private val snapshot = MutableStateFlow(LibrarySnapshot())
    override val library: StateFlow<LibrarySnapshot> = snapshot.asStateFlow()

    init {
        scope.launch {
            database.withTransaction {
                for (feed in dao.allFeeds()) repairXiaoyuzhouDuplicates(database, feed.toModel())
                catalogue.materializeCachedPaidEpisodes()
                initializePlatformPagination(dao.allFeeds())
            }
            combine(dao.observeLibrary(), dao.observePlaylists()) { feeds, playlists ->
                val content = feeds.toSnapshot()
                val feedIds = content.feeds.map { it.id }.toSet()
                val episodeIds = content.episodes.map { it.id }.toSet()
                content.copy(playlists = playlists.map { entity ->
                    entity.toModel().let { it.copy(feedIds = it.feedIds.filter(feedIds::contains),
                        episodeIds = it.episodeIds.filter(episodeIds::contains)) }
                })
            }.distinctUntilChanged().collect { snapshot.value = it }
        }
    }

    /** Each source is initialized separately, including feeds restored after the app has started. */
    private suspend fun initializePlatformPagination(feeds: List<FeedEntity>) {
        val metadata = database.backupMetadataDao()
        for (feed in feeds) {
            val start = platformHistoryStart(feed.sourceUrl) ?: continue
            val marker = "pagination:source:${feed.id}"
            if (metadata.value(marker) == feed.sourceUrl) continue
            val known = maxOf(dao.episodeCount(feed.id), database.platformCatalogueDao().cached(feed.id)?.entries?.size ?: 0)
            if (feed.nextPage == null && (feed.sourceEpisodeCount == null || feed.sourceEpisodeCount > known))
                dao.updateFeed(feed.copy(nextPage = start))
            // Null may mean "finished", not "never initialized". Never restart a completed scan on reopen.
            metadata.put(BackupMetadataEntity(marker, feed.sourceUrl))
        }
    }

    private fun platformHistoryStart(source: String): String? {
        val url = runCatching { FeedIdentity.checkedUrl(source) }.getOrNull() ?: return null
        return if (url.host in XIAOYUZHOU_HOSTS &&
            url.encodedPath.trimEnd('/').matches(Regex("/(podcast|episode)/[a-f0-9]{24}"))) XIAOYUZHOU_HISTORY_START
        else BilibiliFeedResolver.historyStart(source)
    }

    private suspend fun rememberPlatformPagination(feed: FeedEntity) {
        if (platformHistoryStart(feed.sourceUrl) != null)
            database.backupMetadataDao().put(BackupMetadataEntity("pagination:source:${feed.id}", feed.sourceUrl))
    }

    override suspend fun importFeed(url: String, mode: PlaybackMode): ImportResult =
        importFeed(url, mode, null)

    suspend fun importFeed(url: String, mode: PlaybackMode, titleHint: String?): ImportResult = withContext(Dispatchers.IO) {
        val source = FeedIdentity.canonicalSubscriptionSource(fetcher.resolveSourceUrl(FeedIdentity.canonicalSubscriptionSource(url)))
        val id = FeedIdentity.feedId(source)
        sourceLock(id).withLock {
            val duplicate = database.withTransaction { reuseImportedFeed(id, source) }
            if (duplicate != null) return@withLock duplicate
            val response = fetcher.fetchForImport(source, titleHint)
            if (response !is FeedResponse.Content) throw IOException("首次导入收到无内容的条件响应")
            currentCoroutineContext().ensureActive()
            database.withTransaction {
                // Recheck within the transaction, including imports from another repository instance.
                val existing = reuseImportedFeed(id, source)
                if (existing != null) {
                    existing
                } else {
                    val revived = cc.feedtune.android.backup.BackupDeletedRecords.revivedFeed(
                        database.backupMetadataDao().value("deletedRecords"), source, now())
                    val feed = Feed(id, source, response.feed.title, response.feed.description,
                        response.feed.author, response.feed.artworkUrl, mode, now(), response.feed.nextPage, response.feed.sourceEpisodeCount,
                        compatibilityJson = revived)
                    dao.insertFeed(FeedEntity.from(feed, response.validators.etag, response.validators.lastModified))
                    dao.unblock(id)
                    mergeEpisodes(feed, response.feed.episodes)
                    response.feed.xiaoyuzhouCatalogue?.let { catalogue.mergePublic(feed, it) }
                    rememberPlatformPagination(dao.feed(id)!!)
                    database.backupMetadataDao().put(BackupMetadataEntity(refreshValidationKey(id), "1"))
                    ImportResult(feed.title, dao.episodeCount(id))
                }
            }
        }
    }

    /** Called within the import transaction, including the recheck after the network request. */
    private suspend fun reuseImportedFeed(id: String, source: String): ImportResult? {
        // Editing a URL preserves its feed ID. Match both the exact request URL and
        // equivalent source identities (query order, trailing slash, rotating local token).
        val existing = dao.feedByUrl(source) ?: dao.allFeeds().firstOrNull {
            runCatching { FeedIdentity.feedId(it.sourceUrl) }.getOrNull() == id
        } ?: dao.feed(id) ?: return null
        // A stable local RSS route may be re-imported with a renewed access token.
        if (existing.sourceUrl != source) {
            dao.updateFeed(existing.copy(sourceUrl = source, etag = null, lastModified = null))
        }
        dao.unblock(id)
        dao.unblock(existing.id)
        return ImportResult(existing.title, dao.episodeCount(existing.id), alreadyExists = true)
    }

    override suspend fun refreshFeed(feedId: String): Unit = withContext(Dispatchers.IO) {
        sourceLock(feedId).withLock {
            val before = dao.feed(feedId) ?: return@withLock
            if (before.sourceUrl.startsWith("feedtune-backup:")) {
                throw IOException("该迁入资料库没有 HTTP 订阅源，无法刷新；请为它重新添加 RSS 地址")
            }
            val metadata = database.backupMetadataDao()
            val validationKey = refreshValidationKey(feedId)
            // Fetch one fresh body for older libraries. A 304 could otherwise keep items
            // that were already missing when the previous version saved its validators.
            val needsRevalidation = metadata.value(validationKey) == null
            val validators = if (needsRevalidation) FeedValidators() else FeedValidators(before.etag, before.lastModified)
            val response = fetcher.fetch(before.sourceUrl, validators, before.title)
            currentCoroutineContext().ensureActive()
            database.withTransaction {
                // A deleted feed must not be resurrected by an in-flight refresh in another instance.
                val current = dao.feed(feedId) ?: return@withTransaction
                if (current.sourceUrl != before.sourceUrl) throw IOException("订阅地址已更改，请重新刷新")
                when (response) {
                    is FeedResponse.NotModified -> dao.updateFeed(current.copy(
                        refreshedAt = now(), etag = response.validators.etag ?: current.etag,
                        lastModified = response.validators.lastModified ?: current.lastModified,
                    ))
                    is FeedResponse.Content -> {
                        val content = response.feed
                        val updated = current.copy(title = content.title, description = content.description,
                            author = content.author, artworkUrl = content.artworkUrl ?: current.artworkUrl, refreshedAt = now(),
                            // Refreshing newest items must not discard the older pagination frontier.
                            nextPage = if (content.isCompleteSnapshot || current.nextPage == "bili:restart") content.nextPage
                                else current.nextPage ?: content.nextPage,
                            sourceEpisodeCount = content.sourceEpisodeCount ?: current.sourceEpisodeCount)
                        // A new 200 response replaces validators; stale validators must not survive it.
                        dao.updateFeed(updated.copy(etag = response.validators.etag, lastModified = response.validators.lastModified))
                        val feed = updated.toModel()
                        val merged = mergeEpisodes(feed, content.episodes)
                        content.xiaoyuzhouCatalogue?.let { catalogue.mergePublic(feed, it, content.isCompleteSnapshot) }
                        if (content.isCompleteSnapshot) removeMissingEpisodes(feed, content, merged)
                        rememberPlatformPagination(updated)
                        if (needsRevalidation) metadata.put(BackupMetadataEntity(validationKey, "1"))
                    }
                }
            }
        }
    }

    /** Repair missing channel metadata without refetching episodes or changing listening state. */
    suspend fun repairChannelMetadata(): Int = withContext(Dispatchers.IO) {
        val candidates = dao.allFeeds().filter { before ->
            val host = runCatching { FeedIdentity.checkedUrl(before.sourceUrl).host }.getOrNull() ?: return@filter false
            when {
                BilibiliFeedResolver.supports(host) ->
                    before.sourceEpisodeCount == null || needsChannelArtwork(before)
                host in XIAOYUZHOU_HOSTS -> before.sourceEpisodeCount == null ||
                    (before.customDescription == null && before.description.isBlank())
                else -> false
            }
        }
        val semaphore = Semaphore(3)
        candidates.map { before ->
            async {
                semaphore.withPermit {
                    sourceLock(before.id).withLock {
                        val current = dao.feed(before.id) ?: return@withLock false
                        val metadata = try { fetcher.channelMetadata(current.sourceUrl) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        if (metadata != null) {
                            database.withTransaction {
                                val latest = dao.feed(before.id) ?: return@withTransaction false
                                val repaired = latest.copy(
                                    artworkUrl = if (needsChannelArtwork(latest)) metadata.artworkUrl ?: latest.artworkUrl else latest.artworkUrl,
                                    sourceEpisodeCount = latest.sourceEpisodeCount ?: metadata.sourceEpisodeCount,
                                    description = if (latest.customDescription == null && latest.description.isBlank())
                                        metadata.description.takeIf(String::isNotBlank) ?: latest.description
                                    else latest.description,
                                )
                                if (repaired != latest) dao.updateFeed(repaired)
                                repaired != latest
                            }
                        } else false
                    }
                }
            }
        }.awaitAll().count { it }
    }

    private suspend fun needsChannelArtwork(feed: FeedEntity): Boolean =
        feed.artworkUrl?.startsWith("file:") != true &&
            (feed.artworkUrl == null || dao.episodes(feed.id).any { it.artworkUrl == feed.artworkUrl })

    override suspend fun loadMore(feedId: String): Int = withContext(Dispatchers.IO) {
        sourceLock(feedId).withLock {
            val before = dao.feed(feedId) ?: return@withLock 0
            val token = before.nextPage ?: return@withLock 0
            val saved = database.withTransaction {
                repairXiaoyuzhouDuplicates(database, before.toModel())
                dao.episodes(feedId)
            }
            val known = saved.mapTo(hashSetOf()) { it.guid }
            val page = fetcher.loadMore(before.sourceUrl, token, known, uniqueAudioEpisodes(saved).keys, saved.map { it.toModel() })
                ?: throw IOException("此来源暂不支持继续加载，请刷新订阅后重试")
            currentCoroutineContext().ensureActive()
            database.withTransaction {
                val current = dao.feed(feedId) ?: return@withTransaction 0
                val count = dao.episodeCount(feedId)
                mergeEpisodes(current.toModel(), page.episodes)
                page.xiaoyuzhouCatalogue?.let { catalogue.mergePublic(current.toModel(), it) }
                dao.updateFeed(current.copy(nextPage = page.nextPage,
                    sourceEpisodeCount = page.sourceEpisodeCount ?: current.sourceEpisodeCount))
                rememberPlatformPagination(current)
                dao.episodeCount(feedId) - count
            }
        }
    }

    override suspend fun deleteFeed(feedId: String): Unit = withContext(Dispatchers.IO) {
        sourceLock(feedId).withLock {
            val currentFeed = dao.feed(feedId)
            val candidates = dao.episodes(feedId).mapNotNull { it.localPath } +
                listOfNotNull(currentFeed?.artworkUrl, currentFeed?.customArtworkUrl)
                    .filter { it.startsWith("file:") }.mapNotNull { Uri.parse(it).path }
            database.withTransaction {
                dao.block(ImportBlockEntity(feedId))
                currentFeed?.sourceUrl?.let { runCatching { FeedIdentity.feedId(it) }.getOrNull() }
                    ?.let { dao.block(ImportBlockEntity(it)) }
                dao.feed(feedId)?.let { current ->
                    val metadata = database.backupMetadataDao()
                    val removed = cc.feedtune.android.backup.BackupDeletedRecords.feed(current.toModel(), dao.episodes(feedId).map { it.toModel() }, now())
                    metadata.put(BackupMetadataEntity("deletedRecords", cc.feedtune.android.backup.BackupDeletedRecords.merge(metadata.value("deletedRecords"), removed)!!))
                }
                localContent.removeCollectionMembers(setOf(feedId), dao.episodes(feedId).map { it.id }.toSet())
                dao.deleteFeed(feedId)
            }
            removeUnusedBackupAssets(candidates.map(::File))
        }
    }

    /** Opens/migrates Room before workers inspect inventory; StateFlow may still be at its initial value. */
    internal suspend fun committedLibrary(feedId: String? = null): LibrarySnapshot = withContext(Dispatchers.IO) {
        database.withTransaction {
            val feeds = if (feedId == null) dao.allFeeds() else listOfNotNull(dao.feed(feedId))
            val episodes = if (feedId == null) dao.allEpisodes() else dao.episodes(feedId)
            LibrarySnapshot(feeds.map { it.toModel() }, episodes.map { it.toModel(checkFile = true) })
        }
    }

    suspend fun exportSnapshot(): cc.feedtune.android.backup.BackupExportSnapshot = withContext(Dispatchers.IO) {
        database.withTransaction {
            val content = dao.allFeeds().map { it.toModel() }
            val sourceEpisodes = dao.allEpisodes().map { it.toModel(checkFile = true) }
            val validatedTranscriptLocators = catalogue.associations.validatedTranscriptLocators(content, sourceEpisodes)
            val allEpisodes = sourceEpisodes.map { episode ->
                validatedTranscriptLocators[episode.id]?.let { locator -> episode.copy(transcriptUrl = locator) } ?: episode
            }
            val local = database.localContentDao().readFeatures()
            val collections = dao.allPlaylists().map { it.toModel() }
            val organizationDao = database.organizationDao()
            val organizationSnapshot = cc.feedtune.android.core.OrganizationSnapshot(
                tags = organizationDao.tags().map { cc.feedtune.android.core.OrganizationTag(it.id, it.name, it.modeRaw,
                    OrganizationJson.strings(org.json.JSONArray(it.itemIDs)), it.isPinned, it.modifiedAt, it.deletedAt) },
                smartLists = organizationDao.smartLists().map { cc.feedtune.android.core.OrganizationSmartList(it.id, it.name, it.modeRaw,
                    OrganizationJson.decodeRules(org.json.JSONObject(it.rules)), it.modifiedAt, it.deletedAt) })
            cc.feedtune.android.backup.BackupExportSnapshot(
                cc.feedtune.android.core.LibrarySnapshot(content, allEpisodes, collections), local,
                OrganizationJson.encode(organizationSnapshot),
                listeningJson = database.backupMetadataDao().value("listening"),
                deletedRecordsJson = database.backupMetadataDao().value("deletedRecords"),
                preservedResources = database.backupMetadataDao().all().filter { it.key.startsWith("resource:") }
                    .associate { it.key.removePrefix("resource:") to it.value })
        }
    }

    /** User overrides are separate from publisher metadata; refresh can safely replace the latter. */
    suspend fun editFeed(feedId: String, title: String?, description: String?, artwork: String?, sourceUrl: String, mode: PlaybackMode) = withContext(Dispatchers.IO) {
        require(title == null || title.trim().isNotEmpty() && title.length <= 500) { "标题不能为空或超过 500 字符" }
        require(description == null || description.length <= 100_000) { "简介过长" }
        val source = if (sourceUrl.startsWith("feedtune-backup:")) sourceUrl else FeedIdentity.canonicalSubscriptionSource(sourceUrl)
        sourceLock(feedId).withLock {
            database.withTransaction {
                val feed = requireNotNull(dao.feed(feedId)) { "订阅已删除" }
                require(!source.startsWith("feedtune-backup:") || source == feed.sourceUrl) { "请输入有效的 HTTP 订阅地址" }
                artwork?.takeIf { it.isNotBlank() && it != feed.customArtworkUrl && it != feed.artworkUrl }
                    ?.let { FeedIdentity.checkedUrl(it) }
                require(dao.feedByUrl(source)?.id.let { it == null || it == feedId }) { "该订阅地址已存在" }
                dao.updateFeed(feed.copy(sourceUrl = source, mode = mode.name, customTitle = title?.trim(),
                    customDescription = description, customArtworkUrl = artwork?.takeIf { it.isNotBlank() }, modifiedAt = now(),
                    etag = if (source == feed.sourceUrl) feed.etag else null,
                    lastModified = if (source == feed.sourceUrl) feed.lastModified else null))
                // Remove members that no longer belong to a collection's mode; episode IDs remain stable.
                localContent.removeCollectionMembers(setOf(feedId), dao.episodes(feedId).map { it.id }.toSet(), mode.name)
            }
        }
    }

    /** Additive migration: Android edits win for existing rows, and old backup tombstones never delete local data. */
    suspend fun restoreBackup(content: DecodedBackup, resources: Map<String, String>): BackupRestoreResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val feedAliases = mutableMapOf<String, String>()
            val episodeAliases = mutableMapOf<String, String>()
            var feedsAdded = 0
            var episodesAdded = 0
            var playlistsAdded = 0
            var blocked = 0
            for (incoming in content.feeds) {
                val existing = dao.feed(incoming.id) ?: incoming.sourceUrl.takeIf { it.isNotBlank() }?.let { dao.feedByUrl(it) }
                if (existing != null) {
                    feedAliases[incoming.id] = existing.id
                    if (existing.compatibilityJson == null && incoming.compatibilityJson != null)
                        dao.updateFeed(existing.copy(compatibilityJson = incoming.compatibilityJson))
                } else if (dao.blocked(incoming.id) > 0 ||
                    runCatching { FeedIdentity.feedId(incoming.sourceUrl) }.getOrNull()?.let { dao.blocked(it) > 0 } == true) {
                    blocked++
                } else {
                    val artwork = content.feedArtwork[incoming.id]?.let(resources::get)?.let(DownloadedFiles::validate)
                        ?.let { Uri.fromFile(File(it)).toString() }
                    val source = incoming.sourceUrl.ifBlank { "feedtune-backup:${Uri.encode(incoming.id)}" }
                    dao.insertFeed(FeedEntity.from(incoming.copy(sourceUrl = source,
                        customArtworkUrl = artwork ?: incoming.customArtworkUrl), null, null))
                    feedAliases[incoming.id] = incoming.id
                    feedsAdded++
                }
            }
            for (incoming in content.episodes) {
                val feedId = feedAliases[incoming.feedId] ?: continue
                val id = FeedIdentity.episodeId(feedId, incoming.guid)
                val existing = dao.episode(id) ?: dao.episodeByGuid(feedId, incoming.guid)
                val localFile = content.episodeDownloads[incoming.id]?.let(resources::get)
                if (existing != null) {
                    episodeAliases[incoming.id] = existing.id
                    if (DownloadedFiles.readablePath(existing.localPath) == null && localFile != null) {
                        dao.setDownloadedFile(existing.id, DownloadedFiles.validate(localFile))
                    }
                } else {
                    val model = incoming.copy(id = id, feedId = feedId,
                        localPath = localFile?.let(DownloadedFiles::validate))
                    dao.upsertEpisodes(listOf(EpisodeEntity.from(model)))
                    episodeAliases[incoming.id] = id
                    episodesAdded++
                }
            }
            val modes = dao.allFeeds().associate { it.id to it.toModel().mode }
            val episodes = dao.allEpisodes().associateBy { it.id }
            val localDao = database.localContentDao()
            val metadata = database.backupMetadataDao()
            // Read local history before merging the archive's tombstones: an archive never
            // deletes active local content, while local deletions win over repeated imports.
            val deletedPlaylists = cc.feedtune.android.backup.BackupDeletedRecords.deletedPlaylistIds(metadata.value("deletedRecords"))
            content.playlists.forEachIndexed { order, incoming ->
                if (incoming.id !in deletedPlaylists && dao.playlist(incoming.id) == null && localDao.playlist(incoming.id) == null) {
                    val mapped = incoming.copy(
                        artworkUrl = content.playlistArtwork[incoming.id]?.let(resources::get)?.let { Uri.fromFile(File(it)).toString() } ?: incoming.artworkUrl,
                        feedIds = incoming.feedIds.mapNotNull(feedAliases::get).distinct().filter { modes[it] == incoming.mode },
                        episodeIds = incoming.episodeIds.mapNotNull(episodeAliases::get).distinct()
                            .filter { modes[episodes[it]?.feedId] == incoming.mode },
                    )
                    dao.insertPlaylist(PlaylistEntity.from(mapped, order))
                    playlistsAdded++
                }
            }
            cc.feedtune.android.backup.BackupDeletedRecords.merge(metadata.value("deletedRecords"), content.deletedRecordsJson)?.let {
                metadata.put(BackupMetadataEntity("deletedRecords", it))
            }
            content.listeningJson?.let { incoming ->
                val before = org.json.JSONArray(metadata.value("listening") ?: "[]")
                val known = (0 until before.length()).map { before.getJSONObject(it).getString("id") }.toMutableSet()
                val rows = org.json.JSONArray(incoming)
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    if (known.add(row.getString("id"))) before.put(row)
                }
                metadata.put(BackupMetadataEntity("listening", before.toString()))
            }
            (content.preservedResourcePaths + content.episodeTranscripts.values).distinct().forEach { path -> resources[path]?.let { file ->
                if (metadata.value("resource:$path") == null) metadata.put(BackupMetadataEntity("resource:$path", file))
            } }
            // Preserve compatibility-only fields when rereading an original iOS archive, while keeping Android edits.
            content.episodes.forEach { incoming ->
                val id = episodeAliases[incoming.id] ?: return@forEach
                val existing = dao.episode(id) ?: return@forEach
                if (existing.compatibilityJson == null) dao.upsertEpisodes(listOf(existing.copy(
                    compatibilityJson = incoming.compatibilityJson,
                    saved = if (existing.changedAt == 0L) incoming.saved else existing.saved,
                    playedAt = if (existing.changedAt == 0L) incoming.playedAt else existing.playedAt)))
            }
            content.documents.forEach { document ->
                val id = episodeAliases[document.episodeId] ?: return@forEach
                val sources = localDao.sources().filter { it.episodeId == id }
                if (document.cues.isNotEmpty() && sources.none { it.kind == IMPORTED_TEXT })
                    localContent.replaceDocument(id, IMPORTED_TEXT, document.source,
                        cc.feedtune.android.text.ParsedDocument(cues = document.cues, offsetMs = document.offsetMs,
                            originalContent = document.originalContent, originalContentType = document.originalContentType))
                if (document.chapters.isNotEmpty() && sources.none { it.kind == IMPORTED_CHAPTERS })
                    localContent.replaceDocument(id, IMPORTED_CHAPTERS, document.source,
                        cc.feedtune.android.text.ParsedDocument(chapters = document.chapters))
            }
            content.listening.forEach { record ->
                if (record.portableId.isNotEmpty() && localDao.hasListening(record.portableId) == 0)
                    localDao.insertListening(ListeningEntity(episodeId = episodeAliases[record.episodeId] ?: record.episodeId,
                        mode = record.mode.name, startedAt = record.startedAt, listenedMs = record.listenedMs,
                        portableId = record.portableId, deviceId = record.deviceId, sessionId = record.sessionId,
                        feedId = feedAliases[record.feedId] ?: record.feedId, feedTitle = record.feedTitle))
            }
            content.organizationJson?.let { json ->
                val incoming = OrganizationJson.remap(OrganizationJson.decode(json), content.feedIdAliases.mapValues { (_, id) -> feedAliases[id] ?: id } + feedAliases,
                    content.episodeIdAliases.mapValues { (_, id) -> episodeAliases[id] ?: id } + episodeAliases)
                val orgDao = database.organizationDao()
                val tagIds = orgDao.tags().map { it.id }.toSet()
                val smartIds = orgDao.smartLists().map { it.id }.toSet()
                orgDao.saveTags(incoming.tags.filterNot { it.id in tagIds }.map {
                    OrganizationTagEntity(it.id, it.name, it.modeRaw, org.json.JSONArray(it.itemIDs.toList()).toString(), it.isPinned, it.modifiedAt, it.deletedAt)
                })
                orgDao.saveSmartLists(incoming.smartLists.filterNot { it.id in smartIds }.map {
                    OrganizationSmartListEntity(it.id, it.name, it.modeRaw, OrganizationJson.rulesObject(it.rules).toString(), it.modifiedAt, it.deletedAt)
                })
            }
            // A process-wide startup migration cannot see channels imported later from an iOS archive.
            for (id in feedAliases.values.distinct()) dao.feed(id)?.let { repairXiaoyuzhouDuplicates(database, it.toModel()) }
            initializePlatformPagination(feedAliases.values.distinct().mapNotNull { dao.feed(it) })
            BackupRestoreResult(feedsAdded, episodesAdded, playlistsAdded, blocked)
        }
    }

    suspend fun removeUnusedBackupAssets(candidates: List<File>): Unit = withContext(Dispatchers.IO) {
        val directory = importAssetDirectory?.canonicalFile ?: return@withContext
        database.withTransaction {
            val references = (dao.allEpisodes().mapNotNull { it.localPath } +
                database.backupMetadataDao().all().filter { it.key.startsWith("resource:") }.map { it.value } +
                dao.allPlaylists().mapNotNull { it.artworkUrl?.takeIf { url -> url.startsWith("file:") }?.let { url -> Uri.parse(url).path } } +
                database.localContentDao().playlists().mapNotNull { it.artworkUrl?.takeIf { url -> url.startsWith("file:") }?.let { url -> Uri.parse(url).path } } +
                dao.allFeeds().flatMap { listOfNotNull(it.artworkUrl, it.customArtworkUrl) }
                    .filter { it.startsWith("file:") }.mapNotNull { Uri.parse(it).path })
                .mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }.toSet()
            candidates.forEach { file ->
                val canonical = file.canonicalFile
                if (canonical.parentFile == directory && canonical.path !in references) canonical.delete()
            }
        }
    }

    override suspend fun setFavorite(episodeId: String, favorite: Boolean): Unit = withContext(Dispatchers.IO) {
        dao.setFavorite(episodeId, favorite, now())
    }

    override suspend fun setNewEpisodeDismissed(episodeId: String, dismissed: Boolean): Unit = withContext(Dispatchers.IO) {
        dao.setNewEpisodeDismissed(episodeId, if (dismissed) now() else null)
    }

    override suspend fun saveProgress(episodeId: String, positionMs: Long, durationMs: Long): Unit = withContext(Dispatchers.IO) {
        database.withTransaction {
            val episode = dao.episode(episodeId) ?: return@withTransaction
            val progress = ProgressRules.save(positionMs, durationMs, episode.durationSeconds)
            // Only one row's playback columns change; identical ticks don't write anything.
            dao.saveProgress(episodeId, progress.positionMs, progress.durationSeconds, progress.played, now())
        }
    }

    override suspend fun setPlayed(episodeId: String, played: Boolean): Unit = withContext(Dispatchers.IO) {
        database.withTransaction {
            val episode = dao.episode(episodeId) ?: return@withTransaction
            val position = if (played) ProgressRules.durationMs(episode.durationSeconds).takeIf { it > 0 }
                ?: episode.positionMs else 0L
            dao.saveProgress(episodeId, position, episode.durationSeconds, played, now())
        }
    }

    override suspend fun savePlaybackProgress(episodeId: String, positionMs: Long, durationMs: Long): Unit = withContext(Dispatchers.IO) {
        database.withTransaction {
            val episode = dao.episode(episodeId) ?: return@withTransaction
            if (episode.played) return@withTransaction
            val progress = ProgressRules.save(positionMs, durationMs, episode.durationSeconds)
            dao.saveProgress(episodeId, progress.positionMs, progress.durationSeconds, progress.played, now())
        }
    }

    override suspend fun setDownloadedFile(episodeId: String, path: String?): Unit = withContext(Dispatchers.IO) {
        val previous = database.withTransaction {
            // Validate while holding the same transaction used by restored-resource cleanup.
            val checked = path?.let(DownloadedFiles::validate)
            val previous = dao.episode(episodeId)?.localPath
            dao.setDownloadedFile(episodeId, checked)
            previous
        }
        previous?.let { removeUnusedBackupAssets(listOf(File(it))) }
    }

    override suspend fun createPlaylist(title: String, mode: PlaybackMode): String = localContent.createPlaylist(title, mode)
    override suspend fun renamePlaylist(id: String, title: String) = localContent.renamePlaylist(id, title)
    override suspend fun deletePlaylist(id: String) = localContent.deletePlaylist(id)
    override suspend fun setPlaylistItems(id: String, episodeIds: List<String>) = localContent.setPlaylistItems(id, episodeIds)
    override suspend fun setPlaylistFeeds(id: String, feedIds: List<String>) = localContent.setPlaylistFeeds(id, feedIds)
    override suspend fun updatePlaylist(playlist: cc.feedtune.android.core.LocalPlaylist) = localContent.updatePlaylist(playlist)
    override suspend fun recordListening(episodeId: String, mode: PlaybackMode, startedAt: Long, listenedMs: Long) =
        localContent.recordListening(episodeId, mode, startedAt, listenedMs)
    override suspend fun clearListening() = localContent.clearListening()
    override suspend fun importDocument(episodeId: String, filename: String, content: String) = localContent.importDocument(episodeId, filename, content)
    private val automaticMusicMatcher by lazy { cc.feedtune.android.text.AutomaticMusicMatcher(this) }
    override suspend fun autoMatchMusicMetadata(episodes: List<Episode>) = automaticMusicMatcher.match(episodes)

    override suspend fun applyLyricsSelection(episodeId: String, selection: cc.feedtune.android.text.LyricsSelection) {
        saveLyricsSelection(episodeId, selection)
    }

    internal suspend fun applyAutomaticMusicSelection(
        expected: Episode, selection: cc.feedtune.android.text.LyricsSelection,
        expectedDocument: cc.feedtune.android.core.EpisodeDocument? = null,
    ): Boolean {
        if (expectedDocument?.cues.isNullOrEmpty()) return saveLyricsSelection(expected.id, selection, expected)
        // Existing publisher lyrics keep their exact bytes, cues, timing, calibration and artwork.
        val applied = database.withTransaction {
            val current = dao.episode(expected.id) ?: return@withTransaction false
            if (current.title != expected.title || current.author != expected.author || current.compatibilityJson != expected.compatibilityJson ||
                current.audioUrl != expected.audioUrl || dao.feed(current.feedId)?.mode != PlaybackMode.MUSIC.name) return@withTransaction false
            val localDao = database.localContentDao()
            val document = localDao.readFeatures().documents[expected.id] ?: return@withTransaction false
            if (document != expectedDocument || document.originalContent.isNullOrBlank()) return@withTransaction false
            val original = cc.feedtune.android.text.MatchedMusicMetadata.parse(document.originalContent)
            val payload = org.json.JSONObject(selection.copy(artworkUrl = current.artworkUrl).documentJson())
                .put("_feedTuneOriginalLyrics", original?.originalLyrics ?: document.originalContent)
                .put("_feedTuneOriginalContentType", original?.originalContentType ?: document.originalContentType ?: "text/plain")
            val envelope = payload.toString()
            val match = cc.feedtune.android.text.MatchedMusicMetadata.parse(envelope) ?: return@withTransaction false
            val raw = org.json.JSONObject(current.compatibilityJson ?: "{}")
            val extra = raw.optJSONObject("_feedtuneBackup") ?: org.json.JSONObject().also { raw.put("_feedtuneBackup", it) }
            val details = extra.optJSONObject("details") ?: org.json.JSONObject().also { extra.put("details", it) }
            details.put("lyricsText", envelope).put("loadedLyricsContentType", "application/json")
                .put("lyricsContentType", "application/json").put("lyricsSource", "automatic")
            val sources = localDao.sources().filter { it.episodeId == expected.id }
            val source = sources.firstOrNull { it.kind == IMPORTED_TEXT } ?: sources.firstOrNull { it.kind == PUBLISHER_TEXT }
                ?: return@withTransaction false
            localDao.attachMusicIdentity(expected.id, source.kind, envelope)
            dao.upsertEpisodes(listOf(current.copy(title = match.title, author = match.artist,
                changedAt = now(), compatibilityJson = raw.toString())))
            true
        }
        if (applied) localContent.publishFeatures()
        return applied
    }

    private suspend fun saveLyricsSelection(episodeId: String, selection: cc.feedtune.android.text.LyricsSelection, expected: Episode? = null): Boolean = withContext(Dispatchers.IO) {
        require(selection.title.isNotBlank() && selection.title.length <= 1000 && selection.artist.length <= 1000) { "歌曲信息无效" }
        require(selection.durationSeconds == null || selection.durationSeconds.isFinite() && selection.durationSeconds > 0) { "匹配时长无效" }
        val appliedAt = now()
        val payload = org.json.JSONObject(selection.documentJson())
        val androidMatch = payload.getJSONObject("_feedTuneAndroidMusicMatch")
            .put("filename", selection.filename).put("appliedAt", appliedAt)
        val envelope = payload.toString()
        val match = requireNotNull(cc.feedtune.android.text.MatchedMusicMetadata.parse(envelope)) { "歌曲信息无效" }
        val parsed = cc.feedtune.android.text.TextDocumentParser.parse(selection.filename, envelope, "application/json")
        require(parsed.cues.isNotEmpty()) { "候选歌词没有可用文本" }
        val applied = database.withTransaction {
            val episode = dao.episode(episodeId)
            if (expected != null && (episode == null || episode.title != expected.title || episode.author != expected.author ||
                    episode.compatibilityJson != expected.compatibilityJson || episode.audioUrl != expected.audioUrl ||
                    dao.feed(episode.feedId)?.mode != PlaybackMode.MUSIC.name ||
                    database.localContentDao().textCueCount(episodeId) > 0)) return@withTransaction false
            requireNotNull(episode) { "歌曲已删除，请刷新后重试" }
            require(dao.feed(episode.feedId)?.mode == PlaybackMode.MUSIC.name) { "请在音乐模式选择歌曲歌词" }
            val raw = org.json.JSONObject(episode.compatibilityJson ?: "{}")
            val extra = raw.optJSONObject("_feedtuneBackup") ?: org.json.JSONObject().also { raw.put("_feedtuneBackup", it) }
            extra.put("musicMatch", org.json.JSONObject(androidMatch.toString())
                .put("title", match.title).put("artist", match.artist)
                .put("artwork", match.artworkUrl ?: org.json.JSONObject.NULL))
            val details = extra.optJSONObject("details") ?: org.json.JSONObject().also { extra.put("details", it) }
            details.put("lyricsText", envelope).put("loadedLyricsContentType", "application/json")
                .put("lyricsContentType", "application/json").put("lyricsSource", if (expected == null) "manual" else "automatic").put("lyricsLoadFailed", false)
                .put("lyricsTimingOffset", 0).remove("lyricsTimingSourceFingerprint")
            for (key in listOf("lyricsURLString", "fallbackLyricsURLString", "fallbackLyricsContentType", "lyricsMatchError")) details.remove(key)
            localContent.replaceDocument(episodeId, IMPORTED_TEXT, "local:${selection.filename}", parsed)
            dao.upsertEpisodes(listOf(episode.copy(title = match.title, author = match.artist,
                artworkUrl = match.artworkUrl ?: episode.artworkUrl, changedAt = appliedAt, compatibilityJson = raw.toString())))
            true
        }
        if (applied) localContent.publishFeatures()
        applied
    }
    override suspend fun loadPublisherDocument(episodeId: String) = localContent.loadPublisherDocument(episodeId)
    override suspend fun matchXiaoyuzhouTranscript(episodeId: String) = localContent.matchXiaoyuzhouTranscript(episodeId)
    override suspend fun loadAutomaticTranscript(episodeId: String) = localContent.loadAutomaticTranscript(episodeId)
    override suspend fun loadChapters(episodeId: String, durationMs: Long) = localContent.loadChapters(episodeId, durationMs)
    override suspend fun clearPublisherDocuments() = localContent.clearPublisherDocuments()
    override suspend fun setDocumentOffset(episodeId: String, offsetMs: Long) = localContent.setDocumentOffset(episodeId, offsetMs)
    override suspend fun saveSearch(query: String) = localContent.saveSearch(query)
    override suspend fun clearSearches() = localContent.clearSearches()

    /** Primarily for tests. The owner must stop repository calls before closing. */
    fun close() {
        scope.cancel()
        database.close()
    }

    private fun sourceLock(id: String): Mutex = sourceLocks.getOrPut(id) { Mutex() }

    private fun refreshValidationKey(id: String): String = "refresh:reconciliation:$id"

    private fun audioIdentity(url: String) = runCatching { FeedIdentity.canonicalSource(url) }.getOrNull()

    private fun uniqueAudioEpisodes(episodes: Collection<EpisodeEntity>): Map<String, EpisodeEntity> =
        episodes.mapNotNull { item -> audioIdentity(item.audioUrl)?.let { it to item } }
            .groupBy({ it.first }, { it.second }).mapNotNull { (audio, items) ->
                items.singleOrNull()?.let { audio to it }
            }.toMap()

    private suspend fun removeMissingEpisodes(feed: Feed, content: ParsedFeed, merged: List<EpisodeEntity>) {
        val currentIds = merged.mapTo(hashSetOf()) { it.id }
        val catalogueIds = content.xiaoyuzhouCatalogue?.entries.orEmpty().mapTo(hashSetOf()) { it.id }
        val missing = dao.episodesWithoutLocalState(feed.id).filter { episode ->
            episode.id !in currentIds && (catalogueIds.isEmpty() ||
                xiaoyuzhouEpisodeId(feed, episode.guid, episode.audioUrl, episode.transcriptUrl) !in catalogueIds)
        }
        if (missing.isEmpty()) return
        val protectedIds = dao.allPlaylists().flatMapTo(hashSetOf()) { jsonStrings(it.episodeIds) }
        for (tag in database.organizationDao().tags()) {
            if (tag.deletedAt == null) protectedIds.addAll(jsonStrings(tag.itemIDs))
        }
        dao.deleteEpisodes(missing.filter { it.id !in protectedIds })
    }

    private suspend fun mergeEpisodes(feed: Feed, incoming: List<ParsedEpisode>): List<EpisodeEntity> {
        repairXiaoyuzhouDuplicates(database, feed)
        val previous = dao.episodes(feed.id).associateBy { it.id }
        val previousGuids = previous.values.associateBy { it.guid }
        val previousPlatformIds = previous.values.mapNotNull { item ->
            xiaoyuzhouEpisodeId(feed, item.guid, item.audioUrl, item.transcriptUrl)?.let { it to item }
        }.groupBy({ it.first }, { it.second })
        val deletedRecords = database.backupMetadataDao().value("deletedRecords")
        val portableFeedId = cc.feedtune.android.backup.BackupCompatibility.read(feed.compatibilityJson).optString("id", feed.id)
        val revivedEpisodes by lazy { cc.feedtune.android.backup.BackupDeletedRecords.revivedEpisodes(deletedRecords, portableFeedId, now()) }
        val previousVideos = previous.values.mapNotNull { item ->
            BilibiliFeedResolver.videoIdentity(item.audioUrl)?.let { it to item }
        }.toMap()
        // Native XZ pages use eids, while verified original RSS history can use
        // directory GUIDs. Keep the saved identity/state when an episode moves
        // between the two catalogues, including audio without an embedded eid.
        val isXiaoyuzhou = runCatching { FeedIdentity.checkedUrl(feed.sourceUrl).host in XIAOYUZHOU_HOSTS }.getOrDefault(false)
        val previousAudio = if (isXiaoyuzhou) uniqueAudioEpisodes(previous.values) else emptyMap()
        val metadataAliases = xiaoyuzhouEpisodeAliases(feed, previous.values.map { it.toModel() }, incoming)
        val merged = incoming.distinctBy { it.guid }.map { entry ->
            val proposedId = FeedIdentity.episodeId(feed.id, entry.guid)
            val existing = previousGuids[entry.guid] ?: previous[proposedId]
                ?: xiaoyuzhouEpisodeId(feed, entry.guid, entry.audioUrl, entry.transcriptUrl)?.let { previousPlatformIds[it]?.singleOrNull() }
                ?: BilibiliFeedResolver.videoIdentity(entry.audioUrl)?.let(previousVideos::get)
                ?: (if (isXiaoyuzhou) audioIdentity(entry.audioUrl)?.let(previousAudio::get) else null)
                ?: metadataAliases[entry.guid]?.let(previous::get)
            if (existing != null && XiaoyuzhouPaidAudio.episodeId(existing.audioUrl) != null) {
                // Public refresh/history can contain only a short preview of the full paid episode.
                // Keep its locator, full duration and all listening/offline state, even without a catalogue.
                return@map existing.copy(
                    title = entry.title,
                    description = entry.description.ifBlank { existing.description },
                    author = entry.author.ifBlank { existing.author },
                    artworkUrl = entry.artworkUrl ?: existing.artworkUrl,
                    publishedAt = entry.publishedAt.takeIf { it > 0 } ?: existing.publishedAt,
                    transcriptUrl = existing.transcriptUrl ?: entry.transcriptUrl,
                    chaptersUrl = existing.chaptersUrl ?: entry.chaptersUrl,
                )
            }
            val id = existing?.id ?: proposedId
            val revived = if (existing == null) revivedEpisodes[entry.guid] else null
            val episode = Episode(id, feed.id, existing?.guid ?: entry.guid, entry.title, entry.audioUrl, entry.description,
                entry.author.ifBlank { feed.author }, entry.artworkUrl ?: feed.artworkUrl,
                entry.publishedAt, entry.durationSeconds, transcriptUrl = entry.transcriptUrl ?: existing?.transcriptUrl,
                chaptersUrl = entry.chaptersUrl ?: existing?.chaptersUrl,
                changedAt = if (revived != null) now() else 0, compatibilityJson = revived)
            val mergedEpisode = EpisodeMergeRules.merge(episode, existing?.toModel(), feed.mode)
            EpisodeEntity.from(mergedEpisode.copy(compatibilityJson = BilibiliChargeMetadata.merge(
                mergedEpisode.compatibilityJson, entry.bilibiliChargeExclusive)))
        }
        if (merged.isNotEmpty()) dao.upsertEpisodes(merged)
        return merged
    }
}
