package cc.feedtune.android.network

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal enum class PlatformRestrictionReason { RESTRICTED, CAPTCHA, RATE_LIMITED }

/** Metadata describes the originating restriction, including when a later call is blocked locally. */
internal class PlatformRequestBlockedException(
    val status: Int?,
    val retryAfterSeconds: Long,
    platform: String,
    val reason: PlatformRestrictionReason = when (status) {
        403, 418 -> PlatformRestrictionReason.RESTRICTED
        412 -> PlatformRestrictionReason.CAPTCHA
        else -> PlatformRestrictionReason.RATE_LIMITED
    },
    val businessCode: String? = null,
    val isCooldown: Boolean = false,
) : IOException("${platform}暂时限制了请求，已暂停访问，请在 $retryAfterSeconds 秒后重试。")

/** One process-wide budget per provider, shared by feeds, login, chapters and playback URL lookup. */
internal class PlatformRequestPolicy(
    private val minimumIntervalMs: Long = 1_000,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallTime: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = Thread::sleep,
) : Interceptor {
    private class Budget {
        val lock = ReentrantLock(true)
        var nextAt = 0L
        var stoppedUntil = 0L
        var restriction: Restriction? = null
        val pages = LinkedHashMap<String, CachedPage>()
    }
    private data class Restriction(val status: Int?, val reason: PlatformRestrictionReason, val businessCode: String?)
    private data class CachedPage(val response: Response, val bytes: ByteArray, val expiresAt: Long)
    private val bilibili = Budget()
    private val xiaoyuzhou = Budget()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val platform = platform(request.url.host) ?: return chain.proceed(request)
        val budget = if (platform == "B 站") bilibili else xiaoyuzhou
        try {
            while (!budget.lock.tryLock(100, TimeUnit.MILLISECONDS)) checkCancelled(chain)
            try {
                checkCancelled(chain)
                // Cached public pages remain usable during a cooldown without contacting the provider.
                val cacheKey = publicPageKey(request)
                budget.pages.entries.removeAll { it.value.expiresAt <= now() }
                cacheKey?.let { key -> budget.pages[key]?.let { cached ->
                    return cached.response.newBuilder().request(request)
                        .body(cached.bytes.toResponseBody(cached.response.header("Content-Type")?.toMediaTypeOrNull())).build()
                } }
                val remainingCooldown = budget.stoppedUntil - now()
                budget.restriction?.let { restriction ->
                    if (remainingCooldown > 0) throw PlatformRequestBlockedException(
                        restriction.status, (remainingCooldown + 999) / 1000, platform,
                        restriction.reason, restriction.businessCode, isCooldown = true,
                    )
                }
                budget.restriction = null
                while (true) {
                    checkCancelled(chain)
                    val remaining = budget.nextAt - now()
                    if (remaining <= 0) break
                    pause(minOf(100, remaining))
                }
                checkCancelled(chain)
                budget.nextAt = now() + minimumIntervalMs
                val response = chain.proceed(request)
                try {
                    val json = if (response.header("Content-Type").orEmpty().contains("json", true) ||
                        request.url.host in setOf("api.bilibili.com", "app.bilibili.com", "api.xiaoyuzhoufm.com", "web-api.xiaoyuzhoufm.com")) {
                        runCatching { JSONObject(response.peekBody(64 * 1024).string()) }.getOrNull()
                    } else null
                    val restriction = restriction(platform, response.code, json)
                    if (restriction != null) {
                        val seconds = maxOf(60, retryAfter(response.header("Retry-After")) ?: 60)
                        budget.stoppedUntil = now() + seconds * 1000
                        budget.restriction = restriction
                        throw PlatformRequestBlockedException(
                            restriction.status, seconds, platform, restriction.reason, restriction.businessCode,
                        )
                    }
                    // Never cache authentication, account content, signed audio URLs or credentialed pages.
                    if (cacheKey != null && response.isSuccessful && publicPageKey(response.request) != null &&
                        response.header("Set-Cookie") == null && !response.cacheControl.noStore && !response.cacheControl.noCache &&
                        response.header("Content-Type").orEmpty().contains("text/html", true)) {
                        val bytes = response.peekBody(MAX_PAGE_BYTES + 1L).bytes()
                        if (bytes.size <= MAX_PAGE_BYTES && bytes.toString(Charsets.UTF_8).contains("__NEXT_DATA__")) {
                            if (budget.pages.size >= 4) budget.pages.remove(budget.pages.keys.first())
                            // Drop the original body's stream; only bounded bytes are retained in memory.
                            val metadata = response.newBuilder().body(null).build()
                            budget.pages[cacheKey] = CachedPage(metadata, bytes, now() + 60_000)
                        }
                    }
                    return response
                } catch (error: Exception) {
                    response.close()
                    throw error
                }
            } finally { budget.lock.unlock() }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("平台请求等待已中断").apply { initCause(error) }
        }
    }

    private fun checkCancelled(chain: Interceptor.Chain) {
        if (chain.call().isCanceled()) throw IOException("平台请求已取消")
    }

    private fun publicPageKey(request: Request): String? {
        if (request.method != "GET" || request.header("Cookie") != null || request.header("Authorization") != null ||
            request.headers.names().any { it.startsWith("x-jike-", true) } || request.cacheControl.noCache ||
            request.cacheControl.noStore || request.url.host !in setOf("www.xiaoyuzhoufm.com", "xiaoyuzhoufm.com") ||
            !request.url.encodedPath.matches(Regex("/(podcast|episode)/[a-f0-9]{24}/?"))) return null
        return request.url.toString() + "\n" + request.headers.toString()
    }

    private fun retryAfter(raw: String?): Long? {
        val seconds = raw?.trim()?.toLongOrNull() ?: runCatching {
            val date = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (date - wallTime() + 999) / 1000
        }.getOrNull()
        // Bound arithmetic while respecting provider waits longer than the local minimum.
        return seconds?.takeIf { it >= 0 }?.coerceAtMost((Long.MAX_VALUE - now() - 999) / 1000)
    }

    companion object {
        private const val MAX_PAGE_BYTES = 1024 * 1024
        val shared = PlatformRequestPolicy()

        private fun platform(host: String): String? = when {
            host == "bilibili.com" || host.endsWith(".bilibili.com") ||
                host == "b23.tv" || host.endsWith(".b23.tv") ||
                host == "bili2233.cn" || host.endsWith(".bili2233.cn") -> "B 站"
            host == "xiaoyuzhoufm.com" || host.endsWith(".xiaoyuzhoufm.com") &&
                host != "dts-api.xiaoyuzhoufm.com" -> "小宇宙"
            else -> null
        }

        fun bilibiliRestriction(code: Int): PlatformRequestBlockedException? =
            if (code in setOf(-352, -412, -799, -509)) PlatformRequestBlockedException(
                null, 60, "B 站", PlatformRestrictionReason.RESTRICTED, code.toString(),
            ) else null

        private fun restriction(platform: String, status: Int, json: JSONObject?): Restriction? {
            val envelopes = if (platform == "小宇宙" && json != null) listOfNotNull(
                json.optJSONObject("error"), json, json.optJSONObject("data")?.optJSONObject("error"),
                json.optJSONObject("data"),
            ) else emptyList()
            // Match auth's code aliases, retaining only short codes rather than platform response text.
            val codes = envelopes.flatMap { value ->
                listOf("errorCode", "error_code", "error_no", "code").mapNotNull { field ->
                    value.opt(field)?.toString()?.takeIf {
                        it != "0" && it.matches(Regex("[0-9]{1,5}|[A-Za-z][A-Za-z_.-]{0,31}"))
                    }
                }
            }
            val captchaCode = codes.firstOrNull { it in setOf("1003", "1037") }
            val rateLimited = envelopes.any { value ->
                listOf("message", "msg", "toast", "reason", "errorMessage", "error_message").any { field ->
                    val text = value.optString(field)
                    listOf("频繁", "请求过多", "次数过多", "次数已达", "次数达到", "too many", "rate limit")
                        .any { text.contains(it, true) }
                }
            }
            val bilibiliCode = if (platform == "B 站") json?.optInt("code")?.let(::bilibiliRestriction)?.businessCode else null
            val reason = when {
                status == 429 || rateLimited -> PlatformRestrictionReason.RATE_LIMITED
                status == 403 || status == 418 -> PlatformRestrictionReason.RESTRICTED
                status == 412 || captchaCode != null -> PlatformRestrictionReason.CAPTCHA
                bilibiliCode != null -> PlatformRestrictionReason.RESTRICTED
                else -> return null
            }
            return Restriction(status.takeIf { it !in 200..299 }, reason, captchaCode ?: codes.firstOrNull() ?: bilibiliCode)
        }
    }
}

internal fun OkHttpClient.withPlatformRequestPolicy(): OkHttpClient =
    if (interceptors.any { it is PlatformRequestPolicy }) this else newBuilder()
        .retryOnConnectionFailure(false).addInterceptor(PlatformRequestPolicy.shared).build()
