package cc.feedtune.android.accounts

import cc.feedtune.android.network.PlatformRequestBlockedException
import cc.feedtune.android.network.withPlatformRequestPolicy
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class PlatformContentResponse(val status: Int, val body: ByteArray)
internal fun interface PlatformContentTransport { suspend fun send(request: Request): PlatformContentResponse }

/** Resource requests are cookie-free, bounded, cancellable, and never follow a CDN redirect with credentials. */
internal class OkHttpPlatformContentTransport(
    private val maximumBytes: Int = 4 * 1024 * 1024,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build(),
) : PlatformContentTransport {
    private val http = client.withPlatformRequestPolicy()
    override suspend fun send(request: Request): PlatformContentResponse = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWith(Result.failure(
                    if (e is PlatformRequestBlockedException) e else IOException("无法读取平台内容，请检查网络后重试。")))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val body = it.body ?: throw IOException("平台内容为空。")
                        if (body.contentLength() > maximumBytes) throw IOException("平台内容超过大小限制。")
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        body.byteStream().use { input ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (output.size() + count > maximumBytes) throw IOException("平台内容超过大小限制。")
                                output.write(buffer, 0, count)
                            }
                        }
                        PlatformContentResponse(it.code, output.toByteArray())
                    }
                    if (!continuation.isCancelled) continuation.resumeWith(Result.success(result))
                } catch (_: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWith(Result.failure(IOException("平台内容未能完整读取，请重试。")))
                }
            }
        })
    }
}
