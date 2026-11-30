package cc.feedtune.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.carousel.CarouselDefaults
import androidx.compose.material3.carousel.CarouselState
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.DownloadStatus
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.settings.LibraryLayout
import cc.feedtune.android.settings.LibraryLayoutStore
import cc.feedtune.android.settings.orderedFeeds
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun LibraryBrowser(
    snapshot: LibrarySnapshot,
    mode: PlaybackMode,
    page: LibraryPage,
    selectedFeed: Feed?,
    query: String,
    offlineIds: Set<String>,
    downloadStatuses: Map<String, DownloadStatus>,
    playback: PlaybackActions,
    downloads: DownloadActions,
    controller: LibraryUiController,
    onFeed: (Feed) -> Unit,
    onImport: () -> Unit,
    selectedPlaylist: LibraryPlaylist? = null,
    onPlaylist: ((LibraryPlaylist) -> Unit)? = null,
    collectionRequest: String? = null,
    onCollectionRequestConsumed: () -> Unit = {},
    onSearch: (() -> Unit)? = null,
    onQuery: ((String) -> Unit)? = null,
    onDeleteFeed: (() -> Unit)? = null,
    undockedContentWidth: Dp? = null,
    fullContentHeight: Dp? = null,
    sidePlayerVisible: Boolean = false,
    navigation: LibraryNavigation = rememberSaveable(mode.name, page.name, saver = LibraryNavigation.Saver) { LibraryNavigation() },
    globalSearchOpen: Boolean = false,
) {
    val repository = LocalContentRepository.current
    val features by repository.features.collectAsStateWithLifecycle()
    val layoutStore = LibraryLayoutStore.get(LocalContext.current)
    val layouts by layoutStore.layouts.collectAsStateWithLifecycle()
    val layout = layouts.getValue(mode)
    val feeds = remember(snapshot.feeds, mode, layout) { orderedFeeds(snapshot.feeds.filter { it.mode == mode }, layout) }
    val feedById = remember(feeds) { feeds.associateBy { it.id } }
    val episodes = remember(snapshot.episodes, feedById) { snapshot.episodes.filter { it.feedId in feedById } }
    val episodeById = remember(episodes) { episodes.associateBy { it.id } }
    val counts = remember(episodes) { episodes.groupingBy { it.feedId }.eachCount() }
    val records = remember(features.listening, mode) {
        features.listening.filter { it.mode == mode && it.listenedMs > 0 }
    }
    val recent = remember(records, episodeById) {
        records.sortedByDescending { it.startedAt }.distinctBy { it.episodeId }.mapNotNull { episodeById[it.episodeId] }
    }
    val playlists = remember(features.playlists, mode) { features.playlists.filter { it.mode == mode } }
    val imported = remember(snapshot.playlists, playlists, mode) {
        val editableIDs = playlists.map { it.id }.toSet()
        snapshot.playlists.filter { it.mode == mode && it.id !in editableIDs }
    }
    // Selection is scoped to the main destination and content mode. Resize never changes it.
    var selectedCollection by navigation::collection
    LaunchedEffect(collectionRequest) {
        if (collectionRequest != null) {
            selectedCollection = collectionRequest.takeUnless { it == "overview" || it.startsWith("organization") }
            onCollectionRequestConsumed()
        }
    }
    val stateHolder = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notice: (String) -> Unit = { message -> scope.launch { snackbar.showSnackbar(message, withDismissAction = true) } }
    val collection = selectedCollection
    BackHandler(enabled = collection != null && selectedFeed == null && selectedPlaylist == null && query.isBlank() && !globalSearchOpen) { selectedCollection = null }

    CompositionLocalProvider(LocalLibraryNotice provides notice) {
        Box(Modifier.fillMaxSize()) {
            val screenKey = "${mode.name}:${page.name}:" + when {
                selectedFeed != null -> "feed:${selectedFeed.id}"
                selectedPlaylist != null -> "imported:${selectedPlaylist.id}"
                query.isNotBlank() -> "search"
                else -> collection ?: "overview"
            }
            val motionPolicy = LocalMotionPolicy.current
            AnimatedContent(
                targetState = screenKey,
                transitionSpec = {
                    val direction = when {
                        libraryRouteDepth(targetState) > libraryRouteDepth(initialState) -> 1
                        libraryRouteDepth(targetState) < libraryRouteDepth(initialState) -> -1
                        else -> 1
                    }
                    if (!motionPolicy.enabled) fadeIn(tween(motionPolicy.stateDuration, easing = PlayerEaseOut)) togetherWith
                        fadeOut(tween(motionPolicy.stateDuration, easing = PlayerEaseOut))
                    else {
                        val enter = fadeIn(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                            slideInHorizontally(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { it * direction / 18 }
                        val exit = fadeOut(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                            slideOutHorizontally(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { -it * direction / 18 }
                        enter togetherWith exit
                    }
                },
                contentKey = { it },
                label = "library_detail_navigation",
            ) { routeKey ->
            stateHolder.SaveableStateProvider(routeKey) {
                when {
                    selectedFeed != null -> {
                        val source = remember(episodes, selectedFeed.id, mode) {
                            orderedEpisodes(episodes.filter { it.feedId == selectedFeed.id }.sortedByDescending { it.publishedAt }, mode)
                        }
                        FeedDetailScreen(
                            selectedFeed, source, query, offlineIds, playback, downloads, controller, onQuery,
                            onDeleteFeed, undockedContentWidth, fullContentHeight, sidePlayerVisible,
                        )
                    }
                    selectedPlaylist != null -> {
                        PlaylistImportedDetail(
                            selectedPlaylist, episodes, feedById, offlineIds, playback, downloads, controller,
                            query = query, onFeed = onFeed,
                        )
                    }
                    query.isNotBlank() -> {
                        val matchingFeeds = remember(feeds, query) { feeds.filter { it.matches(query) } }
                        val matching = remember(episodes, query, mode) {
                            orderedEpisodes(episodes.filter { it.matches(query, feedById[it.feedId]) }.sortedByDescending { it.publishedAt }, mode)
                        }
                        LazyColumn(state = savedLibraryListState(), contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
                            item(key = "search_heading") { LibrarySectionHeading("搜索结果", "${matchingFeeds.size} 个${mode.itemLabel} · ${matching.size} 集") }
                            if (matchingFeeds.isNotEmpty()) item(key = "search_feeds") { FeedShelf(matchingFeeds, counts, onFeed) }
                            if (matchingFeeds.isEmpty() && matching.isEmpty()) item(key = "search_empty") {
                                EmptyLibraryState("没有找到相关内容", "试试标题、作者或节目名称。搜索范围是当前${mode.label}资料库。", icon = Icons.Outlined.Search)
                            }
                            items(matching, key = { "search:${it.id}" }, contentType = { "episode" }) { episode ->
                                Box(Modifier.animateItem(
                                    fadeInSpec = if (motionPolicy.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
                                    placementSpec = if (motionPolicy.enabled) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow) else snap(),
                                    fadeOutSpec = if (motionPolicy.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
                                )) {
                                    LibraryEpisode(episode, feedById, matching, mode, offlineIds, playback, downloads, controller)
                                }
                            }
                        }
                    }
                    collection?.startsWith("playlist:") == true -> {
                        val playlist = playlists.firstOrNull { it.id == collection.removePrefix("playlist:") }
                        if (playlist != null) PlaylistDetailScreen(
                            playlist, episodes, feedById, offlineIds, playback, downloads, controller,
                            onBack = { selectedCollection = null },
                        ) else CollectionUnavailable { selectedCollection = null }
                    }
                    collection?.startsWith("imported:") == true -> {
                        val playlist = imported.firstOrNull { it.id == collection.removePrefix("imported:") }
                        if (playlist != null) PlaylistImportedDetail(
                            playlist, episodes, feedById, offlineIds, playback, downloads, controller,
                            onBack = { selectedCollection = null }, onFeed = onFeed,
                        ) else CollectionUnavailable { selectedCollection = null }
                    }
                    collection == "playlists" || (collection == null && page.name == "PLAYLISTS") -> {
                        PlaylistManagerScreen(
                            mode, playlists, imported, episodes, feedById,
                            onBack = if (collection != null) ({ selectedCollection = null }) else null,
                            onPlaylist = { selectedCollection = "playlist:$it" },
                            onImported = { id ->
                                val target = imported.firstOrNull { it.id == id }
                                if (target != null && onPlaylist != null) onPlaylist(target) else selectedCollection = "imported:$id"
                            },
                        )
                    }
                    collection == "statistics" || (collection == null && page.name == "STATISTICS") -> {
                        StatisticsScreen(
                            mode, records, episodes, feedById, offlineIds, playback, downloads, controller,
                            onBack = if (collection != null) ({ selectedCollection = null }) else null,
                        )
                    }
                    collection == "updates" -> {
                        UpdatesCollectionScreen(episodes, feedById, mode, offlineIds, playback, downloads, controller,
                            onBack = { selectedCollection = null }, undockedContentWidth = undockedContentWidth,
                            sidePlayerVisible = sidePlayerVisible)
                    }
                    collection != null || page.name in setOf("FAVORITES", "DOWNLOADS", "RECENT") -> {
                        val kind = collection ?: page.name.lowercase()
                        val source = remember(episodes, kind, offlineIds, downloadStatuses, recent, mode) {
                            when (kind) {
                                "recent" -> recent
                                "favorites" -> orderedEpisodes(episodes.filter { it.favorite }.sortedByDescending { it.publishedAt }, mode)
                                else -> orderedEpisodes(episodes.filter { it.id in offlineIds || it.id in downloadStatuses || it.localPath != null }
                                    .sortedByDescending { it.publishedAt }, mode)
                            }
                        }
                        CollectionScreen(
                            kind, source, feedById, mode, offlineIds, playback, downloads, controller,
                            onBack = if (collection != null) ({ selectedCollection = null }) else null,
                        )
                    }
                    page == LibraryPage.HOME -> {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).then(if (layout.customizedHome) Modifier.testTag("configured_home") else Modifier)) {
                                if (layout.customizedHome) ConfiguredHomeScreen(
                                    layout, episodes, feedById, records, mode, playlists, imported,
                                    offlineIds, playback, downloads, controller, onImport,
                                    onCollection = { selectedCollection = it },
                                ) else HomeScreen(
                                    episodes, feeds, feedById, recent, records, mode,
                                    offlineIds, playback, downloads, controller, onImport,
                                    onCollection = { selectedCollection = it }, onFeed = onFeed,
                                )
                            }
                        }
                    }
                    page == LibraryPage.LIBRARY -> {
                        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                        LazyVerticalGrid(
                            modifier = Modifier.testTag("library_grid"),
                            state = rememberSaveable(saver = LazyGridState.Saver) { LazyGridState() },
                            columns = if (layout.columns in 1..3) GridCells.Fixed(layout.columns) else GridCells.Adaptive((156 * scale).dp),
                            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp + LocalFloatingPlayerInset.current),
                            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            item(key = "library_heading", span = { GridItemSpan(maxLineSpan) }) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    LibrarySectionHeading("我的资料库", "${mode.label} · ${feeds.size} 个订阅", modifier = Modifier.weight(1f), inset = false)
                                    if (onSearch != null && LocalCompactPageTitle.current == null) IconButton(onClick = onSearch, modifier = Modifier.size(48.dp).testTag("open_library_search")) {
                                        Icon(Icons.Outlined.Search, "搜索资料库")
                                    }
                                }
                            }
                            if ("quick" !in layout.hiddenEntries) item(key = "quick_cards", span = { GridItemSpan(maxLineSpan) }) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LibraryFeatureCard("新单集", "${episodes.count { !it.played && it.newEpisodesDismissedAt == null }} 集待收听", Icons.Outlined.History,
                                            Modifier.weight(1f).testTag("updates_entry"), compact = true, onClick = { selectedCollection = "updates" })
                                        LibraryFeatureCard("喜欢的声音", "${episodes.count { it.favorite }} 集", Icons.Outlined.FavoriteBorder,
                                            Modifier.weight(1f).testTag("favorites_entry"), prominent = true, compact = true, onClick = { selectedCollection = "favorites" })
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LibraryFeatureCard("最近收听", "${recent.size} 集", Icons.Outlined.History,
                                            Modifier.weight(1f).testTag("recent_entry"), compact = true, onClick = { selectedCollection = "recent" })
                                        LibraryFeatureCard("下载与离线", "${episodes.count { it.id in offlineIds }} 集离线", Icons.Outlined.Download,
                                            Modifier.weight(1f).testTag("downloads_entry"), compact = true, onClick = { selectedCollection = "downloads" })
                                    }
                                }
                            }
                            if ("playlists" !in layout.hiddenEntries) item(key = "playlist_manager", span = { GridItemSpan(maxLineSpan) }) {
                                LibraryFeatureCard(
                                    "播放列表", "${playlists.size + imported.size} 个列表 · 按自己的顺序听", Icons.AutoMirrored.Outlined.QueueMusic,
                                    modifier = Modifier.testTag("playlist_manager_entry"), compact = true,
                                    onClick = { selectedCollection = "playlists" },
                                )
                            }
                            item(key = "subscriptions", span = { GridItemSpan(maxLineSpan) }) {
                                LibrarySectionHeading("订阅的${mode.itemLabel}", "${feeds.size} 个", inset = false)
                            }
                            if (feeds.isEmpty()) item(key = "library_empty", span = { GridItemSpan(maxLineSpan) }) {
                                EmptyLibraryState("资料库还是空的", "添加 RSS 后，你订阅的${mode.itemLabel}会出现在这里。", actionLabel = "添加 RSS", actionEnabled = !controller.importing, onAction = onImport)
                            }
                            gridItems(feeds, key = { "feed:${it.id}" }, contentType = { "feed" }) { feed ->
                                Box(Modifier.animateItem(
                                    fadeInSpec = if (motionPolicy.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
                                    placementSpec = if (motionPolicy.enabled) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow) else snap(),
                                    fadeOutSpec = if (motionPolicy.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
                                )) {
                                    if (layout.columns == 1) FeedListRow(feed, counts[feed.id] ?: 0) { onFeed(feed) }
                                    else FeedTile(feed, counts[feed.id] ?: 0) { onFeed(feed) }
                                }
                            }
                        }
                    }
                    // The app shell owns SETTINGS. Do not render another settings destination here.
                    page.name == "SETTINGS" -> Unit
                }
            }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        }
    }
}

