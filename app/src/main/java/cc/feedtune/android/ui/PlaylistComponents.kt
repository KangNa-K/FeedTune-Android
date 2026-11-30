package cc.feedtune.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The browser owns a host; rows used by the player fall back to their own host. */
internal val LocalLibraryNotice = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal suspend fun createPlaylistWithItems(
    repository: LocalContentRepository, title: String, mode: PlaybackMode, ids: List<String>,
): String {
    val id = repository.createPlaylist(title, mode)
    try {
        if (ids.isNotEmpty()) repository.setPlaylistItems(id, ids.distinct())
    } catch (error: Exception) {
        // Creation and filling are separate API calls. Roll back a failed fill so retrying cannot duplicate lists.
        withContext(NonCancellable) { runCatching { repository.deletePlaylist(id) } }
        throw error
    }
    return id
}

@Composable
internal fun PlaylistNameDialog(
    title: String,
    initialName: String = "",
    confirmLabel: String = "创建",
    onDismiss: () -> Unit,
    onSubmit: suspend (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val notice = LocalLibraryNotice.current
    val trimmed = name.trim()
    val valid = trimmed.isNotEmpty() && trimmed.length <= 200 && trimmed.none(Char::isISOControl)
    FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(Icons.AutoMirrored.Outlined.QueueMusic, null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it; error = null },
                    label = { Text("列表名称") }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("playlist_name_input"),
                    isError = error != null || name.length > 200,
                    supportingText = { Text(error ?: "${name.length}/200 · ${LocalPlaylistModeLabel.current}资料库") },
                )
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                busy = true
                scope.launch {
                    try {
                        onSubmit(trimmed)
                        onDismiss()
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        error = "未能保存播放列表，请重试。"
                        notice?.invoke(error!!)
                    } finally { busy = false }
                }
            }) { Text(if (busy) "正在保存…" else confirmLabel) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
    )
}

internal val LocalPlaylistModeLabel = staticCompositionLocalOf { "当前模式" }

