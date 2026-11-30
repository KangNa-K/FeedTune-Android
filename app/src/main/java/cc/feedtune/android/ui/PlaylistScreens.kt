package cc.feedtune.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Podcasts
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun PlaylistShelf(
    playlists: List<LocalPlaylist>, imported: List<LibraryPlaylist>, episodes: List<Episode>, feeds: Map<String, Feed>,
    onPlaylist: (String) -> Unit, onImported: (String) -> Unit,
) {
    val byId = remember(episodes) { episodes.associateBy { it.id } }
    val cardWidth = (176 * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)).dp
    LazyRow(state = savedLibraryListState(), contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(playlists.filter { it.isVisible }, key = { "local:${it.id}" }) { playlist ->
            val source = (playlist.episodeIds.mapNotNull(byId::get) + playlist.feedIds.flatMap { id -> episodes.filter { it.feedId == id } }).distinctBy { it.id }
            PlaylistTile(playlist.title, "${playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode)} · ${source.size} 集",
                source, feeds, Modifier.width(cardWidth).animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                ), playlist.artworkUrl, playlist.icon) { onPlaylist(playlist.id) }
        }
        items(imported.filter { it.isVisible }, key = { "imported:${it.id}" }) { playlist ->
            PlaylistTile(
                playlist.name.ifBlank { "未命名播放列表" }, "${playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode)} · 已导入",
                (playlist.episodeIds.mapNotNull(byId::get) + playlist.feedIds.flatMap { id -> episodes.filter { it.feedId == id } }).distinctBy { it.id }, feeds,
                Modifier.width(cardWidth).testTag("imported_playlist:${playlist.id}").animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                ), playlist.artworkUrl, playlist.icon,
            ) { onImported(playlist.id) }
        }
    }
}

@Composable
private fun PlaylistTile(
    title: String, subtitle: String, source: List<Episode>, feeds: Map<String, Feed>, modifier: Modifier = Modifier,
    artworkUrl: String? = null, icon: String = "", onClick: () -> Unit,
) {
    Surface(onClick = onClick, modifier = modifier, shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PlaylistCover(source, feeds, Modifier.fillMaxWidth().aspectRatio(1f), artworkUrl, icon)
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun PlaylistCover(
    source: List<Episode>, feeds: Map<String, Feed>, modifier: Modifier = Modifier, artworkUrl: String? = null, icon: String = "",
) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(20.dp))) {
        when {
            !artworkUrl.isNullOrBlank() -> Artwork(artworkUrl, "", Modifier.fillMaxSize().testTag("playlist_custom_artwork"), corner = 20.dp)
            icon.isNotBlank() -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.secondaryContainer)) {
                PlaylistSymbol(icon, Modifier.fillMaxSize())
            }
            else -> PlaylistContentCover(source, feeds, Modifier.fillMaxSize())
        }
        if (!artworkUrl.isNullOrBlank() && icon.isNotBlank()) Surface(
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size((minOf(maxWidth, maxHeight) * .35f).coerceIn(24.dp, 40.dp)),
            shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer,
        ) { PlaylistSymbol(icon, Modifier.fillMaxSize()) }
    }
}

