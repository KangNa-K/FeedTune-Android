package cc.feedtune.android.playback

import cc.feedtune.android.network.PlatformRequestBlockedException
import cc.feedtune.android.network.PlatformRequestPolicy
import cc.feedtune.android.network.withPlatformRequestPolicy
import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONArray
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Resolves stable video-page identities only while opening a media request. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class BilibiliAudioUrlResolver(
    private val requestOverride: ((String, Map<String, String>) -> JSONObject)? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES).build(),
    private val cookieProvider: () -> String? = { null },
) : ResolvingDataSource.Resolver {
    private val http = client.withPlatformRequestPolicy()
    private data class CachedAudio(val urls: List<String>, val expiresAt: Long)
    private data class VideoSource(val bvid: String, val page: Int, val cid: Long?)
    private class PreviewOnlyException : IOException("B 站仅提供试听内容，请在官方客户端收听")

    private val resolved = ConcurrentHashMap<String, CachedAudio>()
    // Detail-page preheating and the player can arrive at the same time. Keep
    // one resolution in flight so the play tap reuses the preheater's result.
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<CachedAudio>>()
    @Volatile private var wbiKey: Pair<String, Long>? = null

    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val source = source(dataSpec.uri.toString()) ?: return dataSpec
        val audio = resolveAudioCandidates(source, forceRefresh = false)
        val headers = dataSpec.httpRequestHeaders.toMutableMap().apply {
            putAll(BilibiliAudioRequestPolicy.cdnHeaders)
        }
        return dataSpec.buildUpon()
            .setUri(Uri.parse(audio.urls.first()))
            .setHttpRequestHeaders(headers)
            .build()
    }

    internal fun resolveStableUrl(url: String): String = resolveDataSpec(
        DataSpec.Builder().setUri(Uri.parse(url)).build()
    ).uri.toString()

    /** Returns every advertised URL for the selected quality, keyed by the stable page URL. */
    internal fun resolveAudioCandidates(stableUrl: String, forceRefresh: Boolean = false): BilibiliResolvedAudio? {
        val source = source(stableUrl) ?: return null
        val audio = resolveAudioCandidates(source, forceRefresh)
        return BilibiliResolvedAudio(audio.urls, audio.expiresAt)
    }

    internal fun invalidate(stableUrl: String) {
        source(stableUrl)?.let { source -> resolved.keys.removeAll { it.startsWith(source.key + ":") } }
    }

    private fun resolveAudioCandidates(source: VideoSource, forceRefresh: Boolean): CachedAudio {
        // A login, logout or account switch must not reuse the previous account's resolved URL.
        val cookieSnapshot = cookieProvider()
        val cacheKey = source.key + ":" + md5(cookieSnapshot.orEmpty())
        if (!forceRefresh) {
            resolved[cacheKey]?.takeIf { it.expiresAt > System.currentTimeMillis() + 60_000L }?.let { return it }
        }
        val pending = CompletableFuture<CachedAudio>()
        val existing = inFlight.putIfAbsent(cacheKey, pending)
        if (existing != null) {
            try {
                val result = existing.get()
                if (cookieSnapshot != cookieProvider()) throw IOException("B 站账号已切换，请重新播放。")
                return result
            }
            catch (error: ExecutionException) { throw IOException("B 站音源解析失败", error.cause) }
            catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("B 站音源解析已中断", error)
            }
        }
        try {
            // A request may have completed between the first cache read and putIfAbsent.
            if (!forceRefresh) resolved[cacheKey]?.takeIf {
                it.expiresAt > System.currentTimeMillis() + 60_000L
            }?.let { pending.complete(it); return it }
            return resolveAudio(source, cookieSnapshot).also { result ->
                if (cookieSnapshot != cookieProvider()) throw IOException("B 站账号已切换，请重新播放。")
                if (resolved.size > 32) resolved.clear()
                resolved[cacheKey] = result
                pending.complete(result)
            }
        } catch (error: Throwable) {
            pending.completeExceptionally(error)
            throw error
        } finally {
            inFlight.remove(cacheKey, pending)
        }
    }

    private fun resolveAudio(source: VideoSource, cookie: String?): CachedAudio {
        val cid = source.cid ?: findCid(source, cookie)
        val parameters = sortedMapOf(
            "bvid" to source.bvid,
            "cid" to cid.toString(),
            "fnval" to "4048",
            "fnver" to "0",
            "fourk" to "1",
            "gaia_source" to "pre-load",
            "qn" to "80",
            "try_look" to "1",
            "voice_balance" to "1",
            "web_location" to "1550101",
        )
        // Keep iOS's public WBI -> legacy endpoint order, and also retry a successful
        // response whose preferred format has no usable track. Never resolve a CDN
        // address as a new stable identity or mix accounts between attempts.
        var lastError: IOException? = null
        try {
            selectAudio(signedPlayUrl(parameters, cookie))?.let { return it }
        } catch (error: PreviewOnlyException) { throw error
        } catch (error: PlatformRequestBlockedException) { throw error
        } catch (error: IOException) { lastError = error }
        try {
            selectAudio(requestData("https://api.bilibili.com/x/player/playurl", parameters, cookie))?.let { return it }
        } catch (error: PreviewOnlyException) { throw error
        } catch (error: PlatformRequestBlockedException) { throw error
        } catch (error: IOException) { lastError = error }
        // Some older videos provide only a progressive MP4 response. Request that
        // format explicitly; multiple durl rows are sequential fragments, NOT mirrors.
        try {
            val progressive = parameters + mapOf("fnval" to "1", "platform" to "html5", "high_quality" to "1")
            selectAudio(requestData("https://api.bilibili.com/x/player/playurl", progressive, cookie))?.let { return it }
        } catch (error: PreviewOnlyException) { throw error
        } catch (error: PlatformRequestBlockedException) { throw error
        } catch (error: IOException) { lastError = error }
        throw IOException("B 站没有返回可播放的音轨或完整单文件媒体；请重试或在官方客户端收听", lastError)
    }

    private fun selectAudio(data: JSONObject): CachedAudio? {
        // A trial clip must never be treated as a complete episode by a fallback.
        if (listOf("is_preview", "isPreview").any { data.optBoolean(it) || data.optInt(it, 0) == 1 }) throw PreviewOnlyException()
        val dash = data.optJSONObject("dash")
        val rows = jsonRows(dash?.optJSONArray("audio"))
            .sortedWith(compareByDescending<JSONObject> { bitrate(it) == 320_000 }.thenByDescending(::bitrate))
        // Keep the existing AAC quality preference. FLAC/Dolby are alternatives
        // only when no ordinary audio row supplies a validated CDN URL.
        val flac = dash?.optJSONObject("flac")?.optJSONObject("audio")
        val dolby = jsonRows(dash?.optJSONObject("dolby")?.optJSONArray("audio"))
            .sortedByDescending(::bitrate)
        for (row in rows + listOfNotNull(flac) + dolby) {
            candidates(row)?.let { return it }
        }
        val progressive = data.optJSONArray("durl")
        if (progressive?.length() == 1) progressive.optJSONObject(0)?.let { candidates(it)?.let { result -> return result } }
        return null
    }

    private fun jsonRows(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull(array::optJSONObject)

    private fun candidates(row: JSONObject): CachedAudio? {
        val candidates = sequenceOf("base_url", "baseUrl", "url").map { row.optString(it) } +
            sequenceOf(row.optJSONArray("backup_url"), row.optJSONArray("backupUrl"))
                .filterNotNull().flatMap { urls -> (0 until urls.length()).asSequence().map(urls::optString) }
        val urls = candidates.mapNotNull { candidate ->
            val checked = candidate.toHttpUrlOrNull() ?: return@mapNotNull null
            if (checked.scheme != "https" || !isAllowedCdn(checked.host) || checked.username.isNotEmpty() || checked.password.isNotEmpty()) return@mapNotNull null
            checked.toString()
        }.distinct().toList()
        if (urls.isEmpty()) return null
        val deadline = urls.mapNotNull(::expirationMillis).minOrNull() ?: (System.currentTimeMillis() + 5 * 60_000L)
        return CachedAudio(urls, deadline)
    }

    private fun findCid(source: VideoSource, cookie: String?): Long {
        val data = requestData("https://api.bilibili.com/x/web-interface/view", mapOf("bvid" to source.bvid), cookie)
        val pages = data.optJSONArray("pages") ?: throw IOException("B 站没有返回视频分 P 信息")
        return pages.optJSONObject(source.page - 1)?.optLong("cid", 0)?.takeIf { it > 0 }
            ?: throw IOException("B 站视频分 P 信息无效")
    }

    private fun signedPlayUrl(parameters: Map<String, String>, cookie: String?): JSONObject {
        try {
            val key = mixinKey(cookie)
            val signed = parameters.toMutableMap().apply { put("wts", (System.currentTimeMillis() / 1_000L).toString()) }
            val query = signed.toSortedMap().entries.joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }
            signed["w_rid"] = md5(query + key)
            return requestData("https://api.bilibili.com/x/player/wbi/playurl", signed, cookie)
        } catch (error: IOException) {
            wbiKey = null
            throw error
        }
    }

    private fun mixinKey(cookie: String?): String {
        wbiKey?.takeIf { it.second > System.currentTimeMillis() }?.let { return it.first }
        val nav = requestJson("https://api.bilibili.com/x/web-interface/nav", emptyMap(), cookie, allowAnonymousCode = true)
        val images = nav.optJSONObject("data")?.optJSONObject("wbi_img")
            ?: throw IOException("B 站没有提供播放签名信息")
        val img = imageStem(images.optString("img_url"))
        val sub = imageStem(images.optString("sub_url"))
        val source = img + sub
        if (source.length < 64) throw IOException("B 站播放签名数据无效")
        val key = WBI_PERMUTATION.take(32).map { source[it] }.joinToString("")
        wbiKey = key to (System.currentTimeMillis() + 3_600_000L)
        return key
    }

    private fun requestData(endpoint: String, parameters: Map<String, String>, cookie: String?): JSONObject {
        val root = requestJson(endpoint, parameters, cookie)
        val code = root.optInt("code", 0)
        if (code != 0) throw IOException("B 站音源暂不可用（错误 $code）")
        return root.optJSONObject("data") ?: throw IOException("B 站音源响应格式无效")
    }

    private fun requestJson(endpoint: String, parameters: Map<String, String>, cookie: String?, allowAnonymousCode: Boolean = false): JSONObject {
        val headers = mapOf(
            "User-Agent" to BILIBILI_USER_AGENT,
            "Referer" to "https://www.bilibili.com/",
            "Accept" to "application/json, text/plain, */*",
        ) + (cookie?.let { mapOf("Cookie" to it) } ?: emptyMap())
        requestOverride?.let { sender ->
            val response = sender(withQuery(endpoint, parameters), headers)
            PlatformRequestPolicy.bilibiliRestriction(response.optInt("code"))?.let { throw it }
            if (!allowAnonymousCode && response.optInt("code", 0) != 0) {
                throw IOException("B 站音源暂不可用（错误 ${response.optInt("code")}）")
            }
            return response
        }
        val request = Request.Builder().url(withQuery(endpoint, parameters))
            .apply { headers.forEach { (name, value) -> header(name, value) } }.build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("B 站接口暂不可用（HTTP ${response.code}）")
            val text = response.body?.string()?.takeIf { it.length <= 4 * 1024 * 1024 }
                ?: throw IOException("B 站接口响应为空或过大")
            val root = runCatching { JSONObject(text) }.getOrElse { throw IOException("B 站接口响应格式无效", it) }
            PlatformRequestPolicy.bilibiliRestriction(root.optInt("code"))?.let { throw it }
            if (!allowAnonymousCode && root.optInt("code", 0) != 0) {
                throw IOException("B 站音源暂不可用（错误 ${root.optInt("code")}）")
            }
            return root
        }
    }

    private fun source(raw: String): VideoSource? {
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!isBilibiliPageHost(url.host) || url.encodedPath.split('/').filter(String::isNotEmpty).size != 2) return null
        val parts = url.encodedPath.split('/').filter(String::isNotEmpty)
        if (parts.firstOrNull() != "video" || !parts.getOrNull(1).orEmpty().matches(BVID)) return null
        val bvid = parts[1]
        val page = url.queryParameter("p")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val cid = url.queryParameter("cid")?.toLongOrNull()?.takeIf { it > 0 }
        return VideoSource(bvid, page, cid)
    }

    private fun bitrate(item: JSONObject): Int {
        item.optInt("bandwidth", 0).takeIf { it > 0 }?.let { return it }
        return when (item.optInt("id", 0)) {
            30280 -> 192_000
            30232 -> 132_000
            30216 -> 64_000
            else -> 0
        }
    }

    private fun imageStem(value: String): String = value.substringBefore('?').substringAfterLast('/').substringBeforeLast('.')

    private fun expirationMillis(value: String): Long? {
        val url = value.toHttpUrlOrNull() ?: return null
        val name = url.queryParameterNames.firstOrNull {
            it.equals("deadline", ignoreCase = true) || it.equals("expires", ignoreCase = true)
        } ?: return null
        return url.queryParameter(name)?.replace("_", "")?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1_000L)
    }

    private fun isBilibiliPageHost(host: String): Boolean =
        host == "bilibili.com" || host == "www.bilibili.com" || host.endsWith(".bilibili.com")

    private fun encode(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xff
            val char = code.toChar()
            if (char in SAFE_QUERY_CHARS) append(char)
            else append('%').append(HEX[code ushr 4]).append(HEX[code and 15])
        }
    }

    private fun withQuery(endpoint: String, parameters: Map<String, String>): String {
        val raw = parameters.toSortedMap().entries.joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }
        return if (raw.isEmpty()) endpoint else "$endpoint?$raw"
    }

    private fun md5(value: String): String = MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun isAllowedCdn(host: String): Boolean =
        host == "bilivideo.com" || host.endsWith(".bilivideo.com") ||
            host == "bilivideo.cn" || host.endsWith(".bilivideo.cn") ||
            host == "akamaized.net" || host.endsWith(".akamaized.net") ||
            host == "akamaized.com" || host.endsWith(".akamaized.com")

    private val VideoSource.key: String get() = "$bvid:$page:${cid ?: 0}"

    private companion object {
        val BVID = Regex("BV[0-9A-Za-z]+")
        const val BILIBILI_USER_AGENT = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
        const val SAFE_QUERY_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.~"
        const val HEX = "0123456789ABCDEF"
        val WBI_PERMUTATION = listOf(46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13,37,48,7,16,24,55,40,61,26,17,0,1,60,51,30,4,22,25,54,21,56,59,6,63,57,62,11,36,20,34,44,52)
    }
}
