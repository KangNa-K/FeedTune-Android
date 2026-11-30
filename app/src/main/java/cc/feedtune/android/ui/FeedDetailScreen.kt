package cc.feedtune.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.settings.EpisodePlaybackFilter
import cc.feedtune.android.settings.LibraryLayoutStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal typealias DetailSortControl = @Composable (MutableInteractionSource, Dp) -> Unit

internal enum class FeedEpisodeOrder(val label: String) {
    DEFAULT("默认"), TITLE("标题 A-Z"), OLDEST("最早发布"),
}

private val FeedDetailSplitMinimum = 760.dp
private val FeedEpisodePaneMinimum = 360.dp

internal fun feedDetailCardWidth(undockedWidth: Dp): Dp = (undockedWidth * .30f).coerceIn(300.dp, 340.dp)

internal fun feedDetailCanSplit(undockedWidth: Dp, contentWidth: Dp, fontScale: Float): Boolean {
    val scale = fontScale.coerceAtLeast(1f)
    return undockedWidth >= FeedDetailSplitMinimum * scale &&
        contentWidth >= feedDetailCardWidth(undockedWidth) + LibraryShapes.CardGap + FeedEpisodePaneMinimum * scale
}

@Composable
internal fun FeedDetailScreen(
    feed: Feed, source: List<Episode>, query: String, offlineIds: Set<String>, playback: PlaybackActions,
    downloads: DownloadActions, controller: LibraryUiController, onQuery: ((String) -> Unit)?,
    onDeleteFeed: (() -> Unit)?, undockedContentWidth: Dp? = null, fullContentHeight: Dp? = null,
    sidePlayerVisible: Boolean = false,
) {
    val detailWindowWidth = undockedContentWidth
        ?: with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    var editOpen by rememberSaveable(feed.id) { mutableStateOf(false) }
    if (editOpen) FeedEditor(feed) { editOpen = false }
    val layoutStore = LibraryLayoutStore.get(LocalContext.current)
    val layouts by layoutStore.layouts.collectAsStateWithLifecycle()
    val selectedFilter = (layouts.getValue(feed.mode).feedPlaybackFilters[feed.id] ?: EpisodePlaybackFilter.ALL).label
    val selectFilter: (String) -> Unit = { label ->
        val selected = EpisodePlaybackFilter.entries.first { it.label == label }
        layoutStore.update(feed.mode) { it.copy(feedPlaybackFilters = it.feedPlaybackFilters + (feed.id to selected)) }
    }
    var order by rememberSaveable(feed.id) { mutableStateOf(FeedEpisodeOrder.DEFAULT) }
    val description = remember(feed.description) { cc.feedtune.android.data.FeedText.clean(feed.description) }
    val visible = remember(feed, source, query, selectedFilter, order) {
        val matching = source.filter { it.matches(query, feed) && feedEpisodeMatchesFilter(it, selectedFilter) }
        when (order) {
            FeedEpisodeOrder.DEFAULT -> matching
            FeedEpisodeOrder.TITLE -> matching.sortedBy { it.title.lowercase() }
            FeedEpisodeOrder.OLDEST -> matching.sortedBy { if (it.publishedAt > 0) it.publishedAt else Long.MAX_VALUE }
        }
    }
    // Match iOS detail-page preheating: warm the first two visible provider
    // items while the user is browsing the channel.
    LaunchedEffect(feed.id, visible.firstOrNull()?.id) {
        playback.prefetch(visible.take(2))
    }
    LaunchedEffect(feed.id, feed.sourceUrl, controller) {
        controller.refreshIfNeeded(feed)
    }
    // Keep state above adaptive branches so resizing or opening the dock retains browsing state.
    val listState = savedLibraryListState()
    val count = feedEpisodeCount(feed.sourceEpisodeCount, source.size, feed.nextPage != null)
    // A failed request leaves its cursor unchanged. Remember manual attempts too, so
    // returning to the footer or changing the layout never starts a retry loop.
    var requestedPage by rememberSaveable(feed.id, feed.refreshedAt) { mutableStateOf<String?>(null) }
    val automaticHistory = query.isBlank()
    val loadMoreKey = feedLoadMoreKey(feed, source.size, Triple(query, selectedFilter, order))
    // Start while the last rows are visible, before a fast scroll reaches an empty footer.
    val historyPrefetchKeys = remember(visible, loadMoreKey) {
        visible.takeLast(5).mapTo(hashSetOf<Any>()) { it.id }.apply { add(loadMoreKey) }
    }
    val loadMore: () -> Unit = {
        if (feed.nextPage != null && feed.id !in controller.loadingMoreIds) {
            requestedPage = feed.nextPage
            controller.loadMore(feed)
        }
    }
    LaunchedEffect(feed, loadMoreKey, historyPrefetchKeys, automaticHistory, listState, controller) {
        if (!automaticHistory || feed.nextPage == null) return@LaunchedEffect
        snapshotFlow {
            requestedPage != feed.nextPage &&
                feed.id !in controller.loadingMoreIds && feed.id !in controller.refreshingIds &&
                listState.layoutInfo.visibleItemsInfo.any { it.key in historyPrefetchKeys }
        }.collect { shouldLoad ->
            if (shouldLoad) {
                requestedPage = feed.nextPage
                controller.loadMore(feed, automatic = true)
            }
        }
    }
    val cardScroll = rememberScrollState()
    RefreshXiaoyuzhouAccountCatalogue(feed)
    val cover by rememberCoverTheme(feed.artworkUrl, publish = false)
    val dark = playerDarkTheme(LocalAppSettings.current.theme)
    val colors = remember(cover.seed, dark) { coverPlayerColorScheme(cover.seed, dark) }
    val cardColor = colors.primaryContainer
    val cardInk = colors.onPrimaryContainer
    val cardInset = 20.dp
    val resume = visible.firstOrNull { it.positionMs > 0 && !it.played }
    val playVisible: () -> Unit = {
        val target = resume ?: visible.firstOrNull()
        if (target != null) playFromList(playback, target, visible, feed.mode)
    }
    var detailsOpen by rememberSaveable(feed.id) { mutableStateOf(false) }
    if (detailsOpen) FeedTuneAlertDialog(
        onDismissRequest = { detailsOpen = false }, title = { Text(feed.title) },
        text = {
            Column(Modifier.heightIn(max = dialogScrollMaxHeight(440.dp)).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (feed.author.isNotBlank()) Text(feed.author)
                Text("${feed.mode.label} · $count")
                if (feed.refreshedAt > 0) Text("更新于 ${shortDate(feed.refreshedAt)}")
                if (description.isNotBlank()) Text(description)
            }
        },
        confirmButton = { TextButton(onClick = { detailsOpen = false }) { Text("关闭") } },
    )

    val channelActions: @Composable (Boolean, Boolean, DetailSortControl?) -> Unit = { horizontal, compactCard, sort ->
        val coverActions = !horizontal && compactCard
        val ink = if (coverActions) cardInk else MaterialTheme.colorScheme.onSurfaceVariant
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = playVisible,
                enabled = visible.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (coverActions) colors.primary else MaterialTheme.colorScheme.primary,
                    contentColor = if (coverActions) colors.onPrimary else MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = ink.copy(alpha = .16f), disabledContentColor = ink.copy(alpha = .6f),
                ),
                shape = CircleShape, contentPadding = PaddingValues(horizontal = 18.dp),
                modifier = (if (horizontal) Modifier else Modifier.weight(1f))
                    .heightIn(min = if (horizontal || compactCard) 48.dp else 64.dp).testTag("feed_play_all"),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(24.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (resume != null) "继续" else if (horizontal) "播放全部" else "播放", style = MaterialTheme.typography.titleMedium, maxLines = 1)
            }
            if (sort != null) DetailFilterSortCapsule("feed", filter = { interaction, width ->
                FeedPlaybackFilter(selectedFilter, selectFilter, ink, groupInteraction = interaction, groupWidth = width)
            }, sort = sort) else FeedPlaybackFilter(
                filter = selectedFilter, onFilter = selectFilter, ink = ink,
                modifier = Modifier.width(48.dp).height(if (horizontal || compactCard) 48.dp else 64.dp)
                    .background(ink.copy(alpha = if (selectedFilter == "全部") .08f else .18f), CircleShape),
            )
            Box {
                var menuOpen by remember(feed.id) { mutableStateOf(false) }
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.width(48.dp).height(if (horizontal || compactCard) 48.dp else 64.dp)
                        .then(if (horizontal) Modifier else Modifier.background(ink.copy(alpha = .08f), CircleShape)).testTag("feed_actions"),
                ) { Icon(Icons.Outlined.MoreHoriz, "订阅操作", tint = ink) }
                FeedTuneDropdownMenu(menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (compactCard) DropdownMenuItem(
                        text = { Text("频道信息与简介") }, leadingIcon = { Icon(Icons.Outlined.Info, null) },
                        onClick = { menuOpen = false; detailsOpen = true },
                    )
                    DropdownMenuItem(
                        text = { Text("编辑频道信息") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = { menuOpen = false; editOpen = true },
                    )
                    DropdownMenuItem(
                        text = { Text(if (feed.id in controller.refreshingIds) "正在刷新…" else "刷新订阅") },
                        leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, enabled = feed.id !in controller.refreshingIds,
                        onClick = { menuOpen = false; controller.refresh(feed) },
                    )
                    if (onDeleteFeed != null) DropdownMenuItem(
                        text = { Text("删除订阅", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                        onClick = { menuOpen = false; onDeleteFeed() },
                    )
                }
            }
        }
    }

    val card: @Composable (Modifier, Boolean, Boolean, Dp?) -> Unit = { modifier, scrollable, horizontal, compactHeight ->
        val compactCoverPage = compactHeight != null && detailWindowWidth < 600.dp
        val informationInk = if (compactCoverPage) cardInk else MaterialTheme.colorScheme.onSurface
        val informationSecondary = if (compactCoverPage) colors.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant
        Surface(
            modifier.testTag("feed_detail_card"), shape = RoundedCornerShape(if (horizontal) 0.dp else 32.dp),
            color = if (compactCoverPage) cardColor else MaterialTheme.colorScheme.surface,
            contentColor = informationInk,
        ) {
            Column(
                Modifier.fillMaxWidth().then(if (scrollable) Modifier.fillMaxHeight() else Modifier)
                    .padding(if (horizontal) PaddingValues(horizontal = cardInset, vertical = 16.dp)
                        else if (compactCoverPage) PaddingValues(horizontal = cardInset, vertical = 12.dp) else PaddingValues(cardInset)),
                verticalArrangement = Arrangement.spacedBy(if (compactCoverPage) 8.dp else 16.dp),
            ) {
                if (compactCoverPage) Artwork(feed.artworkUrl, feed.title, Modifier.fillMaxWidth().aspectRatio(1f)
                    .testTag("feed_detail_artwork"), corner = 20.dp, describe = true)
                if (compactCoverPage) CompactFeedInformation(
                    feed, count, description, colors.onSurfaceVariant, Modifier.weight(1f).fillMaxWidth(),
                    onOpen = { detailsOpen = true },
                ) else Column(
                    Modifier.fillMaxWidth().then(if (scrollable) Modifier.weight(1f).verticalScroll(cardScroll) else Modifier),
                    // A tablet that falls back to paging still scrolls its information above fixed actions.
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (horizontal) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.Top) {
                            Artwork(feed.artworkUrl, feed.title, Modifier.size(136.dp).testTag("feed_detail_artwork"), corner = 18.dp, describe = true)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(feed.mode.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(feed.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                                val metadata = listOfNotNull(feed.author.takeIf { it.isNotBlank() }, if (feed.refreshedAt > 0) "更新于 ${shortDate(feed.refreshedAt)}" else null).joinToString(" · ")
                                if (metadata.isNotBlank()) Text(
                                    metadata,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                FeedInlineDescription(
                                    feed.id, description, MaterialTheme.colorScheme.onSurfaceVariant,
                                    collapsedLines = 2, expandedMaxHeight = 144.dp,
                                    footer = {
                                        Text(count, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("feed_detail_count"))
                                    },
                                )
                            }
                        }
                    } else {
                        Artwork(feed.artworkUrl, feed.title, Modifier.fillMaxWidth().aspectRatio(1f)
                            .testTag("feed_detail_artwork"), corner = 20.dp, describe = true)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(color = informationInk.copy(alpha = .06f), contentColor = informationInk, shape = CircleShape) {
                                Text(feed.mode.label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                            }
                            Text(feed.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                            if (feed.author.isNotBlank()) Text(feed.author, style = MaterialTheme.typography.bodySmall, color = informationSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            FeedInlineDescription(feed.id, description, informationSecondary, collapsedLines = 6)
                            if (feed.refreshedAt > 0) Text("更新于 ${shortDate(feed.refreshedAt)}", style = MaterialTheme.typography.bodySmall, color = informationSecondary)
                            Text("${feed.mode.label} · $count", style = MaterialTheme.typography.bodySmall, color = informationSecondary, modifier = Modifier.testTag("feed_detail_count"))
                        }
                    }
                }
                if (!horizontal) channelActions(false, compactCoverPage, null)
            }
        }
    }

    EpisodeDetailLayout("feed_detail", undockedContentWidth, sidePlayerVisible, listState, feed.id,
        showList = query.isNotBlank() || selectedFilter != "全部", card = card) { modifier, header, collapsing ->
        FeedEpisodeList(
            feed, source, visible, query, onQuery, selectedFilter, order, { order = it },
            offlineIds, playback, downloads, controller, loadMore, loadMoreKey, listState, modifier,
            header = header, collapsingHeader = collapsing,
            expandedControls = { sort -> channelActions(true, false, sort) },
            compactHeader = { sort ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("feed_detail_compact_header"), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(feed.artworkUrl, feed.title, Modifier.size(32.dp), corner = 8.dp)
                    if (LocalCompactPageTitle.current != feed.title) Text(feed.title, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    else Spacer(Modifier.weight(1f))
                    DetailFilterSortCapsule("feed", filter = { interaction, width ->
                        FeedPlaybackFilter(selectedFilter, selectFilter, MaterialTheme.colorScheme.onSurfaceVariant, groupInteraction = interaction, groupWidth = width)
                    }, sort = sort)
                    Spacer(Modifier.width(8.dp))
                    IconButton(
                        onClick = playVisible, enabled = visible.isNotEmpty(),
                        modifier = Modifier.size(48.dp).background(MaterialTheme.colorScheme.primary, CircleShape).testTag("feed_detail_compact_play"),
                    ) {
                        Icon(Icons.Outlined.PlayArrow, if (resume != null) "继续收听" else "播放频道", Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            },
        )
    }
}

@Composable
private fun CompactFeedInformation(feed: Feed, count: String, description: String, ink: Color, modifier: Modifier, onOpen: () -> Unit) {
    val density = LocalDensity.current
    val titleStyle = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Medium)
    val titleLineHeight = with(density) { titleStyle.lineHeight.toDp() }
    val bodyHeight = with(density) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.clickable(onClickLabel = "查看频道信息与完整简介", onClick = onOpen)) {
        val availableHeight = maxHeight
        val titleWidth = constraints.maxWidth
        val titleLines = if (availableHeight >= titleLineHeight * 2) 2 else 1
        val titleHeight = with(density) {
            textMeasurer.measure(feed.title, titleStyle, overflow = TextOverflow.Ellipsis, maxLines = titleLines,
                constraints = Constraints(maxWidth = titleWidth)).size.height.toDp()
        }
        // Reserve the full-size artwork and actions first. Only show complete text lines
        // in the remaining space, prioritizing a two-line title over secondary text.
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (availableHeight >= titleHeight) Text(feed.title, style = titleStyle,
                maxLines = titleLines, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() })
            if (availableHeight >= titleHeight + bodyHeight + 4.dp) Text(
                listOf(feed.author, count).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (availableHeight >= titleHeight + bodyHeight * 2 + 8.dp && description.isNotBlank()) Text(
                description, style = MaterialTheme.typography.bodySmall, color = ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("feed_detail_description"),
            )
        }
    }
}

@Composable
private fun FeedInlineDescription(
    feedId: String, description: String, ink: Color, collapsedLines: Int,
    expandedMaxHeight: Dp? = null, footer: (@Composable () -> Unit)? = null,
) {
    if (description.isBlank()) {
        footer?.invoke()
        return
    }
    var expanded by rememberSaveable(feedId) { mutableStateOf(false) }
    var overflows by remember(feedId, description, collapsedLines) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    Column {
        Text(
            description, style = MaterialTheme.typography.bodySmall, color = ink,
            maxLines = if (expanded) Int.MAX_VALUE else collapsedLines, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
            modifier = Modifier.then(
                if (expanded && expandedMaxHeight != null) Modifier.heightIn(max = expandedMaxHeight).verticalScroll(scroll)
                else Modifier,
            ).testTag("feed_detail_description"),
        )
        if (footer != null || expanded || overflows) Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            footer?.invoke()
            if (expanded || overflows) TextButton(
                onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.heightIn(min = 48.dp).testTag("feed_description_toggle"),
            ) { Text(if (expanded) "收起简介" else "展开简介", color = ink) }
        }
    }
}