@Composable
private fun PlaylistSymbol(value: String, modifier: Modifier) {
    val vector = when (value.trim().lowercase()) {
        "dot.radiowaves.left.and.right", "mic", "mic.fill", "podcasts" -> Icons.Outlined.Podcasts
        "music.note", "music.note.list", "music.note.house" -> Icons.Outlined.MusicNote
        "heart", "heart.fill" -> Icons.Outlined.FavoriteBorder
        "star", "star.fill" -> Icons.Outlined.StarBorder
        "folder", "folder.fill" -> Icons.Outlined.Folder
        "book", "book.fill", "books.vertical", "books.vertical.fill" -> Icons.AutoMirrored.Outlined.MenuBook
        "headphones" -> Icons.Outlined.Headphones
        else -> if (value.all { it.isLetterOrDigit() && it.code < 128 || it in "._-" }) Icons.AutoMirrored.Outlined.QueueMusic else null
    }
    BoxWithConstraints(modifier.testTag("playlist_custom_icon"), contentAlignment = Alignment.Center) {
        val size = minOf(maxWidth, maxHeight) * .55f
        if (vector != null) Icon(vector, null, Modifier.size(size), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        else Text(value, fontSize = with(LocalDensity.current) { size.toSp() }, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

@Composable
private fun PlaylistContentCover(source: List<Episode>, feeds: Map<String, Feed>, modifier: Modifier = Modifier) {
    if (source.isEmpty()) {
        Box(modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Outlined.QueueMusic, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    } else if (source.size < 4) {
        val first = source.first()
        Artwork(first.artworkUrl ?: feeds[first.feedId]?.artworkUrl, first.title, modifier, corner = 20.dp)
    } else Column(modifier.clip(RoundedCornerShape(20.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        source.take(4).chunked(2).forEach { pair ->
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                pair.forEach { episode -> Artwork(episode.artworkUrl ?: feeds[episode.feedId]?.artworkUrl, episode.title, Modifier.weight(1f).aspectRatio(1f), corner = 0.dp) }
            }
        }
    }
}

@Composable
internal fun PlaylistManagerScreen(
    mode: PlaybackMode, playlists: List<LocalPlaylist>, imported: List<LibraryPlaylist>, episodes: List<Episode>, feeds: Map<String, Feed>,
    onBack: (() -> Unit)?, onPlaylist: (String) -> Unit, onImported: (String) -> Unit,
) {
    val repository = LocalContentRepository.current
    val notice = LocalLibraryNotice.current
    var create by rememberSaveable { mutableStateOf(false) }
    var pendingCreatedId by remember { mutableStateOf<String?>(null) }
    val byId = remember(episodes) { episodes.associateBy { it.id } }
    LazyColumn(state = savedLibraryListState(), modifier = Modifier.testTag("playlist_manager"), contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
        if (onBack != null) item(key = "back") { CollectionBack(onBack) }
        item(key = "heading") { LibrarySectionHeading("播放列表", "${mode.label} · ${playlists.size} 个本地列表", action = "新建", onAction = { create = true }) }
        if (playlists.isEmpty()) item(key = "empty") {
            EmptyLibraryState(
                "留一张，给喜欢的声音", "把当前${mode.label}资料库中的单集加入列表，按自己的顺序播放。",
                icon = Icons.AutoMirrored.Outlined.QueueMusic, actionLabel = "新建播放列表", onAction = { create = true },
            )
        }
        items(playlists, key = { "local:${it.id}" }) { playlist ->
            val source = (playlist.episodeIds.mapNotNull(byId::get) + playlist.feedIds.flatMap { id -> episodes.filter { it.feedId == id } }).distinctBy { it.id }
            Surface(
                onClick = { onPlaylist(playlist.id) }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp).fillMaxWidth().testTag("playlist:${playlist.id}").animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                ),
                shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    PlaylistCover(source, feeds, Modifier.size(76.dp), playlist.artworkUrl, playlist.icon)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(playlist.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode)} · ${source.size} 集${if (playlist.isVisible) "" else " · 首页已隐藏"}",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.AutoMirrored.Outlined.QueueMusic, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (imported.isNotEmpty()) {
            item(key = "imported_heading") { LibrarySectionHeading("已导入的播放列表", "保留导入时的订阅与单集成员") }
            items(imported, key = { "imported:${it.id}" }) { playlist ->
                val source = (playlist.episodeIds.mapNotNull(byId::get) + playlist.feedIds.flatMap { id -> episodes.filter { it.feedId == id } }).distinctBy { it.id }
                Surface(onClick = { onImported(playlist.id) }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp).fillMaxWidth().testTag("imported_playlist:${playlist.id}").animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                ),
                    shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        PlaylistCover(source, feeds, Modifier.size(76.dp), playlist.artworkUrl, playlist.icon)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(playlist.name.ifBlank { "未命名播放列表" }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
    if (create) CompositionLocalProvider(LocalPlaylistModeLabel provides mode.label) {
        PlaylistNameDialog(title = "新建播放列表", onDismiss = { create = false; pendingCreatedId = null }, onSubmit = { name ->
            // Wait for the observed list before navigating; Room can return before its StateFlow emits.
            val id = pendingCreatedId ?: repository.createPlaylist(name, mode).also { pendingCreatedId = it }
            if (repository.features.value.playlists.firstOrNull { it.id == id }?.title?.let { it != name } == true) {
                repository.renamePlaylist(id, name)
            }
            checkNotNull(withTimeoutOrNull(5_000) { repository.features.first { state -> state.playlists.any { it.id == id && it.mode == mode } } })
            pendingCreatedId = null
            notice?.invoke("已创建「$name」")
            onPlaylist(id)
        })
    }
}

@Composable
internal fun PlaylistDetailScreen(
    playlist: LocalPlaylist, episodes: List<Episode>, feeds: Map<String, Feed>, offlineIds: Set<String>,
    playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController, onBack: () -> Unit,
) {
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    val notice = LocalLibraryNotice.current
    val kind = playlistContentKind(playlist.feedIds, playlist.episodeIds)
    val episodeActionsAllowed = kind == PlaylistContentKind.EMPTY || kind == PlaylistContentKind.EPISODES
    val available = remember(episodes) { episodes.associateBy { it.id } }
    val serverIds = remember(playlist.episodeIds) { playlist.episodeIds.distinct() }
    val missingEpisodes = playlist.episodeIds.count { it !in available }
    val missingFeeds = playlist.feedIds.count { it !in feeds }
    // The detail screen can appear before Room publishes the first membership update.
    // Keying by the saved IDs prevents a stale empty draft from shadowing visible rows.
    var order by remember(playlist.id, serverIds) { mutableStateOf(serverIds) }
    val source = remember(order, available, playlist.feedIds) {
        (order.mapNotNull(available::get) + playlist.feedIds.flatMap { id -> orderedEpisodes(episodes.filter { it.feedId == id }, playlist.mode) }).distinctBy { it.id }
    }
    var editInfo by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var editFeeds by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var rename by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var deleting by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var choosing by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var editing by rememberSaveable(playlist.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var deleteFailure by remember { mutableStateOf(false) }
    var keepKind by rememberSaveable(playlist.id) { mutableStateOf<String?>(null) }
    var memberFailure by remember { mutableStateOf<String?>(null) }
    var draggedId by remember { mutableStateOf<String?>(null) }
    var dragDraft by remember { mutableStateOf<PlaylistOrderDraft?>(null) }
    var dragY by remember { mutableStateOf(0f) }
    var listTop by remember { mutableStateOf(0f) }
    val listState = savedLibraryListState()

    fun latestIds(): List<String> = repository.features.value.playlists
        .firstOrNull { it.id == playlist.id && it.mode == playlist.mode }?.episodeIds.orEmpty()

    LaunchedEffect(kind) {
        if (!episodeActionsAllowed) {
            choosing = false; editing = false; draggedId = null; dragDraft = null
        }
    }

    LaunchedEffect(serverIds) {
        if (dragDraft?.baseIds?.let { it != serverIds } == true) {
            draggedId = null; dragDraft = null
            notice?.invoke("列表已在其他操作中更新，已取消本次拖动。")
        }
        if (dragDraft == null) order = serverIds
    }
    val persistDraft: (PlaylistOrderDraft) -> Unit = { draft ->
        val latest = latestIds()
        val next = draft.commitAgainst(latest)
        if (next == null) {
            order = latest
            notice?.invoke("列表已更新，请按最新内容重新排序。")
        } else if (!busy && next != latest) {
            order = next; busy = true
            scope.launch {
                try {
                    check(repository.features.value.playlists.any { it.id == playlist.id && it.mode == playlist.mode && it.feedIds.isEmpty() })
                    check(draft.commitAgainst(latestIds()) != null)
                    repository.setPlaylistItems(playlist.id, next)
                    checkNotNull(withTimeoutOrNull(5_000) { repository.features.first { state ->
                        state.playlists.firstOrNull { it.id == playlist.id }?.episodeIds == next
                    } })
                    order = next
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    order = latestIds()
                    notice?.invoke("列表更新失败，已恢复保存的顺序。")
                } finally { busy = false }
            }
        } else if (!busy) {
            order = latest
        }
    }
    val persist: (List<String>) -> Unit = { next -> persistDraft(PlaylistOrderDraft(serverIds, next)) }
    val move: (String, Int) -> Unit = { id, delta ->
        val from = order.indexOf(id)
        val target = from + delta
        if (!busy && from >= 0 && target in order.indices) {
            val next = order.toMutableList().apply { add(target, removeAt(from)) }
            persist(next)
        }
    }
    val latestMoveDrag by rememberUpdatedState<(String) -> Unit> { targetId ->
        val id = draggedId
        if (id != null) dragDraft?.move(id, targetId)?.let { draft -> dragDraft = draft; order = draft.ids }
    }
    val latestBeginDrag by rememberUpdatedState<(String, Float) -> Unit> { id, pointerY ->
        val latest = latestIds()
        if (!busy && latest == serverIds && id in latest) {
            dragDraft = PlaylistOrderDraft(latest)
            draggedId = id
            dragY = pointerY
        }
    }
    val latestEndDrag by rememberUpdatedState {
        val draft = dragDraft
        draggedId = null; dragDraft = null
        if (draft != null) persistDraft(draft)
    }
    val latestCancelDrag by rememberUpdatedState {
        if (dragDraft != null) order = latestIds()
        draggedId = null; dragDraft = null
    }
    // Keep moving at the edges while the finger stays still. The item keys keep the dragged row stable.
    LaunchedEffect(draggedId) {
        if (draggedId == null) return@LaunchedEffect
        while (draggedId != null) {
            val info = listState.layoutInfo
            val margin = 80f
            val velocity = when {
                dragY < info.viewportStartOffset + margin -> -14f
                dragY > info.viewportEndOffset - margin -> 14f
                else -> 0f
            }
            if (velocity != 0f) listState.scrollBy(velocity)
            val target = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                item.key.toString().startsWith("episode:") && dragY >= item.offset && dragY <= item.offset + item.size
            }
            target?.let { latestMoveDrag(it.key.toString().removePrefix("episode:")) }
            delay(32)
        }
    }
    LazyColumn(state = listState, modifier = Modifier.testTag("playlist_detail").onGloballyPositioned { listTop = it.positionInRoot().y }, contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
        item(key = "back") { CollectionBack(onBack) }
        item(key = "header") {
            Surface(Modifier.padding(horizontal = 20.dp).fillMaxWidth(), shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.secondaryContainer) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    PlaylistCover(source, feeds, Modifier.size(112.dp), playlist.artworkUrl, playlist.icon)
                    Text("${playlistKindLabel(kind, playlist.mode)} · ${playlist.mode.label}", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.testTag("playlist_type"))
                    Text(playlist.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                        lineHeight = 1.35.em, softWrap = true,
                        modifier = Modifier.fillMaxWidth().testTag("playlist_title").semantics { heading() })
                    Text("${source.size} 集 · ${listeningDuration(source.sumOf(::episodeDuration))}", style = MaterialTheme.typography.bodyMedium)
                    if (kind == PlaylistContentKind.FEEDS) Text("${playlist.feedIds.size} 个${playlist.mode.itemLabel} · 自动包含后续新内容", style = MaterialTheme.typography.bodyMedium)
                    if (missingEpisodes + missingFeeds > 0) Text("有 ${missingEpisodes + missingFeeds} 项成员不在当前资料库中，暂时无法播放。编辑时会提示处理，不会自动移除。", style = MaterialTheme.typography.bodySmall)
                    if (source.isNotEmpty()) Button(
                        onClick = { playback.play(source.first(), source) }, modifier = Modifier.heightIn(min = 56.dp),
                    ) { Icon(Icons.Outlined.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("按列表顺序播放") }
                    TextButton(onClick = { rename = true }, enabled = !busy && draggedId == null, modifier = Modifier.heightIn(min = 48.dp).testTag("playlist_rename")) {
                        Icon(Icons.Outlined.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("重命名")
                    }
                }
            }
        }
        item(key = "actions") {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { editInfo = true }, enabled = !busy) { Text("封面、图标与可见性") }
                if (kind == PlaylistContentKind.MIXED) {
                    Text("这个旧列表同时包含${playlist.mode.itemLabel}和单集。请明确保留一种成员类型后再编辑；现有成员仍可播放。", color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("playlist_mixed_warning"))
                    if (playlist.mode != PlaybackMode.MUSIC) TextButton(enabled = !busy, onClick = { keepKind = PlaylistContentKind.FEEDS.name }) {
                        Text("保留${playlist.mode.itemLabel}集合，移除 ${playlist.episodeIds.size} 个单集成员")
                    }
                    TextButton(enabled = !busy, onClick = { keepKind = PlaylistContentKind.EPISODES.name }) {
                        Text("保留单集列表，移除 ${playlist.feedIds.size} 个订阅成员")
                    }
                }
                if (playlist.mode != PlaybackMode.MUSIC && kind != PlaylistContentKind.MIXED) FilledTonalButton(
                    onClick = { editFeeds = true }, enabled = !busy, modifier = Modifier.testTag("playlist_manage_feeds"),
                ) {
                    Text(if (kind == PlaylistContentKind.EPISODES) "改为${playlist.mode.itemLabel}集合…" else "管理${playlist.mode.itemLabel}集合 (${playlist.feedIds.size})")
                }
                if (episodeActionsAllowed) FilledTonalButton(onClick = { choosing = true }, enabled = !busy && draggedId == null, modifier = Modifier.heightIn(min = 48.dp).testTag("playlist_add_items")) {
                    Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text("添加 / 移除单集")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    if (episodeActionsAllowed) TextButton(onClick = { editing = !editing }, enabled = !busy && draggedId == null && missingEpisodes == 0, modifier = Modifier.heightIn(min = 48.dp).testTag("playlist_edit_order")) { Text(if (editing) "完成排序" else "调整单集顺序") }
                    TextButton(onClick = { deleting = true }, enabled = !busy && draggedId == null, modifier = Modifier.heightIn(min = 48.dp).testTag("playlist_delete")) {
                        Icon(Icons.Outlined.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("删除列表", color = MaterialTheme.colorScheme.error)
                    }
                }
                if (editing && episodeActionsAllowed) Text("长按每集下方的拖动柄调整顺序，也可以使用上移、下移按钮。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (missingEpisodes > 0 && episodeActionsAllowed) Text("整理单集成员并处理不可用项后，即可调整顺序。", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (source.isEmpty()) item(key = "empty") {
            if (kind == PlaylistContentKind.FEEDS) EmptyLibraryState("集合暂无可播放内容", "在成员管理中调整${playlist.mode.itemLabel}，或刷新订阅获取新的单集。",
                icon = Icons.AutoMirrored.Outlined.QueueMusic, actionLabel = "管理${playlist.mode.itemLabel}集合", actionEnabled = !busy, onAction = { editFeeds = true })
            else if (episodeActionsAllowed) EmptyLibraryState("列表里还没有声音", "从当前${playlist.mode.label}资料库选择单集；节目或书籍集合需保持为空后再添加订阅成员。",
                icon = Icons.AutoMirrored.Outlined.QueueMusic, actionLabel = "管理单集", actionEnabled = !busy, onAction = { choosing = true })
        }
        items(source, key = { "episode:${it.id}" }, contentType = { "playlist_episode" }) { episode ->
            val index = order.indexOf(episode.id)
            var handleTop by remember(episode.id) { mutableStateOf(0f) }
            Column(
                Modifier.testTag("playlist_episode:${episode.id}").padding(horizontal = 20.dp, vertical = 2.dp).clip(RoundedCornerShape(12.dp))
                    .animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec())
                    .background(if (draggedId == episode.id) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)
                    .semantics {
                        if (editing && episodeActionsAllowed && !busy && missingEpisodes == 0) customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction("上移") { move(episode.id, -1); true })
                            if (index < order.lastIndex) add(CustomAccessibilityAction("下移") { move(episode.id, 1); true })
                            add(CustomAccessibilityAction("从列表移除") { persist(order - episode.id); true })
                        }
                    },
            ) {
                EpisodeRow(
                    episode, feeds[episode.feedId], episode.id in offlineIds, downloads, controller,
                    // Custom lists always keep the user's order, including audiobook mode.
                    onPlay = { playback.play(episode, source) }, onEnqueue = { playback.enqueue(episode) },
                )
                if (editing && episodeActionsAllowed && missingEpisodes == 0 && episode.id in order) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f).padding(start = 10.dp))
                    IconButton(onClick = { move(episode.id, -1) }, enabled = !busy && draggedId == null && index > 0,
                        modifier = Modifier.size(48.dp).testTag("playlist_move_up:${episode.id}")) { Icon(Icons.Outlined.ArrowUpward, "上移${episode.title}") }
                    IconButton(onClick = { move(episode.id, 1) }, enabled = !busy && draggedId == null && index >= 0 && index < order.lastIndex,
                        modifier = Modifier.size(48.dp).testTag("playlist_move_down:${episode.id}")) { Icon(Icons.Outlined.ArrowDownward, "下移${episode.title}") }
                    IconButton(onClick = { persist(order - episode.id) }, enabled = !busy && draggedId == null, modifier = Modifier.size(48.dp)) { Icon(Icons.Outlined.DeleteOutline, "从列表移除${episode.title}") }
                    Box(
                        Modifier.size(48.dp).testTag("playlist_drag:${episode.id}").onGloballyPositioned { handleTop = it.positionInRoot().y }
                            .semantics { contentDescription = "长按拖动${episode.title}，或使用上移下移按钮" }
                            .pointerInput(playlist.id, episode.id, busy) {
                                if (!busy) detectDragGesturesAfterLongPress(
                                    onDragStart = { position -> latestBeginDrag(episode.id, handleTop - listTop + position.y) },
                                    onDrag = { change, amount -> change.consume(); dragY += amount.y },
                                    onDragEnd = { latestEndDrag() },
                                    onDragCancel = { latestCancelDrag() },
                                )
                            }, contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Outlined.DragHandle, null, tint = MaterialTheme.colorScheme.primary) }
                }
            }
        }
    }
    if (editInfo) CollectionEditor(playlist) { editInfo = false }
    if (editFeeds) CollectionFeedsEditor(playlist, feeds, onDismiss = { editFeeds = false }, onManageEpisodes = { choosing = true })
    if (choosing && episodeActionsAllowed) PlaylistItemsDialog(playlist, episodes, feeds, onDismiss = { choosing = false })
    if (keepKind != null) FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) { keepKind = null; memberFailure = null } },
        title = { Text("确定整理成员类型？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (keepKind == PlaylistContentKind.FEEDS.name) "将从列表移除 ${playlist.episodeIds.size} 个单集成员，保留 ${playlist.feedIds.size} 个${playlist.mode.itemLabel}。"
                else "将从列表移除 ${playlist.feedIds.size} 个订阅成员，保留 ${playlist.episodeIds.size} 个单集。")
            Text("只调整这个列表的成员关系，资料库中的订阅、单集和下载会保留。")
            memberFailure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            busy = true; memberFailure = null
            scope.launch {
                try {
                    val latest = checkNotNull(repository.features.value.playlists.firstOrNull { it.id == playlist.id && it.mode == playlist.mode })
                    check(latest.feedIds == playlist.feedIds && latest.episodeIds == playlist.episodeIds)
                    if (keepKind == PlaylistContentKind.FEEDS.name) repository.setPlaylistItems(playlist.id, emptyList())
                    else repository.setPlaylistFeeds(playlist.id, emptyList())
                    keepKind = null
                    notice?.invoke("成员类型已整理")
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    memberFailure = "未能整理成员，列表可能已更新，请取消后重试。"
                } finally { busy = false }
            }
        }) { Text("确认移除") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { keepKind = null; memberFailure = null }) { Text("保留原列表") } },
    )
    if (rename) CompositionLocalProvider(LocalPlaylistModeLabel provides playlist.mode.label) {
        PlaylistNameDialog("重命名播放列表", playlist.title, "保存", onDismiss = { rename = false }, onSubmit = { name ->
            repository.renamePlaylist(playlist.id, name)
            notice?.invoke("已重命名为「$name」")
        })
    }
    if (deleting) FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) deleting = false }, title = { Text("删除播放列表？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("删除「${playlist.title}」后，订阅、单集和下载仍会保留。")
            if (deleteFailure) Text("删除失败，请重试。", color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            busy = true; deleteFailure = false
            scope.launch {
                try {
                    repository.deletePlaylist(playlist.id)
                    notice?.invoke("已删除播放列表")
                    onBack()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    deleteFailure = true; notice?.invoke("播放列表删除失败，请重试。")
                } finally { busy = false }
            }
        }) { Text(if (busy) "正在删除…" else "删除", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(enabled = !busy, onClick = { deleting = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("保留") } },
    )
}

/** Imported backup collections keep their feed/episode membership and are intentionally read-only. */
@Composable
internal fun PlaylistImportedDetail(
    playlist: LibraryPlaylist, episodes: List<Episode>, feeds: Map<String, Feed>, offlineIds: Set<String>,
    playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController,
    query: String = "", onBack: (() -> Unit)? = null, onFeed: (Feed) -> Unit,
) {
    val byId = remember(episodes) { episodes.associateBy { it.id } }
    val memberFeeds = remember(playlist.feedIds, feeds) { playlist.feedIds.distinct().mapNotNull(feeds::get) }
    val memberEpisodes = remember(playlist.episodeIds, byId) { playlist.episodeIds.distinct().mapNotNull(byId::get) }
    val source = remember(memberEpisodes, query, feeds) { memberEpisodes.filter { it.matches(query, feeds[it.feedId]) } }
    val visibleFeeds = remember(memberFeeds, query) { memberFeeds.filter { it.matches(query) } }
    val missing = playlist.feedIds.distinct().size - memberFeeds.size + playlist.episodeIds.distinct().size - memberEpisodes.size
    val counts = remember(episodes) { episodes.groupingBy { it.feedId }.eachCount() }
    LazyColumn(state = savedLibraryListState(), modifier = Modifier.testTag("imported_playlist_detail"), contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
        if (onBack != null) item(key = "back") { CollectionBack(onBack) }
        item(key = "header") {
            Surface(Modifier.padding(20.dp).fillMaxWidth(), shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    PlaylistCover(memberEpisodes, feeds, Modifier.size(112.dp), playlist.artworkUrl, playlist.icon)
                    Text("${playlistKindLabel(playlistContentKind(playlist.feedIds, playlist.episodeIds), playlist.mode)} · 已导入 · ${playlist.mode.label}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(playlist.name.ifBlank { "未命名播放列表" }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
                    Text("${memberFeeds.size} 个订阅 · ${memberEpisodes.size} 集", style = MaterialTheme.typography.bodyMedium)
                    if (missing > 0) Text("有 $missing 项成员不在当前资料库中，暂时无法显示。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (source.isNotEmpty()) Button(onClick = { playback.play(source.first(), source) }, modifier = Modifier.heightIn(min = 56.dp)) {
                        Icon(Icons.Outlined.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("按导入顺序播放")
                    }
                }
            }
        }
        if (visibleFeeds.isEmpty() && source.isEmpty()) item(key = "empty") {
            EmptyLibraryState(if (query.isBlank()) "播放列表暂无可显示的内容" else "没有匹配的内容", if (query.isBlank()) "这个已导入列表没有可用成员，部分内容可能已从资料库移除。" else "换个标题、作者或订阅名称再试试。", icon = Icons.AutoMirrored.Outlined.QueueMusic)
        }
        if (visibleFeeds.isNotEmpty()) {
            item(key = "feeds_heading") { LibrarySectionHeading("${playlist.mode.itemLabel}成员", "${visibleFeeds.size} 个订阅") }
            item(key = "feeds") {
                LazyRow(state = savedLibraryListState(), contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(visibleFeeds, key = { it.id }) { feed ->
                        FeedTile(
                            feed, counts[feed.id] ?: 0,
                            Modifier.width((160 * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)).dp).animateItem(
                                fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                            ),
                        ) { onFeed(feed) }
                    }
                }
            }
        }
        if (source.isNotEmpty()) item(key = "episodes_heading") { LibrarySectionHeading("单集成员", "${source.size} 集 · 导入时的顺序") }
        items(source, key = { "episode:${it.id}" }) { episode ->
            EpisodeRow(episode, feeds[episode.feedId], episode.id in offlineIds, downloads, controller,
                onPlay = { playback.play(episode, source) }, onEnqueue = { playback.enqueue(episode) }, modifier = Modifier.padding(horizontal = 20.dp, vertical = 1.dp)
                    .animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec()))
        }
    }
}
