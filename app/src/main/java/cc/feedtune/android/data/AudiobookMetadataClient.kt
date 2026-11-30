package cc.feedtune.android.data

import cc.feedtune.android.text.MAX_DOCUMENT_BYTES
import cc.feedtune.android.text.OkHttpPublicMetadataTransport
import cc.feedtune.android.text.PublicMetadataTransport
import cc.feedtune.android.text.checkJsonDepth
import cc.feedtune.android.text.metadataObjects
import cc.feedtune.android.text.metadataText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

internal enum class AudiobookMetadataSource(val label: String) { XIMALAYA("喜马拉雅"), DRAMAPULSE("剧脉") }
internal data class AudiobookMatch(
    val source: AudiobookMetadataSource,
    val sourceId: String?,
    val title: String,
    val subtitle: String? = null,
    val author: String? = null,
    val narrator: String? = null,
    val publisher: String? = null,
    val publishedYear: Int? = null,
    val description: String? = null,
    val cover: String? = null,
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val language: String? = null,
    val detailUnavailable: Boolean = false,
) {
    val id: String get() = "${source.name}:${sourceId ?: listOf(title, subtitle, author, cover).joinToString("|")}"
}
internal enum class AudiobookMetadataFailure { EMPTY_QUERY, UNAVAILABLE, RATE_LIMITED, INVALID_RESPONSE }
internal class AudiobookMetadataException(val reason: AudiobookMetadataFailure, source: AudiobookMetadataSource, cause: Throwable? = null) : IOException(
    when (reason) {
        AudiobookMetadataFailure.EMPTY_QUERY -> "请输入书名或搜索关键词"
        AudiobookMetadataFailure.UNAVAILABLE -> "${source.label}搜索暂时不可用，请检查网络后重试"
        AudiobookMetadataFailure.RATE_LIMITED -> "${source.label}请求过于频繁，请稍后再试"
        AudiobookMetadataFailure.INVALID_RESPONSE -> "${source.label}返回的数据格式无效"
    }, cause,
)

/** Public metadata only; the caller decides which fields to save after explicit selection. */
internal class AudiobookMetadataClient(private val transport: PublicMetadataTransport = OkHttpPublicMetadataTransport()) {
    private val detailLimit = Semaphore(5)

    suspend fun search(source: AudiobookMetadataSource, query: String): List<AudiobookMatch> {
        val keyword = query.trim()
        if (keyword.isEmpty() || keyword.length > 500) throw AudiobookMetadataException(AudiobookMetadataFailure.EMPTY_QUERY, source)
        currentCoroutineContext().ensureActive()
        return when (source) {
            AudiobookMetadataSource.XIMALAYA -> searchXimalaya(keyword)
            AudiobookMetadataSource.DRAMAPULSE -> searchDramaPulse(keyword)
        }
    }

    private suspend fun searchXimalaya(query: String): List<AudiobookMatch> = coroutineScope {
        val source = AudiobookMetadataSource.XIMALAYA
        val root = request(source, url("https://www.ximalaya.com/revision/search", mapOf(
            "core" to "album", "kw" to query, "page" to "1", "spellchecker" to "true", "rows" to "10", "condition" to "relation", "device" to "web")))
        if (root.has("ret") && root.optInt("ret", -1) != 200) throw AudiobookMetadataException(AudiobookMetadataFailure.UNAVAILABLE, source)
        val response = root.optJSONObject("data")?.optJSONObject("result")?.optJSONObject("response")
        if (response?.optJSONArray("docs") == null) throw AudiobookMetadataException(AudiobookMetadataFailure.INVALID_RESPONSE, source)
        response.metadataObjects("docs").take(10).mapNotNull { document ->
            val title = document.metadataText("title") ?: return@mapNotNull null
            async {
                val id = document.metadataText("id")
                var description = cleanDescription(document.metadataText("intro").orEmpty())
                var detailUnavailable = false
                if (!id.isNullOrBlank()) {
                    try {
                        detailLimit.withPermit {
                            val detail = request(source, url("https://www.ximalaya.com/revision/album", mapOf("albumId" to id)))
                            if (detail.has("ret") && detail.optInt("ret", -1) != 200) throw AudiobookMetadataException(AudiobookMetadataFailure.UNAVAILABLE, source)
                            val richer = detail.optJSONObject("data")?.optJSONObject("mainInfo")?.metadataText("detailRichIntro")
                            if (!richer.isNullOrBlank()) cleanDescription(richer).takeIf { it.isNotBlank() }?.let { description = it }
                        }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        detailUnavailable = true
                    }
                }
                val category = document.metadataText("category_title")
                AudiobookMatch(source, id, normalizedWorkTitle(title), document.metadataText("custom_title"), narrator = document.metadataText("nickname"),
                    publisher = source.label, publishedYear = yearFromTimestamp(document.optDouble("created_at")),
                    description = description.take(2000).takeIf(String::isNotBlank), cover = normalizedCover(document.metadataText("cover_path")),
                    genres = listOfNotNull(category), tags = stringList(document.opt("tags")), language = if (category == "外语") "外语" else "中文", detailUnavailable = detailUnavailable)
            }
        }.awaitAll().distinctBy { it.id }
    }

