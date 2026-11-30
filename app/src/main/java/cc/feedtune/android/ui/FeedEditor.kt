package cc.feedtune.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.AudiobookMetadataClient
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FeedEditor(feed: Feed, onDismiss: () -> Unit) {
    FeedEditor(feed, metadataClient = null, onDismiss = onDismiss)
}

@Composable
internal fun FeedEditor(feed: Feed, metadataClient: AudiobookMetadataClient?, onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as FeedTuneApplication
    var title by rememberSaveable(feed.id) { mutableStateOf(feed.title) }
    var description by rememberSaveable(feed.id) { mutableStateOf(feed.description) }
    var artwork by rememberSaveable(feed.id) { mutableStateOf(feed.artworkUrl.orEmpty()) }
    var source by rememberSaveable(feed.id) { mutableStateOf(feed.sourceUrl) }
    var mode by rememberSaveable(feed.id) { mutableStateOf(feed.mode) }
    var reset by rememberSaveable(feed.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() }, title = { Text("编辑${feed.mode.itemLabel}") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(480.dp)).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("自定信息会保留，刷新订阅仍会获取新内容。")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlaybackMode.entries.forEach { choice ->
                        FilterChip(mode == choice, { mode = choice }, label = { Text(choice.label) }, enabled = !busy,
                            modifier = Modifier.testTag("feed_editor_mode:${choice.name}"))
                    }
                }
                if (mode == PlaybackMode.AUDIOBOOK) {
                    Text("直接查询喜马拉雅和剧脉。选择结果只会填入当前草稿，仍需点击保存后生效。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    AudiobookMetadataButton(title, enabled = !busy && !reset, client = metadataClient) { match ->
                        title = match.title
                        match.description?.takeIf { it.isNotBlank() }?.let { description = it }
                        match.cover?.takeIf { it.isNotBlank() }?.let { artwork = it }
                    }
                }
                OutlinedTextField(title, { title = it }, label = { Text("标题") }, enabled = !busy && !reset,
                    modifier = Modifier.fillMaxWidth().testTag("feed_editor_title"))
                OutlinedTextField(description, { description = it }, label = { Text("简介") }, enabled = !busy && !reset, maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("feed_editor_description"))
                OutlinedTextField(artwork, { artwork = it }, label = { Text("封面地址") }, enabled = !busy && !reset,
                    modifier = Modifier.fillMaxWidth().testTag("feed_editor_artwork"))
                if (mode == PlaybackMode.AUDIOBOOK) {
                    Text("封面预览", style = MaterialTheme.typography.labelMedium)
                    if (artwork.isNotBlank()) {
                        AsyncImage(artwork, "书籍封面预览", Modifier.align(Alignment.Start).size(112.dp), contentScale = ContentScale.Crop)
                    } else {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.size(112.dp), contentAlignment = Alignment.Center) { Text("暂无封面") }
                        }
                    }
                }
                OutlinedTextField(source, { source = it }, label = { Text("订阅地址") }, enabled = !busy)
                if (feed.mode == PlaybackMode.PODCAST && mode == PlaybackMode.PODCAST && source == feed.sourceUrl) {
                    XiaoyuzhouAssociationEntry(feed, enabled = !busy)
                }
                Row { Checkbox(reset, { reset = it }, enabled = !busy); Text("恢复发布者标题、简介及封面") }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !busy, modifier = Modifier.testTag("feed_editor_save"), onClick = {
            busy = true; error = null
            scope.launch {
                try {
                    app.repository.editFeed(feed.id,
                        if (reset) null else if (title == feed.title) feed.customTitle else title,
                        if (reset) null else if (description == feed.description) feed.customDescription else description,
                        if (reset) null else if (artwork == feed.artworkUrl.orEmpty()) feed.customArtworkUrl else artwork,
                        source, mode)
                    onDismiss()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    error = if (e is IllegalArgumentException) e.message else "保存失败，请检查地址后重试"
                } finally { busy = false }
            }
        }) { Text(if (busy) "正在保存…" else "保存") } },
        dismissButton = { TextButton(enabled = !busy, modifier = Modifier.testTag("feed_editor_cancel"), onClick = onDismiss) { Text("取消") } },
    )
}
