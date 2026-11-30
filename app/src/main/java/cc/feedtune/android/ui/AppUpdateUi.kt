package cc.feedtune.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.updates.UpdateController
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AppUpdateSettings(controller: UpdateController) {
    val state by controller.state.collectAsStateWithLifecycle()
    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("应用更新", style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                state.checking -> "正在检查更新…"
                state.downloading -> "正在下载 ${state.manifest?.versionName.orEmpty()}"
                state.manifest != null -> "发现新版本 ${state.manifest!!.versionName}"
                state.lastChecked > 0 -> "上次检查：${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(state.lastChecked))}"
                else -> "检查是否有新版本可用"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { controller.check() }, enabled = !state.busy,
                modifier = Modifier.heightIn(min = 48.dp).testTag("check_app_update")) { Text("检查更新") }
            if (state.manifest != null) OutlinedButton(onClick = controller::showDetails, modifier = Modifier.heightIn(min = 48.dp).testTag("show_app_update")) {
                Text(if (state.downloading) "查看进度" else "查看新版")
            }
        }
        if (state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.downloading) LinearProgressIndicator(
            progress = { (state.bytes.toFloat() / (state.manifest?.size ?: 1)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("自动检查更新")
                Text("每 24 小时检查一次，下载前会询问你", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(state.autoCheck, controller::setAutoCheck, modifier = Modifier.testTag("auto_check_app_update"))
        }
        if (state.message != null) Text(state.message!!, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("app_update_message"))
    }
}

@Composable
internal fun AppUpdateDialogs(controller: UpdateController) {
    val state by controller.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onForeground() }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { controller.onBackground() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (controller.client.canInstall()) controller.install() else controller.permissionFailed()
    }
    val manifest = state.manifest
    if (state.dialogVisible && manifest != null) FeedTuneAlertDialog(
        onDismissRequest = controller::dismiss,
        title = { Text("发现新版本 ${manifest.versionName}") },
        text = { Column(Modifier.heightIn(max = dialogScrollMaxHeight(420.dp)).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("FeedTune ${manifest.versionName} · ${bytesLabel(manifest.size)}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(manifest.notes.ifBlank { "发布方没有提供更新说明。" })
            if (state.downloading) {
                LinearProgressIndicator(progress = { (state.bytes.toFloat() / manifest.size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("${state.bytes * 100 / manifest.size}% · ${bytesLabel(state.bytes)} / ${bytesLabel(manifest.size)}")
            }
            if (state.preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.message != null) Text(state.message!!, modifier = Modifier.testTag("update_dialog_message"))
        } },
        confirmButton = {
            when {
                state.downloading -> TextButton(onClick = controller::cancelDownload, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消下载") }
                state.readyApk != null -> TextButton(enabled = !state.busy, onClick = {
                    if (controller.client.canInstall()) controller.install()
                    else runCatching { permission.launch(controller.client.permissionIntent()) }.onFailure { controller.permissionFailed() }
                }, modifier = Modifier.heightIn(min = 48.dp).testTag("install_app_update")) { Text(if (state.preparing) "正在校验…" else "安装更新") }
                else -> TextButton(enabled = !state.busy, onClick = controller::download, modifier = Modifier.heightIn(min = 48.dp).testTag("download_app_update")) { Text("下载更新") }
            }
        },
        dismissButton = { TextButton(onClick = controller::dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (state.downloading) "后台下载" else "稍后") } },
    )
}
