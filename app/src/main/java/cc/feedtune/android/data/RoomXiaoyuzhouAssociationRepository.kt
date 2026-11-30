package cc.feedtune.android.data

import androidx.room.withTransaction
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.accounts.XiaoyuzhouTranscriptSource
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class XiaoyuzhouPodcastAssociation(
    val podcastId: String, val title: String, val confirmedAt: Long, val confirmedEpisodeCount: Int,
    internal val revision: String = "",
) {
    val officialUrl: String get() = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
}

internal class XiaoyuzhouAssociationPreview internal constructor(
    internal val token: String,
    val podcastTitle: String,
    val officialUrl: String,
    val candidates: XiaoyuzhouAssociationCandidates,
)

internal sealed interface XiaoyuzhouAssociationPreviewOutcome {
    data class Ready(val preview: XiaoyuzhouAssociationPreview) : XiaoyuzhouAssociationPreviewOutcome
    data object InvalidUrl : XiaoyuzhouAssociationPreviewOutcome
    data class Failed(val issue: PlatformCatalogueIssue) : XiaoyuzhouAssociationPreviewOutcome
}

/** Uses existing metadata DAO only. Feed URL, episode GUID/media/text and cached documents are never changed. */
internal class RoomXiaoyuzhouAssociationRepository(
    private val database: LibraryDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Plan(
        val preview: XiaoyuzhouAssociationPreview, val feed: Feed, val podcastId: String, val previous: String?,
    )
    private data class Stored(val sourceFingerprint: String, val association: XiaoyuzhouPodcastAssociation, val matches: List<StoredMatch>)
    private data class StoredMatch(val episodeId: String, val eid: String, val audioFingerprint: String,
        val guidFingerprint: String, val transcriptFingerprint: String?)
    private val plans = LinkedHashMap<String, Plan>()
    private val library = database.libraryDao()
    private val metadata = database.backupMetadataDao()

    suspend fun linkedPodcast(feed: Feed): XiaoyuzhouPodcastAssociation? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val current = library.feed(feed.id)?.toModel() ?: return@withTransaction null
            if (current.sourceUrl != feed.sourceUrl) return@withTransaction null
            decode(metadata.value(key(feed.id)), current)?.association
        }
    }

    /** Called only after the user pastes a show URL and presses preview; there is no automatic discovery. */
    suspend fun preview(
        feed: Feed, officialUrl: String, fetch: suspend (String) -> AccountContentOutcome<XiaoyuzhouCatalogue>,
    ): XiaoyuzhouAssociationPreviewOutcome = withContext(Dispatchers.IO) {
        val url = XiaoyuzhouIdentity.httpUrl(officialUrl.trim())
        val pid = url?.takeIf { it.isHttps && it.port == 443 }?.let { XiaoyuzhouIdentity.pageId(it.toString(), "podcast") }
            ?: return@withContext XiaoyuzhouAssociationPreviewOutcome.InvalidUrl
        synchronized(plans) { plans.remove(feed.id) }
        try {
            val before = database.withTransaction {
                val current = library.feed(feed.id)?.toModel()
                if (current?.sourceUrl != feed.sourceUrl) return@withTransaction null
                library.episodes(feed.id).map { it.toModel() } to metadata.value(key(feed.id))
            } ?: return@withContext failed(PlatformCatalogueProblem.FEED_CHANGED)
            val result = try { fetch(pid) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return@withContext failed(PlatformCatalogueProblem.NETWORK) }
            currentCoroutineContext().ensureActive()
            when (result) {
                is AccountContentOutcome.Available -> {
                    if (result.value.id != pid) return@withContext failed(PlatformCatalogueProblem.INVALID_RESPONSE)
                    val candidates = try { XiaoyuzhouRssAssociationMatcher.match(feed, before.first, result.value) }
                    catch (_: IllegalArgumentException) { return@withContext failed(PlatformCatalogueProblem.INVALID_RESPONSE) }
                    val preview = XiaoyuzhouAssociationPreview(UUID.randomUUID().toString(), result.value.title,
                        "https://www.xiaoyuzhoufm.com/podcast/$pid", candidates)
                    synchronized(plans) {
                        plans[feed.id] = Plan(preview, feed, pid, before.second)
                        while (plans.size > 16) plans.remove(plans.keys.first())
                    }
                    XiaoyuzhouAssociationPreviewOutcome.Ready(preview)
                }
                AccountContentOutcome.LoginRequired -> failed(PlatformCatalogueProblem.LOGIN_REQUIRED)
                AccountContentOutcome.Forbidden -> failed(PlatformCatalogueProblem.FORBIDDEN)
                is AccountContentOutcome.RateLimited -> XiaoyuzhouAssociationPreviewOutcome.Failed(
                    PlatformCatalogueIssue(PlatformCatalogueProblem.RATE_LIMITED, result.retryAfterSeconds))
                AccountContentOutcome.NetworkFailure -> failed(PlatformCatalogueProblem.NETWORK)
                AccountContentOutcome.UnrecognizedSource -> failed(PlatformCatalogueProblem.UNSUPPORTED_SOURCE)
                AccountContentOutcome.Absent, AccountContentOutcome.InvalidResponse -> failed(PlatformCatalogueProblem.INVALID_RESPONSE)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed(PlatformCatalogueProblem.CACHE_READ) }
    }

    /** Confirmation validates the displayed proof again in the same transaction as the metadata write. */
    suspend fun confirm(feed: Feed, preview: XiaoyuzhouAssociationPreview): Int = withContext(Dispatchers.IO) {
        val plan = synchronized(plans) { plans[feed.id]?.takeIf { it.preview.token == preview.token } }
            ?: throw IOException("匹配预览已失效，请重新预览后确认。")
        if (plan.preview.candidates.matches.isEmpty()) throw IOException("没有音频地址完全一致的单集，无法关联。")
        database.withTransaction {
            currentCoroutineContext().ensureActive()
            val currentFeed = library.feed(feed.id)?.toModel()
                ?: throw IOException("订阅已删除，请重新打开关联页面。")
            if (currentFeed.sourceUrl != plan.feed.sourceUrl || feed.sourceUrl != plan.feed.sourceUrl)
                throw IOException("订阅已删除或地址已改变，请重新打开关联页面。")
            if (metadata.value(key(feed.id)) != plan.previous) throw IOException("关联已在其他操作中改变，请重新预览。")
            val currentEpisodes = library.episodes(feed.id).map { it.toModel() }
            val byId = currentEpisodes.associateBy { it.id }
            val byAudio = currentEpisodes.mapNotNull { XiaoyuzhouRssAssociationMatcher.audioUrl(it.audioUrl) }
                .groupingBy { XiaoyuzhouRssAssociationMatcher.fingerprint(it) }.eachCount()
            for (match in plan.preview.candidates.matches) {
                val episode = byId[match.episodeId] ?: throw IOException("匹配的单集已改变，请重新预览。")
                val audio = XiaoyuzhouRssAssociationMatcher.audioUrl(episode.audioUrl)
                if (audio == null || XiaoyuzhouRssAssociationMatcher.fingerprint(audio) != match.audioFingerprint ||
                    XiaoyuzhouRssAssociationMatcher.fingerprint(episode.guid) != match.guidFingerprint ||
                    XiaoyuzhouRssAssociationMatcher.fingerprint(episode.transcriptUrl.orEmpty()) != match.transcriptFingerprint ||
                    byAudio[match.audioFingerprint] != 1 ||
                    XiaoyuzhouRssAssociationMatcher.conflict(currentFeed, episode, match.platformEpisodeId) != null)
                    throw IOException("匹配的单集来源或文本已改变，请重新预览。")
            }
            val value = JSONObject().put("version", 1).put("feedId", feed.id)
                .put("sourceFingerprint", XiaoyuzhouRssAssociationMatcher.fingerprint(currentFeed.sourceUrl))
                .put("podcastId", plan.podcastId).put("podcastTitle", plan.preview.podcastTitle)
                .put("confirmedAt", now()).put("revision", UUID.randomUUID().toString())
                .put("matches", JSONArray().apply { plan.preview.candidates.matches.forEach { match ->
                    put(JSONObject().put("episodeId", match.episodeId).put("eid", match.platformEpisodeId)
                        .put("audioFingerprint", match.audioFingerprint).put("guidFingerprint", match.guidFingerprint)
                        .put("transcriptFingerprint", match.transcriptFingerprint))
                } })
            metadata.put(BackupMetadataEntity(key(feed.id), value.toString()))
        }
        synchronized(plans) { if (plans[feed.id]?.preview?.token == preview.token) plans.remove(feed.id) }
        plan.preview.candidates.matches.size
    }

    /** Tombstone also invalidates an outstanding preview from a different instance of this repository. */
    suspend fun clear(feed: Feed): Unit = withContext(Dispatchers.IO) {
        database.withTransaction {
            if (library.feed(feed.id)?.sourceUrl != feed.sourceUrl) throw IOException("订阅已改变，请重新打开关联页面。")
            metadata.put(BackupMetadataEntity(key(feed.id), JSONObject().put("version", 1).put("feedId", feed.id)
                .put("cleared", true).put("revision", UUID.randomUUID().toString()).toString()))
        }
        synchronized(plans) { plans.remove(feed.id) }
    }

    /** Main's publisher loader calls this first, then uses its original native-source fallback when null. */
    suspend fun transcriptSource(episodeId: String): XiaoyuzhouTranscriptSource? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val episode = library.episode(episodeId)?.toModel() ?: return@withTransaction null
            val feed = library.feed(episode.feedId)?.toModel() ?: return@withTransaction null
            val stored = decode(metadata.value(key(feed.id)), feed) ?: return@withTransaction null
            val match = stored.matches.singleOrNull { it.episodeId == episode.id } ?: return@withTransaction null
            val audio = XiaoyuzhouRssAssociationMatcher.audioUrl(episode.audioUrl) ?: return@withTransaction null
            if (!validMatch(feed, episode, match)) return@withTransaction null
            val sameAudioCount = library.episodes(feed.id).count {
                XiaoyuzhouRssAssociationMatcher.audioUrl(it.audioUrl) == audio
            }
            if (sameAudioCount != 1) return@withTransaction null
            XiaoyuzhouTranscriptSource(episode.guid, episode.audioUrl, feed.sourceUrl, XiaoyuzhouIdentity.Episode(match.eid).transcriptLocator)
        }
    }

    /**
     * Export-only public locators. Three bulk reads in one transaction, then linear in-memory checks.
     * Call within exportSnapshot's existing Room transaction so the proof and snapshot are consistent.
     * No private fingerprints, refresh URLs, GUIDs or database rows are changed/exported here.
     */
    suspend fun validatedTranscriptLocators(feeds: List<Feed>, episodes: List<Episode>): Map<String, String> =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val currentFeeds = library.allFeeds().associateBy { it.id }
                val currentEpisodes = library.allEpisodes().map { it.toModel() }.groupBy { it.feedId }
                val storedMetadata = metadata.all().associate { it.key to it.value }
                val snapshotEpisodes = episodes.groupBy { it.feedId }
                val idCounts = episodes.groupingBy { it.id }.eachCount()
                val result = linkedMapOf<String, String>()
                for ((feedId, copies) in feeds.groupBy { it.id }) {
                    currentCoroutineContext().ensureActive()
                    val feed = copies.singleOrNull() ?: continue
                    val current = currentFeeds[feedId]?.toModel() ?: continue
                    if (current.sourceUrl != feed.sourceUrl) continue
                    val stored = decode(storedMetadata[key(feedId)], current) ?: continue
                    val matches = stored.matches.associateBy { it.episodeId }
                    val currentRows = currentEpisodes[feedId].orEmpty()
                    val rowsById = currentRows.associateBy { it.id }
                    val currentCounts = audioCounts(currentRows)
                    val snapshotRows = snapshotEpisodes[feedId].orEmpty()
                    val snapshotCounts = audioCounts(snapshotRows)
                    for (episode in snapshotRows) {
                        if (idCounts[episode.id] != 1) continue
                        val match = matches[episode.id] ?: continue
                        val row = rowsById[episode.id] ?: continue
                        if (row.guid != episode.guid || row.audioUrl != episode.audioUrl || row.transcriptUrl != episode.transcriptUrl ||
                            !validMatch(current, row, match) || !validMatch(feed, episode, match) ||
                            currentCounts[match.audioFingerprint] != 1 || snapshotCounts[match.audioFingerprint] != 1) continue
                        result[episode.id] = XiaoyuzhouIdentity.Episode(match.eid).transcriptLocator
                    }
                }
                result
            }
        }

    private fun audioCounts(episodes: List<Episode>) = episodes.mapNotNull {
        XiaoyuzhouRssAssociationMatcher.audioUrl(it.audioUrl)?.let(XiaoyuzhouRssAssociationMatcher::fingerprint)
    }.groupingBy { it }.eachCount()

    private fun validMatch(feed: Feed, episode: Episode, match: StoredMatch): Boolean {
        val audio = XiaoyuzhouRssAssociationMatcher.audioUrl(episode.audioUrl) ?: return false
        return XiaoyuzhouRssAssociationMatcher.fingerprint(audio) == match.audioFingerprint &&
            XiaoyuzhouRssAssociationMatcher.fingerprint(episode.guid) == match.guidFingerprint &&
            (match.transcriptFingerprint == null ||
                XiaoyuzhouRssAssociationMatcher.fingerprint(episode.transcriptUrl.orEmpty()) == match.transcriptFingerprint) &&
            XiaoyuzhouRssAssociationMatcher.conflict(feed, episode, match.eid) == null
    }

    private fun decode(raw: String?, feed: Feed): Stored? = try {
        val root = raw?.let(::JSONObject)
        if (root == null || root.optInt("version") != 1 || root.optBoolean("cleared") || root.getString("feedId") != feed.id ||
            root.getString("sourceFingerprint") != XiaoyuzhouRssAssociationMatcher.fingerprint(feed.sourceUrl)) null
        else {
            val pid = root.getString("podcastId")
            require(XiaoyuzhouIdentity.isId(pid))
            val rows = root.getJSONArray("matches")
            require(rows.length() in 1..100_000)
            val matches = (0 until rows.length()).map { index -> rows.getJSONObject(index).let { row ->
                StoredMatch(row.getString("episodeId"), row.getString("eid"), row.getString("audioFingerprint"), row.getString("guidFingerprint"),
                    if (row.has("transcriptFingerprint")) row.getString("transcriptFingerprint") else null)
            } }
            val fingerprint = Regex("[0-9a-f]{64}")
            require(matches.all { it.episodeId.isNotBlank() && XiaoyuzhouIdentity.isId(it.eid) &&
                it.audioFingerprint.matches(fingerprint) && it.guidFingerprint.matches(fingerprint) &&
                (it.transcriptFingerprint == null || it.transcriptFingerprint.matches(fingerprint)) })
            require(matches.map { it.episodeId }.distinct().size == matches.size && matches.map { it.eid }.distinct().size == matches.size)
            Stored(root.getString("sourceFingerprint"), XiaoyuzhouPodcastAssociation(pid, root.getString("podcastTitle"),
                root.getLong("confirmedAt"), matches.size, root.optString("revision")), matches)
        }
    } catch (_: Exception) { null }

    private fun key(feedId: String) = "xiaoyuzhou:association:v1:${XiaoyuzhouRssAssociationMatcher.fingerprint(feedId)}"
    private fun failed(problem: PlatformCatalogueProblem) = XiaoyuzhouAssociationPreviewOutcome.Failed(PlatformCatalogueIssue(problem))
}
