package cc.feedtune.android.settings

import android.content.Context
import android.os.Build
import cc.feedtune.android.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DiagnosticsStore(context: Context, private val settings: SettingsRepository) {
    private val directory = File(context.filesDir, "diagnostics")
    @Synchronized fun event(kind: String, detail: String = "") {
        if (settings.settings.value.diagnosticsUntil < System.currentTimeMillis() && kind != "problem") return
        directory.mkdirs()
        val file = File(directory, "events.log")
        if (file.length() > 512 * 1024) { File(directory, "previous.log").delete(); file.renameTo(File(directory, "previous.log")) }
        // Callers supply event codes and opaque IDs, never network addresses or credentials.
        file.appendText("${Instant.now()} ${kind.take(48)} ${detail.replace(Regex("[\\r\\n]"), " ").take(300)}\n")
    }
    fun markProblem() {
        val now = System.currentTimeMillis()
        settings.update { it.copy(lastProblemAt = now) }
        event("problem", "user-mark")
    }
    fun summary(): String = buildString {
        appendLine("FeedTune Android ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
        val s = settings.settings.value
        appendLine("播放页：Material；衔接：${s.transition}；音量均衡：${s.normalizeVolume}")
        appendLine("问题标记：${s.lastProblemAt.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: "无"}")
        appendLine("详细日志：${if (s.diagnosticsUntil > System.currentTimeMillis()) "已开启（到期自动停止）" else "已关闭"}")
        appendLine("日志大小：${directory.listFiles()?.sumOf { it.length() } ?: 0} 字节")
    }
    suspend fun export(description: String): ByteArray = withContext(Dispatchers.IO) {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            zip.putNextEntry(ZipEntry("report.txt")); zip.write((summary() + "\n问题描述：\n" + description.take(8000)).toByteArray()); zip.closeEntry()
            synchronized(this@DiagnosticsStore) {
                directory.listFiles()?.filter { it.name.endsWith(".log") }?.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.name)); file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
            }
        }
        buffer.toByteArray()
    }
    suspend fun clear() = withContext(Dispatchers.IO) { synchronized(this@DiagnosticsStore) { directory.listFiles()?.forEach(File::delete) }; Unit }
}
