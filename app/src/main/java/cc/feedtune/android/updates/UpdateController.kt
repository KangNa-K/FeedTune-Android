package cc.feedtune.android.updates

import android.content.Context
import android.os.Build
import cc.feedtune.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class UpdateState(
    val autoCheck: Boolean = true,
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val preparing: Boolean = false,
    val bytes: Long = 0,
    val manifest: UpdateManifest? = null,
    val readyApk: File? = null,
    val dialogVisible: Boolean = false,
    val lastChecked: Long = 0,
    val message: String? = null,
) {
    val busy: Boolean get() = checking || downloading || preparing
}

class UpdateController internal constructor(context: Context, private val scope: CoroutineScope,
    val client: UpdateClient = UpdateClient(context.applicationContext)) {
    private val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    init {
        // Retire legacy overrides, including empty addresses saved before the public release.
        if (prefs.contains("source")) {
            val changed = prefs.getString("source", null) != BuildConfig.UPDATE_MANIFEST_URL
            val editor = prefs.edit().remove("source")
            if (changed) editor.remove("manifest").remove("last_checked").remove("last_attempt").remove("dismissed_version")
            editor.apply()
        }
    }
    private val restored = runCatching { UpdateManifest.parse(prefs.getString("manifest", "").orEmpty()) }
        .getOrNull()?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
    private val mutable = MutableStateFlow(UpdateState(
        autoCheck = prefs.getBoolean("auto_check", true), lastChecked = prefs.getLong("last_checked", 0),
        manifest = restored, readyApk = restored?.let { client.cachedFile(it).takeIf(File::isFile) },
    ))
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var foreground = false
    private var pendingInstall = false

    fun setAutoCheck(enabled: Boolean) {
        prefs.edit().putBoolean("auto_check", enabled).apply()
        mutable.update { it.copy(autoCheck = enabled) }
    }

    fun check(manual: Boolean = true) {
        val previous = state.value
        if (previous.busy) return
        val now = System.currentTimeMillis()
        if (!manual && (!previous.autoCheck || now >= previous.lastChecked && now - previous.lastChecked < CHECK_INTERVAL)) return
        mutable.update { it.copy(checking = true, message = null) }
        job = scope.launch {
            try {
                val manifest = client.check(BuildConfig.UPDATE_MANIFEST_URL)
                val checked = System.currentTimeMillis()
                prefs.edit().putLong("last_checked", checked).apply()
                when {
                    manifest.versionCode <= BuildConfig.VERSION_CODE -> {
                        prefs.edit().remove("manifest").apply()
                        mutable.update { it.copy(manifest = null, readyApk = null, dialogVisible = false, lastChecked = checked,
                            message = if (manual) "已是最新版本" else null) }
                    }
                    manifest.minSdk > Build.VERSION.SDK_INT -> {
                        prefs.edit().remove("manifest").apply()
                        mutable.update { it.copy(manifest = null, readyApk = null, dialogVisible = false, lastChecked = checked,
                            message = if (manual) "新版需要 Android API ${manifest.minSdk} 或更高版本" else null) }
                    }
                    else -> {
                        prefs.edit().putString("manifest", manifest.toJson()).apply()
                        mutable.update { it.copy(manifest = manifest, readyApk = client.cachedFile(manifest).takeIf(File::isFile),
                            lastChecked = checked, dialogVisible = manual || prefs.getLong("dismissed_version", 0) != manifest.versionCode) }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                // Failed background requests are quiet and throttled, including repeated Activity resumes.
                if (!manual) prefs.edit().putLong("last_attempt", now).apply()
                mutable.update { it.copy(message = if (manual) "检查失败：${error.message ?: "请检查网络后重试"}" else it.message) }
            } finally { mutable.update { it.copy(checking = false) } }
        }
    }

    fun onForeground() {
        foreground = true
        if (pendingInstall) { install(); return }
        val lastAttempt = prefs.getLong("last_attempt", 0)
        val now = System.currentTimeMillis()
        if (now < lastAttempt || now - lastAttempt >= 15 * 60 * 1000) check(manual = false)
    }

    fun onBackground() { foreground = false }

    fun showDetails() { if (state.value.manifest != null) mutable.update { it.copy(dialogVisible = true) } }

    fun dismiss() {
        state.value.manifest?.let { prefs.edit().putLong("dismissed_version", it.versionCode).apply() }
        mutable.update { it.copy(dialogVisible = false) }
    }

    fun download() {
        val manifest = state.value.manifest ?: return
        if (state.value.busy) return
        mutable.update { it.copy(downloading = true, bytes = 0, message = null) }
        job = scope.launch {
            try {
                val file = client.download(manifest) { bytes -> mutable.update { it.copy(bytes = bytes) } }
                mutable.update { it.copy(readyApk = file, bytes = manifest.size, message = "下载完成，可以安装更新") }
            } catch (cancelled: CancellationException) {
                mutable.update { it.copy(message = "下载已取消") }; throw cancelled
            } catch (error: Exception) {
                mutable.update { it.copy(readyApk = null, message = "下载失败：${error.message ?: "请重试"}") }
            } finally { mutable.update { it.copy(downloading = false) } }
        }
    }

    fun cancelDownload() { if (state.value.downloading) job?.cancel() }

    fun install() {
        val manifest = state.value.manifest ?: return
        if (state.value.busy) return
        // Activity results can arrive before ON_RESUME, especially after process recreation.
        if (!foreground) { pendingInstall = true; return }
        pendingInstall = false
        mutable.update { it.copy(preparing = true, message = null) }
        job = scope.launch {
            try {
                val apk = client.verifiedApk(manifest)
                if (!foreground) {
                    pendingInstall = true
                    mutable.update { it.copy(message = "请返回应用后继续安装") }
                    return@launch
                }
                check(client.canInstall()) { "请先允许 FeedTune 安装应用" }
                client.install(apk)
                mutable.update { it.copy(message = "请在系统界面确认安装") }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                mutable.update { it.copy(readyApk = null, message = "安装未开始：${error.message ?: "请重新下载后重试"}") }
            } finally { mutable.update { it.copy(preparing = false) } }
        }
    }

    fun permissionFailed() {
        pendingInstall = false
        mutable.update { it.copy(message = "未获得安装权限，可以稍后重试") }
    }

    companion object { const val CHECK_INTERVAL = 24L * 60 * 60 * 1000 }
}
