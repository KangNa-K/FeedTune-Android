package cc.feedtune.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.LibraryTransferActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.TransferPreview

/**
 * App integration: rememberTransferFilePicker at the root, LibraryImportSettings in storage
 * settings, and TransferDialogs after the other app dialogs. Actions own all import work.
 * Only picker callbacks and a small error string live in the UI.
 */
internal data class TransferFilePicker(
    val openOpml: () -> Unit,
    val openBackupZip: () -> Unit,
    val openBackupDirectory: () -> Unit,
    val error: String?,
    val dismissError: () -> Unit,
)

private fun LibraryTransferActions.canPrepare(): Boolean = state.value.let {
    !it.busy && it.preview == null && it.report == null && it.error == null
}

@Composable
internal fun rememberTransferFilePicker(actions: LibraryTransferActions?, mode: PlaybackMode): TransferFilePicker? {
    if (actions == null) return null
    // Save the mode at launch, rather than using a possibly changed mode on result delivery.
    var opmlModeName by rememberSaveable { mutableStateOf(mode.name) }
    var pickerError by rememberSaveable { mutableStateOf<String?>(null) }
    val opml = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && actions.canPrepare()) actions.prepareOpml(uri.toString(), PlaybackMode.valueOf(opmlModeName))
    }
    val backupZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && actions.canPrepare()) actions.prepareBackup(uri.toString(), directory = false)
    }
    val backupDirectory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && actions.canPrepare()) actions.prepareBackup(uri.toString(), directory = true)
    }
    fun launchPicker(launch: () -> Unit) {
        if (!actions.canPrepare()) return
        pickerError = null
        runCatching(launch).onFailure {
            pickerError = "无法打开系统文件选择器：${it.localizedMessage ?: "请稍后重试。"}"
        }
    }
    return TransferFilePicker(
        openOpml = {
            launchPicker {
                opmlModeName = mode.name
                // Some providers label .opml/.xml files as generic binary data.
                opml.launch(arrayOf("*/*"))
            }
        },
        openBackupZip = { launchPicker { backupZip.launch(arrayOf("*/*")) } },
        openBackupDirectory = { launchPicker { backupDirectory.launch(null) } },
        error = pickerError,
        dismissError = { pickerError = null },
    )
}

@Composable
internal fun LibraryImportSettings(actions: LibraryTransferActions, picker: TransferFilePicker, mode: PlaybackMode) {
    val state by actions.state.collectAsStateWithLifecycle()
    val enabled = !state.busy && state.preview == null && state.report == null && state.error == null
    Column(Modifier.fillMaxWidth().testTag("library_import_settings"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("导入资料库", style = MaterialTheme.typography.titleMedium)
        Text("OPML 加入当前「${mode.label}」模式，可先在首页切换模式。备份保留原有模式。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = picker.openOpml, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag("library_import_opml")) { Text("导入 OPML（${mode.label}）") }
        TextButton(onClick = picker.openBackupZip, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag("library_import_backup_zip")) { Text("导入备份 ZIP（兼容 iOS）") }
        TextButton(onClick = picker.openBackupDirectory, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag("library_import_backup_directory")) { Text("选择备份文件夹") }
    }
}

@Composable
internal fun TransferDialogs(actions: LibraryTransferActions, picker: TransferFilePicker) {
    val state by actions.state.collectAsStateWithLifecycle()
    val preview = state.preview
    when {
        state.busy -> FeedTuneAlertDialog(
            onDismissRequest = {},
            modifier = Modifier.widthIn(max = 560.dp),
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(if (state.exporting) "正在导出资料库" else "正在处理导入") },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(440.dp)).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    Text(
                        state.message.ifBlank { "正在读取所选文件，请稍候。" },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Text(
                        if (state.exporting) "导出期间可以取消；未完成的 ZIP/OPML 文件需要删除后重试。" else "OPML 最多同时获取 4 个订阅；取消后，已经导入的订阅会保留。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = actions::cancel, modifier = Modifier.heightIn(min = 48.dp).testTag("transfer_cancel")) { Text("取消") }
            },
        )
        state.report != null || state.error != null -> TransferResultDialog(state.report, state.error, actions::dismiss, exporting = state.exporting)
        preview != null -> TransferPreviewDialog(
            preview,
            onConfirm = { restoreSettings ->
                if (!actions.state.value.busy && actions.state.value.preview != null) actions.confirmImport(restoreSettings)
            },
            onDismiss = actions::dismiss,
        )
        picker.error != null -> TransferResultDialog(null, picker.error, picker.dismissError)
    }
}

@Composable
private fun TransferPreviewDialog(preview: TransferPreview, onConfirm: (Boolean) -> Unit, onDismiss: () -> Unit) {
    var restoreSettings by rememberSaveable(preview) { mutableStateOf(false) }
    FeedTuneAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 560.dp).testTag("transfer_preview"),
        title = { Text("导入预览") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(480.dp)).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(preview.title, style = MaterialTheme.typography.titleMedium)
                Text("检查内容后，点「开始导入」才会写入资料库。", style = MaterialTheme.typography.bodyMedium)
                TransferCount("订阅", preview.feedCount)
                TransferCount("单集", preview.episodeCount)
                TransferCount("播放列表", preview.playlistCount)
                TransferCount("离线文件", preview.offlineCount)
                if (preview.hasAndroidSettings) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = restoreSettings, onCheckedChange = { restoreSettings = it })
                        Text("恢复 Android 界面、播放与自动化设置（替换本机设置）", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                HorizontalDivider()
                Text("合并规则", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Text("仅补充缺少的内容，保留 Android 已有的收藏与播放进度。", style = MaterialTheme.typography.bodyMedium)
                Text("已在 Android 删除的订阅，不会因旧备份恢复。", style = MaterialTheme.typography.bodyMedium)
                if (preview.warnings.isNotEmpty()) {
                    Text("导入提醒", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    preview.warnings.forEach { warning ->
                        Text(warning, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(restoreSettings) }, modifier = Modifier.heightIn(min = 48.dp).testTag("confirm_transfer")) { Text("开始导入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("transfer_cancel")) { Text("取消") }
        },
    )
}

@Composable
private fun TransferCount(label: String, count: Int) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(count.toString(), style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun TransferResultDialog(report: String?, error: String?, onDismiss: () -> Unit, exporting: Boolean = false) {
    FeedTuneAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 560.dp),
        title = { Text(if (exporting) { if (error != null) "导出未完成" else "导出结果" } else { if (error != null) "导入未完成" else "导入结果" }) },
        text = {
            SelectionContainer {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(480.dp)).verticalScroll(rememberScrollState())
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (report != null) Text(report, style = MaterialTheme.typography.bodyMedium)
                    if (error != null) Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("transfer_close")) { Text("关闭") }
        },
    )
}
