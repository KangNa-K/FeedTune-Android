package cc.feedtune.android.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode

@Composable
internal fun UpdatesCollectionScreen(
    episodes: List<Episode>, feeds: Map<String, Feed>, mode: PlaybackMode, offline: Set<String>,
    playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController, onBack: () -> Unit,
    undockedContentWidth: Dp? = null, sidePlayerVisible: Boolean = false,
) {
    var filter by rememberSaveable(mode.name) { mutableStateOf(UpdatesFilter.NEW) }
    var search by rememberSaveable(mode.name) { mutableStateOf("") }
    var offlineOnly by rememberSaveable(mode.name) { mutableStateOf(false) }
    var order by rememberSaveable(mode.name) { mutableStateOf(FeedEpisodeOrder.DEFAULT) }
    val source = remember(episodes, feeds, filter, search, offlineOnly, offline, order) {
        val matching = updateEpisodes(episodes, filter).filter {
            it.matches(search, feeds[it.feedId]) && (!offlineOnly || it.id in offline)
        }
        when (order) {
            FeedEpisodeOrder.DEFAULT -> matching
            FeedEpisodeOrder.TITLE -> matching.sortedBy { it.title.lowercase() }
            FeedEpisodeOrder.OLDEST -> matching.sortedBy { if (it.publishedAt > 0) it.publishedAt else Long.MAX_VALUE }
        }
    }
    val newItems = source.filter { it.newEpisodesDismissedAt == null }
    val dismissedItems = source.filter { it.newEpisodesDismissedAt != null }
    var pendingDismiss by remember { mutableStateOf<Boolean?>(null) }
    var pendingIds by remember { mutableStateOf(emptySet<String>()) }
    // Apply confirmation only to the chosen IDs that still have the expected state.
    val pendingItems = episodes.filter {
        it.id in pendingIds && !it.played && when (pendingDismiss) {
            true -> it.newEpisodesDismissedAt == null
            false -> it.newEpisodesDismissedAt != null
            null -> false
        }
    }
    val listState = savedLibraryListState()
    val cardScroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val resume = source.firstOrNull { it.positionMs > 0 }
    val play: () -> Unit = {
        (resume ?: source.firstOrNull())?.let { playFromList(playback, it, source, mode) }
    }
    val actions: @Composable (Boolean, DetailSortControl?) -> Unit = { horizontal, sort ->
        val ink = if (horizontal) colors.onSurfaceVariant else colors.onPrimaryContainer
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = play, enabled = source.isNotEmpty(), shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = colors.primary, contentColor = colors.onPrimary),
                contentPadding = PaddingValues(horizontal = 18.dp),
                modifier = (if (horizontal) Modifier else Modifier.weight(1f))
                    .heightIn(min = if (horizontal) 48.dp else 64.dp).testTag("updates_play_all"),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(24.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (resume != null) "继续" else if (horizontal) "播放全部" else "播放",
                    style = MaterialTheme.typography.titleMedium, maxLines = 1)
            }
            if (sort != null) DetailFilterSortCapsule("updates", filter = { interaction, width ->
                UpdatesFilterMenu(filter, { filter = it }, offlineOnly, { offlineOnly = !offlineOnly }, ink, groupInteraction = interaction, groupWidth = width)
            }, sort = sort) else UpdatesFilterMenu(filter, { filter = it }, offlineOnly, { offlineOnly = !offlineOnly }, ink,
                Modifier.width(48.dp).height(if (horizontal) 48.dp else 64.dp)
                    .background(ink.copy(alpha = if (filter == UpdatesFilter.NEW && !offlineOnly) .08f else .18f), CircleShape))
            androidx.compose.foundation.layout.Box {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }, modifier = Modifier.width(48.dp).height(if (horizontal) 48.dp else 64.dp)
                    .background(ink.copy(alpha = .08f), CircleShape).testTag("updates_actions")) {
                    Icon(Icons.Outlined.MoreHoriz, "新单集操作", tint = ink)
                }
                FeedTuneDropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("清除当前筛选的新单集 (${newItems.size})") }, enabled = newItems.isNotEmpty(),
                        leadingIcon = { Icon(Icons.Outlined.ClearAll, null) },
                        onClick = { open = false; pendingIds = newItems.map { it.id }.toSet(); pendingDismiss = true },
                        modifier = Modifier.testTag("updates_clear_filtered"))
                    DropdownMenuItem(text = { Text("恢复当前筛选的新单集 (${dismissedItems.size})") }, enabled = dismissedItems.isNotEmpty(),
                        leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                        onClick = { open = false; pendingIds = dismissedItems.map { it.id }.toSet(); pendingDismiss = false },
                        modifier = Modifier.testTag("updates_restore_filtered"))
                    if (search.isNotBlank() || offlineOnly || filter != UpdatesFilter.NEW) DropdownMenuItem(text = { Text("重置筛选") },
                        leadingIcon = { Icon(Icons.Outlined.FilterList, null) },
                        onClick = { open = false; search = ""; offlineOnly = false; filter = UpdatesFilter.NEW })
                }
            }
        }
    }
    val card: @Composable (Modifier, Boolean, Boolean, Dp?) -> Unit = { modifier, scrollable, horizontal, compactHeight ->
        Surface(modifier.testTag("updates_detail_card"), shape = RoundedCornerShape(if (horizontal) 0.dp else 32.dp),
            color = if (horizontal) colors.surface else colors.primaryContainer,
            contentColor = if (horizontal) colors.onSurface else colors.onPrimaryContainer) {
            Column(Modifier.fillMaxWidth().then(if (scrollable) Modifier.fillMaxHeight() else Modifier).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.fillMaxWidth().then(if (scrollable) Modifier.weight(1f).verticalScroll(cardScroll) else Modifier),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (LocalCompactPageTitle.current == null) IconButton(onClick = onBack, modifier = Modifier.size(48.dp).testTag("updates_back")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回")
                    }
                    if (horizontal) Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        UpdatesArtwork(Modifier.size(136.dp))
                        UpdatesInformation(source.size, mode, filter, offlineOnly, horizontal = true, modifier = Modifier.weight(1f))
                    } else {
                        UpdatesArtwork(Modifier.fillMaxWidth().aspectRatio(1f))
                        UpdatesInformation(source.size, mode, filter, offlineOnly, horizontal = false)
                    }
                }
                if (!horizontal) actions(false, null)
            }
        }
    }
    EpisodeDetailLayout("updates_detail", undockedContentWidth, sidePlayerVisible, listState, "updates:${mode.name}", card = card) { modifier, header, collapsing ->
        EpisodeDetailList(
            scopeId = "updates:${mode.name}", mode = mode, source = episodes, visible = source, query = search,
            onQuery = { search = it }, filterKey = filter to offlineOnly, order = order, onOrder = { order = it },
            offlineIds = offline, playback = playback, downloads = downloads, controller = controller,
            feedForEpisode = { feeds[it.feedId] }, listState = listState, modifier = modifier,
            header = header, collapsingHeader = collapsing, expandedControls = { sort -> actions(true, sort) },
            compactHeader = { sort ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("updates_detail_compact_header"), verticalAlignment = Alignment.CenterVertically) {
                    if (LocalCompactPageTitle.current == null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
                    if (LocalCompactPageTitle.current != "新单集") Text("新单集", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    else Spacer(Modifier.weight(1f))
                    DetailFilterSortCapsule("updates", filter = { interaction, width ->
                        UpdatesFilterMenu(filter, { filter = it }, offlineOnly, { offlineOnly = !offlineOnly }, colors.onSurfaceVariant, groupInteraction = interaction, groupWidth = width)
                    }, sort = sort)
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = play, enabled = source.isNotEmpty(),
                        modifier = Modifier.size(48.dp).background(colors.primary, CircleShape).testTag("updates_detail_compact_play")) {
                        Icon(Icons.Outlined.PlayArrow, "播放新单集", tint = colors.onPrimary)
                    }
                }
            },
            tagPrefix = "updates", searchTag = "updates_search", searchPlaceholder = "筛选标题、作者或节目", searchDescription = "搜索新单集",
            emptyTitle = if (filter == UpdatesFilter.DISMISSED) "暂无已清除的未播放内容" else "暂无符合条件的新单集",
            emptyMessage = "刷新订阅获取新内容，或调整上方筛选条件。",
        )
    }
    if (pendingDismiss != null) FeedTuneAlertDialog(
        onDismissRequest = { pendingDismiss = null; pendingIds = emptySet() },
        title = { Text(if (pendingDismiss == true) "清除新单集状态？" else "恢复新单集状态？") },
        text = { Text(if (pendingDismiss == true) "将清除所选 ${pendingItems.size} 集的新单集状态。可以在“已清除”中恢复，收听进度保持原样。"
            else "将所选 ${pendingItems.size} 集恢复到新单集，收听进度保持原样。") },
        confirmButton = { TextButton(enabled = pendingItems.isNotEmpty(), onClick = {
            val dismissed = pendingDismiss == true
            pendingItems.forEach { controller.dismissNew(it, dismissed) }
            pendingDismiss = null; pendingIds = emptySet()
        }) { Text(if (pendingDismiss == true) "清除" else "恢复") } },
        dismissButton = { TextButton(onClick = { pendingDismiss = null; pendingIds = emptySet() }) { Text("取消") } },
    )
}

