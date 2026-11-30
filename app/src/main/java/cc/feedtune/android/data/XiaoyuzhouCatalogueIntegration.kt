package cc.feedtune.android.data

import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import org.json.JSONObject

/** Public parsing supplies free audio; Room materializes paid metadata with account-resolved locators. */
internal fun XiaoyuzhouCatalogue.playableFeed(): ParsedFeed = ParsedFeed(
    title = title, description = description, author = author, artworkUrl = artworkUrl,
    sourceEpisodeCount = declaredEpisodeCount,
    xiaoyuzhouCatalogue = this,
    episodes = entries.mapNotNull { entry ->
        val audio = entry.audioUrl?.takeUnless { entry.isPaid } ?: return@mapNotNull null
        ParsedEpisode(entry.guid, entry.title, audio, entry.description, author, entry.artworkUrl,
            entry.publishedAt ?: 0, entry.durationSeconds ?: 0.0, entry.transcriptLocator)
    },
)

/** Match saved public-page/RSS identities without relying on a preview or an expiring media URL. */
internal fun xiaoyuzhouEpisodeId(feed: Feed, guid: String, audioUrl: String, transcriptUrl: String?): String? {
    val paidId = XiaoyuzhouPaidAudio.episodeId(audioUrl)
    val transcriptId = XiaoyuzhouIdentity.pageId(transcriptUrl, "episode")
    val locator = (transcriptId ?: paidId)?.let { XiaoyuzhouIdentity.Episode(it).transcriptLocator } ?: transcriptUrl
    val identity = if (XiaoyuzhouIdentity.isId(guid) && XiaoyuzhouIdentity.pageId(feed.sourceUrl, "episode") != null)
        "xiaoyuzhou:$guid" else guid
    val id = XiaoyuzhouIdentity.episode(identity, audioUrl, feed.sourceUrl, locator)?.id ?: return null
    return id.takeIf { paidId == null || paidId == it }
}

internal object XiaoyuzhouCatalogueIntegration {
    /** Bind only when the caller's actual catalogue page and exact audio URL prove the same episode. */
    fun attachPublicTranscriptLocators(podcast: JSONObject, feed: ParsedFeed): ParsedFeed {
        val pid = podcast.optString("pid").takeIf(XiaoyuzhouIdentity::isId) ?: return feed
        val rows = podcast.optJSONArray("episodes")
        val byAudio = mutableMapOf<String, XiaoyuzhouIdentity.Episode?>()
        if (rows != null) for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val eid = row.optString("eid").takeIf(XiaoyuzhouIdentity::isId) ?: continue
            val source = row.optJSONObject("media")?.optJSONObject("source") ?: continue
            val audio = XiaoyuzhouIdentity.httpUrl(source.optString("url"))?.toString() ?: continue
            val mediaId = listOf(row.opt("transcriptMediaId"), row.optJSONObject("transcript")?.opt("mediaId"),
                row.optJSONObject("media")?.opt("id")).filterIsInstance<String>().map(String::trim)
                .firstOrNull { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }
            val identity = XiaoyuzhouIdentity.Episode(eid, mediaId)
            if (byAudio.containsKey(audio) && byAudio[audio]?.id != eid) byAudio[audio] = null
            else if (!byAudio.containsKey(audio)) byAudio[audio] = identity
        }
        return feed.copy(episodes = feed.episodes.map { episode ->
            if (episode.transcriptUrl != null) return@map episode
            val audio = XiaoyuzhouIdentity.httpUrl(episode.audioUrl)?.toString()
            val identity = if (audio != null && byAudio.containsKey(audio)) byAudio[audio] else
                XiaoyuzhouIdentity.episode(episode.guid, episode.audioUrl, "https://www.xiaoyuzhoufm.com/podcast/$pid")
            if (identity == null) episode else episode.copy(transcriptUrl = identity.transcriptLocator)
        })
    }
}
