package cc.feedtune.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cc.feedtune.android.core.*
import kotlinx.coroutines.delay

@Composable
internal fun PlayerSeekStep(playback: PlaybackActions, seconds: Int, modifier: Modifier = Modifier) {
    IconButton(onClick = {
        val live = playback.state.value
        val target = (live.positionMs.coerceAtLeast(0).coerceAtMost(Long.MAX_VALUE - 60_000) + seconds * 1000L).coerceAtLeast(0)
        playback.seekTo(if (live.durationMs > 0) target.coerceAtMost(live.durationMs) else target)
    }, modifier = modifier.size(48.dp)) {
        // Center the transport glyph itself; the seconds are a caption beneath it.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(if (seconds < 0) Icons.Outlined.FastRewind else Icons.Outlined.FastForward, if (seconds < 0) "后退 ${-seconds} 秒" else "前进 $seconds 秒", Modifier.size(20.dp))
            Text("${kotlin.math.abs(seconds)}", Modifier.align(Alignment.TopCenter).offset(y = 32.dp), style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** Unknown download length uses a static pause affordance, without an ungated infinite spinner. */
@Composable
internal fun PlayerDownloadButton(episode: Episode, progress: DownloadProgress?, offline: Boolean, downloads: DownloadActions) {
    val working = progress?.status == DownloadStatus.DOWNLOADING || progress?.status == DownloadStatus.QUEUED
    val label = when {
        offline -> "删除${episode.title}的下载"
        working -> "暂停下载${episode.title}"
        progress?.status == DownloadStatus.PAUSED -> "继续下载${episode.title}"
        progress?.status == DownloadStatus.FAILED || progress?.status == DownloadStatus.COMPLETED -> "重新下载${episode.title}"
        else -> "下载${episode.title}"
    }
    IconButton(onClick = {
        when { offline -> downloads.remove(episode.id); working -> downloads.pause(episode.id); else -> downloads.download(episode) }
    }, modifier = Modifier.size(48.dp)) {
        Box(contentAlignment = Alignment.Center) {
            if (working && progress != null && progress.totalBytes > 0) CircularProgressIndicator(
                progress = { (progress.bytes.toDouble() / progress.totalBytes).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.size(30.dp), strokeWidth = 2.dp,
            )
            Icon(when {
                offline -> Icons.Outlined.CheckCircle
                working -> Icons.Outlined.Pause
                progress?.status == DownloadStatus.PAUSED -> Icons.Outlined.PlayArrow
                progress != null -> Icons.Outlined.Refresh
                else -> Icons.Outlined.CloudDownload
            }, label, modifier = Modifier.size(if (working) 18.dp else 24.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

internal fun playerSpeedLabel(speed: Float) = speed.toString().trimEnd('0').trimEnd('.')

@Composable
private fun SleepTimerLabel(timer: SleepTimerState, legacyEndAt: Long? = null) {
    val endAt = timer.endAt ?: legacyEndAt
    var now by remember(endAt) { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(endAt, lifecycle) {
        if (endAt != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                if (now >= endAt) break
                delay(1000)
            }
        }
    }
    Text(when {
        timer.kind == SleepTimerKind.END_CURRENT -> "本集结束后停止"
        timer.kind == SleepTimerKind.AFTER_EPISODES -> "再播完 ${timer.remainingEpisodes} 集"
        endAt != null -> "剩余 ${durationLabel((endAt - now).coerceAtLeast(0))}"
        else -> "睡眠定时"
    })
}

@Composable
internal fun PlayerSpeedDialog(current: Float, onDismiss: () -> Unit, onSelect: (Float) -> Unit) {
    FeedTuneAlertDialog(onDismissRequest = onDismiss, title = { Text("播放速度") }, text = {
        Column(Modifier.heightIn(max = dialogScrollMaxHeight(432.dp)).verticalScroll(rememberScrollState())) {
            listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).forEach { speed ->
                TextButton({ onSelect(speed) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("${playerSpeedLabel(speed)} 倍${if (speed == 1f) " · 标准速度" else ""}", Modifier.weight(1f))
                    if (speed == current) Icon(Icons.Outlined.Check, "已选中")
                }
            }
        }
    }, confirmButton = { TextButton(onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("完成") } })
}

@Composable
internal fun PlayerSleepDialog(timer: SleepTimerState, onDismiss: () -> Unit, onSelect: (SleepTimerSelection) -> Unit) {
    var customCount by remember { mutableStateOf("") }
    FeedTuneAlertDialog(onDismissRequest = onDismiss, title = { Text("睡眠定时") }, text = {
        Column(Modifier.heightIn(max = dialogScrollMaxHeight(432.dp)).verticalScroll(rememberScrollState())) {
            if (timer.kind != SleepTimerKind.OFF) SleepTimerLabel(timer)
            TextButton({ onSelect(SleepTimerSelection.Off) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("关闭定时") }
            TextButton({ onSelect(SleepTimerSelection.EndCurrent) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("播完当前集后停止") }
            listOf(2, 3, 5, 10).forEach { count ->
                TextButton({ onSelect(SleepTimerSelection.afterEpisodes(count)) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("再播完 $count 集后停止") }
            }
            OutlinedTextField(customCount, { customCount = it.filter(Char::isDigit).take(3) },
                modifier = Modifier.fillMaxWidth().testTag("sleep_custom_episodes"),
                label = { Text("自定义集数（1–100）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            val count = customCount.toIntOrNull()?.takeIf { it in 1..100 }
            TextButton({ count?.let { onSelect(SleepTimerSelection.afterEpisodes(it)) } },
                Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = count != null) { Text("按自定义集数停止") }
            listOf(5, 10, 15, 30, 45, 60, 90, 120, 180).forEach { minutes -> TextButton({ onSelect(SleepTimerSelection.duration(minutes)) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("$minutes 分钟后停止播放") } }
            Text("手动切集不计数；循环播放每完整播完一轮计一集。", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } })
}

@Composable
internal fun PlayerPlaybackPreferencesDialog(state: PlayerSnapshot, playback: PlaybackActions, onDismiss: () -> Unit) {
    var channel by remember { mutableStateOf(state.speedIsChannelOverride || state.dialogueIsChannelOverride) }
    FeedTuneAlertDialog(onDismissRequest = onDismiss, title = { Text("播放设置") }, text = {
        Column(Modifier.heightIn(max = dialogScrollMaxHeight(480.dp)).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("仅为当前频道记忆", Modifier.weight(1f))
                Switch(channel, { channel = it })
            }
            Text(if (channel) "以下更改仅用于当前频道。" else "以下更改作为当前模式默认值，并清除当前频道的对应覆盖。", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("人声增强", Modifier.weight(1f))
                Switch(state.dialogueEnhancement, { playback.setDialogueEnhancement(it, channel) }, Modifier.testTag("dialogue_enhancement"))
            }
            Text("减弱低频并突出语音。", style = MaterialTheme.typography.bodySmall)
            state.sponsorStatus?.let { status ->
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(status, style = MaterialTheme.typography.bodySmall)
                if (status.contains("重试")) TextButton(playback::retrySponsorLookup) { Text("重新查询赞助片段") }
                state.sponsorRanges.forEach { (start, end) ->
                    TextButton({ playback.replaySponsor(start) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("重听赞助片段 ${durationLabel(start)}–${durationLabel(end)}")
                    }
                }
            }
            listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).forEach { speed ->
                TextButton({ playback.setSpeed(speed, channel) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("${playerSpeedLabel(speed)} 倍速", Modifier.weight(1f))
                    if (speed == state.speed) Icon(Icons.Outlined.Check, "已选中")
                }
            }
        }
    }, confirmButton = { TextButton(onDismiss) { Text("完成") } })
}