internal val feedEpisodeFilters = EpisodePlaybackFilter.entries.map { it.label }

internal fun feedEpisodeMatchesFilter(episode: Episode, filter: String): Boolean = when (filter) {
    "未播放" -> !episode.played
    "已播放" -> episode.played
    else -> true
}

@Composable
private fun FeedPlaybackFilter(filter: String, onFilter: (String) -> Unit, ink: Color, modifier: Modifier = Modifier,
    groupInteraction: MutableInteractionSource? = null, groupWidth: Dp? = null) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.testTag("feed_episode_filters")) {
        val buttonModifier = modifier.testTag("feed_filter_menu").semantics { stateDescription = filter }
        if (groupInteraction != null) CirrusToolbarButton(Icons.Outlined.FilterList, "单集筛选：$filter", filter != "全部",
            { open = true }, buttonModifier, groupPosition = 0, interaction = groupInteraction, width = groupWidth)
        else IconButton(onClick = { open = true }, modifier = buttonModifier) {
            Icon(Icons.Outlined.FilterList, "单集筛选：$filter", Modifier.size(24.dp), tint = ink)
        }
        FeedTuneDropdownMenu(open, onDismissRequest = { open = false }) {
            feedEpisodeFilters.forEach { label ->
                val icon = when (label) {
                    "未播放" -> Icons.Outlined.PlayArrow
                    "已播放" -> Icons.Outlined.CheckCircle
                    else -> Icons.Outlined.FilterList
                }
                DropdownMenuItem(
                    text = { Text(label) }, leadingIcon = { Icon(icon, null) },
                    trailingIcon = { if (label == filter) Icon(Icons.Outlined.Check, "已选中") },
                    onClick = { open = false; onFilter(label) }, modifier = Modifier.testTag("feed_filter:$label"),
                )
            }
        }
    }
}

