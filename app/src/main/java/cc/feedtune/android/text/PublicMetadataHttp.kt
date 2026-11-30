package cc.feedtune.android.text

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class MetadataHttpResponse(val code: Int, val body: String)
internal fun interface PublicMetadataTransport {
    suspend fun execute(request: Request): MetadataHttpResponse
}

/** Public metadata requests never inherit platform account cookies. Injectable for contract tests. */
internal class OkHttpPublicMetadataTransport : PublicMetadataTransport {
    private val http = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).build()

    override suspend fun execute(request: Request): MetadataHttpResponse = withContext(Dispatchers.IO) {
        http.newCall(request).await().use { response ->
            val body = response.body ?: throw IOException("来源响应为空")
            if (body.contentLength() > MAX_DOCUMENT_BYTES) throw IOException("来源响应超过 4 MiB")
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer, 0, minOf(buffer.size, MAX_DOCUMENT_BYTES - output.size() + 1))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    if (output.size() > MAX_DOCUMENT_BYTES) throw IOException("来源响应超过 4 MiB")
                }
            }
            MetadataHttpResponse(response.code, output.toString(Charsets.UTF_8.name()))
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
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

internal fun JSONObject.metadataText(key: String): String? {
    val value = opt(key)
    return if (value is String) value.trim().takeIf(String::isNotEmpty)
    else if (value is Number) value.toString()
    else null
}

internal fun JSONObject.metadataObjects(key: String): List<JSONObject> = optJSONArray(key)?.let { array ->
    (0 until array.length()).mapNotNull(array::optJSONObject)
}.orEmpty()
