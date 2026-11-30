package cc.feedtune.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.LibraryTransferActions

/** Drop into SettingsScreen's storage section. Root TransferDialogs renders progress/results. */
@Composable
internal fun BackupExportSettings(actions: LibraryTransferActions = (LocalContext.current.applicationContext as FeedTuneApplication).transfers) {
    val state by actions.state.collectAsStateWithLifecycle()
    val enabled = !state.busy && state.preview == null && state.report == null && state.error == null
    var includeDownloads by rememberSaveable { mutableStateOf(false) }
    var selectedDownloads by rememberSaveable { mutableStateOf(false) }
    var pickerError by rememberSaveable { mutableStateOf<String?>(null) }
    val zip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null && !actions.state.value.busy) actions.exportBackup(uri.toString(), false, selectedDownloads)
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && !actions.state.value.busy) actions.exportBackup(uri.toString(), true, selectedDownloads)
    }
    val opml = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri ->
        if (uri != null && !actions.state.value.busy) actions.exportOpml(uri.toString())
    }
    fun launch(action: () -> Unit) {
        selectedDownloads = includeDownloads
        pickerError = null
        runCatching(action).onFailure { pickerError = "无法打开系统文件选择器，请稍后重试。" }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text("备份与迁移", style = MaterialTheme.typography.titleMedium)
        Text("完整备份包含订阅、单集、收藏、播放进度、播放列表、文本与收听统计。账号需在目标设备重新登录。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("包含已下载音频", Modifier.weight(1f))
            Switch(checked = includeDownloads, onCheckedChange = { includeDownloads = it }, enabled = enabled)
        }
        TextButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("backup_export_directory"),
            onClick = { launch { directory.launch(null) } }) { Text("导出备份文件夹（兼容 iOS）") }
        TextButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("backup_export_zip"),
            onClick = { launch { zip.launch("FeedTune-${java.time.LocalDate.now()}.feedtunebackup.zip") } }) { Text("导出备份 ZIP") }
        TextButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("backup_export_opml"),
            onClick = { launch { opml.launch("FeedTune-${java.time.LocalDate.now()}.opml") } }) { Text("导出 OPML 订阅") }
        Text("ZIP 迁回现有 iOS 前需先解压，选择其中的 .feedtunebackup 文件夹。OPML 仅包含 RSS 订阅。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        pickerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