// Wait for the current rows to be laid out before using the footer's visibility;
// old pages or filtered results may still occupy the viewport during recomposition.
private fun feedLoadMoreKey(feed: Feed, loadedCount: Int, browsing: Triple<String, String, FeedEpisodeOrder>): String =
    "feed_more:${feed.id}:${feed.nextPage}:$loadedCount:$browsing"

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun FeedEpisodeList(
    feed: Feed, source: List<Episode>, visible: List<Episode>, query: String, onQuery: ((String) -> Unit)?,
    filter: String, order: FeedEpisodeOrder, onOrder: (FeedEpisodeOrder) -> Unit,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController,
    onLoadMore: () -> Unit, loadMoreKey: String, listState: LazyListState, modifier: Modifier,
    header: (@Composable () -> Unit)? = null, collapsingHeader: Boolean = false,
    expandedControls: (@Composable (DetailSortControl) -> Unit)? = null,
    compactHeader: (@Composable (DetailSortControl) -> Unit)? = null,
) {
    EpisodeDetailList(
        scopeId = feed.id, mode = feed.mode, source = source, visible = visible, query = query,
        onQuery = onQuery, filterKey = filter, order = order, onOrder = onOrder,
        offlineIds = offlineIds, playback = playback, downloads = downloads, controller = controller,
        feedForEpisode = { feed }, listState = listState, modifier = modifier,
        header = header, collapsingHeader = collapsingHeader, expandedControls = expandedControls,
        compactHeader = compactHeader, showFeedTitle = false,
        matchHomeArtworkAndTitle = true,
        footer = {
            if (feed.nextPage != null) item(key = loadMoreKey) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center) {
                    TextButton(
                        onClick = onLoadMore, enabled = feed.id !in controller.loadingMoreIds,
                        modifier = Modifier.testTag("feed_load_more"),
                    ) { Text(if (feed.id in controller.loadingMoreIds) "正在加载历史内容…" else "加载更多历史内容") }
                }
            }
        },
    )
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun EpisodeDetailList(
    scopeId: String, mode: cc.feedtune.android.core.PlaybackMode, source: List<Episode>, visible: List<Episode>,
    query: String, onQuery: ((String) -> Unit)?, filterKey: Any, order: FeedEpisodeOrder, onOrder: (FeedEpisodeOrder) -> Unit,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController,
    feedForEpisode: (Episode) -> Feed?, listState: LazyListState, modifier: Modifier,
    header: (@Composable () -> Unit)? = null, collapsingHeader: Boolean = false,
    expandedControls: (@Composable (DetailSortControl) -> Unit)? = null, compactHeader: (@Composable (DetailSortControl) -> Unit)? = null,
    showFeedTitle: Boolean = true, tagPrefix: String = "feed", searchTag: String = "library_search",
    matchHomeArtworkAndTitle: Boolean = false,
    searchPlaceholder: String = "在频道中查找", searchDescription: String = "搜索频道单集",
    emptyTitle: String = if (source.isEmpty()) "还没有单集" else "没有匹配的单集",
    emptyMessage: String = if (source.isEmpty()) "在订阅操作中刷新，检查订阅是否有更新。" else "换个关键词或筛选条件再试试。",
    notice: (@Composable () -> Unit)? = null,
    footer: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
) {
    val scale = LocalDensity.current.fontScale
    // Playback position ticks do not invalidate the list; only the current item and play state do.
    val initialPlayback = remember(playback) { playback.state.value.let { it.episodeId to it.isPlaying } }
    val currentPlayback by remember(playback) {
        playback.state.map { it.episodeId to it.isPlaying }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialPlayback)
    val reducedMotion = !LocalMotionPolicy.current.enabled
    val transitionDistance = with(LocalDensity.current) { 64.dp.toPx() }
    val compactProgress by remember(listState, transitionDistance) {
        derivedStateOf {
            if (listState.firstVisibleItemIndex > 0) 1f else {
                val banner = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
                if (banner == null) 0f else (1f - (banner.offset + banner.size) / transitionDistance).coerceIn(0f, 1f)
            }
        }
    }
    val browsing = Triple(query, filterKey, order)
    var previousBrowsing by remember { mutableStateOf(browsing) }
    LaunchedEffect(browsing) {
        if (previousBrowsing != browsing) {
            previousBrowsing = browsing
            listState.requestScrollToItem(if (collapsingHeader || header == null) 0 else 1)
        }
    }
    BoxWithConstraints(modifier.testTag("${tagPrefix}_episode_pane")) {
        val (table, dateColumn) = episodeListLayout(maxWidth, scale, mode)
        val channelControls: (@Composable (Modifier, DetailSortControl) -> Unit)? = if (collapsingHeader) { controlsModifier, sort ->
            // The toolbar keeps its measured height throughout the drag. Only the leading
            // content fades, so sticky placement never pushes the episode rows around.
            val compact = header == null || compactProgress >= .5f
            val opacity = if (header == null) 1f else if (compact) (compactProgress - .5f) * 2f else 1f - compactProgress * 2f
            val travel = with(LocalDensity.current) { 8.dp.toPx() }
            Box(controlsModifier.heightIn(min = 48.dp).graphicsLayer {
                alpha = opacity
                translationY = if (reducedMotion) 0f else if (compact) (1f - opacity) * travel else -(1f - opacity) * travel
            }) {
                if (compact) compactHeader?.invoke(sort) else expandedControls?.invoke(sort)
            }
        } else null
        val toolbar: @Composable () -> Unit = {
            FeedEpisodeToolbar(
                scopeId, query, onQuery, order, onOrder, channelControls,
                tagPrefix, searchTag, searchPlaceholder, searchDescription,
            )
        }
        Column(Modifier.fillMaxSize()) {
            // The wide toolbar stays above the scrolling rows; the compact card scrolls with them.
            if (header == null) toolbar()
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().testTag(if (tagPrefix == "updates") "updates_collection" else "${tagPrefix}_detail_list"), contentPadding = PaddingValues(bottom = if (header == null && !collapsingHeader) 0.dp else LocalFloatingPlayerInset.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (header != null) {
                    item(key = "${tagPrefix}_header:$scopeId", contentType = "header") { header() }
                    if (collapsingHeader) stickyHeader(key = "${tagPrefix}_toolbar", contentType = "toolbar") {
                        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
                            toolbar()
                        }
                    } else item(key = "${tagPrefix}_toolbar", contentType = "toolbar") { toolbar() }
                }
                if (notice != null) item(key = "${tagPrefix}_notice:$scopeId", contentType = "notice") { notice() }
                if (visible.isEmpty()) item(key = "detail_empty") {
                    EmptyLibraryState(emptyTitle, emptyMessage)
                }
                itemsIndexed(visible, key = { _, episode -> episode.id }, contentType = { _, _ -> "episode" }) { index, episode ->
                    EpisodeRow(
                        episode, feedForEpisode(episode), episode.id in offlineIds, downloads, controller,
                        onPlay = { playFromList(playback, episode, visible, mode) }, onEnqueue = { playback.enqueue(episode) },
                        modifier = Modifier.animateItem(
                            fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                        ), showFeedTitle = showFeedTitle, channelDetail = true,
                        tableIndex = if (table) index + 1 else null, showTableIndex = tagPrefix != "feed", showDateColumn = dateColumn,
                        matchHomeArtworkAndTitle = matchHomeArtworkAndTitle,
                        isCurrent = currentPlayback.first == episode.id, isPlaying = currentPlayback.second,
                    )
                }
                footer()
            }
        }
    }
}