    private suspend fun searchDramaPulse(query: String): List<AudiobookMatch> = coroutineScope {
        val source = AudiobookMetadataSource.DRAMAPULSE
        val root = request(source, url("https://www.dramapulse.cn/api/v1/search", mapOf("q" to query, "limit" to "10")))
        if (root.optJSONArray("dramas") == null) throw AudiobookMetadataException(AudiobookMetadataFailure.INVALID_RESPONSE, source)
        root.metadataObjects("dramas").take(10).mapNotNull { summary ->
            val title = summary.metadataText("title") ?: return@mapNotNull null
            async {
                val id = summary.metadataText("id")?.toLongOrNull()?.takeIf { it > 0 }?.toString()
                var detail: JSONObject? = null
                var detailUnavailable = false
                if (id != null) {
                    try {
                        detail = detailLimit.withPermit {
                            request(source, "https://www.dramapulse.cn/api/v1/dramas/$id").optJSONObject("data")
                                ?: throw AudiobookMetadataException(AudiobookMetadataFailure.INVALID_RESPONSE, source)
                        }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        detailUnavailable = true
                    }
                }
                val narrators = detail?.metadataObjects("cvs")?.mapNotNull { it.metadataText("name") }.orEmpty()
                AudiobookMatch(source, id, normalizedWorkTitle(detail?.metadataText("title") ?: title),
                    author = detail?.optJSONObject("author_info")?.metadataText("name"),
                    narrator = narrators.joinToString("、").takeIf(String::isNotEmpty) ?: summary.metadataText("main_cv_names"),
                    publisher = source.label, publishedYear = detail?.metadataText("release_date")?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 },
                    cover = normalizedCover(detail?.metadataText("cover_image_url") ?: summary.metadataText("cover_image_url")),
                    tags = detail?.metadataObjects("tags")?.mapNotNull { it.metadataText("name") }.orEmpty(), language = "中文", detailUnavailable = detailUnavailable)
            }
        }.awaitAll().distinctBy { it.id }
    }

    private suspend fun request(source: AudiobookMetadataSource, url: String): JSONObject {
        val request = Request.Builder().url(url).header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36")
            .header("Referer", if (source == AudiobookMetadataSource.XIMALAYA) "https://www.ximalaya.com/" else "https://www.dramapulse.cn/")
        if (source == AudiobookMetadataSource.DRAMAPULSE) request.header("X-Drama-Client", "1")
        else request.header("Origin", "https://www.ximalaya.com")
        val response = try { transport.execute(request.build()) }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            throw AudiobookMetadataException(AudiobookMetadataFailure.UNAVAILABLE, source, error)
        }
        currentCoroutineContext().ensureActive()
        if (response.code in setOf(408, 412, 425, 429)) throw AudiobookMetadataException(AudiobookMetadataFailure.RATE_LIMITED, source)
        if (response.code !in 200..299) throw AudiobookMetadataException(
            if (response.code >= 500) AudiobookMetadataFailure.UNAVAILABLE else AudiobookMetadataFailure.INVALID_RESPONSE, source)
        try {
            if (response.body.toByteArray().size > MAX_DOCUMENT_BYTES) throw IOException("来源响应超过 4 MiB")
            checkJsonDepth(response.body)
            return JSONObject(response.body)
        } catch (error: Exception) { throw AudiobookMetadataException(AudiobookMetadataFailure.INVALID_RESPONSE, source, error) }
    }

    companion object {
        fun suggestedQuery(rawTitle: String): String {
            val title = rawTitle.trim()
            Regex("[《「“]([^》」”]+)[》」”]").find(title)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
            return title.replace(Regex("有声书|有声小说|有声剧|广播剧|全集|全本|完结"), " ")
                .split(Regex("[，,；;｜丨|]"), limit = 2).first().replace(Regex("\\s+"), " ").trim().trim(' ', '-', '_', '：', ':').ifBlank { title }
        }

        private fun normalizedWorkTitle(raw: String): String {
            var value = raw.trim()
            value.split(Regex("[丨|｜]"), limit = 2).first().trim().takeIf { it.length >= 2 }?.let { value = it }
            value.replace(Regex("[\\s\\-—_－·・]+有声(?:版|剧|书)?$"), "").takeIf { it.length >= 2 }?.let { value = it }
            return value.trim().ifBlank { raw.trim() }
        }

        private fun normalizedCover(raw: String?): String? {
            var value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
            if (value.startsWith("//")) value = "https:$value"
            value = value.substringBefore("!op_type=")
            val url = value.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            return url.newBuilder().scheme("https").build().toString()
        }

        private fun cleanDescription(value: String): String = FeedText.clean(value.substringBefore("购买须知"))
        private fun stringList(value: Any?): List<String> = when (value) {
            is JSONArray -> (0 until value.length()).mapNotNull { (value.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }
            is String -> value.split(Regex("[,，]")).map(String::trim).filter(String::isNotEmpty)
            else -> emptyList()
        }
        private fun yearFromTimestamp(value: Double): Int? {
            if (!value.isFinite() || value <= 0) return null
            val seconds = if (value > 10_000_000_000) value / 1000 else value
            if (seconds > 4_133_980_799) return null
            return Instant.ofEpochSecond(seconds.toLong()).atZone(ZoneOffset.UTC).year.takeIf { it in 1900..2100 }
        }
        private fun url(base: String, params: Map<String, String>) = base.toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build().toString()
    }
}
