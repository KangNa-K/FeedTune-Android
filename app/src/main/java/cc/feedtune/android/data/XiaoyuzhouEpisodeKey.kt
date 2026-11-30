package cc.feedtune.android.data

import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import kotlin.math.roundToLong
import kotlin.math.abs

/** Only for a verified native Xiaoyuzhou channel, never for global/title-only deduplication. */
internal data class XiaoyuzhouEpisodeKey(val title: String, val publishedAt: Long, val durationSeconds: Long)
private val episodeTitleWhitespace = Regex("\\s+")

internal fun xiaoyuzhouEpisodeKey(title: String, publishedAt: Long, durationSeconds: Double): XiaoyuzhouEpisodeKey? {
    if (title.isBlank() || publishedAt <= 0 || !durationSeconds.isFinite() || durationSeconds < 1) return null
    return XiaoyuzhouEpisodeKey(title.trim().replace(episodeTitleWhitespace, " "), publishedAt, durationSeconds.roundToLong())
}

internal fun ParsedEpisode.xiaoyuzhouKey() = xiaoyuzhouEpisodeKey(title, publishedAt, durationSeconds)
internal fun EpisodeEntity.xiaoyuzhouKey() = xiaoyuzhouEpisodeKey(title, publishedAt, durationSeconds)

/** Independent uploads differ by seconds or minutes; keep the allowed difference tightly bounded. */
internal fun XiaoyuzhouEpisodeKey.matches(other: XiaoyuzhouEpisodeKey): Boolean =
    title == other.title && abs(publishedAt - other.publishedAt) <= 60 * 60_000L &&
        abs(durationSeconds - other.durationSeconds) <= 1

/** Both sides must have a unique complete key, and native identities must not conflict. */
internal fun xiaoyuzhouEpisodeAliases(feed: Feed, saved: List<Episode>, incoming: List<ParsedEpisode>): Map<String, String> {
    if (XiaoyuzhouIdentity.pageId(feed.sourceUrl, "podcast") == null &&
        XiaoyuzhouIdentity.pageId(feed.sourceUrl, "episode") == null) return emptyMap()
    val previous = saved.mapNotNull { row -> xiaoyuzhouEpisodeKey(row.title, row.publishedAt, row.durationSeconds)?.let { it to row } }
        .groupBy { it.first.title }
    val remote = incoming.mapNotNull { row -> row.xiaoyuzhouKey()?.let { it to row } }.groupBy { it.first.title }
    return incoming.mapNotNull { entry ->
        val key = entry.xiaoyuzhouKey() ?: return@mapNotNull null
        val (oldKey, existing) = previous[key.title]?.filter { it.first.matches(key) }?.singleOrNull() ?: return@mapNotNull null
        if (remote[key.title]?.count { it.first.matches(oldKey) } != 1) return@mapNotNull null
        val oldId = xiaoyuzhouEpisodeId(feed, existing.guid, existing.audioUrl, existing.transcriptUrl)
        val newId = xiaoyuzhouEpisodeId(feed, entry.guid, entry.audioUrl, entry.transcriptUrl)
        if (oldId == null && hasXiaoyuzhouEpisodeEvidence(existing.guid, existing.audioUrl, existing.transcriptUrl) ||
            newId == null && hasXiaoyuzhouEpisodeEvidence(entry.guid, entry.audioUrl, entry.transcriptUrl)) return@mapNotNull null
        if ((oldId == null && newId == null) || (oldId != null && newId != null && oldId != newId)) null
        else entry.guid to existing.id
    }.toMap()
}

/** Reject chains and ambiguous clusters rather than transitively extending the upload-time tolerance. */
internal fun xiaoyuzhouDuplicateGroups(rows: List<EpisodeEntity>): List<List<EpisodeEntity>> = buildList {
    val byTitle = rows.mapNotNull { row -> row.xiaoyuzhouKey()?.let { it to row } }.groupBy { it.first.title }
    for (sameTitle in byTitle.values) {
        val pending = sameTitle.toMutableList()
        while (pending.isNotEmpty()) {
            val group = mutableListOf(pending.removeAt(0))
            var index = 0
            while (index < group.size) {
                val neighbors = pending.filter { it.first.matches(group[index].first) }
                pending.removeAll(neighbors.toSet())
                group += neighbors
                index++
            }
            if (group.size > 1 && group.all { left -> group.all { right -> left.first.matches(right.first) } })
                add(group.map { it.second })
        }
    }
}

internal fun hasXiaoyuzhouEpisodeEvidence(guid: String, audioUrl: String, transcriptUrl: String?): Boolean =
    XiaoyuzhouIdentity.isId(guid.removePrefix("xiaoyuzhou:")) ||
        XiaoyuzhouIdentity.pageId(guid, "episode") != null ||
        XiaoyuzhouIdentity.pageId(transcriptUrl, "episode") != null ||
        XiaoyuzhouIdentity.httpUrl(audioUrl)?.host == "dts-api.xiaoyuzhoufm.com" ||
        XiaoyuzhouPaidAudio.episodeId(audioUrl) != null
