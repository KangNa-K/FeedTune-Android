package cc.feedtune.android.updates

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class UpdateClient internal constructor(private val context: Context, private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followSslRedirects(false).build()) {

    suspend fun check(source: String): UpdateManifest = fetch(secureUpdateUrl(source), "application/json") { response, call ->
        val body = response.body ?: error("更新服务器返回空内容")
        require(body.contentLength() <= 128 * 1024) { "更新信息过大" }
        val bytes = body.byteStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                if (call.isCanceled()) throw IOException("请求已取消")
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 128 * 1024) { "更新信息过大" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        UpdateManifest.parse(bytes.toString(Charsets.UTF_8))
    }

    fun cachedFile(manifest: UpdateManifest): File = File(
        File(context.cacheDir, "updates").apply { mkdirs() },
        "FeedTune-${manifest.versionCode}-${manifest.sha256.take(16)}.apk",
    )

    suspend fun download(manifest: UpdateManifest, progress: (Long) -> Unit): File {
        // Also validate restored metadata, so download cannot bypass manifest validation.
        UpdateManifest.parse(manifest.toJson())
        val target = cachedFile(manifest)
        if (target.isFile) {
            val valid = withContext(Dispatchers.IO) { runCatching { verify(target, manifest) }.isSuccess }
            if (valid) return target
            target.delete()
        }
        return fetch(manifest.apkUrl, "application/octet-stream") { response, call ->
            val part = File(target.parentFile, "${target.name}.part.apk")
            try {
                val body = response.body ?: error("安装包内容为空")
                require(body.contentLength() == -1L || body.contentLength() == manifest.size) { "安装包大小与更新信息不符" }
                var total = 0L
                var lastPercent = -1L
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (call.isCanceled()) throw IOException("下载已取消")
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= manifest.size) { "安装包超出预期大小" }
                            output.write(buffer, 0, count)
                            val percent = total * 100 / manifest.size
                            if (percent != lastPercent) { lastPercent = percent; progress(total) }
                        }
                    }
                }
                require(!call.isCanceled()) { "下载已取消" }
                verify(part, manifest)
                require(!call.isCanceled()) { "下载已取消" }
                check(part.renameTo(target)) { "无法保存安装包，请检查存储空间" }
                // Retain only the current verified package.
                target.parentFile?.listFiles()?.filter { it != target }?.forEach { it.delete() }
                target
            } finally { part.delete() }
        }
    }

    suspend fun verifiedApk(manifest: UpdateManifest): File = withContext(Dispatchers.IO) {
        cachedFile(manifest).also { verify(it, manifest) }
    }

    internal fun verify(file: File, manifest: UpdateManifest) {
        require(file.isFile && file.length() == manifest.size) { "安装包不完整，请重新下载" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) }.equals(manifest.sha256, true)) {
            "安装包校验失败，请重新下载"
        }
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: error("下载的文件不是有效安装包")
        @Suppress("DEPRECATION")
        val installed = manager.getPackageInfo(context.packageName, flags)
        validateUpdatePackage(archive, installed, manifest, Build.VERSION.SDK_INT)
    }

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun permissionIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun install(file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").apply {
            clipData = ClipData.newRawUri("FeedTune 更新", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    /** The cancellation hook remains active through streaming, and interrupts OkHttp's socket reads. */
    private suspend fun <T> fetch(url: String, accept: String, read: (Response, Call) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(secureUpdateUrl(url))
                .header("Accept", accept).header("Cache-Control", "no-cache")
                .header("User-Agent", "FeedTune-Android-Updater").build()
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            secureUpdateUrl(it.request.url.toString())
                            check(it.isSuccessful) { "更新服务器返回 HTTP ${it.code}" }
                            read(it, call)
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            })
        }
}

@Suppress("DEPRECATION")
internal fun validateUpdatePackage(archive: PackageInfo, installed: PackageInfo, manifest: UpdateManifest, sdk: Int) {
    fun code(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    fun signers(info: PackageInfo): Set<String> = if (Build.VERSION.SDK_INT >= 28)
        info.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
    else info.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
    require(archive.packageName == installed.packageName) { "安装包不属于 FeedTune" }
    require(code(archive) == manifest.versionCode && code(archive) > code(installed) && archive.versionName == manifest.versionName) {
        "安装包版本与更新信息不符，或版本未高于当前版本"
    }
    require(manifest.minSdk <= sdk && (archive.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) <= sdk) { "新版暂不支持当前 Android 系统" }
    val current = signers(installed)
    require(current.isNotEmpty() && current == signers(archive)) { "安装包签名与当前应用不一致，无法覆盖更新" }
}
