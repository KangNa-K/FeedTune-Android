package cc.feedtune.android.transfer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import cc.feedtune.android.backup.BackupExportSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

enum class BackupArtworkProblem { INVALID_URL, NETWORK, HTTP_STATUS, FILE_TOO_LARGE, TOTAL_TOO_LARGE, INVALID_IMAGE, STORAGE }

/** Safe to display: never includes a source URL, query, underlying HTTP exception or account data. */
class BackupArtworkException(val problem: BackupArtworkProblem, val statusCode: Int? = null) : IOException(when (problem) {
    BackupArtworkProblem.INVALID_URL -> "封面地址无效：仅支持不含账号密码的 HTTP(S) 地址，请修改封面后重试。"
    BackupArtworkProblem.NETWORK -> "下载备份封面失败，请检查网络后重试；本次封面收集未完成。"
    BackupArtworkProblem.HTTP_STATUS -> "封面服务器返回 HTTP $statusCode，请检查封面是否仍可公开访问后重试。"
    BackupArtworkProblem.FILE_TOO_LARGE -> "单张备份封面超过 8 MiB，请更换较小的图片后重试。"
    BackupArtworkProblem.TOTAL_TOO_LARGE -> "本次备份的远程封面合计超过 64 MiB，请减少或缩小封面后重试。"
    BackupArtworkProblem.INVALID_IMAGE -> "远程封面不是可读取的图片，或图片尺寸过大，请更换封面后重试。"
    BackupArtworkProblem.STORAGE -> "无法暂存备份封面，请检查应用存储空间后重试。"
})

/**
 * Snapshot-only preparation. Call from the export coordinator AFTER creating its private staging root,
 * BEFORE BackupExporter.writeDirectory, and retain staging until the exporter has copied the images:
 * val prepared = BackupArtworkCollector().prepare(snapshot, staging)
 *
 * Downloads custom feed covers and effective playlist covers only; publisher feed covers stay remote.
 * Returned local paths belong to a unique child of stagingRoot. Caller removes staging on success;
 * this collector removes its own child on failure/cancellation, never the caller's other files.
 * This does not perform or claim iOS application restore acceptance.
 */
