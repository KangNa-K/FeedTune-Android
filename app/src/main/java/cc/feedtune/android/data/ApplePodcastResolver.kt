package cc.feedtune.android.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** Apple directory pages identify a podcast; only the exact collection's publisher RSS is loaded. */
internal class ApplePodcastResolver(
    private val transport: PlatformHttpTransport,
    private val parser: FeedParser = XmlFeedParser(),
) {
    data class Podcast(val feedUrl: String, val title: String?)

    suspend fun resolve(sourceUrl: String): Podcast {
        currentCoroutineContext().ensureActive()
        val source = checked(sourceUrl)
        val path = source.pathSegments.filter(String::isNotEmpty)
        val token = path.lastOrNull().orEmpty()
        val rawId = token.removePrefix("id")
        // Match iOS: a podcast route, final ASCII idNNN token, and no explicit port.
        val authority = sourceUrl.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (!supports(source.host) || ':' in authority || "podcast" !in path || !token.startsWith("id") ||
            rawId.isEmpty() || rawId.any { it !in '0'..'9' }) {
            throw PlatformFeedException("Apple Podcasts 地址格式不受支持，请使用节目分享链接")
        }
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }
            ?: throw PlatformFeedException("Apple Podcasts 节目编号无效")
        val country = path.firstOrNull()?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it.length == 2 && it.all { char -> char in 'a'..'z' } } ?: "us"
        val endpoint = "https://itunes.apple.com/lookup".toHttpUrl().newBuilder()
            .addQueryParameter("id", id.toString()).addQueryParameter("entity", "podcast")
            .addQueryParameter("country", country).build().toString()
        val response = transport.get(endpoint, mapOf("User-Agent" to "FeedTune-Android/1", "Accept" to "application/json"))
        currentCoroutineContext().ensureActive()
        requireSuccess(response, "Apple Podcasts 目录")
        val final = checked(response.finalUrl)
        if (final.scheme != "https" || final.host != "itunes.apple.com" || final.encodedPath != "/lookup") {
            throw PlatformFeedException("Apple Podcasts 目录返回了无法识别的重定向地址")
        }
        val results = try { JSONObject(response.body.toString(Charsets.UTF_8)).getJSONArray("results") }
        catch (error: Exception) { throw PlatformFeedException("Apple Podcasts 目录响应格式无效", error) }
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val collectionId = item.opt("collectionId") as? Number
            if (item.optString("kind") != "podcast" || collectionId?.toString()?.toLongOrNull() != id) continue
            val feedUrl = (item.opt("feedUrl") as? String)?.let(::checked)
                ?: throw PlatformFeedException("此 Apple Podcasts 节目没有公开的 RSS 地址")
            if (supports(feedUrl.host)) throw PlatformFeedException("Apple Podcasts 没有返回发布者的 RSS 地址")
            return Podcast(feedUrl.newBuilder().fragment(null).build().toString(),
                (item.opt("collectionName") as? String)?.trim()?.takeIf(String::isNotEmpty))
        }
        throw PlatformFeedException("Apple Podcasts 目录中没有找到对应节目或公开 RSS；请检查分享链接所在地区")
    }

    suspend fun resolveFeed(sourceUrl: String): ParsedFeed {
        val podcast = resolve(sourceUrl)
        currentCoroutineContext().ensureActive()
        val response = transport.get(podcast.feedUrl, mapOf(
            "User-Agent" to "FeedTune-Android/1",
            "Accept" to "application/rss+xml, application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.1",
        ))
        currentCoroutineContext().ensureActive()
        requireSuccess(response, "节目 RSS")
        val final = checked(response.finalUrl)
        if (supports(final.host)) throw PlatformFeedException("节目 RSS 返回了 Apple 网页，请重试或直接使用 RSS 地址")
        // Relative enclosures and artwork are resolved against the final publisher URL.
        return response.body.inputStream().use { parser.parse(it, final.toString()) }
    }

    private fun checked(value: String): HttpUrl = try { FeedIdentity.checkedUrl(value) }
    catch (error: IllegalArgumentException) { throw PlatformFeedException("Apple Podcasts 返回或输入的地址无效（仅支持无内嵌凭据的 HTTP/HTTPS）", error) }

    private fun requireSuccess(response: PlatformHttpResponse, label: String) {
        if (response.code !in 200..299) throw PlatformFeedException("$label 请求失败（HTTP ${response.code}），请稍后重试")
        if (response.body.isEmpty() || response.body.size > 16 * 1024 * 1024) throw PlatformFeedException("$label 响应为空或超过 16 MiB")
    }

    companion object {
        fun supports(host: String): Boolean = host in setOf("podcasts.apple.com", "itunes.apple.com")
    }
}
