package cc.feedtune.android.data

import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.network.withPlatformRequestPolicy
import cc.feedtune.android.text.DocumentResourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal data class XiaoyuzhouEpisodeNotes(val description: String, val durationMs: Long)

/** Public show notes only; comments and account-only transcripts are deliberately not consulted. */
internal class XiaoyuzhouEpisodeClient(
    private val transport: PlatformHttpTransport = OkHttpPlatformHttpTransport(OkHttpClient()),
) {
    suspend fun notes(episodeId: String): XiaoyuzhouEpisodeNotes {
        currentCoroutineContext().ensureActive()
        if (!XiaoyuzhouIdentity.isId(episodeId)) {
            throw DocumentResourceException("小宇宙单集 ID 无效")
        }
        val response = transport.get(
            "https://www.xiaoyuzhoufm.com/episode/$episodeId",
            mapOf("Accept" to "text/html"),
        )
        currentCoroutineContext().ensureActive()
        checkEpisodeUrl(response.finalUrl, episodeId)
        if (response.code !in 200..299) {
            throw DocumentResourceException("小宇宙公开简介请求失败（HTTP ${response.code}）")
        }
        if (response.body.size > MAX_RESPONSE_BYTES) {
            throw DocumentResourceException("小宇宙单集页面超过 4 MiB")
        }
        val html = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(response.body)).toString()
        } catch (error: CharacterCodingException) {
            throw DocumentResourceException("小宇宙单集页面编码无效", error)
        }
        val data = NEXT_DATA.find(html)?.groupValues?.get(1)
            ?: throw DocumentResourceException("小宇宙单集页面缺少公开数据")
        val episode = try {
            JSONObject(data).optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("episode")
                ?: throw DocumentResourceException("小宇宙单集没有公开数据")
        } catch (error: JSONException) {
            throw DocumentResourceException("小宇宙单集页面数据格式无效", error)
        }
        if (episode.opt("eid") != episodeId) {
            throw DocumentResourceException("小宇宙单集页面与请求的单集不匹配")
        }
        val rawDescription = (episode.opt("shownotes") as? String)?.takeIf(String::isNotBlank)
            ?: (episode.opt("description") as? String)
            ?: throw DocumentResourceException("小宇宙单集缺少公开简介")
        val seconds = episode.optDouble("duration", 0.0)
        val durationMs = if (seconds.isFinite() && seconds > 0 && seconds < Long.MAX_VALUE.toDouble() / 1000) {
            (seconds * 1000).toLong()
        } else 0L
        val description = FeedText.clean(rawDescription)
        currentCoroutineContext().ensureActive()
        return XiaoyuzhouEpisodeNotes(description, durationMs)
    }

    // The resolver's transport implementation is file-private. Keep this bounded adapter local
    // rather than widening its visibility or changing the shared transport contract.
    private class OkHttpPlatformHttpTransport(private val client: OkHttpClient) : PlatformHttpTransport {
        override suspend fun get(url: String, headers: Map<String, String>): PlatformHttpResponse {
            val episodeId = XiaoyuzhouIdentity.pageId(url, "episode")
                ?: throw DocumentResourceException("小宇宙单集地址无效")
            checkEpisodeUrl(url, episodeId)
            val request = Request.Builder().url(url).get().apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.build()
            val http = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
                .followSslRedirects(false)
                .addNetworkInterceptor { chain ->
                    // Reject a bad redirect before contacting it, as well as checking finalUrl.
                    checkEpisodeUrl(chain.request().url.toString(), episodeId)
                    chain.proceed(chain.request())
                }.build().withPlatformRequestPolicy()
            return suspendCancellableCoroutine { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!continuation.isCancelled) continuation.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // Buffer on OkHttp's callback thread while cancellation still owns the call.
                        val result = try {
                            response.use {
                                continuation.context.ensureActive()
                                checkEpisodeUrl(it.request.url.toString(), episodeId)
                                if (!it.isSuccessful) {
                                    throw DocumentResourceException("小宇宙公开简介请求失败（HTTP ${it.code}）")
                                }
                                val body = it.body ?: throw DocumentResourceException("小宇宙单集页面为空")
                                if (body.contentLength() > MAX_RESPONSE_BYTES) {
                                    throw DocumentResourceException("小宇宙单集页面超过 4 MiB")
                                }
                                val output = ByteArrayOutputStream()
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        continuation.context.ensureActive()
                                        val read = input.read(buffer, 0, minOf(buffer.size, MAX_RESPONSE_BYTES - output.size() + 1))
                                        if (read < 0) break
                                        if (output.size() + read > MAX_RESPONSE_BYTES) {
                                            throw DocumentResourceException("小宇宙单集页面超过 4 MiB")
                                        }
                                        output.write(buffer, 0, read)
                                    }
                                }
                                Result.success(PlatformHttpResponse(it.code, it.request.url.toString(), output.toByteArray()))
                            }
                        } catch (cancelled: CancellationException) {
                            Result.failure(cancelled)
                        } catch (error: IOException) {
                            Result.failure(error)
                        }
                        continuation.resumeWith(result)
                    }
                })
            }
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        val NEXT_DATA = Regex(
            """<script\b(?=[^>]*\sid\s*=\s*["']__NEXT_DATA__["'])[^>]*>(.*?)</script\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        fun checkEpisodeUrl(raw: String, episodeId: String) {
            val url = XiaoyuzhouIdentity.httpUrl(raw)
            if (url == null || !url.isHttps || url.host !in XIAOYUZHOU_HOSTS || url.port != 443 ||
                url.encodedPath !in setOf("/episode/$episodeId", "/episode/$episodeId/")) {
                throw DocumentResourceException("小宇宙单集重定向地址与请求不匹配")
            }
        }
    }
}
