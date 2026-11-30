package cc.feedtune.android.accounts

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Persistent platform identities never contain an access token or an expiring CDN URL. */
internal object XiaoyuzhouIdentity {
    private val idPattern = Regex("[0-9a-f]{24}")
    private val pageHosts = setOf("www.xiaoyuzhoufm.com", "xiaoyuzhoufm.com")
    fun isId(value: String): Boolean = value.matches(idPattern)

    fun pageId(raw: String?, kind: String): String? {
        val url = httpUrl(raw) ?: return null
        val parts = url.pathSegments.filter(String::isNotEmpty)
        return parts.takeIf { url.host in pageHosts && url.port == (if (url.isHttps) 443 else 80) &&
            it.size == 2 && it[0] == kind }?.get(1)?.takeIf(::isId)
    }

    fun httpUrl(raw: String?): HttpUrl? = raw?.toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }

    data class Episode(val id: String, val mediaId: String? = null) {
        val officialUrl: String get() = "https://www.xiaoyuzhoufm.com/episode/$id"
        val transcriptLocator: String get() = officialUrl.toHttpUrlOrNull()!!.newBuilder()
            .apply { mediaId?.let { addQueryParameter("mediaId", it) } }
            .fragment("rssmusic-transcript").build().toString()
    }

    /**
     * A random RSS hex GUID or an arbitrary audio filename is insufficient. Match iOS's
     * explicit identity/locator/tracking provenance, and reject conflicting native evidence.
     */
    fun episode(identity: String, audioUrl: String, feedUrl: String? = null, transcriptUrl: String? = null): Episode? {
        val explicit = identity.removePrefix("xiaoyuzhou:").takeIf { identity.startsWith("xiaoyuzhou:") && isId(it) }
        val page = pageId(identity, "episode")
        val locator = httpUrl(transcriptUrl)?.takeIf { it.fragment == "rssmusic-transcript" }
        val locatorId = locator?.let { pageId(it.toString(), "episode") }
        val audio = httpUrl(audioUrl)
        val parts = audio?.pathSegments.orEmpty()
        val tracked = parts.getOrNull(2)?.takeIf {
            audio?.host == "dts-api.xiaoyuzhoufm.com" && parts.size >= 3 && parts[0] == "track" &&
                isId(parts[1]) && isId(it)
        }
        val evidence = listOfNotNull(explicit, page, locatorId, tracked).distinct()
        if (evidence.size > 1) return null
        val nativeFeed = pageId(feedUrl, "podcast") != null || httpUrl(feedUrl)?.host in
            setOf("feed.xyzfm.space", "feed.xiaoyuzhoufm.com")
        val nativeMedia = audio?.host == "media.xyzcdn.net"
        val raw = identity.takeIf { isId(it) && (nativeFeed || nativeMedia || tracked != null) }
        if (raw != null && evidence.isNotEmpty() && raw != evidence.single()) return null
        val id = evidence.singleOrNull() ?: raw ?: return null
        val mediaId = locator?.takeIf { locatorId == id }?.queryParameter("mediaId")?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }
        return Episode(id, mediaId)
    }
}