@Composable
private fun FeedEpisodeToolbar(
    feedId: String, query: String, onQuery: ((String) -> Unit)?,
    order: FeedEpisodeOrder, onOrder: (FeedEpisodeOrder) -> Unit,
    channelControls: (@Composable (Modifier, DetailSortControl) -> Unit)? = null,
    tagPrefix: String = "feed", searchTag: String = "library_search",
    searchPlaceholder: String = "在频道中查找", searchDescription: String = "搜索频道单集",
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var searchExpanded by rememberSaveable(feedId) { mutableStateOf(false) }
    val compactActions = channelControls != null
    val sort: DetailSortControl = { interaction, width ->
        FeedEpisodeSortButton(order, onOrder, tagPrefix, groupInteraction = interaction, groupWidth = width)
    }
    val searchField: @Composable (Modifier) -> Unit = { modifier ->
        if (onQuery != null) Surface(
            modifier.heightIn(min = 48.dp), shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                BasicTextField(
                    value = query, onValueChange = onQuery,
                    modifier = Modifier.weight(1f).padding(vertical = 14.dp).focusRequester(focusRequester).testTag(searchTag),
                    singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    decorationBox = { field ->
                        if (query.isEmpty()) Text(searchPlaceholder, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        field()
                    },
                )
                IconButton(onClick = { onQuery(""); keyboard?.hide() }) { Icon(Icons.Outlined.Close, "清除搜索", Modifier.size(18.dp)) }
            }
        }
    }
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("${tagPrefix}_episode_toolbar")) {
        // Use the episode pane's width, including when a side player is docked.
        val inlineSearch = tagPrefix == "feed" && maxWidth >= (if (compactActions) 640.dp else 480.dp) * fontScale
        val searchWidth = (maxWidth * .35f).coerceIn(240.dp * fontScale, 320.dp * fontScale)
        val searchVisible = onQuery != null && (inlineSearch || searchExpanded || query.isNotEmpty())
        val closeSearch: () -> Unit = {
            searchExpanded = false
            onQuery?.invoke("")
            keyboard?.hide()
        }
        BackHandler(enabled = searchVisible && !inlineSearch, onBack = closeSearch)
        LaunchedEffect(searchVisible, inlineSearch) {
            if (searchVisible && (!inlineSearch || searchExpanded)) {
                focusRequester.requestFocus()
                keyboard?.show()
            }
        }
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (channelControls != null) channelControls(Modifier.weight(1f), sort) else Spacer(Modifier.weight(1f))
                if (searchVisible && inlineSearch) searchField(Modifier.width(searchWidth))
                if (onQuery != null && !inlineSearch) IconButton(
                    onClick = { if (searchVisible) closeSearch() else searchExpanded = true },
                    modifier = Modifier.size(48.dp).testTag("${tagPrefix}_search_button"),
                ) {
                    Icon(
                        if (searchVisible) Icons.Outlined.Close else Icons.Outlined.Search,
                        if (searchVisible) (if (tagPrefix == "feed") "关闭频道搜索" else "关闭新单集搜索") else searchDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!compactActions) FeedEpisodeSortButton(order, onOrder, tagPrefix)
            }
            if (searchVisible && !inlineSearch) searchField(Modifier.fillMaxWidth())
        }
    }
}