private fun libraryRouteDepth(route: String): Int {
    val content = route.substringAfterLast(':')
    return when {
        route.contains(":playlist:") || route.contains(":imported:") -> 2
        content == "overview" -> 0
        else -> 1
    }
}

@Composable
internal fun savedLibraryListState(): LazyListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

@Composable
internal fun LibrarySectionHeading(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    inset: Boolean = true,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = if (inset) 24.dp else 0.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (title != LocalCompactPageTitle.current) Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (action != null && onAction != null) TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
    }
}

@Composable
internal fun CollectionBack(onBack: () -> Unit) {
    if (LocalCompactPageTitle.current != null) return
    TextButton(onClick = onBack, modifier = Modifier.padding(start = 12.dp).heightIn(min = 48.dp)) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("返回")
    }
}

@Composable
private fun CollectionUnavailable(onBack: () -> Unit) {
    Column { CollectionBack(onBack); EmptyLibraryState("播放列表已不存在", "它可能已被删除。返回资料库查看其他列表。") }
}

@Composable
private fun FeedShelf(feeds: List<Feed>, counts: Map<String, Int>, onFeed: (Feed) -> Unit) {
    val cardWidth = (160 * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)).dp
    LazyRow(
        state = savedLibraryListState(), contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(feeds, key = { it.id }, contentType = { "feed" }) { feed ->
            Box(Modifier.animateItem(
                fadeInSpec = if (LocalMotionPolicy.current.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
                placementSpec = if (LocalMotionPolicy.current.enabled) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow) else snap(),
                fadeOutSpec = if (LocalMotionPolicy.current.enabled) spring(stiffness = Spring.StiffnessMediumLow) else snap(),
            )) {
                FeedTile(feed, counts[feed.id] ?: 0, Modifier.width(cardWidth)) { onFeed(feed) }
            }
        }
    }
}

