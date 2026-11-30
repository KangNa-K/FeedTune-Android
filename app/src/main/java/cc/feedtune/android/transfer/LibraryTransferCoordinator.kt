package cc.feedtune.android.transfer

import android.content.Context
import android.net.Uri
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.backup.PreparedBackup
import cc.feedtune.android.core.LibraryTransferActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.TransferPreview
import cc.feedtune.android.core.TransferState
import cc.feedtune.android.data.RoomLibraryRepository
import cc.feedtune.android.data.FeedParseException
import cc.feedtune.android.data.PlatformFeedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Staging belongs to the application, so rotating an Activity never repeats or interrupts an import. */
class LibraryTransferCoordinator(
    context: Context,
    private val repository: RoomLibraryRepository,
    private val scope: CoroutineScope,
) : LibraryTransferActions {
    private val app = context.applicationContext
    private val cacheRoot = File(app.cacheDir, "library_transfers")
    private val assetRoot = File(app.filesDir, "restored_resources")
    private val mutableState = MutableStateFlow(TransferState())
    override val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var pending: Pending? = null
    @Volatile private var committing = false
    private var cancellationReport = "已取消；资料库未更改。"

    private sealed interface Pending {
        data class Opml(val document: OpmlDocument, val mode: PlaybackMode) : Pending
        data class Backup(val backup: PreparedBackup, val staging: File) : Pending
    }

    override fun prepareOpml(uri: String, mode: PlaybackMode) = start("正在读取 OPML…") {
        discardPending()
        val document = runInterruptible(Dispatchers.IO) {
            app.contentResolver.openInputStream(Uri.parse(uri))?.use { OpmlParser().parse(it) }
                ?: throw IOException("无法读取所选文件")
        }
        pending = Pending.Opml(document, mode)
        val warnings = buildList {
            if (document.duplicateCount > 0) add("文件内 ${document.duplicateCount} 个重复订阅已合并。")
            if (document.invalidCount > 0) add("${document.invalidCount} 个无效订阅地址将跳过。")
            add("将同时获取最多 4 个订阅，已有订阅保留；失败的订阅会单独汇报。")
        }
        mutableState.value = TransferState(preview = TransferPreview(
            "导入 OPML · ${mode.label}", document.urls.size, warnings = warnings,
        ))
    }

    override fun prepareBackup(uri: String, directory: Boolean) = start("正在校验备份及资源…") {
        discardPending()
        repository.removeUnusedBackupAssets(assetRoot.listFiles()?.toList().orEmpty())
        val staging = runInterruptible(Dispatchers.IO) {
            cacheRoot.mkdirs()
            // The coordinator has a single job. Anything here predates this selection/process.
            cacheRoot.listFiles()?.forEach { it.deleteRecursively() }
            File(cacheRoot, UUID.randomUUID().toString()).also {
                if (!it.mkdirs()) throw IOException("无法创建备份暂存目录")
            }.canonicalFile
        }
        var prepared = false
        try {
            val backup = runInterruptible(Dispatchers.IO) {
                if (directory) {
                    BackupTreeCopier(app.contentResolver).copy(Uri.parse(uri), staging)
                    BackupPackageReader.validateDirectory(staging)
                } else {
                    app.contentResolver.openInputStream(Uri.parse(uri))?.use {
                        BackupPackageReader.prepareZip(it, staging)
                    } ?: throw IOException("无法读取所选备份")
                }
            }
            currentCoroutineContext().ensureActive()
            pending = Pending.Backup(backup, staging)
            val content = backup.content
            mutableState.value = TransferState(preview = TransferPreview(
                title = "恢复资料库备份",
                feedCount = content.feeds.size,
                episodeCount = content.episodes.size,
                playlistCount = content.playlists.size,
                offlineCount = content.episodeDownloads.size,
                hasAndroidSettings = content.androidSettingsJson != null,
                warnings = content.warnings + listOf(
                    "仅补入缺少的内容；已有 Android 收藏、进度和列表优先，缺少的离线文件可补齐。",
                    "Android 已删除的订阅和列表不会被旧备份恢复。备份中的删除标记不会删除本机内容。",
                    "这是手动迁入；后续两端各自保存资料库和进度。",
                ),
            ))
            prepared = true
        } finally {
            if (!prepared) withContext(NonCancellable + Dispatchers.IO) { staging.deleteRecursively() }
        }
    }

    override fun exportBackup(uri: String, directory: Boolean, includeDownloads: Boolean) = start("正在读取资料库快照…", exporting = true) {
        discardPending()
        val rawSnapshot = repository.exportSnapshot()
        val snapshot = rawSnapshot.copy(androidSettingsJson = cc.feedtune.android.backup.BackupAndroidSettings.merge(
            rawSnapshot.androidSettingsJson, AndroidBackupSettings(app).capture()))
        val staging = runInterruptible(Dispatchers.IO) {
            val parent = File(app.cacheDir, "library_exports").apply { mkdirs() }.canonicalFile
            File(parent, UUID.randomUUID().toString()).also { if (!it.mkdir()) throw IOException("无法创建导出暂存目录") }
        }
        try {
            mutableState.value = TransferState(busy = true, exporting = true, message = "正在收集备份封面…")
            val preparedSnapshot = BackupArtworkCollector().prepare(snapshot, staging)
            val result = runInterruptible(Dispatchers.IO) {
                val name = "FeedTune-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.feedtunebackup"
                val result = BackupExporter.writeDirectory(preparedSnapshot, File(staging, name),
                    BackupExporter.Options(includeDownloads, cc.feedtune.android.BuildConfig.VERSION_NAME))
                mutableState.value = TransferState(busy = true, exporting = true, message = "正在写入并校验备份…")
                if (directory) BackupTreeWriter(app.contentResolver).write(result.root, Uri.parse(uri))
                else app.contentResolver.openOutputStream(Uri.parse(uri), "wt")?.use { BackupExporter.writeZip(result.root, it) }
                    ?: throw IOException("无法写入所选文件")
                result
            }
            mutableState.value = TransferState(exporting = true, report = buildString {
                append("备份导出完成：${snapshot.library.feeds.size} 个订阅、${snapshot.library.episodes.size} 个单集。")
                append(if (directory) "\n迁回 iOS 时请选择新建的 .feedtunebackup 文件夹。" else "\n迁回现有 iOS 前，请先解压 ZIP，再选择其中的 .feedtunebackup 文件夹。")
                append("\n" + result.warnings.joinToString("\n"))
            })
        } finally { withContext(NonCancellable + Dispatchers.IO) { staging.deleteRecursively() } }
    }

    override fun exportOpml(uri: String) = start("正在导出 OPML…", exporting = true) {
        discardPending()
        val snapshot = repository.exportSnapshot()
        runInterruptible(Dispatchers.IO) {
            app.contentResolver.openOutputStream(Uri.parse(uri), "wt")?.use { BackupExporter.writeOpml(snapshot, it) }
                ?: throw IOException("无法写入所选文件")
        }
        mutableState.value = TransferState(exporting = true,
            report = "OPML 已导出，包含三种模式的 RSS 订阅。平台网页来源、单集、列表、标签和进度请使用完整备份迁移。")
    }

    override fun confirmImport() = confirmImport(false)

    override fun confirmImport(restoreAndroidSettings: Boolean) {
        val selection = pending ?: return
        start("正在导入…") {
            try {
                when (selection) {
                    is Pending.Opml -> importOpml(selection)
                    is Pending.Backup -> importBackup(selection, restoreAndroidSettings)
                }
            } finally { discardPending() }
        }
    }

    override fun dismiss() {
        if (job?.isActive == true) return
        job = scope.launch {
            discardPending()
            mutableState.value = TransferState()
        }
    }

    override fun cancel() {
        if (job?.isActive == true) {
            if (committing) return
            mutableState.value = mutableState.value.copy(message = "正在取消并清理暂存文件…")
            job?.cancel()
        } else dismiss()
    }

    private fun start(message: String, exporting: Boolean = false, block: suspend () -> Unit) {
        if (job?.isActive == true) return
        cancellationReport = if (exporting) "已取消导出；请删除文件选择器中可能留下的不完整文件。" else "已取消；资料库未更改。"
        mutableState.value = TransferState(busy = true, message = message, exporting = exporting)
        job = scope.launch {
            try {
                block()
            } catch (_: CancellationException) {
                withContext(NonCancellable) { discardPending() }
                mutableState.value = TransferState(report = cancellationReport, exporting = exporting)
            } catch (error: Exception) {
                withContext(NonCancellable) { discardPending() }
                // Network/provider exception messages may contain signed URLs or private document IDs.
                val detail = if (error is cc.feedtune.android.backup.BackupFormatException ||
                    error is OpmlParseException || error is BackupArtworkException) error.message else null
                mutableState.value = TransferState(exporting = exporting, error = detail ?: if (exporting) "导出失败：请检查目标目录权限与可用空间。未完成的 ZIP/OPML 文件需要删除后重试。" else "导入失败：无法读取或保存所选资料，请检查文件和可用空间后重试。")
            }
        }
    }

    private suspend fun importOpml(selection: Pending.Opml) {
        // Like the iOS refresh pipeline, keep a fixed window of four requests.
        // Room still serializes each source's transaction; slow providers do not block other sources.
        val subscriptions = selection.document.subscriptions
        val progress = Mutex()
        var nextIndex = 0
        var completed = 0
        var added = 0
        var existing = 0
        val failed = sortedMapOf<Int, String>()
        mutableState.value = TransferState(busy = true, message = "正在导入订阅 0/${subscriptions.size}…")
        coroutineScope {
            repeat(minOf(4, subscriptions.size)) {
                launch {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val index = progress.withLock {
                            nextIndex.takeIf { it < subscriptions.size }?.also { nextIndex++ }
                        } ?: break
                        val subscription = subscriptions[index]
                        val outcome = try {
                            Result.success(repository.importFeed(subscription.url, selection.mode, subscription.title))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                        // Publish a completed import before honouring cancellation of the next one.
                        withContext(NonCancellable) {
                            progress.withLock {
                                outcome.fold(
                                    onSuccess = { if (it.alreadyExists) existing++ else added++ },
                                    onFailure = { error ->
                                        val label = subscription.title?.let(::reportTitle)
                                            ?: runCatching { Uri.parse(subscription.url).host }.getOrNull()
                                            ?: "订阅 ${index + 1}"
                                        failed[index] = "$label：${safeFailure(error)}"
                                    },
                                )
                                completed++
                                cancellationReport = "已取消。已新增 $added 个订阅，已有 $existing 个，失败 ${failed.size} 个；已导入内容保留。"
                                mutableState.value = TransferState(busy = true,
                                    message = "正在导入订阅 $completed/${subscriptions.size}…（新增 $added，已有 $existing，失败 ${failed.size}）")
                            }
                        }
                    }
                }
            }
        }
        val failedRows = if (failed.isEmpty()) "" else "\n失败明细：\n${failed.values.joinToString("\n") { "• $it" }}"
        mutableState.value = TransferState(report =
            "OPML 导入完成：新增 $added 个订阅，已有 $existing 个，失败 ${failed.size} 个。$failedRows")
    }

    private fun reportTitle(value: String): String = value.replace(Regex("\\s+"), " ")
        .trim().take(64).let { if (value.trim().length > it.length) "$it…" else it }

    private fun safeFailure(error: Throwable): String = when (error) {
        is PlatformFeedException, is FeedParseException -> error.message ?: "来源返回了无法识别的数据"
        else -> Regex("订阅请求失败（HTTP (\\d{3})）").find(error.message.orEmpty())
            ?.groupValues?.get(1)?.let { "订阅服务器返回 HTTP $it" }
            ?: "网络请求失败或订阅格式无法解析"
    }

    private suspend fun importBackup(selection: Pending.Backup, restoreAndroidSettings: Boolean) {
        val content = selection.backup.content
        val wanted = (content.episodeDownloads.values + content.feedArtwork.values + content.playlistArtwork.values +
            content.episodeTranscripts.values + content.preservedResourcePaths).toSet()
        val created = mutableListOf<File>()
        try {
            val resources = runInterruptible(Dispatchers.IO) {
                if (!assetRoot.exists() && !assetRoot.mkdirs()) throw IOException("无法创建离线资源目录")
                content.resources.filter { it.path in wanted }.associate { resource ->
                    val destination = File(assetRoot, "${resource.sha256.lowercase()}.asset")
                    if (!BackupAssetFiles.matches(destination, resource)) {
                        val temporary = File(assetRoot, ".${UUID.randomUUID()}.tmp")
                        try {
                            BackupAssetFiles.copyVerified(File(selection.backup.root, resource.path), temporary, resource)
                            if (!destination.exists()) created += destination
                            Files.move(temporary.toPath(), destination.toPath(),
                                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } finally { temporary.delete() }
                    }
                    resource.path to destination.absolutePath
                }.also { if (!it.keys.containsAll(wanted)) throw IOException("备份缺少引用的资源") }
            }
            currentCoroutineContext().ensureActive()
            committing = true
            mutableState.value = TransferState(busy = true, message = "正在保存资料库…提交期间将完成当前事务。")
            val result = withContext(NonCancellable) { repository.restoreBackup(content, resources) }
            cancellationReport = "备份已迁入，新增 ${result.feedsAdded} 个订阅、${result.episodesAdded} 个单集、${result.playlistsAdded} 个列表。"
            val settingsReport = if (restoreAndroidSettings) try {
                withContext(NonCancellable) { AndroidBackupSettings(app).restore(content, repository.exportSnapshot().library) }
                "\n已保存 Android 界面、播放与自动化设置；重启应用后播放设置完整生效。"
            } catch (_: Exception) { "\n资料库已保存；Android 设置恢复未完成，请重新导入后重试。" } else ""
            mutableState.value = TransferState(report = cancellationReport + settingsReport +
                if (result.skippedFeeds > 0) "\n${result.skippedFeeds} 个本机已删除的订阅保持删除。" else "")
        } finally {
            committing = false
            // Also runs after a cancellation delivered immediately after SQLite commits.
            // Referenced assets survive; copied resources that were not used by an additive merge are removed.
            withContext(NonCancellable) { repository.removeUnusedBackupAssets(created) }
        }
    }

    private suspend fun discardPending() {
        val old = pending
        pending = null
        if (old is Pending.Backup) withContext(NonCancellable + Dispatchers.IO) { old.staging.deleteRecursively() }
    }
}
