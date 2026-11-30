package cc.feedtune.android.text

import cc.feedtune.android.data.FeedIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit

class DocumentResourceException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal data class PublisherResource(val content: String, val contentType: String?, val finalUrl: String)
internal fun interface PublisherDocumentFetcher {
    suspend fun fetch(url: String): PublisherResource
}

internal class OkHttpPublisherDocumentFetcher(client: OkHttpClient = OkHttpClient()) : PublisherDocumentFetcher {
    private val http = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            try {
                FeedIdentity.checkedUrl(chain.request().url.toString())
            } catch (exception: IllegalArgumentException) {
                throw DocumentResourceException("字幕或章节的重定向地址无效，不允许非 HTTP 地址或内嵌凭据", exception)
            }
            chain.proceed(chain.request())
        }.build()

    override suspend fun fetch(url: String): PublisherResource = withContext(Dispatchers.IO) {
        val checked = try {
            FeedIdentity.checkedUrl(url).newBuilder().fragment(null).build()
        } catch (exception: IllegalArgumentException) {
            throw DocumentResourceException("字幕或章节地址无效，请更新订阅资源地址（仅允许无内嵌凭据的 HTTP/HTTPS）", exception)
        }
        val request = Request.Builder().url(checked)
            .header("User-Agent", "FeedTune-Android/1")
            .header("Accept", "text/vtt, application/x-subrip, application/ttml+xml, text/lrc, application/json, text/plain;q=0.8, */*;q=0.1")
            .build()
        try {
            http.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    val action = when (response.code) {
                        401, 403 -> "发布方拒绝访问，请检查资源权限或刷新订阅"
                        404, 410 -> "资源已失效，请刷新订阅或导入本地文件"
                        429 -> "请求过于频繁，请稍后重试"
                        else -> "请检查网络或稍后重试"
                    }
                    throw DocumentResourceException("字幕或章节请求失败（HTTP ${response.code}）：$action")
                }
                FeedIdentity.checkedUrl(response.request.url.toString())
                val body = response.body ?: throw DocumentResourceException("字幕或章节响应为空，请检查资源地址")
                if (body.contentLength() > MAX_DOCUMENT_BYTES) throw DocumentResourceException("字幕或章节超过 4 MiB，请下载后拆分导入")
                val buffer = ByteArray(8192)
                val bytes = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer, 0, minOf(buffer.size, MAX_DOCUMENT_BYTES - bytes.size() + 1))
                        if (read < 0) break
                        bytes.write(buffer, 0, read)
                        if (bytes.size() > MAX_DOCUMENT_BYTES) throw DocumentResourceException("字幕或章节解压后超过 4 MiB，请拆分导入")
                    }
                }
                if (bytes.size() == 0) throw DocumentResourceException("字幕或章节响应为空，请检查资源地址")
                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val content = try {
                    charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                } catch (exception: Exception) {
                    throw DocumentResourceException("字幕或章节编码无效，请使用 UTF-8 文件或检查服务器 Content-Type", exception)
                }
                PublisherResource(content, body.contentType()?.toString(), response.request.url.toString())
            }
        } catch (exception: DocumentResourceException) {
            throw exception
        } catch (exception: IOException) {
            throw DocumentResourceException("无法下载字幕或章节，请检查网络后重试", exception)
        }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWith(Result.failure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }
}