/** Use the player's capsule, segment buttons and press-width behavior directly. */
@Composable
internal fun DetailFilterSortCapsule(tagPrefix: String, filter: DetailSortControl, sort: DetailSortControl) {
    val interactions = remember { List(2) { MutableInteractionSource() } }
    val widths = cirrusGroupWeights(interactions, listOf(true, true), 52.dp, LocalMotionPolicy.current.enabled)
    CirrusToolbarCapsule(Modifier.testTag("${tagPrefix}_filter_sort_capsule")) {
        filter(interactions[0], widths[0].dp)
        sort(interactions[1], widths[1].dp)
    }
}

@Composable
private fun FeedEpisodeSortButton(order: FeedEpisodeOrder, onOrder: (FeedEpisodeOrder) -> Unit, tagPrefix: String,
    groupInteraction: MutableInteractionSource? = null, groupWidth: Dp? = null) {
    Box {
        var open by remember { mutableStateOf(false) }
        if (groupInteraction != null) CirrusToolbarButton(Icons.AutoMirrored.Outlined.Sort, "单集排序：${order.label}",
            order != FeedEpisodeOrder.DEFAULT, { open = true },
            Modifier.testTag("${tagPrefix}_sort_menu").semantics { stateDescription = order.label },
            groupPosition = 2, interaction = groupInteraction, width = groupWidth)
        else FilledTonalButton(onClick = { open = true }, shape = CircleShape, contentPadding = PaddingValues(horizontal = 14.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("${tagPrefix}_sort_menu")) {
            Icon(Icons.AutoMirrored.Outlined.Sort, "单集排序", Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (order == FeedEpisodeOrder.DEFAULT) "默认顺序" else order.label, maxLines = 1)
        }
        FeedTuneDropdownMenu(open, onDismissRequest = { open = false }) {
            FeedEpisodeOrder.entries.forEach { choice ->
                DropdownMenuItem(text = { Text(choice.label) },
                    leadingIcon = { Icon(if (choice == FeedEpisodeOrder.OLDEST) Icons.Outlined.History else Icons.AutoMirrored.Outlined.Sort, null) },
                    trailingIcon = { if (choice == order) Icon(Icons.Outlined.Check, "已选中") },
                    onClick = { open = false; onOrder(choice) }, modifier = Modifier.testTag("${tagPrefix}_sort:${choice.name}"))
            }
        }
    }
}