@Composable
private fun FeedListRow(feed: Feed, episodeCount: Int, onClick: () -> Unit) {
    val count = feedEpisodeCount(feed.sourceEpisodeCount, episodeCount, feed.nextPage != null)
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth().testTag("feed:${feed.id}"),
        color = MaterialTheme.colorScheme.surfaceContainerLow, shape = LibraryShapes.Row,
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Artwork(feed.artworkUrl, feed.title, Modifier.size(64.dp), corner = LibraryShapes.InsetArtworkRadius)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(feed.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "$count${if (feed.author.isBlank()) "" else " · ${feed.author}"}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("feed_count:${feed.id}"),
                )
            }
        }
    }
}

internal enum class HomeEpisodeFilter(val label: String) { ALL("全部"), UNPLAYED("未播放"), OFFLINE("离线可用") }

internal enum class UpdatesFilter(val label: String) { NEW("新单集"), DISMISSED("已清除"), ALL("全部未播放") }

/** Clearing new status is independent of playback progress; completed episodes never reappear here. */
internal fun updateEpisodes(episodes: List<Episode>, filter: UpdatesFilter = UpdatesFilter.NEW): List<Episode> =
    episodes.filter { episode ->
        !episode.played && when (filter) {
            UpdatesFilter.NEW -> episode.newEpisodesDismissedAt == null
            UpdatesFilter.DISMISSED -> episode.newEpisodesDismissedAt != null
            UpdatesFilter.ALL -> true
        }
    }.sortedWith(compareByDescending<Episode> { it.publishedAt }.thenBy { it.id })

internal fun configuredHomeSections(layout: LibraryLayout): List<String> {
    val defaults = LibraryLayout().sections
    return (layout.sections + defaults).distinct().filter { it in defaults && it !in layout.hiddenSections }
}

/** Input episodes already belong to the selected mode; queue lookup cannot introduce other modes. */
internal fun configuredHomeEpisodes(
    section: String,
    episodes: List<Episode>,
    records: List<ListeningRecord>,
    currentEpisodeId: String? = null,
    manualQueueIds: List<String> = emptyList(),
    filter: HomeEpisodeFilter = HomeEpisodeFilter.ALL,
    offlineIds: Set<String> = emptySet(),
): List<Episode> {
    val source = when (section) {
        "continue" -> {
            val lastPlayed = records.groupBy { it.episodeId }.mapValues { (_, rows) -> rows.maxOf { it.startedAt } }
            episodes.filter { it.positionMs > 0 && !it.played }
                .sortedWith(compareByDescending<Episode> { lastPlayed[it.id] ?: 0 }.thenByDescending { it.publishedAt }.thenBy { it.id })
        }
        "updates" -> updateEpisodes(episodes)
        "favorites" -> episodes.filter { it.favorite }.sortedWith(compareByDescending<Episode> { it.publishedAt }.thenBy { it.id })
        "pending" -> homePendingEpisodes(episodes, configuredHomeEpisodes("continue", episodes, records), currentEpisodeId, manualQueueIds)
        else -> emptyList()
    }
    return when (filter) {
        HomeEpisodeFilter.ALL -> source
        HomeEpisodeFilter.UNPLAYED -> source.filterNot { it.played }
        HomeEpisodeFilter.OFFLINE -> source.filter { it.id in offlineIds }
    }
}

