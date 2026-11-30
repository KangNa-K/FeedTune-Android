package cc.feedtune.android.data

import cc.feedtune.android.accounts.AccountTransport
import cc.feedtune.android.accounts.OkHttpAccountTransport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Chapter/sponsor identity includes the part; a CDN URL is not a stable video identity. */
internal data class BilibiliChapterSource private constructor(val bvid: String, val page: Int, val cid: Long?) {
    companion object {
        fun fromUrl(raw: String): BilibiliChapterSource? {
            val url = raw.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
                !(url.host == "bilibili.com" || url.host.endsWith(".bilibili.com"))) return null
            val parts = url.pathSegments.filter(String::isNotEmpty)
            if (parts.size != 2 || parts[0] != "video" || !parts[1].matches(Regex("BV[0-9A-Za-z]{10}"))) return null
            if (url.queryParameterValues("p").size > 1 || url.queryParameterValues("cid").size > 1) return null
            val page = url.queryParameter("p")?.toIntOrNull()?.takeIf { it > 0 }
            val cid = url.queryParameter("cid")?.toLongOrNull()?.takeIf { it > 0 }
            if ("p" in url.queryParameterNames && page == null || "cid" in url.queryParameterNames && cid == null) return null
            return BilibiliChapterSource(parts[1], page ?: 1, cid)
        }
    }
}

internal data class BilibiliNativeChapter(val startMs: Long, val title: String)

internal object BilibiliChapterParser {
    fun parse(points: JSONArray, durationSeconds: Double? = null): List<BilibiliNativeChapter> {
        if (points.length() > 20_000) throw IOException("B 站章节数量超出限制。")
        val seen = HashSet<Long>()
        return (0 until points.length()).mapNotNull { index ->
            val row = points.optJSONObject(index) ?: return@mapNotNull null
            val type = row.opt("type") as? Number ?: return@mapNotNull null
            if (type.toDouble() != 2.0) return@mapNotNull null
            val seconds = (row.opt("from") as? Number)?.toDouble()?.takeIf {
                it.isFinite() && it >= 0 && it < Long.MAX_VALUE.toDouble() / 1000 &&
                    (durationSeconds == null || !durationSeconds.isFinite() || durationSeconds <= 0 || it < durationSeconds)
            } ?: return@mapNotNull null
            val title = (row.opt("content") as? String)?.trim()?.replace(Regex("[\\r\\n]+"), " ")?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            val ms = (seconds * 1000).toLong()
            if (!seen.add(ms)) null else BilibiliNativeChapter(ms, title)
        }.sortedBy { it.startMs }
    }
}

/** Detail/reader/playback can share this instance. Only successful results (including empty) are cached. */
internal class BilibiliChapterClient(
    private val transport: AccountTransport = OkHttpAccountTransport(),
    private val cookieProvider: () -> String? = { null },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class CacheKey(val source: BilibiliChapterSource, val accountHash: String)
    private data class Cached(val chapters: List<BilibiliNativeChapter>, val expiresAt: Long)
    private val mutex = Mutex()
    private val cache = LinkedHashMap<CacheKey, Cached>()

    suspend fun chapters(source: BilibiliChapterSource): List<BilibiliNativeChapter> = mutex.withLock {
        val cookie = cookieProvider()
        val key = CacheKey(source, cookie.orEmpty().let { value -> java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) } })
        cache[key]?.takeIf { it.expiresAt > now() }?.let { return@withLock it.chapters }
        val (cid, duration) = if (source.cid != null) source.cid to null else page(source, cookie)
        val data = request("https://api.bilibili.com/x/player/v2?bvid=${source.bvid}&cid=$cid", cookie)
        val chapters = BilibiliChapterParser.parse(data.optJSONArray("view_points") ?: JSONArray(), duration)
        currentCoroutineContext().ensureActive()
        if (cookieProvider() != cookie) throw kotlinx.coroutines.CancellationException("B 站账号已切换")
        if (cache.size >= 128) cache.remove(cache.keys.first())
        cache[key] = Cached(chapters, now() + if (chapters.isEmpty()) 300_000 else 3_600_000)
        chapters
    }

    private suspend fun page(source: BilibiliChapterSource, cookie: String?): Pair<Long, Double?> {
        val data = request("https://api.bilibili.com/x/web-interface/view?bvid=${source.bvid}", cookie)
        if (data.optString("bvid").let { it.isNotEmpty() && it != source.bvid }) throw IOException("B 站章节视频身份不匹配。")
        val pages = data.optJSONArray("pages") ?: throw IOException("B 站没有返回分 P 信息。")
        val row = (0 until pages.length()).mapNotNull(pages::optJSONObject).firstOrNull {
            it.optInt("page", -1) == source.page
        } ?: throw IOException("B 站视频分 P 不存在。")
        val cid = (row.opt("cid") as? Number)?.toLong()?.takeIf { it > 0 } ?: throw IOException("B 站视频 CID 无效。")
        return cid to (row.opt("duration") as? Number)?.toDouble()
    }

    private suspend fun request(url: String, cookie: String?): JSONObject {
        val request = Request.Builder().url(url).header("User-Agent", BILIBILI_METADATA_USER_AGENT)
            .header("Referer", "https://www.bilibili.com/").header("Accept", "application/json, text/plain, */*")
            .apply { cookie?.let { header("Cookie", it) } }.build()
        val response = transport.send(request)
        currentCoroutineContext().ensureActive()
        if (response.status !in 200..299 || response.json.optInt("code", -1) != 0) throw IOException("B 站章节暂时不可用，请稍后重试。")
        return response.json.optJSONObject("data") ?: throw IOException("B 站章节数据无效。")
    }
}

internal const val BILIBILI_METADATA_USER_AGENT = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