@Composable
internal fun EpisodePlaylistDialog(episode: Episode, mode: PlaybackMode, onDismiss: () -> Unit) {
    val repository = LocalContentRepository.current
    val features by repository.features.collectAsStateWithLifecycle()
    val modePlaylists = features.playlists.filter { it.mode == mode }
    val playlists = modePlaylists.filter { it.feedIds.isEmpty() }
    val scope = rememberCoroutineScope()
    val notice = LocalLibraryNotice.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    if (creating) {
        androidx.compose.runtime.CompositionLocalProvider(LocalPlaylistModeLabel provides mode.label) {
            PlaylistNameDialog(
                title = "新建播放列表", onDismiss = { creating = false },
                onSubmit = { name ->
                    createPlaylistWithItems(repository, name, mode, listOf(episode.id))
                    notice?.invoke("已加入「$name」")
                    onDismiss()
                },
            )
        }
        return
    }
    FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("加入播放列表") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(episode.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${mode.label} · ${playlists.size} 个播放列表", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                if (modePlaylists.size > playlists.size) Text("节目或书籍集合不接收单集，可新建单集列表。", style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.heightIn(max = dialogScrollMaxHeight(320.dp, reservedHeight = 280.dp)), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (playlists.isEmpty()) item { Text("还没有播放列表。创建一个，把喜欢的声音放在一起。", style = MaterialTheme.typography.bodyMedium) }
                    items(playlists, key = { it.id }) { playlist ->
                        val included = episode.id in playlist.episodeIds
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                    .clickable(enabled = !busy && !included, role = Role.Button) {
                                        busy = true; error = null
                                        scope.launch {
                                            try {
                                                val latest = checkNotNull(repository.features.value.playlists.firstOrNull { it.id == playlist.id && it.mode == mode })
                                                check(latest.feedIds.isEmpty())
                                                repository.setPlaylistItems(latest.id, (latest.episodeIds + episode.id).distinct())
                                                notice?.invoke("已加入「${playlist.title}」")
                                                onDismiss()
                                            } catch (failure: Exception) {
                                                if (failure is CancellationException) throw failure
                                                error = "加入失败，列表可能已删除或改为订阅集合，请重新选择或新建单集列表。"
                                                notice?.invoke(error!!)
                                            } finally { busy = false }
                                        }
                                    }.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.AutoMirrored.Outlined.QueueMusic, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(playlist.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(if (included) "已在列表中" else "${playlist.episodeIds.size} 集", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { creating = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("新建列表")
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("完成") } },
    )
}

@Composable
internal fun PlaylistItemsDialog(
    playlist: LocalPlaylist, episodes: List<Episode>, feeds: Map<String, Feed>, onDismiss: () -> Unit,
) {
    if (playlist.feedIds.isNotEmpty()) {
        FeedTuneAlertDialog(
            onDismissRequest = onDismiss, title = { Text("当前是${playlist.mode.itemLabel}集合") },
            text = { Text("集合会自动包含成员的当前和后续新内容，不能混入单独的单集。请使用成员管理，或新建单集列表。") },
            confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
        )
        return
    }
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    val notice = LocalLibraryNotice.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // The caller passes only the current mode's episodes; never offer or persist another mode's items.
    val available = remember(episodes) { episodes.associateBy { it.id } }
    val initialIds = rememberSaveable(playlist.id) { playlist.episodeIds }
    var selection by rememberSaveable(playlist.id) { mutableStateOf(playlist.episodeIds.distinct()) }
    var query by rememberSaveable(playlist.id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val visible = remember(episodes, feeds, query) { episodes.filter { it.matches(query, feeds[it.feedId]) } }
    val missing = selection.count { it !in available }
    FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("管理列表内容") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${playlist.title} · ${playlist.mode.label}", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("搜索当前资料库") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("playlist_item_search"), enabled = !busy)
                if (failure != null) Text(
                    failure!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("playlist_item_error").semantics { liveRegion = LiveRegionMode.Assertive },
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("单集列表 · 已选 ${selection.size} 集", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(enabled = !busy && selection.isNotEmpty(), onClick = { selection = emptyList() }) { Text("清空选择") }
                }
                if (missing > 0) {
                    Text("有 $missing 项成员不在当前资料库中。先移除不可用成员才能保存，取消会保留原列表。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !busy, onClick = { selection = selection.filter { it in available } }) { Text("移除 $missing 个不可用成员") }
                }
                Text("新增内容按选择顺序加入；清空并保存后，可以改为节目或书籍集合。", style = MaterialTheme.typography.bodySmall)
                LazyColumn(
                    Modifier.weight(1f, fill = false)
                        .heightIn(max = dialogScrollMaxHeight(360.dp, reservedHeight = 320.dp))
                        .testTag("playlist_item_picker"),
                    state = savedLibraryListState(),
                ) {
                    if (visible.isEmpty()) item { Text(if (episodes.isEmpty()) "当前资料库还没有单集。先添加 RSS，再回来整理列表。" else "没有找到相关单集。", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 16.dp)) }
                    items(visible, key = { it.id }) { episode ->
                        val selected = episode.id in selection
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("playlist_item_choice:${episode.id}").toggleable(value = selected, enabled = !busy, role = Role.Checkbox, onValueChange = { checked ->
                                selection = if (checked) selection + episode.id else selection - episode.id
                            }).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = selected, onCheckedChange = null)
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(episode.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                feeds[episode.feedId]?.let { Text(it.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && missing == 0, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                focus.clearFocus()
                keyboard?.hide()
                busy = true; failure = null
                scope.launch {
                    try {
                        val latest = checkNotNull(repository.features.value.playlists.firstOrNull { it.id == playlist.id && it.mode == playlist.mode })
                        val selected = checkNotNull(PlaylistOrderDraft(initialIds, selection.distinct()).commitAgainst(latest.episodeIds, latest.feedIds))
                        repository.setPlaylistItems(playlist.id, selected)
                        notice?.invoke("已保存 ${selection.size} 集")
                        onDismiss()
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        failure = if (repository.features.value.playlists.firstOrNull { it.id == playlist.id }?.episodeIds != initialIds) {
                            "列表内容已更新，请取消后重新打开再选择。"
                        } else "保存失败，请重试。选择的内容已保留。"
                        notice?.invoke(failure!!)
                    } finally { busy = false }
                }
            }) { Text(if (busy) "正在保存…" else "保存 (${selection.size})") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
    )
}
