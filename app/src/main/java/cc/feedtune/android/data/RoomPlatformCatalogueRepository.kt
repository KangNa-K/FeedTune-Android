package cc.feedtune.android.data

import androidx.room.withTransaction
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal enum class PlatformCatalogueProblem {
    LOGIN_REQUIRED, FORBIDDEN, RATE_LIMITED, NETWORK, INVALID_RESPONSE, UNSUPPORTED_SOURCE, CACHE_READ, CACHE_WRITE, FEED_CHANGED,
}
internal data class PlatformCatalogueIssue(val problem: PlatformCatalogueProblem, val retryAfterSeconds: Long? = null)
internal data class PlatformCatalogueState(
    val catalogue: XiaoyuzhouCatalogue? = null,
    val cachedAt: Long? = null,
    val initialized: Boolean = false,
    val loading: Boolean = false,
    val issue: PlatformCatalogueIssue? = null,
)

/** UI calls load(feed, accounts::catalogue); DAO observation supplies the persisted data after restart. */
internal class RoomPlatformCatalogueRepository(
    private val database: LibraryDatabase,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val associations = RoomXiaoyuzhouAssociationRepository(database, now)
    private data class Key(val feedId: String, val sourceFingerprint: String, val podcastId: String?)
    private data class Authorization(val podcastId: String, val association: XiaoyuzhouPodcastAssociation?)
    private data class RequestState(val loading: Boolean = false, val issue: PlatformCatalogueIssue? = null)
    private val dao = database.platformCatalogueDao()
    private val requests = MutableStateFlow<Map<Key, RequestState>>(emptyMap())
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val streams = ConcurrentHashMap<Key, StateFlow<PlatformCatalogueState>>()

    /** Emits again after unlink/retarget/source edits, including writes from another repository instance. */
    fun observePodcastId(feed: Feed): Flow<String?> = database.invalidationTracker
        .createFlow("feeds", "backup_metadata", "platform_catalogues", "platform_catalogue_entries", emitInitialState = true)
        .map { resolvedPodcastId(feed) }.distinctUntilChanged()
        .catch { error -> if (error is CancellationException) throw error else emit(null) }

    suspend fun resolvedPodcastId(feed: Feed): String? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val current = database.libraryDao().feed(feed.id)?.toModel() ?: return@withTransaction null
            if (current.sourceUrl != feed.sourceUrl) null
            else nativePodcastId(current) ?: associations.linkedPodcast(current)?.podcastId
        }
    }

    /** Shares the import/refresh transaction; the exact public page has already been verified. */
    suspend fun mergePublic(feed: Feed, remote: XiaoyuzhouCatalogue, complete: Boolean = false): Unit = database.withTransaction {
        val current = database.libraryDao().feed(feed.id)?.toModel() ?: return@withTransaction
        if (current.sourceUrl != feed.sourceUrl || !XiaoyuzhouIdentity.isId(remote.id)) return@withTransaction
        val native = XiaoyuzhouIdentity.pageId(current.sourceUrl, "podcast")
        val sharedEpisode = XiaoyuzhouIdentity.pageId(current.sourceUrl, "episode")
        if (native != remote.id && (sharedEpisode == null || remote.entries.none { it.id == sharedEpisode })) return@withTransaction
        val entries = if (complete) remote.entries else {
            val previous = dao.cached(feed.id)?.takeIf { it.catalogue.podcastId == remote.id }?.toModel()
            (remote.entries + previous?.entries.orEmpty()).distinctBy { it.id }
        }
        dao.replace(PlatformCatalogueEntity(feed.id, remote.id, remote.title, remote.description, remote.author,
            remote.artworkUrl, remote.declaredEpisodeCount, now()),
            entries.mapIndexed { position, entry -> PlatformCatalogueEntryEntity.from(feed.id, position, entry) })
        materializePaidEpisodes(current, remote.copy(entries = entries))
    }

    /** Runs before the first library snapshot, including for caches saved by older app versions. */
    suspend fun materializeCachedPaidEpisodes(): Unit = database.withTransaction {
        for (row in database.libraryDao().allFeeds()) {
            val feed = row.toModel()
            val cached = dao.cached(feed.id) ?: continue
            // Retargeted subscriptions and revoked RSS associations cannot import a stale cache.
            if (authorize(feed, cached.catalogue.podcastId) == null) continue
            materializePaidEpisodes(feed, cached.toModel())
        }
    }

    /** Caller owns the cache/library transaction. Existing IDs keep playlists, documents and user state. */
    private suspend fun materializePaidEpisodes(feed: Feed, catalogue: XiaoyuzhouCatalogue) {
        val paid = catalogue.entries.filter { it.isPaid }.distinctBy { it.id }
        if (paid.isEmpty()) return
        val library = database.libraryDao()
        val previous = library.episodes(feed.id)
        val byGuid = previous.associateBy { it.guid }
        val byId = previous.associateBy { it.id }
        val byPlatformId = previous.mapNotNull { episode ->
            xiaoyuzhouEpisodeId(feed, episode.guid, episode.audioUrl, episode.transcriptUrl)?.let { it to episode }
        }.groupBy({ it.first }, { it.second })
        val episodes = paid.map { entry ->
            val id = FeedIdentity.episodeId(feed.id, entry.guid)
            val existing = byGuid[entry.guid] ?: byId[id] ?: byPlatformId[entry.id]?.singleOrNull()
            val episode = existing?.toModel() ?: Episode(id, feed.id, entry.guid, entry.title,
                XiaoyuzhouPaidAudio.locator(entry.id))
            EpisodeEntity.from(episode.copy(
                guid = entry.guid,
                title = entry.title,
                audioUrl = XiaoyuzhouPaidAudio.locator(entry.id),
                description = entry.description.ifBlank { episode.description },
                author = catalogue.author.ifBlank { feed.author.ifBlank { episode.author } },
                artworkUrl = entry.artworkUrl ?: episode.artworkUrl ?: catalogue.artworkUrl ?: feed.artworkUrl,
                publishedAt = entry.publishedAt?.takeIf { it > 0 } ?: episode.publishedAt,
                durationSeconds = entry.durationSeconds?.takeIf { it.isFinite() && it > 0 } ?: episode.durationSeconds,
                transcriptUrl = entry.transcriptLocator,
            ))
        }
        library.upsertEpisodes(episodes)
    }

    private suspend fun nativePodcastId(feed: Feed): String? {
        XiaoyuzhouIdentity.pageId(feed.sourceUrl, "podcast")?.let { return it }
        val sharedEpisode = XiaoyuzhouIdentity.pageId(feed.sourceUrl, "episode") ?: return null
        return dao.cached(feed.id)?.takeIf { cached -> cached.entries.any { it.episodeId == sharedEpisode } }
            ?.catalogue?.podcastId?.takeIf(XiaoyuzhouIdentity::isId)
    }

    fun state(feed: Feed, podcastId: String? = XiaoyuzhouIdentity.pageId(feed.sourceUrl, "podcast")): StateFlow<PlatformCatalogueState> {
        val key = key(feed, podcastId)
        return streams.getOrPut(key) {
            combine(requests.map { it[key] ?: RequestState() }.distinctUntilChanged(),
                database.invalidationTracker.createFlow("feeds", "backup_metadata", "platform_catalogues", "platform_catalogue_entries"),
            ) { request, _ ->
                withContext(Dispatchers.IO) {
                    database.withTransaction {
                        val authorized = authorize(feed, key.podcastId) != null
                        val applicable = if (authorized) dao.cached(feed.id)?.takeIf { it.catalogue.podcastId == key.podcastId } else null
                        PlatformCatalogueState(applicable?.toModel(), applicable?.catalogue?.cachedAt,
                            initialized = true, loading = request.loading,
                            issue = request.issue ?: if (!authorized) PlatformCatalogueIssue(PlatformCatalogueProblem.UNSUPPORTED_SOURCE) else null)
                    }
                }
            }.catch { error ->
                if (error is CancellationException) throw error
                // Do not retain an earlier readable cache when its authorization cannot be checked.
                emit(PlatformCatalogueState(initialized = true, issue = PlatformCatalogueIssue(PlatformCatalogueProblem.CACHE_READ)))
            }.stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5000, replayExpirationMillis = 0), PlatformCatalogueState())
        }
    }

    suspend fun load(feed: Feed, fetch: suspend (String) -> AccountContentOutcome<XiaoyuzhouCatalogue>): Unit = withContext(Dispatchers.IO) {
        load(feed, resolvedPodcastId(feed), fetch)
    }

    /** Explicit PID is a request, not trusted identity. Current source/confirmed association must authorize it. */
    suspend fun load(feed: Feed, podcastId: String?, fetch: suspend (String) -> AccountContentOutcome<XiaoyuzhouCatalogue>): Unit = withContext(Dispatchers.IO) {
        val key = key(feed, podcastId)
        val lock = locks.getOrPut(feed.id) { Mutex() }
        if (!lock.tryLock()) return@withContext
        var issue: PlatformCatalogueIssue? = null
        requests.update { it + (key to RequestState(loading = true)) }
        try {
            val pid = key.podcastId
            val initial = database.withTransaction { authorize(feed, pid) }
            if (pid == null || initial == null) {
                issue = PlatformCatalogueIssue(PlatformCatalogueProblem.UNSUPPORTED_SOURCE)
                return@withContext
            }
            when (val result = fetch(pid)) {
                is AccountContentOutcome.Available -> {
                    currentCoroutineContext().ensureActive()
                    if (result.value.id != pid) {
                        issue = PlatformCatalogueIssue(PlatformCatalogueProblem.INVALID_RESPONSE)
                    } else {
                        try {
                            val remote = result.value
                            val header = PlatformCatalogueEntity(feed.id, pid, remote.title, remote.description, remote.author,
                                remote.artworkUrl, remote.declaredEpisodeCount, now())
                            val entries = remote.entries.mapIndexed { position, entry -> PlatformCatalogueEntryEntity.from(feed.id, position, entry) }
                            database.withTransaction {
                                currentCoroutineContext().ensureActive()
                                // Deletion or source editing during a request cannot resurrect or misassociate its cache.
                                // linkedPodcast reads the current source fingerprint. Revision equality also rejects unlink/relink during fetch.
                                if (authorize(feed, pid) != initial) issue = PlatformCatalogueIssue(PlatformCatalogueProblem.FEED_CHANGED)
                                else {
                                    dao.replace(header, entries)
                                    materializePaidEpisodes(requireNotNull(database.libraryDao().feed(feed.id)).toModel(), remote)
                                }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: IllegalArgumentException) { issue = PlatformCatalogueIssue(PlatformCatalogueProblem.INVALID_RESPONSE) }
                        catch (_: Exception) { issue = PlatformCatalogueIssue(PlatformCatalogueProblem.CACHE_WRITE) }
                    }
                }
                else -> issue = issueFor(result)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { issue = PlatformCatalogueIssue(PlatformCatalogueProblem.NETWORK) }
        finally {
            requests.update { it + (key to RequestState(issue = issue)) }
            lock.unlock()
        }
    }

    private fun key(feed: Feed, pid: String?) = Key(feed.id, XiaoyuzhouRssAssociationMatcher.fingerprint(feed.sourceUrl), pid)

    /** Must run in the caller's transaction, including immediately before a cache write. */
    private suspend fun authorize(feed: Feed, pid: String?): Authorization? {
        if (pid == null || !XiaoyuzhouIdentity.isId(pid)) return null
        val current = database.libraryDao().feed(feed.id)?.toModel() ?: return null
        if (current.sourceUrl != feed.sourceUrl) return null
        val native = nativePodcastId(current)
        if (native != null) return if (native == pid) Authorization(pid, null) else null
        val linked = associations.linkedPodcast(current)?.takeIf { it.podcastId == pid } ?: return null
        return Authorization(pid, linked)
    }

    private fun issueFor(outcome: AccountContentOutcome<*>): PlatformCatalogueIssue = when (outcome) {
        AccountContentOutcome.LoginRequired -> PlatformCatalogueIssue(PlatformCatalogueProblem.LOGIN_REQUIRED)
        AccountContentOutcome.Forbidden -> PlatformCatalogueIssue(PlatformCatalogueProblem.FORBIDDEN)
        is AccountContentOutcome.RateLimited -> PlatformCatalogueIssue(PlatformCatalogueProblem.RATE_LIMITED, outcome.retryAfterSeconds)
        AccountContentOutcome.NetworkFailure -> PlatformCatalogueIssue(PlatformCatalogueProblem.NETWORK)
        AccountContentOutcome.UnrecognizedSource -> PlatformCatalogueIssue(PlatformCatalogueProblem.UNSUPPORTED_SOURCE)
        else -> PlatformCatalogueIssue(PlatformCatalogueProblem.INVALID_RESPONSE)
    }
}
