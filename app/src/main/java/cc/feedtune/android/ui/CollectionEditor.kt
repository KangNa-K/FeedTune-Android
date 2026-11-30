package cc.feedtune.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CollectionEditor(playlist: LocalPlaylist, onDismiss: () -> Unit) {
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    var title by remember(playlist.id) { mutableStateOf(playlist.title) }
    var artwork by remember(playlist.id) { mutableStateOf(playlist.artworkUrl.orEmpty()) }
    var icon by remember(playlist.id) { mutableStateOf(playlist.icon) }
    var visible by remember(playlist.id) { mutableStateOf(playlist.isVisible) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    FeedTuneAlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("列表信息") }, text = {
        Column(Modifier.heightIn(max = dialogScrollMaxHeight(420.dp)).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PlaylistCover(emptyList(), emptyMap(), Modifier.size(96.dp), artworkUrl = artwork, icon = icon)
            Text(playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode), style = MaterialTheme.typography.labelLarge)
            OutlinedTextField(title, { title = it }, enabled = !busy, label = { Text("名称") })
            OutlinedTextField(artwork, { artwork = it }, enabled = !busy, label = { Text("封面地址") })
            OutlinedTextField(icon, { icon = it }, enabled = !busy, label = { Text("图标 / 表情") }, supportingText = { Text("支持表情和已有的图标名称；留空使用内容封面。") })
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(visible, { visible = it }, enabled = !busy); Text("显示在首页") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = {
        busy = true
        scope.launch {
            try {
                repository.updatePlaylist(playlist.copy(title = title, icon = icon.trim(), isVisible = visible, artworkUrl = artwork.trim().ifBlank { null }))
                onDismiss()
            } catch (e: Exception) { if (e is CancellationException) throw e; error = "保存失败，请检查名称和封面地址" }
            finally { busy = false }
        }
    }) { Text("保存") } }, dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } })
}

@Composable
internal fun CollectionFeedsEditor(
    playlist: LocalPlaylist, feeds: Map<String, Feed>, onManageEpisodes: (() -> Unit)? = null, onDismiss: () -> Unit,
) {
    if (playlist.episodeIds.isNotEmpty()) {
        FeedTuneAlertDialog(
            onDismissRequest = onDismiss, title = { Text("当前是单集列表") },
            text = { Text("节目或书籍集合会包含成员的当前和后续单集，不能与逐集选择混用。请先移除这个列表中的全部单集，再添加${playlist.mode.itemLabel}；也可以返回列表管理，新建一个集合。已有成员会保留。") },
            confirmButton = { TextButton(onClick = { onDismiss(); onManageEpisodes?.invoke() }) { Text(if (onManageEpisodes != null) "管理单集" else "知道了") } },
            dismissButton = { if (onManageEpisodes != null) TextButton(onClick = onDismiss) { Text("取消") } },
        )
        return
    }
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    val originalIds = rememberSaveable(playlist.id) { playlist.feedIds }
    var ids by rememberSaveable(playlist.id) { mutableStateOf(playlist.feedIds) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val available = remember(feeds, playlist.mode) { feeds.values.filter { it.mode == playlist.mode }.sortedBy { it.title.lowercase() } }
    val availableIds = remember(available) { available.map { it.id }.toSet() }
    val missing = ids.count { it !in availableIds }
    FeedTuneAlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("管理${playlist.mode.itemLabel}集合") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("每个${playlist.mode.itemLabel}包含当前及后续新内容。按下方成员顺序播放，不能添加单独的单集。")
            if (missing > 0) {
                Text("有 $missing 个成员不在当前资料库中。先移除不可用成员才能保存，取消会保留原列表。", color = MaterialTheme.colorScheme.error)
                TextButton(enabled = !busy, onClick = { ids = ids.filter { it in availableIds } }) { Text("移除 $missing 个不可用成员") }
            }
            LazyColumn(Modifier.heightIn(max = dialogScrollMaxHeight(380.dp))) {
                if (ids.isNotEmpty()) {
                    item(key = "selected_heading") { Text("已选 ${ids.size} 个 · 播放顺序", style = MaterialTheme.typography.labelLarge) }
                    items(ids, key = { "selected:$it" }) { id ->
                        val index = ids.indexOf(id)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(feeds[id]?.title ?: "不可用成员", Modifier.weight(1f), maxLines = 2)
                            TextButton(enabled = !busy && index > 0, onClick = { ids = ids.toMutableList().apply { add(index - 1, removeAt(index)) } }) { Text("上移") }
                            TextButton(enabled = !busy, onClick = { ids = ids - id }) { Text("移除") }
                        }
                    }
                }
                item(key = "available_heading") { Text("选择${playlist.mode.itemLabel}", style = MaterialTheme.typography.labelLarge) }
                if (available.isEmpty()) item(key = "available_empty") { Text("当前模式还没有订阅。添加订阅后再回来选择。") }
                items(available, key = { it.id }) { feed ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(feed.id in ids, { checked -> ids = if (checked) ids + feed.id else ids - feed.id }, enabled = !busy)
                        Text(feed.title, Modifier.weight(1f).padding(vertical = 12.dp))
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = !busy && missing == 0, modifier = Modifier.testTag("collection_save_feeds"), onClick = {
        busy = true
        scope.launch {
            try {
                val latest = checkNotNull(repository.features.value.playlists.firstOrNull { it.id == playlist.id && it.mode == playlist.mode })
                val selection = checkNotNull(PlaylistOrderDraft(originalIds, ids).commitAgainst(latest.feedIds, latest.episodeIds))
                repository.setPlaylistFeeds(playlist.id, selection)
                onDismiss()
            }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                error = "保存失败或列表成员已更新，请取消后重新打开。原列表不会被替换。"
            }
            finally { busy = false }
        }
    }) { Text("保存 (${ids.size})") } }, dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } })
}