class BackupArtworkCollector internal constructor(
    baseClient: OkHttpClient,
    private val maxFileBytes: Long,
    private val maxTotalBytes: Long,
) {
    constructor() : this(OkHttpClient(), MAX_FILE_BYTES, MAX_TOTAL_BYTES)

    init {
        require(maxFileBytes in 1..MAX_FILE_BYTES && maxTotalBytes in 1..MAX_TOTAL_BYTES)
    }

    // Even an injected/test client cannot attach app cookies, auth challenges, headers or interceptors.
    private val client = baseClient.newBuilder().apply {
        interceptors().clear()
        networkInterceptors().clear()
    }.cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .cache(null).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()

    suspend fun prepare(snapshot: BackupExportSnapshot, stagingRoot: File): BackupExportSnapshot {
        var owned: File? = null
        var completed = false
        try {
            val prepared = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val urls = linkedMapOf<String, HttpUrl>()
                fun collect(raw: String?) { remote(raw)?.let { urls[it.toString()] = it } }
                val localListIds = snapshot.features.playlists.map { it.id }.toSet()
                snapshot.library.feeds.forEach { collect(it.customArtworkUrl) }
                // Match BackupExporter's local-list precedence; obsolete imported covers need no request.
                snapshot.library.playlists.filterNot { it.id in localListIds }.forEach { collect(it.artworkUrl) }
                snapshot.features.playlists.forEach { collect(it.artworkUrl) }
                if (urls.isEmpty()) return@withContext snapshot

                val root = checkedStaging(stagingRoot)
                val directory = Files.createTempDirectory(root, "artwork-").toFile().also { owned = it }
                val files = linkedMapOf<String, String>()
                var total = 0L
                for ((index, item) in urls.entries.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (total >= maxTotalBytes) throw BackupArtworkException(BackupArtworkProblem.TOTAL_TOO_LARGE)
                    val partial = File(directory, "$index.part")
                    val size = download(item.value, partial, maxTotalBytes - total)
                    currentCoroutineContext().ensureActive()
                    val extension = imageExtension(partial)
                    currentCoroutineContext().ensureActive()
                    val image = File(directory, "$index.$extension")
                    if (!partial.renameTo(image)) throw BackupArtworkException(BackupArtworkProblem.STORAGE)
                    files[item.key] = image.absolutePath
                    total += size
                }
                fun local(raw: String?): String? = remote(raw)?.let { files.getValue(it.toString()) } ?: raw
                val library = snapshot.library.copy(
                    feeds = snapshot.library.feeds.map { feed ->
                        val path = local(feed.customArtworkUrl)
                        if (path == feed.customArtworkUrl) feed else feed.copy(customArtworkUrl = path,
                            artworkUrl = if (feed.artworkUrl == feed.customArtworkUrl) path else feed.artworkUrl)
                    },
                    playlists = snapshot.library.playlists.map { list ->
                        if (list.id in localListIds) list else list.copy(artworkUrl = local(list.artworkUrl))
                    },
                )
                val features = snapshot.features.copy(playlists = snapshot.features.playlists.map { it.copy(artworkUrl = local(it.artworkUrl)) })
                currentCoroutineContext().ensureActive()
                snapshot.copy(library = library, features = features)
            }
            currentCoroutineContext().ensureActive()
            completed = true
            return prepared
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: BackupArtworkException) { throw error }
        catch (_: IOException) { throw BackupArtworkException(BackupArtworkProblem.STORAGE) }
        catch (_: SecurityException) { throw BackupArtworkException(BackupArtworkProblem.STORAGE) }
        finally { if (!completed) withContext(NonCancellable + Dispatchers.IO) { owned?.deleteRecursively() } }
    }

    private fun remote(raw: String?): HttpUrl? {
        if (raw.isNullOrBlank() || raw.startsWith('/') || raw.startsWith("file:", ignoreCase = true)) return null
        return checkedUrl(raw)
    }

    private fun checkedUrl(raw: String): HttpUrl = raw.toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
    } ?: throw BackupArtworkException(BackupArtworkProblem.INVALID_URL)

    private fun checkedStaging(root: File): Path {
        val path = root.absoluteFile.toPath().normalize()
        var ancestor: Path? = path
        while (ancestor != null) {
            if (Files.isSymbolicLink(ancestor)) throw BackupArtworkException(BackupArtworkProblem.STORAGE)
            ancestor = ancestor.parent
        }
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw BackupArtworkException(BackupArtworkProblem.STORAGE)
        return path
    }

    private sealed interface Download {
        data class Redirect(val url: HttpUrl) : Download
        data class Complete(val bytes: Long) : Download
    }

    private suspend fun download(initial: HttpUrl, target: File, remaining: Long): Long {
        var url = initial
        val visited = mutableSetOf<String>()
        repeat(6) {
            currentCoroutineContext().ensureActive()
            if (!visited.add(url.toString())) throw BackupArtworkException(BackupArtworkProblem.NETWORK)
            when (val result = request(url, target, remaining)) {
                is Download.Complete -> return result.bytes
                is Download.Redirect -> url = result.url
            }
        }
        throw BackupArtworkException(BackupArtworkProblem.NETWORK)
    }

    /** Keep Call.cancel attached until the entire body has been consumed, not just response headers. */
    private suspend fun request(url: HttpUrl, target: File, remaining: Long): Download = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).header("Accept", "image/*").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(BackupArtworkException(BackupArtworkProblem.NETWORK)))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!continuation.isActive) throw CancellationException()
                        if (it.code in setOf(301, 302, 303, 307, 308)) {
                            val redirect = it.header("Location")?.let(url::resolve)
                                ?: throw BackupArtworkException(BackupArtworkProblem.INVALID_URL)
                            val checked = checkedUrl(redirect.toString())
                            if (url.isHttps && !checked.isHttps) throw BackupArtworkException(BackupArtworkProblem.INVALID_URL)
                            Download.Redirect(checked)
                        } else {
                            if (!it.isSuccessful) throw BackupArtworkException(BackupArtworkProblem.HTTP_STATUS, it.code)
                            val body = it.body ?: throw BackupArtworkException(BackupArtworkProblem.INVALID_IMAGE)
                            val declared = body.contentLength()
                            if (declared > maxFileBytes) throw BackupArtworkException(BackupArtworkProblem.FILE_TOO_LARGE)
                            if (declared > remaining) throw BackupArtworkException(BackupArtworkProblem.TOTAL_TOO_LARGE)
                            var bytes = 0L
                            val output = try { target.outputStream() }
                            catch (_: IOException) { throw BackupArtworkException(BackupArtworkProblem.STORAGE) }
                            output.use { sink ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        if (!continuation.isActive) throw CancellationException()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        if (read > maxFileBytes - bytes) throw BackupArtworkException(BackupArtworkProblem.FILE_TOO_LARGE)
                                        if (read > remaining - bytes) throw BackupArtworkException(BackupArtworkProblem.TOTAL_TOO_LARGE)
                                        try { sink.write(buffer, 0, read) }
                                        catch (_: IOException) { throw BackupArtworkException(BackupArtworkProblem.STORAGE) }
                                        bytes += read
                                    }
                                }
                            }
                            if (bytes == 0L || declared >= 0 && declared != bytes) throw BackupArtworkException(BackupArtworkProblem.INVALID_IMAGE)
                            Download.Complete(bytes)
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(Result.success(result))
                } catch (cancelled: CancellationException) {
                    if (continuation.isActive) continuation.cancel(cancelled)
                } catch (error: BackupArtworkException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(BackupArtworkException(BackupArtworkProblem.NETWORK)))
                }
            }
        })
    }

    private fun imageExtension(file: File): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val extension = when (bounds.outMimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heif", "image/heic" -> "heic"
            "image/avif" -> "avif"
            else -> throw BackupArtworkException(BackupArtworkProblem.INVALID_IMAGE)
        }
        if (bounds.outWidth !in 1..16_384 || bounds.outHeight !in 1..16_384 ||
            bounds.outWidth.toLong() * bounds.outHeight > 64_000_000L) throw BackupArtworkException(BackupArtworkProblem.INVALID_IMAGE)
        var sample = 1
        while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565; inScaled = false }
        val bitmap = try { BitmapFactory.decodeFile(file.absolutePath, options) }
        catch (_: RuntimeException) { null }
            ?: throw BackupArtworkException(BackupArtworkProblem.INVALID_IMAGE)
        bitmap.recycle()
        return extension
    }

    companion object {
        const val MAX_FILE_BYTES = 8L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
    }
}
