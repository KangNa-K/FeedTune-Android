package cc.feedtune.android.data

import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import java.security.MessageDigest

internal enum class XiaoyuzhouAssociationSkip {
    INVALID_AUDIO, NO_EXACT_AUDIO, AMBIGUOUS_AUDIO, EXISTING_TEXT, IDENTITY_CONFLICT,
}

internal data class XiaoyuzhouAssociationMatch(
    val episodeId: String,
    val title: String,
    val platformEpisodeId: String,
    val platformTitle: String,
    internal val audioFingerprint: String,
    internal val guidFingerprint: String,
    internal val transcriptFingerprint: String,
)

internal data class XiaoyuzhouAssociationCandidates(
    val matches: List<XiaoyuzhouAssociationMatch>,
    val skipped: Map<XiaoyuzhouAssociationSkip, Int>,
)

/** Explicit show selection + unique, complete HTTP URL equality. No GUID/title/filename inference. */
internal object XiaoyuzhouRssAssociationMatcher {
    fun match(feed: Feed, episodes: List<Episode>, catalogue: XiaoyuzhouCatalogue): XiaoyuzhouAssociationCandidates {
        require(XiaoyuzhouIdentity.isId(catalogue.id))
        require(catalogue.entries.all { XiaoyuzhouIdentity.isId(it.id) })
        val local = episodes.filter { it.feedId == feed.id }
        val localByAudio = local.mapNotNull { episode -> audioUrl(episode.audioUrl)?.let { it to episode } }.groupBy({ it.first }, { it.second })
        val remoteByAudio = catalogue.entries.filterNot { it.isPaid }.mapNotNull { entry ->
            audioUrl(entry.audioUrl)?.let { it to entry }
        }.groupBy({ it.first }, { it.second })
        val skipped = mutableMapOf<XiaoyuzhouAssociationSkip, Int>()
        val matches = local.mapNotNull { episode ->
            fun skip(reason: XiaoyuzhouAssociationSkip): XiaoyuzhouAssociationMatch? {
                skipped[reason] = skipped.getOrDefault(reason, 0) + 1
                return null
            }
            val audio = audioUrl(episode.audioUrl) ?: return@mapNotNull skip(XiaoyuzhouAssociationSkip.INVALID_AUDIO)
            val candidates = remoteByAudio[audio].orEmpty()
            if (candidates.isEmpty()) return@mapNotNull skip(XiaoyuzhouAssociationSkip.NO_EXACT_AUDIO)
            if (candidates.size != 1 || localByAudio[audio]?.size != 1) return@mapNotNull skip(XiaoyuzhouAssociationSkip.AMBIGUOUS_AUDIO)
            val entry = candidates.single()
            conflict(feed, episode, entry.id)?.let { return@mapNotNull skip(it) }
            XiaoyuzhouAssociationMatch(episode.id, episode.title, entry.id, entry.title,
                fingerprint(audio), fingerprint(episode.guid), fingerprint(episode.transcriptUrl.orEmpty()))
        }
        // One native episode may not bind multiple different RSS media entries either.
        val duplicated = matches.groupingBy { it.platformEpisodeId }.eachCount().filterValues { it > 1 }.keys
        val unambiguous = matches.filterNot { it.platformEpisodeId in duplicated }
        if (unambiguous.size != matches.size) skipped[XiaoyuzhouAssociationSkip.AMBIGUOUS_AUDIO] =
            skipped.getOrDefault(XiaoyuzhouAssociationSkip.AMBIGUOUS_AUDIO, 0) + matches.size - unambiguous.size
        return XiaoyuzhouAssociationCandidates(unambiguous, skipped)
    }

    fun conflict(feed: Feed, episode: Episode, eid: String): XiaoyuzhouAssociationSkip? {
        if (!episode.transcriptUrl.isNullOrBlank()) {
            val url = XiaoyuzhouIdentity.httpUrl(episode.transcriptUrl)
            val existing = url?.takeIf { it.fragment == "rssmusic-transcript" }?.let {
                XiaoyuzhouIdentity.pageId(it.toString(), "episode")
            }
            if (existing == null) return XiaoyuzhouAssociationSkip.EXISTING_TEXT
            if (existing != eid) return XiaoyuzhouAssociationSkip.IDENTITY_CONFLICT
        }
        val locator = XiaoyuzhouIdentity.Episode(eid).transcriptLocator
        val identity = XiaoyuzhouIdentity.episode(episode.guid, episode.audioUrl, feed.sourceUrl, locator)
        return if (identity?.id == eid) null else XiaoyuzhouAssociationSkip.IDENTITY_CONFLICT
    }

    /** Retain scheme, full path, query order and every query value; never strip CDN/signature data. */
    fun audioUrl(raw: String?): String? = XiaoyuzhouIdentity.httpUrl(raw)?.takeIf { it.fragment == null }?.toString()

    fun fingerprint(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
