package cc.feedtune.android.backup

import cc.feedtune.android.data.FeedIdentity
import cc.feedtune.android.data.BilibiliFeedResolver
import cc.feedtune.android.data.SubscriptionLinks
import org.json.JSONObject

/** Keep untouched iOS source metadata; reconcile it only when the effective source changed. */
internal object BackupFeedSource {
    fun fields(platform: Boolean): List<String> = if (platform)
        listOf("original_source_url", "feed_url", "resolved_source_url", "source_url")
    else listOf("feed_url", "resolved_source_url", "original_source_url", "source_url")

    fun read(row: JSONObject, platform: Boolean): String? = fields(platform).firstNotNullOfOrNull {
        http(row.text(it), platform)
    }

    /** Call before replacing feed_url, while the imported source selection is still available. */
    fun reconcileForExport(row: JSONObject, currentSource: String) {
        val platform = row.text("source_kind", "rss").orEmpty().ifBlank { "rss" } != "rss"
        val current = http(currentSource, keepFragment = true)
        if (current != null && current != read(row, platform)) {
            row.put("source_kind", kind(currentSource)).put("original_source_url", currentSource)
            if (row.has("resolved_source_url")) row.put("resolved_source_url", currentSource)
        }
        if (row.text("source_kind") == null) row.put("source_kind", kind(currentSource))
        if (row.text("original_source_url") == null) row.put("original_source_url", currentSource)
        // source_url and id are portable sync identities, not editable request addresses.
    }

    fun kind(url: String): String {
        val host = runCatching { FeedIdentity.checkedUrl(url).host }.getOrDefault("")
        return when {
            BilibiliFeedResolver.supports(host) -> "bilibili"
            host in setOf("www.xiaoyuzhoufm.com", "xiaoyuzhoufm.com") -> "xiaoyuzhou"
            SubscriptionLinks.neteaseHost(host) || SubscriptionLinks.neteaseShortHost(host) -> "netease"
            else -> "rss"
        }
    }

    private fun http(raw: String?, keepFragment: Boolean): String? = raw?.let {
        try { if (keepFragment) FeedIdentity.checkedUrl(it).toString() else FeedIdentity.canonicalSource(it) }
        catch (_: IllegalArgumentException) { null }
    }
}
