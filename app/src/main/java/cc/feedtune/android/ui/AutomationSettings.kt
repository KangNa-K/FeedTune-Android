package cc.feedtune.android.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.automation.AutomationPolicy
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.automation.LibraryAutomation
import cc.feedtune.android.core.DownloadStatus
import cc.feedtune.android.core.Episode
import cc.feedtune.android.downloads.DownloadRecoveryWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AutomationSettings() {
    val context = LocalContext.current
    val app = context.applicationContext as FeedTuneApplication
    val store = remember { AutomationSettingsStore.get(context) }
    val settings by store.settings.collectAsStateWithLifecycle()
    val library by app.repository.library.collectAsStateWithLifecycle()
    val tasks by app.downloads.downloads.collectAsStateWithLifecycle()
    val work = remember { WorkManager.getInstance(context) }
    val workFlow = remember { work.getWorkInfosByTagFlow(AutomationPolicy.WORK_TAG) }
    val refreshWork by workFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val manualFlow = remember { work.getWorkInfosForUniqueWorkFlow(AutomationPolicy.MANUAL_WORK) }
    val manualWork by manualFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var feedQuery by remember { mutableStateOf("") }
    var feedPage by remember { mutableIntStateOf(0) }
    var taskPage by remember { mutableIntStateOf(0) }
    var pendingBatch by remember { mutableStateOf<List<Episode>?>(null) }
    var confirmCancel by remember { mutableStateOf(false) }
    var noticesAllowed by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        noticesAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
        message = if (noticesAllowed) "订阅更新通知已允许" else "通知未获允许，后台刷新仍可正常使用"
    }
    fun operation(block: suspend () -> Unit) {
        scope.launch {
            try { block(); message = "已保存" }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "保存失败，请重试" }
        }
    }
    val activeRefresh = refreshWork.any { it.state == WorkInfo.State.RUNNING }
    val waitingRefresh = manualWork.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }

    AutomationGroup("后台刷新", "约每小时检查订阅；实际时间由 Android 的网络、电量和后台限制决定。") {
        AutomationToggle("后台检查更新", "两端资料库仍独立运行", settings.refreshEnabled) { enabled ->
            operation { LibraryAutomation.setEnabled(context, enabled) }
        }
        Text(if (settings.lastRefreshAt == 0L) settings.lastRefreshSummary else
            "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(settings.lastRefreshAt))}\n${settings.lastRefreshSummary}",
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
        if (activeRefresh) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { LibraryAutomation.refreshNow(context); message = "已安排刷新，等待网络和系统调度" },
                enabled = !waitingRefresh, modifier = Modifier.heightIn(min = 48.dp).testTag("automation_refresh_now")) { Text("立即检查") }
            if (waitingRefresh) TextButton(onClick = { LibraryAutomation.cancelRefresh(context); message = "手动刷新已取消" },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("取消手动刷新") }
        }
        AutomationToggle("订阅更新通知", "发现已保存的新内容后提醒；同一内容不会重复提醒", settings.notificationsEnabled) { enabled ->
            operation { store.update { it.copy(notificationsEnabled = enabled) } }
        }
        if (settings.notificationsEnabled && !noticesAllowed) {
            Text("系统尚未允许通知，刷新和资料库仍可正常使用。", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp)) { Text("允许更新通知") }
        }
    }

    AutomationGroup("下载策略", "此策略适用于新建的手动下载与自动下载。已有离线音频可在断网时播放。") {
        AutomationToggle("仅非计费网络下载", "默认开启；计费网络下任务排队等待", settings.downloadsUnmeteredOnly) { enabled ->
            operation {
                store.update { it.copy(downloadsUnmeteredOnly = enabled) }
                DownloadRecoveryWorker.schedule(context, replaceConstraints = true)
            }
        }
        if (settings.downloadsPaused) Text("全部下载已暂停；点继续后恢复排队任务。", Modifier.padding(horizontal = 16.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { if (settings.downloadsPaused) app.downloads.resumeAll() else app.downloads.pauseAll() },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(if (settings.downloadsPaused) "继续下载" else "全部暂停") }
            OutlinedButton(onClick = { app.downloads.retryAll(library.episodes) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("重试失败任务") }
        }
        TextButton(onClick = { confirmCancel = true }, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp)) {
            Text("取消未完成任务")
        }
    }

    val feedEpisodes = remember(library.episodes) { library.episodes.groupBy { it.feedId } }
    val feeds = remember(library.feeds, feedQuery) { library.feeds.filter { it.title.contains(feedQuery, ignoreCase = true) }.sortedBy { it.title } }
    AutomationGroup("频道自动下载", "每个频道默认关闭。开启只下载今后后台刷新发现的新内容；历史内容可由你手动批量加入。") {
        OutlinedTextField(feedQuery, { feedQuery = it; feedPage = 0 }, label = { Text("搜索频道或书籍") },
            singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        if (feeds.isEmpty()) Text("暂无匹配的订阅", Modifier.padding(16.dp))
        val page = feedPage.coerceIn(0, ((feeds.size - 1) / PAGE_SIZE).coerceAtLeast(0))
        feeds.drop(page * PAGE_SIZE).take(PAGE_SIZE).forEach { feed ->
            val episodes = feedEpisodes[feed.id].orEmpty()
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(feed.title, style = MaterialTheme.typography.titleSmall)
                        Text("${feed.mode.label} · ${episodes.size} 条", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(feed.id in settings.autoDownloadFeedIds, { enabled ->
                        operation { store.setAutoDownload(feed.id, enabled, episodes.map { it.id }.toSet()) }
                    }, modifier = Modifier.testTag("auto_download:${feed.id}"))
                }
                TextButton(onClick = {
                    pendingBatch = episodes.filter { AutomationPolicy.downloadable(it) && tasks[it.id]?.status !in
                        setOf(DownloadStatus.COMPLETED, DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED) }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("批量下载未离线内容") }
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        }
        AutomationPager(page, feeds.size) { feedPage = it }
    }

    val episodeById = remember(library.episodes) { library.episodes.associateBy { it.id } }
    val entries = tasks.entries.sortedWith(compareBy({ it.value.status == DownloadStatus.COMPLETED }, { it.key }))
    AutomationGroup("下载任务", "${entries.count { it.value.status == DownloadStatus.COMPLETED }} 条已完成 · ${entries.count { it.value.status != DownloadStatus.COMPLETED }} 条未完成") {
        if (entries.isEmpty()) Text("尚无下载任务", Modifier.padding(16.dp))
        val page = taskPage.coerceIn(0, ((entries.size - 1) / PAGE_SIZE).coerceAtLeast(0))
        entries.drop(page * PAGE_SIZE).take(PAGE_SIZE).forEach { (id, task) ->
            val episode = episodeById[id]
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(episode?.title ?: "已移除的内容", style = MaterialTheme.typography.titleSmall)
                Text(task.error ?: when (task.status) {
                    DownloadStatus.QUEUED -> if (settings.downloadsUnmeteredOnly) "排队中，等待可用的非计费网络" else "排队中"
                    DownloadStatus.DOWNLOADING -> "下载中 · ${bytesLabel(task.bytes)}" + if (task.totalBytes > 0) " / ${bytesLabel(task.totalBytes)}" else ""
                    DownloadStatus.PAUSED -> "已暂停"
                    DownloadStatus.COMPLETED -> "离线可用 · ${bytesLabel(task.bytes)}"
                    DownloadStatus.FAILED -> "下载失败，可重试"
                }, style = MaterialTheme.typography.bodySmall)
                if (task.status == DownloadStatus.DOWNLOADING && task.totalBytes > 0)
                    LinearProgressIndicator(progress = { (task.bytes.toFloat() / task.totalBytes).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.QUEUED)
                        TextButton(onClick = { app.downloads.pause(id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("暂停") }
                    if ((task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) && episode != null)
                        TextButton(onClick = { app.downloads.download(episode) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("重试") }
                    if (task.status != DownloadStatus.COMPLETED)
                        TextButton(onClick = { app.downloads.remove(id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
                }
            }
        }
        AutomationPager(page, entries.size) { taskPage = it }
    }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodyMedium)
    pendingBatch?.let { episodes ->
        FeedTuneAlertDialog(onDismissRequest = { pendingBatch = null }, title = { Text("加入批量下载？") },
            text = { Text(if (episodes.isEmpty()) "没有需要下载的单文件音频。" else
                "将加入 ${episodes.size} 条内容，最多同时下载 2 条。${if (settings.downloadsUnmeteredOnly) "任务会等待非计费网络。" else "允许使用计费网络。"}") },
            confirmButton = { TextButton(onClick = {
                pendingBatch = null; app.downloads.downloadBatch(episodes); message = "已加入 ${episodes.size} 条下载任务"
            }, enabled = episodes.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text("加入下载") } },
            dismissButton = { TextButton(onClick = { pendingBatch = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } })
    }
    if (confirmCancel) FeedTuneAlertDialog(onDismissRequest = { confirmCancel = false }, title = { Text("取消未完成任务？") },
        text = { Text("将取消排队、暂停和失败的任务，并清除这些任务的部分下载数据。已完成的离线音频保留。") },
        confirmButton = { TextButton(onClick = { confirmCancel = false; app.downloads.cancelPending(); message = "未完成任务已取消" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消任务") } },
        dismissButton = { TextButton(onClick = { confirmCancel = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") } })
}

@Composable
private fun AutomationGroup(title: String, detail: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }
}

@Composable
private fun AutomationToggle(title: String, detail: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) { Text(title); Text(detail, style = MaterialTheme.typography.bodySmall) }
        Switch(value, change)
    }
}

@Composable
private fun AutomationPager(page: Int, count: Int, change: (Int) -> Unit) {
    if (count <= PAGE_SIZE) return
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { change(page - 1) }, enabled = page > 0, modifier = Modifier.heightIn(min = 48.dp)) { Text("上一页") }
        Text("${page + 1} / ${(count + PAGE_SIZE - 1) / PAGE_SIZE}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { change(page + 1) }, enabled = (page + 1) * PAGE_SIZE < count, modifier = Modifier.heightIn(min = 48.dp)) { Text("下一页") }
    }
}

private const val PAGE_SIZE = 20
