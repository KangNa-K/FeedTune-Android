package cc.feedtune.android.accounts

import cc.feedtune.android.network.PlatformRequestBlockedException
import cc.feedtune.android.network.PlatformRestrictionReason
import cc.feedtune.android.network.withPlatformRequestPolicy
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class AccountResponse(val status: Int, val headers: Headers, val json: JSONObject)
internal fun interface AccountTransport {
    suspend fun send(request: Request): AccountResponse
    fun clearWebAuthCookies() {}
}

/**
 * The web authentication page uses credentialed CORS requests. Keep the
 * resulting session cookies in memory so the SMS request and the following
 * SMS login share the same server session, while never forwarding them to the
 * app API or persisting them with the account tokens.
 */
internal class XiaoyuzhouAuthCookieJar(
    private val authHost: String = "web-api.xiaoyuzhoufm.com",
) {
    private val cookies = mutableListOf<Cookie>()

    fun request(request: Request): Request {
        if (request.url.host != authHost) return request
        val values = synchronized(this) {
            removeExpired()
            cookies.filter { it.matches(request.url) }
        }
        if (values.isEmpty()) return request
        return request.newBuilder().removeHeader("Cookie")
            .header("Cookie", values.joinToString("; ") { "${it.name}=${it.value}" }).build()
    }

    fun save(url: HttpUrl, headers: Headers) {
        if (url.host != authHost) return
        synchronized(this) {
            for (raw in headers.values("Set-Cookie")) {
                val cookie = Cookie.parse(url, raw) ?: continue
                cookies.removeAll { existing ->
                    existing.name == cookie.name && existing.domain == cookie.domain && existing.path == cookie.path
                }
                if (cookie.expiresAt > System.currentTimeMillis()) cookies += cookie
            }
            removeExpired()
        }
    }

    fun clear() = synchronized(this) { cookies.clear() }

    private fun removeExpired() {
        val now = System.currentTimeMillis()
        cookies.removeAll { it.expiresAt <= now }
    }
}

internal class OkHttpAccountTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES).build(),
    private val authCookies: XiaoyuzhouAuthCookieJar = XiaoyuzhouAuthCookieJar(),
) : AccountTransport {
    private val http = client.withPlatformRequestPolicy()
    override fun clearWebAuthCookies() = authCookies.clear()

    override suspend fun send(request: Request): AccountResponse = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(authCookies.request(request))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val error = if (e is PlatformRequestBlockedException && request.url.host.endsWith(".xiaoyuzhoufm.com")) {
                    val kind = when (e.reason) {
                        PlatformRestrictionReason.RESTRICTED -> XiaoyuzhouFailure.RESTRICTED
                        PlatformRestrictionReason.CAPTCHA -> XiaoyuzhouFailure.CAPTCHA
                        PlatformRestrictionReason.RATE_LIMITED -> XiaoyuzhouFailure.RATE_LIMITED
                    }
                    XiaoyuzhouAccountException(kind, e.message.orEmpty(), e.retryAfterSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        .apply { initCause(e) }
                } else if (e is PlatformRequestBlockedException) e else IOException("无法连接平台，请检查网络后重试。")
                if (!continuation.isCancelled) continuation.resumeWith(Result.failure(error))
            }
            override fun onResponse(call: Call, response: Response) {
                // Consume the body on OkHttp's worker, keeping cancellation attached until it is closed.
                try {
                    authCookies.save(response.request.url, response.headers)
                    val result = parse(response)
                    if (!continuation.isCancelled) continuation.resumeWith(Result.success(result))
                } catch (_: Exception) {
                    if (!continuation.isCancelled) continuation.resumeWith(Result.failure(IOException("平台响应未能完整读取（HTTP ${response.code}），请重试。")))
                }
            }
        })
    }

    private fun parse(response: Response): AccountResponse = response.use {
            val body = it.body ?: throw IOException("平台返回的数据为空，请重试。")
            if (body.contentLength() > 4 * 1024 * 1024) throw IOException("平台返回的数据过大。")
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val input = body.byteStream()
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > 4 * 1024 * 1024) throw IOException("平台返回的数据过大。")
                output.write(buffer, 0, read)
            }
            val bytes = output.toByteArray()
            val json = try { JSONObject(bytes.toString(Charsets.UTF_8).ifBlank { "{}" }) }
                catch (_: Exception) {
                    if (!it.isSuccessful) JSONObject() else throw IOException("平台返回的数据无效（HTTP ${it.code}）。")
                }
            AccountResponse(it.code, it.headers, json)
    }
}