@Composable
private fun ConfiguredHomeScreen(
    layout: LibraryLayout, episodes: List<Episode>, feedById: Map<String, Feed>, records: List<ListeningRecord>,
    mode: PlaybackMode, playlists: List<LocalPlaylist>, imported: List<LibraryPlaylist>,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions,
    controller: LibraryUiController, onImport: () -> Unit, onCollection: (String) -> Unit,
) {
    val sections = remember(layout.sections, layout.hiddenSections) { configuredHomeSections(layout) }
    var filterName by rememberSaveable(mode.name) { mutableStateOf(HomeEpisodeFilter.ALL.name) }
    val filter = HomeEpisodeFilter.valueOf(filterName)
    var expandedSections by rememberSaveable(mode.name, filterName) { mutableStateOf(emptyList<String>()) }
    val queueFlow = remember(playback) { playback.state.map { it.episodeId to it.manualQueueIds }.distinctUntilChanged() }
    val initialQueue = remember(playback) { playback.state.value.let { it.episodeId to it.manualQueueIds } }
    val queue by queueFlow.collectAsStateWithLifecycle(initialValue = initialQueue)
    val sources = remember(episodes, records, queue, filter, offlineIds) {
        listOf("continue", "updates", "pending", "favorites").associateWith { section ->
            configuredHomeEpisodes(section, episodes, records, queue.first, queue.second, filter, offlineIds)
        }
    }
    val visiblePlaylists = remember(playlists) { playlists.filter { it.isVisible } }
    val visibleImported = remember(imported) { imported.filter { it.isVisible } }
    val clock = rememberStatisticsClock()
    val weekStart = remember(clock) { statisticsWeekStart(clock) }
    val weekMs = remember(records, weekStart, clock) { listeningTimeInRange(records, weekStart, clock) }

    LazyColumn(
        state = savedLibraryListState(), modifier = Modifier.fillMaxSize().testTag("library_home"),
        contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current),
    ) {
        item(key = "home_heading") {
            LibrarySectionHeading("首页", "${mode.label} · 自定板块", action = "添加订阅", onAction = onImport.takeUnless { controller.importing })
        }
        if (sections.any { it in sources }) item(key = "home_filters") {
            LazyRow(contentPadding = PaddingValues(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(HomeEpisodeFilter.entries, key = { it.name }) { choice ->
                    FilterChip(
                        selected = choice == filter, onClick = { filterName = choice.name }, label = { Text(choice.label) },
                        modifier = Modifier.testTag("home_filter:${choice.name}"),
                    )
                }
            }
        }
        if (sections.isEmpty()) item(key = "home_empty") {
            EmptyLibraryState("首页板块已隐藏", "在设置的“资料库与存储”中开启你需要的首页板块。")
        }
        sections.forEach { section ->
            when (section) {
                "statistics" -> {
                    item(key = "home_heading:$section") {
                        LibrarySectionHeading(homeSectionLabels.getValue(section), mode.label, action = "查看统计", onAction = { onCollection("statistics") })
                    }
                    item(key = "home_statistics") {
                        Box(Modifier.padding(horizontal = 20.dp).testTag("home_section:statistics")) {
                            LibraryFeatureCard("本周收听", listeningDuration(weekMs), Icons.Outlined.BarChart,
                                Modifier.testTag("statistics_entry"), onClick = { onCollection("statistics") })
                        }
                    }
                }
                "playlists" -> {
                    item(key = "home_heading:$section") {
                        LibrarySectionHeading(homeSectionLabels.getValue(section), "${visiblePlaylists.size + visibleImported.size} 个可见列表",
                            action = "管理", onAction = { onCollection("playlists") })
                    }
                    item(key = "home_playlists") {
                        Box(Modifier.testTag("home_section:playlists")) {
                            if (visiblePlaylists.isEmpty() && visibleImported.isEmpty()) {
                                HomeInlineEmpty("还没有可见播放列表", "在列表管理中创建列表或调整可见性。", Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                            } else PlaylistShelf(visiblePlaylists, visibleImported, episodes, feedById,
                                onPlaylist = { onCollection("playlist:$it") }, onImported = { onCollection("imported:$it") })
                        }
                    }
                }
                else -> {
                    val source = sources.getValue(section)
                    val displayed = if (section == "updates") source.take(4) else if (section in expandedSections) source else source.take(6)
                    item(key = "home_heading:$section") {
                        LibrarySectionHeading(homeSectionLabels.getValue(section), "${source.size} 集 · ${filter.label}",
                            modifier = Modifier.testTag("home_section:$section"),
                            action = if (section == "updates") "查看更多" else null,
                            onAction = if (section == "updates") ({ onCollection("updates") }) else null)
                    }
                    if (source.isEmpty()) item(key = "home_empty:$section") {
                        val detail = when {
                            filter != HomeEpisodeFilter.ALL -> "试试其他筛选条件。"
                            section == "continue" -> "开始收听后，未听完的内容会出现在这里。"
                            section == "pending" -> "在单集菜单中加入待播队列。"
                            section == "favorites" -> "在单集菜单中收藏喜欢的声音。"
                            else -> "添加订阅后，新的内容会出现在这里。"
                        }
                        HomeInlineEmpty("暂无${homeSectionLabels.getValue(section)}内容", detail, Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                    }
                    items(displayed, key = { "home:$section:${it.id}" }, contentType = { "episode" }) { episode ->
                        EpisodeRow(
                            episode, feedById[episode.feedId], episode.id in offlineIds, downloads, controller,
                            onPlay = {
                                val queueIds = playback.state.value.queueIds
                                if (section == "pending" && episode.id in queueIds) {
                                    val byId = episodes.associateBy { it.id }
                                    playback.play(episode, queueIds.mapNotNull(byId::get))
                                } else playFromList(playback, episode, source, mode)
                            },
                            onEnqueue = { playback.enqueue(episode) },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp).testTag("home_$section:${episode.id}"),
                        )
                    }
                    if (section != "updates" && source.size > 6) item(key = "home_more:$section") {
                        TextButton(onClick = {
                            expandedSections = if (section in expandedSections) expandedSections - section else expandedSections + section
                        }, modifier = Modifier.padding(horizontal = 20.dp).heightIn(min = 48.dp)) {
                            Text(if (section in expandedSections) "收起" else "显示全部 ${source.size} 集")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    episodes: List<Episode>, feeds: List<Feed>, feedById: Map<String, Feed>, recent: List<Episode>,
    records: List<cc.feedtune.android.core.ListeningRecord>, mode: PlaybackMode,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions,
    controller: LibraryUiController, onImport: () -> Unit, onCollection: (String) -> Unit, onFeed: (Feed) -> Unit,
) {
    val lastPlayed = remember(records) { records.groupBy { it.episodeId }.mapValues { (_, rows) -> rows.maxOf { it.startedAt } } }
    val continuing = remember(episodes, lastPlayed) {
        episodes.filter { it.positionMs > 0 && !it.played }.sortedByDescending { lastPlayed[it.id] ?: 0 }
    }
    // Keep browsing state above the adaptive branches, whose composition positions can change
    // while window insets settle or the dock/sidebar changes the available space.
    val pendingList = savedLibraryListState()
    val updatesList = savedLibraryListState()
    var pendingItem by rememberSaveable { mutableIntStateOf(0) }
    // The update shelf is chronological in every mode, including audiobooks.
    val updated = remember(episodes) { updateEpisodes(episodes) }
    val favorites = remember(episodes) { episodes.filter { it.favorite } }
    val hero = continuing.firstOrNull() ?: recent.firstOrNull() ?: favorites.firstOrNull() ?: updated.firstOrNull()
    val heroSource = remember(episodes, hero?.feedId, mode) {
        orderedEpisodes(episodes.filter { it.feedId == hero?.feedId }.sortedByDescending { it.publishedAt }, mode)
    }
    val covers = remember(hero, continuing, updated, recent, feedById) {
        homeHeroArtwork(continuing, listOfNotNull(hero) + updated + recent, feedById)
    }
    val queueFlow = remember(playback) { playback.state.map { Triple(it.episodeId, it.queueIds, it.manualQueueIds) }.distinctUntilChanged() }
    val initialQueue = remember(playback) { playback.state.value.let { Triple(it.episodeId, it.queueIds, it.manualQueueIds) } }
    val queue by queueFlow.collectAsStateWithLifecycle(initialValue = initialQueue)
    val pendingEpisodes = remember(episodes, continuing, queue) {
        homePendingEpisodes(episodes, continuing, queue.first, queue.third)
    }
    val playPending: (Episode) -> Unit = { episode ->
        val byId = episodes.associateBy { it.id }
        val liveQueue = playback.state.value.queueIds
        // Selecting a visible pending item must not replace the existing playback source.
        if (episode.id in liveQueue) playback.play(episode, liveQueue.mapNotNull(byId::get))
        else playFromList(playback, episode, pendingEpisodes, mode)
    }
    val nextQueue = remember(queue, episodes) {
        val byId = episodes.associateBy { it.id }
        val current = queue.second.indexOf(queue.first)
        queue.second.drop(if (current >= 0) current + 1 else 0).mapNotNull(byId::get)
    }
    val nextEpisode = nextQueue.firstOrNull() ?: updated.firstOrNull { it.id != hero?.id } ?: updated.firstOrNull()
    val nextSource = if (nextQueue.isNotEmpty()) nextQueue else updated
    val clock = rememberStatisticsClock()
    val weekStart = remember(clock) { statisticsWeekStart(clock) }
    val weekMs = remember(records, weekStart, clock) { listeningTimeInRange(records, weekStart, clock) }
    val weekDays = remember(records, clock) {
        val today = statisticsLocalDate(clock)
        (0L..6L).map { index ->
            val date = today.minusDays(today.dayOfWeek.value - 1L).plusDays(index)
            listeningTimeInRange(records, statisticsDayStart(date), minOf(statisticsDayStart(date.plusDays(1)), clock))
        }
    }
    val density = LocalDensity.current
    val scale = density.fontScale
    val rowHeight = with(density) {
        (MaterialTheme.typography.bodyMedium.lineHeight.toDp() + MaterialTheme.typography.bodySmall.lineHeight.toDp() + 18.dp).coerceAtLeast(64.dp)
    }
    val headingHeight = (24 * scale + 12).dp.coerceAtLeast(48.dp)
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = LocalFloatingPlayerInset.current).testTag("library_home").padding(LibraryShapes.ContentInset)) {
        val width = maxWidth
        val height = maxHeight
        val twoColumns = width >= 600.dp && scale <= 1.3f
        val quickHeight = if (twoColumns) {
            (44 * scale).dp.plus(CirrusHomeContentInset * 2).coerceAtLeast(80.dp)
        } else {
            (44 * scale + 2).dp.plus(CirrusHomeCompactVerticalInset * 2).coerceAtLeast(72.dp)
        }
        val pendingHeight = headingHeight + 144.dp
        val minimumUpdates = headingHeight + rowHeight * 4 + 12.dp
        val minimumContent = if (twoColumns) {
            maxOf(minimumUpdates, pendingHeight)
        } else {
            minimumUpdates + pendingHeight + LibraryShapes.CardGap
        }
        val minimumHero = if (twoColumns) 220.dp else if (scale > 1.3f) 228.dp else 176.dp
        val compactHeroHeight = (168 * scale + 48).dp.coerceAtLeast(minimumHero)
        val minimumNext = (92 * scale + 32).dp.coerceAtLeast(124.dp)
        val dashboardNextHeight = (64 * scale + 32).dp.coerceAtLeast(96.dp)
        val squareQuickHeight = if (twoColumns) ((width - LibraryShapes.CardGap) * .4f - LibraryShapes.CardGap) / 2f else 0.dp
        val squareTop = maxOf(minimumHero, squareQuickHeight + dashboardNextHeight + LibraryShapes.CardGap)
        // Width alone must not make shortcut tiles so tall that a landscape tablet loses its
        // dashboard. Compact the shortcuts before falling back to paging the entire home screen.
        val squareShortcuts = twoColumns && height >= squareTop + minimumContent + LibraryShapes.CardGap
        val shortcutHeight = if (squareShortcuts) squareQuickHeight else if (twoColumns) maxOf(128.dp, quickHeight) else quickHeight
        val minimumTop = if (twoColumns) maxOf(minimumHero, shortcutHeight + dashboardNextHeight + LibraryShapes.CardGap)
            else compactHeroHeight + minimumNext + quickHeight + LibraryShapes.CardGap * 2
        val pagedSections = height < minimumTop + minimumContent + LibraryShapes.CardGap

        val heroCard: @Composable (Modifier) -> Unit = { modifier ->
            HomeHero(
                hero, continuing.isNotEmpty(), covers, clock,
                modifier, importEnabled = !controller.importing,
                onPlay = { hero?.let { playFromList(playback, it, heroSource, mode) } },
                onImport = onImport,
            )
        }
        val nextCard: @Composable (Modifier) -> Unit = { modifier ->
            CirrusHomeNextCard(nextEpisode, nextQueue.isNotEmpty(), modifier, !controller.importing,
                onImport = onImport, onPlay = {
                    nextEpisode?.let { if (nextQueue.isNotEmpty()) playback.play(it, nextSource) else playFromList(playback, it, nextSource, mode) }
                })
        }
        val shortcuts: @Composable (Modifier) -> Unit = { modifier ->
            Row(modifier, horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                CirrusHomeFavoriteTile(favorites.size, Modifier.weight(1f).fillMaxHeight(),
                    onPlay = { favorites.firstOrNull()?.let { playFromList(playback, it, favorites, mode) } },
                    onOpen = { onCollection("favorites") })
                CirrusHomeWeekTile(weekMs, weekDays, statisticsLocalDate(clock).dayOfWeek.value - 1,
                    Modifier.weight(1f).fillMaxHeight().testTag("statistics_entry")) { onCollection("statistics") }
            }
        }
        val heroOverview: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.verticalScroll(rememberScrollState()).testTag("home_overview"),
                verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                heroCard(Modifier.fillMaxWidth().height(compactHeroHeight))
                nextCard(Modifier.fillMaxWidth().height(minimumNext))
                shortcuts(Modifier.fillMaxWidth().height(quickHeight))
            }
        }
        val updates: @Composable (Modifier) -> Unit = { modifier ->
            BoxWithConstraints(modifier) {
                // Four update rows share the available height instead of leaving a trailing gap.
                val fittedRowHeight = if (twoColumns && !pagedSections) {
                    maxOf(rowHeight, (maxHeight - headingHeight - 6.dp) / 4)
                } else rowHeight
                HomeUpdatesSection(updated, feedById, offlineIds, playback, downloads, controller, mode,
                    fittedRowHeight, headingHeight, Modifier.fillMaxSize(), updatesList, onMore = { onCollection("updates") })
            }
        }
        val pending: @Composable (Modifier) -> Unit = { modifier ->
            HomePendingSection(pendingEpisodes, feedById, playback, rowHeight.coerceAtLeast(76.dp), headingHeight,
                modifier, pendingList, pendingItem, { pendingItem = it }, fillHeight = twoColumns && !pagedSections, onPlay = playPending)
        }

        if (!twoColumns) {
            // Reserve the pending row, captions and square covers before growing cards.
            // Card gutters stay fixed instead of stretching with the viewport.
            val shortcutsHeight = minOf(quickHeight, height * .15f)
            val subscriptionCaptionHeight = if (feeds.isNotEmpty()) {
                with(density) { MaterialTheme.typography.titleSmall.lineHeight.toDp() } + 8.dp
            } else 0.dp
            val preferredSubscriptionHeight = ((width - LibraryShapes.CardGap * 2) / 3).coerceAtLeast(0.dp) + subscriptionCaptionHeight
            val compactPendingArtwork = if (width < 400.dp) 56.dp else 64.dp
            val compactPendingPadding = CirrusHomeCompactVerticalInset
            val compactPendingRowHeight = maxOf(compactPendingArtwork, (24 * scale).dp)
            val compactPendingHeight = compactPendingPadding * 2 + compactPendingRowHeight
            // On short windows, reduce the hero before squeezing channel names into tiny covers.
            val baseHeroHeight = minOf(compactHeroHeight,
                (height - shortcutsHeight - compactPendingHeight - preferredSubscriptionHeight - LibraryShapes.CardGap * 3)
                    .coerceAtLeast(minimumHero))
            val remainingHeight = (height - baseHeroHeight - shortcutsHeight - LibraryShapes.CardGap * 3).coerceAtLeast(0.dp)
            val subscriptionHeight = minOf(preferredSubscriptionHeight,
                (remainingHeight - compactPendingHeight).coerceAtLeast(minOf(48.dp + subscriptionCaptionHeight, remainingHeight * .35f)))
            val extraCardHeight = (remainingHeight - compactPendingHeight - subscriptionHeight).coerceAtLeast(0.dp)
            val fittedHeroHeight = baseHeroHeight + extraCardHeight * .75f
            val fittedShortcutsHeight = shortcutsHeight + extraCardHeight * .25f
            Column(Modifier.fillMaxSize().testTag("home_compact_dashboard"),
                verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                heroCard(Modifier.fillMaxWidth().height(fittedHeroHeight))
                HomeCompactPendingCard(pendingEpisodes, feedById, playback, pendingItem, { pendingItem = it },
                    Modifier.fillMaxWidth(), onPlay = playPending)
                shortcuts(Modifier.fillMaxWidth().height(fittedShortcutsHeight))
                HomeSubscriptionRow(feeds, Modifier.fillMaxWidth().height(subscriptionHeight), !controller.importing, onImport, onFeed)
            }
        } else if (pagedSections) {
            // Keep the section pager for small windows, with a scrollable overview for large fonts.
            val pager = rememberPagerState { 3 }
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                LazyRow(state = savedLibraryListState(), modifier = Modifier.height(headingHeight).testTag("home_section_tabs"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(3) { index ->
                        val label = listOf("继续收听", "最近更新", "待播清单")[index]
                        TextButton(onClick = { scope.launch { pager.animateScrollToPage(index) } }, modifier = Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = if (pager.currentPage == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)) { Text(label, maxLines = 1) }
                    }
                }
                HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth().testTag("home_sections"), pageSpacing = LibraryShapes.CardGap) { page ->
                    if (page == 0) heroOverview(Modifier.fillMaxSize()) else {
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                            if (page == 1) updates(Modifier.weight(1f).fillMaxWidth())
                            else pending(Modifier.weight(1f).fillMaxWidth())
                            shortcuts(Modifier.fillMaxWidth().height(quickHeight))
                        }
                    }
                }
            }
        } else {
            // Give the larger update artwork room before growing the hero. In a shorter
            // viewport the rows still adapt, without turning the dashboard into pages.
            val preferredContentHeight = maxOf(minimumContent, headingHeight + 72.dp * 4 + 12.dp)
            val topBudget = (height - preferredContentHeight - LibraryShapes.CardGap).coerceAtLeast(minimumTop)
            val targetTop = if (twoColumns) (height * .51f).coerceIn(minimumTop, maxOf(minimumTop, 372.dp)) else minimumTop
            val topHeight = targetTop.coerceAtMost(topBudget)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                if (twoColumns) Row(Modifier.fillMaxWidth().height(topHeight), horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                    heroCard(Modifier.weight(.6f).fillMaxHeight())
                    Column(Modifier.weight(.4f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                        nextCard(Modifier.weight(1f).fillMaxWidth())
                        if (squareShortcuts) Row(Modifier.fillMaxWidth().height(shortcutHeight), horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                            CirrusHomeFavoriteTile(favorites.size, Modifier.weight(1f).aspectRatio(1f),
                                onPlay = { favorites.firstOrNull()?.let { playFromList(playback, it, favorites, mode) } },
                                onOpen = { onCollection("favorites") })
                            CirrusHomeWeekTile(weekMs, weekDays, statisticsLocalDate(clock).dayOfWeek.value - 1, Modifier.weight(1f).aspectRatio(1f).testTag("statistics_entry")) { onCollection("statistics") }
                        } else shortcuts(Modifier.fillMaxWidth().height(shortcutHeight))
                    }
                } else heroOverview(Modifier.fillMaxWidth().height(topHeight))
                if (twoColumns) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                        updates(Modifier.weight(.42f).fillMaxHeight())
                        pending(Modifier.weight(.58f).fillMaxHeight())
                    }
                } else {
                    Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                        updates(Modifier.weight(1f).fillMaxWidth())
                        pending(Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** The home pending shelf is not the channel's automatic playback continuation. */
internal fun homePendingEpisodes(
    episodes: List<Episode>, continuing: List<Episode>, currentId: String?, manualIds: List<String>,
): List<Episode> {
    val byId = episodes.associateBy { it.id }
    val current = byId[currentId]?.takeUnless { it.played }
    return (listOfNotNull(current) + manualIds.mapNotNull(byId::get) + continuing)
        .distinctBy { it.id }
}

@Composable
private fun HomeSubscriptionRow(
    feeds: List<Feed>, modifier: Modifier, importEnabled: Boolean,
    onImport: () -> Unit, onFeed: (Feed) -> Unit,
) {
    if (feeds.isEmpty()) {
        Surface(onClick = onImport, enabled = importEnabled, modifier = modifier.testTag("home_subscriptions"),
            shape = CirrusHomeCardShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Outlined.Add, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("订阅的频道", style = MaterialTheme.typography.titleSmall)
                    Text("添加 RSS，发现更多声音", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    } else {
        val captionHeight = with(LocalDensity.current) { MaterialTheme.typography.titleSmall.lineHeight.toDp() }
        BoxWithConstraints(modifier) {
            val artworkSize = (maxHeight - captionHeight - 8.dp).coerceAtLeast(0.dp)
            LazyRow(state = savedLibraryListState(), modifier = Modifier.fillMaxSize().testTag("home_subscriptions")
                .semantics { contentDescription = "订阅的频道" }, horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap)) {
                items(feeds, key = { it.id }, contentType = { "feed" }) { feed ->
                    Surface(onClick = { onFeed(feed) }, modifier = Modifier.width(artworkSize).fillMaxHeight().testTag("feed:${feed.id}"),
                        shape = RectangleShape, color = Color.Transparent) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(Modifier.size(artworkSize).testTag("home_subscription_artwork:${feed.id}"),
                                shape = CirrusHomeCardShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                Artwork(feed.artworkUrl, "", Modifier.fillMaxSize(), corner = 0.dp)
                            }
                            Text(feed.title, modifier = Modifier.fillMaxWidth().height(captionHeight).testTag("home_subscription_title:${feed.id}"),
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeCompactPendingCard(
    source: List<Episode>, feeds: Map<String, Feed>, playback: PlaybackActions,
    initialItem: Int, onItemChanged: (Int) -> Unit, modifier: Modifier, onPlay: (Episode) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val state by playback.state.collectAsStateWithLifecycle()
    val pager = rememberPagerState(initialPage = initialItem.coerceIn(0, (source.size - 1).coerceAtLeast(0))) { source.size }
    val updateItem by rememberUpdatedState(onItemChanged)
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { updateItem(it) }
    }
    LaunchedEffect(source.size) {
        if (source.isNotEmpty() && pager.currentPage >= source.size) pager.scrollToPage(source.lastIndex)
    }
    Surface(modifier.fillMaxWidth().testTag("home_pending"), shape = CirrusHomeCardShape,
        color = colors.surfaceContainer, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val density = LocalDensity.current
            val largeText = density.fontScale > 1.3f
            val narrow = maxWidth < 400.dp
            val artworkSize = if (narrow) 56.dp else 64.dp
            val rowHeight = maxOf(artworkSize, (24 * density.fontScale).dp)
            Box(Modifier.fillMaxWidth().padding(horizontal = CirrusHomeContentInset, vertical = CirrusHomeCompactVerticalInset)) {
                if (source.isEmpty()) Box(Modifier.fillMaxWidth().height(rowHeight), contentAlignment = Alignment.CenterStart) {
                    Text("还没有待播节目", style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().height(rowHeight).testTag("home_pending_list")
                        .semantics { stateDescription = "第 ${pager.currentPage + 1} 项，共 ${source.size} 项" },
                        key = { source.getOrNull(it)?.id ?: "pending-placeholder:$it" }, pageSpacing = LibraryShapes.CardGap) { page ->
                        val episode = source.getOrNull(page) ?: return@HorizontalPager
                        val feed = feeds[episode.feedId]
                        val playing = state.episodeId == episode.id && state.isPlaying
                        Surface(onClick = { if (state.episodeId == episode.id) playback.toggle() else onPlay(episode) },
                            modifier = Modifier.fillMaxSize().testTag("pending:${episode.id}"),
                            shape = RoundedCornerShape(LibraryShapes.CardArtworkRadius), color = Color.Transparent) {
                            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Artwork(episode.artworkUrl ?: feed?.artworkUrl, episode.title,
                                    Modifier.size(artworkSize), corner = LibraryShapes.CardArtworkRadius)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(episode.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (!largeText && feed != null) Text(feed.title, style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                                    if (playing) "暂停" else "播放", Modifier.size(if (narrow) 28.dp else 32.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeUpdatesSection(
    source: List<Episode>, feeds: Map<String, Feed>, offlineIds: Set<String>, playback: PlaybackActions,
    downloads: DownloadActions, controller: LibraryUiController, mode: PlaybackMode,
    rowHeight: Dp, headingHeight: Dp, modifier: Modifier, list: LazyListState, onMore: () -> Unit,
) {
    Column(modifier.testTag("home_updates")) {
        Row(Modifier.fillMaxWidth().height(headingHeight), verticalAlignment = Alignment.CenterVertically) {
            Text("最近更新的节目", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
            FilledTonalIconButton(onClick = onMore, modifier = Modifier.testTag("home_updates_more")) {
                Icon(Icons.AutoMirrored.Outlined.ArrowForward, "查看更多", modifier = Modifier.size(20.dp))
            }
        }
        if (source.isEmpty()) HomeInlineEmpty("暂无新单集", "未播放且未清除的新内容会出现在这里。", Modifier.weight(1f).fillMaxWidth())
        else LazyColumn(
            state = list,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("home_updates_list"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(source.take(4).size, key = { source[it].id }, contentType = { "episode" }) { index ->
                val episode = source[index]
                val last = index == minOf(source.lastIndex, 3)
                val segmentedShape = RoundedCornerShape(
                    topStart = if (index == 0) CirrusHomeCardRadius else 4.dp, topEnd = if (index == 0) CirrusHomeCardRadius else 4.dp,
                    bottomStart = if (last) CirrusHomeCardRadius else 4.dp, bottomEnd = if (last) CirrusHomeCardRadius else 4.dp)
                EpisodeRow(episode, feeds[episode.feedId], episode.id in offlineIds, downloads, controller,
                    onPlay = { playFromList(playback, episode, source, mode) }, onEnqueue = { playback.enqueue(episode) },
                    modifier = Modifier.height(rowHeight).fillMaxWidth().testTag("home_update:${episode.id}")
                        .animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec()), compact = true, shape = segmentedShape, minHeight = rowHeight, homeCard = true)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomePendingSection(
    source: List<Episode>, feeds: Map<String, Feed>, playback: PlaybackActions, rowHeight: Dp, headingHeight: Dp,
    modifier: Modifier, list: LazyListState, initialItem: Int, onItemChanged: (Int) -> Unit,
    fillHeight: Boolean, onPlay: (Episode) -> Unit,
) {
    val reducedMotion = !LocalMotionPolicy.current.enabled
    val playerState by playback.state.collectAsStateWithLifecycle()
    BoxWithConstraints(modifier.testTag("home_pending")) {
        val scale = LocalDensity.current.fontScale
        val viewportWidth = maxWidth
        val useCoverCards = maxHeight - headingHeight >= 144.dp && scale <= 1.3f
        val availableCardHeight = (maxHeight - headingHeight).coerceAtLeast(0.dp)
        val cardSize = minOf(availableCardHeight, 260.dp, maxWidth * .85f)
        val cardHeight = if (fillHeight) availableCardHeight else cardSize
        val itemCount by rememberUpdatedState(source.size)
        // Pager keeps measurements internally. Recreate them for a changed viewport or motion mode,
        // while the logical browsing position lives above the adaptive layout branches.
        val carousel = remember(viewportWidth, cardSize, reducedMotion, source.isEmpty()) {
            CarouselState(currentItem = initialItem.coerceIn(0, (source.size - 1).coerceAtLeast(0)), itemCount = { itemCount })
        }
        val updateItem by rememberUpdatedState(onItemChanged)
        LaunchedEffect(carousel, useCoverCards) {
            if (source.isEmpty()) return@LaunchedEffect
            if (reducedMotion || !useCoverCards) {
                // BoxWithConstraints can compose during measure; defer the list restore to its
                // next layout pass instead of forcing a nested measure via scrollToItem.
                list.requestScrollToItem(initialItem.coerceIn(source.indices))
                snapshotFlow { list.firstVisibleItemIndex }.collect { updateItem(it) }
            } else snapshotFlow { carousel.currentItem }.collect { updateItem(it) }
        }
        // The reduced-motion row keeps direct manipulation without morphing or animated jumps.
        val currentItem = if (reducedMotion || !useCoverCards) list.firstVisibleItemIndex else carousel.currentItem
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(headingHeight), verticalAlignment = Alignment.CenterVertically) {
                Text("待播清单", style = MaterialTheme.typography.titleMedium, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
            }
            if (source.isEmpty()) HomeInlineEmpty("还没有待播节目", "手动加入待播或尚未听完的节目会留在这里。", Modifier.fillMaxWidth().height(rowHeight))
            else if (useCoverCards) {
                val carouselModifier = Modifier.fillMaxWidth().height(cardHeight).testTag("home_pending_list")
                    .semantics { stateDescription = "第 ${currentItem + 1} 项，共 ${source.size} 项" }
                if (reducedMotion) LazyRow(
                    state = list, modifier = carouselModifier,
                    horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap),
                ) {
                    items(source, key = { it.id }) { episode ->
                        HomePendingCover(episode, feeds[episode.feedId], playerState, Modifier.size(cardSize, cardHeight).testTag("pending:${episode.id}")) {
                            if (playerState.episodeId == episode.id) playback.toggle() else onPlay(episode)
                        }
                    }
                } else key(carousel) {
                    HorizontalMultiBrowseCarousel(
                        state = carousel, preferredItemWidth = cardSize, modifier = carouselModifier,
                        itemSpacing = LibraryShapes.CardGap,
                        flingBehavior = CarouselDefaults.singleAdvanceFlingBehavior(
                            carousel,
                            snapAnimationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        ),
                    ) { index ->
                        val episode = source.getOrNull(index) ?: return@HorizontalMultiBrowseCarousel
                        val drawInfo = carouselItemDrawInfo
                        // Read the mask in the draw phase. Re-laying out text while dragging would
                        // make it reflow; leaving it opaque exposes chopped words and controls.
                        val detailsAlpha = {
                            val expansion = if (drawInfo.maxSize > 0f) drawInfo.size / drawInfo.maxSize else 1f
                            val progress = ((expansion - .85f) / .15f).coerceIn(0f, 1f)
                            progress * progress * (3f - 2f * progress)
                        }
                        Box(Modifier.fillMaxWidth().height(cardHeight).maskClip(CirrusHomeCardShape)) {
                            HomePendingCover(
                                episode, feeds[episode.feedId], playerState,
                                Modifier.fillMaxSize().testTag("pending:${episode.id}"), shape = RectangleShape,
                                detailsAlpha = detailsAlpha,
                            ) {
                                if (playerState.episodeId == episode.id) playback.toggle() else onPlay(episode)
                            }
                        }
                    }
                }
            }
            else LazyColumn(
                state = list, modifier = Modifier.fillMaxWidth().weight(1f).testTag("home_pending_list"),
                verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 4.dp),
            ) {
                items(source, key = { it.id }) { episode ->
                    ContinueTile(episode, feeds[episode.feedId], Modifier.fillMaxWidth().height(rowHeight).testTag("pending:${episode.id}")
                        .animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec())) { onPlay(episode) }
                }
            }
        }
    }
}

@Composable
private fun HomePendingCover(
    episode: Episode, feed: Feed?, state: PlayerSnapshot, modifier: Modifier,
    shape: Shape = CirrusHomeCardShape, detailsAlpha: () -> Float = { 1f }, onPlay: () -> Unit,
) {
    val artworkUrl = episode.artworkUrl ?: feed?.artworkUrl
    val background by rememberPendingCardBackground(artworkUrl)
    val current = state.episodeId == episode.id
    val duration = (if (current) state.durationMs else 0L).takeIf { it > 0 } ?: episodeDuration(episode)
    val position = if (current) state.positionMs else episode.positionMs
    val showsProgress = current || position > 0
    val fraction = if (duration > 0) (position.toDouble() / duration).toFloat().coerceIn(0f, 1f) else 0f
    val remaining = (duration - position).coerceAtLeast(0)
    Surface(onClick = onPlay, modifier = modifier.semantics {
        contentDescription = "${if (current && state.isPlaying) "暂停" else "继续收听"}${episode.title}，进度 ${(fraction * 100).toInt()}%，${if (showsProgress) "剩余 ${durationLabel(remaining)}" else "时长 ${durationLabel(duration)}"}"
    }, shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Box(Modifier.fillMaxSize().background(background)) {
            Artwork(artworkUrl, "", Modifier.align(Alignment.TopCenter).fillMaxWidth().aspectRatio(1f)
                .testTag("pending_artwork:${episode.id}"), corner = 0.dp)
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = detailsAlpha() }.pendingCardScrim(background))
            // The whole card is one playback action, including when its details have faded out.
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().graphicsLayer { alpha = detailsAlpha() }.clearAndSetSemantics {}.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(episode.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Normal,
                    color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Surface(shape = CircleShape, color = Color.White.copy(alpha = .3f), contentColor = Color.White,
                    modifier = Modifier.height(36.dp)) {
                    Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Icon(if (current && state.isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, null, Modifier.size(16.dp))
                        if (showsProgress) Box(Modifier.width(32.dp).height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = .35f))) {
                            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Color.White, CircleShape))
                        }
                        Text(if (showsProgress) "−${durationLabel(remaining)}" else duration.takeIf { it > 0 }?.let(::durationLabel) ?: "--:--",
                            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeInlineEmpty(title: String, detail: String, modifier: Modifier) {
    Surface(modifier, shape = CirrusHomeCardShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        BoxWithConstraints(Modifier.padding(CirrusHomeContentInset)) {
            val scale = LocalDensity.current.fontScale
            val showDetail = maxHeight >= (44 * scale).dp
            Column(Modifier.align(Alignment.CenterStart), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (showDetail) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

internal val HomeFlowerShape: Shape = GenericShape { size, _ ->
    val cx = size.width / 2f
    val cy = size.height / 2f
    for (step in 0..240) {
        val angle = step * 2.0 * PI / 240 - PI / 2
        val radius = .92 + .08 * cos(angle * 12)
        val x = cx + (cx * radius * cos(angle)).toFloat()
        val y = cy + (cy * radius * sin(angle)).toFloat()
        if (step == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

private data class HomeHeroColors(
    val background: Color, val ink: Color, val button: Color, val buttonInk: Color, val badge: Color, val badgeInk: Color,
)

@Composable
private fun homeHeroColors(): HomeHeroColors = with(MaterialTheme.colorScheme) {
    HomeHeroColors(lerp(primaryContainer, primary, .10f), onPrimaryContainer,
        primary, onPrimary, primaryContainer, onPrimaryContainer)
}

private val HomeHeroCoverShape: Shape = GenericShape { size, _ ->
    val cx = size.width / 2f
    val cy = size.height / 2f
    for (step in 0..240) {
        val angle = step * 2.0 * PI / 240 - PI / 2
        val radius = .94 + .06 * cos(angle * 8)
        val x = cx + (cx * radius * cos(angle)).toFloat()
        val y = cy + (cy * radius * sin(angle)).toFloat()
        if (step == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

@Composable
private fun HomeHero(
    episode: Episode?, resumable: Boolean, covers: List<HomeHeroArtwork>, clock: Long,
    modifier: Modifier, importEnabled: Boolean,
    onPlay: () -> Unit, onImport: () -> Unit,
) {
    val density = LocalDensity.current
    val scale = density.fontScale
    val (color, ink, button, buttonInk, badge, badgeInk) = homeHeroColors()
    BoxWithConstraints(modifier) {
        val horizontalInset = CirrusHomeContentInset
        val verticalInset = CirrusHomeContentInset
        Surface(Modifier.fillMaxSize().testTag("home_hero"),
            shape = CirrusHomeHeroShape, color = color) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = horizontalInset, vertical = verticalInset)) {
                val height = maxHeight
                val gap = 12.dp
                val stacked = episode != null && maxWidth < 460.dp && height >= 400.dp && scale <= 1.3f
                val showArt = episode != null && maxWidth >= 270.dp && scale <= 1.3f && height >= 148.dp
                val artSize = minOf(maxWidth * .43f, height, 300.dp)
                val textWidth = if (showArt && !stacked) maxWidth - artSize - gap else maxWidth
                // Keep controls on a reading scale rather than scaling them with the artwork.
                val actionHeight = (32 * scale + 24).dp.coerceAtLeast(56.dp)
                val heading = if (episode == null) "从这里开始" else if (resumable) "继续收听" else "今日推荐"
                val titleSize = minOf(44f, textWidth.value / ((heading.length + .2f) * scale)).coerceAtLeast(20f)
                val headingHeight = with(density) { (titleSize * 1.15f).sp.toDp() }
                val detailHeight = with(density) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
                val dateHeight = with(density) { MaterialTheme.typography.labelMedium.lineHeight.toDp() }
                val headingBudget = actionHeight + 24.dp + headingHeight + 10.dp + detailHeight
                val showHeading = height >= headingBudget
                val showDate = showHeading && height >= headingBudget + dateHeight + 8.dp
                val duration = episode?.let(::episodeDuration) ?: 0L
                val position = episode?.positionMs?.coerceAtLeast(0) ?: 0L
                val progressPosition = if (duration > 0) position.coerceAtMost(duration) else position
                val resumeDescription = if (resumable) {
                    if (duration > 0) "已听 ${durationLabel(progressPosition)} · 剩余 ${durationLabel(duration - progressPosition)}"
                    else "已听 ${durationLabel(progressPosition)}"
                } else ""
                val intro: @Composable () -> Unit = {
                    Column {
                        if (showDate) {
                            Text(statisticsDateLabel(clock), style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Normal, color = ink.copy(alpha = .78f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("home_hero_date"))
                            Spacer(Modifier.height(8.dp))
                        }
                        if (showHeading) {
                            Text(heading,
                                style = MaterialTheme.typography.headlineLarge, fontSize = titleSize.sp, lineHeight = (titleSize * 1.15f).sp,
                                letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold, color = ink,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("home_hero_heading").semantics { heading() })
                            Spacer(Modifier.height(10.dp))
                        }
                        Text(episode?.title ?: "订阅、收藏、慢慢听。", style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Normal, color = ink.copy(alpha = .88f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("home_hero_title"))
                    }
                }
                val action: @Composable () -> Unit = {
                    Button(onClick = if (episode == null) onImport else onPlay, enabled = episode != null || importEnabled,
                            modifier = Modifier.widthIn(min = minOf(textWidth, 152.dp), max = textWidth)
                                .height(actionHeight).testTag(if (episode == null) "home_import" else "home_hero_play")
                                .semantics { if (resumeDescription.isNotEmpty()) stateDescription = resumeDescription },
                            shape = CircleShape, colors = ButtonDefaults.buttonColors(containerColor = button, contentColor = buttonInk),
                            contentPadding = PaddingValues(horizontal = 24.dp)) {
                            Icon(if (episode == null) Icons.Outlined.Add else Icons.Filled.PlayArrow, null,
                                Modifier.size(24.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (episode == null) "添加 RSS" else "播放", style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
                if (stacked && showArt) {
                    Column(Modifier.fillMaxSize()) {
                        intro()
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = gap), contentAlignment = Alignment.CenterEnd) {
                            val size = minOf(maxWidth * .85f, maxHeight, 300.dp)
                            HomeHeroCollage(covers, clock, Modifier.size(size).testTag("home_hero_artwork"), color, badge, badgeInk)
                        }
                        action()
                    }
                } else {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).testTag("home_hero_copy"), verticalArrangement = Arrangement.Center) {
                            intro()
                            Spacer(Modifier.height(if (showHeading) 24.dp else gap))
                            action()
                        }
                        if (showArt) HomeHeroCollage(covers, clock, Modifier.size(artSize).testTag("home_hero_artwork"), color, badge, badgeInk)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeHeroCollage(
    covers: List<HomeHeroArtwork>, clock: Long, modifier: Modifier, cardColor: Color, badgeColor: Color, badgeInk: Color,
) {
    BoxWithConstraints(modifier.clearAndSetSemantics {}) {
        val edge = minOf(maxWidth, maxHeight)
        covers.firstOrNull()?.let { cover ->
            Box(Modifier.align(Alignment.CenterStart).offset(y = if (covers.size > 1) edge * -.07f else 0.dp)
                .size(edge * .86f).testTag("home_hero_primary_artwork").clip(HomeHeroCoverShape)) {
                Artwork(cover.url, cover.title, Modifier.fillMaxSize(), corner = 0.dp)
            }
        }
        covers.getOrNull(1)?.let { cover ->
            val shape = RoundedCornerShape(topStartPercent = 50, topEndPercent = 50, bottomEndPercent = 12, bottomStartPercent = 12)
            Box(Modifier.align(Alignment.BottomEnd).offset(y = edge * -.05f).size(edge * .43f)
                .background(cardColor, shape).padding(3.dp).clip(shape)) {
                Artwork(cover.url, cover.title, Modifier.fillMaxSize(), corner = 0.dp)
            }
        }
        covers.getOrNull(2)?.let { cover ->
            Box(Modifier.align(Alignment.BottomStart).offset(x = edge * .04f).size(edge * .25f)
                .background(cardColor, CircleShape).padding(3.dp).clip(CircleShape)) {
                Artwork(cover.url, cover.title, Modifier.fillMaxSize(), corner = 0.dp)
            }
        }
        Box(Modifier.align(Alignment.TopEnd).size(edge * .4f).background(cardColor, HomeHeroCoverShape).padding(3.dp)
            .background(badgeColor, HomeHeroCoverShape), contentAlignment = Alignment.Center) {
            Text(statisticsLocalDate(clock).dayOfMonth.toString(), fontSize = (edge.value * .16f).coerceIn(20f, 44f).sp,
                fontWeight = FontWeight.Bold, color = badgeInk)
        }
    }
}

internal data class HomeHeroArtwork(val url: String?, val title: String)

internal fun homeHeroArtwork(
    continuingEpisodes: List<Episode>,
    fallbackEpisodes: List<Episode>,
    feeds: Map<String, Feed>,
): List<HomeHeroArtwork> {
    val hasContinuingEpisodes = continuingEpisodes.isNotEmpty()
    val source = if (hasContinuingEpisodes) continuingEpisodes else fallbackEpisodes
    return source.distinctBy { episode ->
        if (hasContinuingEpisodes) episode.feedId
        else episode.artworkUrl ?: feeds[episode.feedId]?.artworkUrl ?: episode.feedId
    }.take(3).map { episode ->
        val channelArtwork = feeds[episode.feedId]?.artworkUrl
        HomeHeroArtwork(
            url = if (hasContinuingEpisodes) channelArtwork ?: episode.artworkUrl else episode.artworkUrl ?: channelArtwork,
            title = episode.title,
        )
    }
}

@Composable
private fun ContinueTile(episode: Episode, feed: Feed?, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier, color = MaterialTheme.colorScheme.surfaceContainerLow, shape = CirrusHomeCardShape) {
        Row(Modifier.padding(LibraryShapes.RowInset), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Artwork(episode.artworkUrl ?: feed?.artworkUrl, episode.title, Modifier.size(40.dp), corner = LibraryShapes.InsetArtworkRadius)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(episode.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("已听 ${durationLabel(episode.positionMs)}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Outlined.PlayArrow, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun CollectionScreen(
    kind: String, source: List<Episode>, feeds: Map<String, Feed>, mode: PlaybackMode, offline: Set<String>,
    playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController, onBack: (() -> Unit)?,
) {
    val title = when (kind) { "favorites" -> "喜欢的声音"; "recent" -> "最近收听"; else -> "下载与离线" }
    LazyColumn(state = savedLibraryListState(), contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
        if (onBack != null) item(key = "back") { CollectionBack(onBack) }
        item(key = "heading") {
            LibrarySectionHeading(title, if (kind == "downloads") "${source.count { it.id in offline }} 集离线可用 · ${mode.label}" else "${source.size} 集 · ${mode.label}")
        }
        if (source.isEmpty()) item(key = "empty") {
            EmptyLibraryState(
                when (kind) { "favorites" -> "还没有收藏"; "recent" -> "还没有收听记录"; else -> "还没有下载" },
                when (kind) { "favorites" -> "在单集菜单中收藏，把喜欢的声音留在这里。"; "recent" -> "开始收听后，实际听过的内容会出现在这里。"; else -> "在单集菜单中下载音频，完成后就能离线收听。" },
                icon = when (kind) { "favorites" -> Icons.Outlined.FavoriteBorder; "recent" -> Icons.Outlined.History; else -> Icons.Outlined.Download },
            )
        }
        items(source, key = { it.id }, contentType = { "episode" }) { episode ->
            Box(Modifier.animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec())) {
                LibraryEpisode(episode, feeds, source, mode, offline, playback, downloads, controller, showDownload = kind == "downloads")
            }
        }
    }
}

@Composable
internal fun LibraryEpisode(
    episode: Episode, feeds: Map<String, Feed>, source: List<Episode>, mode: PlaybackMode, offline: Set<String>,
    playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController, showDownload: Boolean = false,
) {
    EpisodeRow(
        episode, feeds[episode.feedId], episode.id in offline, downloads, controller,
        onPlay = { playFromList(playback, episode, source, mode) }, onEnqueue = { playback.enqueue(episode) },
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp), showDownloadAction = showDownload,
    )
}