@Composable
private fun UpdatesArtwork(modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = .12f)) {
        androidx.compose.foundation.layout.Box(contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.History, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun UpdatesInformation(count: Int, mode: PlaybackMode, filter: UpdatesFilter, offline: Boolean, horizontal: Boolean, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(mode.label, style = MaterialTheme.typography.labelMedium)
        Text("新单集", style = if (horizontal) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Medium, modifier = Modifier.semantics { heading() })
        Text("未播放的内容集中在这里，随时接着听。清除后可在“已清除”中恢复，收听进度保持原样。", style = MaterialTheme.typography.bodySmall)
        Text("$count 集 · ${filter.label}${if (offline) " · 离线可用" else ""}", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("updates_detail_count"))
    }
}

@Composable
private fun UpdatesFilterMenu(filter: UpdatesFilter, onFilter: (UpdatesFilter) -> Unit, offline: Boolean, onOffline: () -> Unit, ink: Color,
    modifier: Modifier = Modifier, groupInteraction: MutableInteractionSource? = null, groupWidth: Dp? = null) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        val buttonModifier = modifier.testTag("updates_filter_menu")
            .semantics { stateDescription = "${filter.label}${if (offline) " · 离线可用" else ""}" }
        if (groupInteraction != null) CirrusToolbarButton(Icons.Outlined.FilterList, "新单集筛选：${filter.label}",
            filter != UpdatesFilter.NEW || offline, { open = true }, buttonModifier,
            groupPosition = 0, interaction = groupInteraction, width = groupWidth)
        else IconButton(onClick = { open = true }, modifier = buttonModifier) {
            Icon(Icons.Outlined.FilterList, "新单集筛选：${filter.label}", tint = ink)
        }
        FeedTuneDropdownMenu(open, onDismissRequest = { open = false }) {
            UpdatesFilter.entries.forEach { choice ->
                val icon = when (choice) {
                    UpdatesFilter.NEW -> Icons.Outlined.PlayArrow
                    UpdatesFilter.DISMISSED -> Icons.Outlined.History
                    UpdatesFilter.ALL -> Icons.Outlined.FilterList
                }
                DropdownMenuItem(text = { Text(choice.label) },
                    leadingIcon = { Icon(icon, null) },
                    trailingIcon = { if (filter == choice) Icon(Icons.Outlined.Check, "已选中") },
                    onClick = { open = false; onFilter(choice) }, modifier = Modifier.testTag("updates_filter:${choice.name}"))
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text("离线可用") }, trailingIcon = { if (offline) Icon(Icons.Outlined.Check, "已选中") },
                leadingIcon = { Icon(Icons.Outlined.Download, null) },
                onClick = { open = false; onOffline() }, modifier = Modifier.testTag("updates_filter:OFFLINE"))
        }
    }
}
