package cc.feedtune.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.MenuOpen
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LibraryTransferActions
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** UI only. Playback, download and transfer lifetimes belong to the supplied actions. */
@Composable
fun FeedTuneApp(
    repository: LibraryRepository,
    playback: PlaybackActions,
    downloads: DownloadActions,
    transfers: LibraryTransferActions? = null,
    notificationTarget: cc.feedtune.android.automation.NotificationRoute.Target? = null,
    onNotificationConsumed: () -> Unit = {},
) {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as cc.feedtune.android.FeedTuneApplication
    val settings by app.settings.settings.collectAsStateWithLifecycle()
    val playerFlightRegistry = remember { CirrusPlayerFlightRegistry() }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalAppSettings provides settings,
        LocalCirrusPlayerFlightRegistry provides playerFlightRegistry,
        LocalSettingsRepository provides app.settings,
        LocalContentRepository provides (repository as cc.feedtune.android.core.LocalContentRepository),
        LocalEpisodePlayback provides playback,
    ) {
        FeedTuneTheme {
            val motionPolicy = rememberMotionPolicy()
            androidx.compose.runtime.CompositionLocalProvider(LocalMotionPolicy provides motionPolicy) {
            val library by repository.library.collectAsStateWithLifecycle()
            val statusesFlow = remember(downloads) { downloads.downloads.map { tasks -> tasks.mapValues { it.value.status } }.distinctUntilChanged() }
            val downloadStatuses by statusesFlow.collectAsStateWithLifecycle(initialValue = emptyMap())
            val offlineIds by rememberOfflineEpisodes(library.episodes, downloadStatuses)
            val snackbar = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val controller = remember(repository, scope, snackbar) { LibraryUiController(repository, scope, snackbar) }
            var modeName by rememberSaveable { mutableStateOf(PlaybackMode.PODCAST.name) }
            var pageName by rememberSaveable { mutableStateOf(LibraryPage.HOME.name) }
            var feedId by rememberSaveable { mutableStateOf<String?>(null) }
            var searchOpen by rememberSaveable { mutableStateOf(false) }
            var query by rememberSaveable { mutableStateOf("") }
            var importOpen by rememberSaveable { mutableStateOf(false) }
            var playerOpen by rememberSaveable { mutableStateOf(false) }
            var queueOpen by rememberSaveable { mutableStateOf(false) }
            val queueBackgroundFocus = remember { FocusRequester() }
            var queueFocusSaved by remember { mutableStateOf(false) }
            val openQueue = {
                queueFocusSaved = queueBackgroundFocus.saveFocusedChild()
                queueOpen = true
            }
            val restoreQueueFocus = {
                if (queueFocusSaved && !queueBackgroundFocus.restoreFocusedChild()) queueBackgroundFocus.requestFocus()
                queueFocusSaved = false
            }
            var collectionRequest by rememberSaveable { mutableStateOf<String?>(null) }
            var deleteFeedId by rememberSaveable { mutableStateOf<String?>(null) }
            val mode = PlaybackMode.valueOf(modeName)
            LaunchedEffect(notificationTarget, library.feeds) {
                val target = notificationTarget ?: return@LaunchedEffect
                val targetFeed = library.feeds.firstOrNull { it.id == target.feedId } ?: return@LaunchedEffect
                modeName = targetFeed.mode.name
                pageName = LibraryPage.LIBRARY.name
                feedId = target.feedId
                query = ""; searchOpen = false
                collectionRequest = null
                onNotificationConsumed()
            }
            val page = LibraryPage.valueOf(pageName)
            val libraryNavigation = rememberSaveable(mode.name, page.name, saver = LibraryNavigation.Saver) { LibraryNavigation() }
            val settingsNavigation = rememberSaveable(page.name, saver = SettingsNavigation.Saver) { SettingsNavigation() }
            val transferPicker = rememberTransferFilePicker(transfers, mode)
            val feed = library.feeds.firstOrNull { it.id == feedId && it.mode == mode }
            val deletingFeed = library.feeds.firstOrNull { it.id == deleteFeedId }
            val channelLayouts by cc.feedtune.android.settings.LibraryLayoutStore.get(androidx.compose.ui.platform.LocalContext.current).layouts.collectAsStateWithLifecycle()
            val channels = remember(library.feeds, mode, channelLayouts) {
                cc.feedtune.android.settings.orderedFeeds(library.feeds.filter { it.mode == mode }, channelLayouts.getValue(mode))
            }
            val destinations = listOf(LibraryPage.HOME, LibraryPage.LIBRARY, LibraryPage.SETTINGS)
            fun navigate(destination: LibraryPage) { libraryNavigation.collection = null; pageName = destination.name; feedId = null; query = ""; searchOpen = false; collectionRequest = if (destination == LibraryPage.LIBRARY) "overview" else null }
            BackHandler(enabled = (feedId != null || searchOpen || page !in destinations) && !playerOpen && !queueOpen && !importOpen && deletingFeed == null) {
                if (searchOpen) { searchOpen = false; query = "" }
                else if (feedId != null) feedId = null
                else navigate(LibraryPage.LIBRARY)
            }
            LaunchedEffect(query) {
                if (query.isNotBlank()) { kotlinx.coroutines.delay(1000); runCatching { app.repository.saveSearch(query.trim()) } }
            }
            PlaybackErrorMessages(playback, snackbar)
            BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                val compact = maxWidth < 600.dp
                val expandable = maxWidth >= 840.dp
                val expanded = expandable && settings.sidebarExpanded
                val targetSidebarWidth = librarySidebarWidth(maxWidth, expanded)
                val sidebarWidth by androidx.compose.animation.core.animateDpAsState(
                    targetSidebarWidth,
                    animationSpec = androidx.compose.animation.core.tween(
                        durationMillis = if (motionPolicy.enabled) motionPolicy.navigationDuration else 0,
                        easing = PlayerEaseOut,
                    ),
                    label = "sidebar_width",
                )
                // Every dependent measurement follows the animated sidebar frame.
                val availableWidth = maxWidth - sidebarWidth
                val dockWidth = playerPanelWidth(maxWidth, expanded, sidebarWidth)
                val dockSlotWidth = dockWidth + PlayerPanelGap + PlayerPanelOuterInset
                val detailWidth = availableWidth - LibraryShapes.ContentInset * 2
                val detailCanDock = feed == null || feedDetailCanSplit(
                    detailWidth, detailWidth - dockSlotWidth, androidx.compose.ui.platform.LocalDensity.current.fontScale,
                )
                val canDock = !compact && availableWidth - dockSlotWidth >= 480.dp && detailCanDock
                val playbackItem by remember(playback) { playback.state.map { it.episodeId }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = null)
                val dock = canDock && settings.dockPlayer && playbackItem != null
                val keepHomeMiniPlayer = compact && page == LibraryPage.HOME && feed == null
                // The shell owns safe areas; each card layout owns its uniform content inset.
                val framedContent = !compact && (feed != null || (page == LibraryPage.HOME && !searchOpen))
                Row(Modifier.fillMaxSize().focusRequester(queueBackgroundFocus).focusGroup().semantics { if (queueOpen) hideFromAccessibility() }) {
                    if (!compact) LibrarySidebar(
                        expanded, page, mode, channels, feedId,
                        onPlaylist = { playlist ->
                            navigate(LibraryPage.LIBRARY)
                            collectionRequest = "playlist:${playlist.id}"
                        },
                        onMode = { modeName = it.name; feedId = null; query = ""; searchOpen = false; collectionRequest = null },
                        onNavigate = ::navigate,
                        onFeed = { selected -> navigate(LibraryPage.LIBRARY); feedId = selected.id },
                        onImport = { importOpen = true },
                        importEnabled = !controller.importing,
                        modifier = Modifier.width(sidebarWidth).testTag("sidebar").sidebarSwipe(expanded, expandable,
                            with(androidx.compose.ui.platform.LocalDensity.current) { 44.dp.toPx() }) { value -> app.settings.update { it.copy(sidebarExpanded = value) } },
                    )
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxSize()
                            .then(if (framedContent || dock) Modifier.statusBarsPadding().navigationBarsPadding() else Modifier)
                            .padding(vertical = if (compact) 0.dp else if (framedContent || dock) PlayerPanelVerticalInset else LibraryShapes.PageInset)
                            .testTag("library_surface"),
                        color = MaterialTheme.colorScheme.surface,
                        shape = if (compact) androidx.compose.ui.graphics.RectangleShape else if (framedContent) LibraryShapes.Shell else LibraryShapes.Card,
                    ) {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val fullContentHeight = maxHeight
                            val density = LocalDensity.current
                            var miniPlayerHeight by remember { mutableStateOf(80.dp) }
                            val showMiniPlayer = !dock && (playbackItem != null || keepHomeMiniPlayer)
                            val floatingPlayerInset = if (showMiniPlayer) miniPlayerHeight else 0.dp
                            val miniPlayer: @Composable (Modifier) -> Unit = { modifier ->
                                MiniPlayer(playback, downloads, library, offlineIds, controller,
                                    modifier.padding(horizontal = if (compact) 16.dp else 24.dp, vertical = 8.dp)
                                        .widthIn(max = 1304.dp).fillMaxWidth(),
                                    active = !playerOpen && !queueOpen,
                                    onOpen = { playerOpen = true }, onQueue = openQueue,
                                    onDock = if (canDock) ({ app.settings.update { it.copy(dockPlayer = true) } }) else null,
                                    shadowElevation = if (!compact && feed != null) 0.dp else 3.dp,
                                    alwaysVisible = keepHomeMiniPlayer)
                            }
                            val collection = libraryNavigation.collection
                            val compactTitle = when {
                                page == LibraryPage.SETTINGS -> settingsNavigation.title
                                feed != null -> feed.title
                                collection == "updates" -> "新单集"
                                collection == "statistics" -> "收听统计"
                                collection == "favorites" -> "喜欢的声音"
                                collection == "downloads" -> "下载与离线"
                                collection == "recent" -> "最近收听"
                                page == LibraryPage.FAVORITES -> "喜欢的声音"
                                page == LibraryPage.DOWNLOADS -> "下载与离线"
                                page == LibraryPage.RECENT -> "最近收听"
                                collection == "playlists" || collection?.startsWith("playlist:") == true || collection?.startsWith("imported:") == true -> "播放列表"
                                page != LibraryPage.HOME && page != LibraryPage.LIBRARY -> page.label
                                else -> mode.label
                            }
                            val compactBack: (() -> Unit)? = when {
                                page == LibraryPage.SETTINGS && settingsNavigation.category != null -> settingsNavigation::back
                                feed != null -> ({ feedId = null; query = ""; searchOpen = false })
                                collection != null -> ({ libraryNavigation.collection = null; query = ""; searchOpen = false })
                                page !in listOf(LibraryPage.HOME, LibraryPage.LIBRARY, LibraryPage.SETTINGS) -> ({ navigate(LibraryPage.LIBRARY) })
                                else -> null
                            }
                            Scaffold(
                                containerColor = MaterialTheme.colorScheme.surface,
                                contentWindowInsets = if (framedContent) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
                                topBar = { if (compact) LibraryTopBar(
                                    mode, feed, searchOpen, query, controller.importing, feed != null && feed.id in controller.refreshingIds,
                                    onBack = { feedId = null; query = ""; searchOpen = false },
                                    onSearch = { if (page == LibraryPage.SETTINGS) pageName = LibraryPage.LIBRARY.name; searchOpen = !searchOpen; if (!searchOpen) query = "" },
                                    onQuery = { query = it; if (it.isNotBlank()) { searchOpen = true; if (page == LibraryPage.SETTINGS) pageName = LibraryPage.LIBRARY.name } },
                                    onImport = { importOpen = true },
                                    onMode = { modeName = it.name; feedId = null; query = ""; collectionRequest = null },
                                    onRefresh = { feed?.let(controller::refresh) }, onDelete = { deleteFeedId = feed?.id },
                                    wideLayout = !compact, sidebarExpanded = expanded,
                                    onToggleSidebar = if (expandable) ({ app.settings.update { it.copy(sidebarExpanded = !expanded) } }) else null,
                                    libraryMenu = {
                                        Box(Modifier.size(48.dp)) { AddContentButton(false, mode, !controller.importing, { importOpen = true }) }
                                    },
                                    compactTitle = compactTitle,
                                    compactBack = compactBack,
                                    compactBackDescription = if (page == LibraryPage.SETTINGS) settingsNavigation.backDescription else "返回资料库",
                                    showCompactMode = page != LibraryPage.SETTINGS && feed == null && collection == null && page in listOf(LibraryPage.HOME, LibraryPage.LIBRARY),
                                    showCompactSearch = page != LibraryPage.SETTINGS && collection != "updates",
                                    showCompactImport = page != LibraryPage.SETTINGS && feed == null && collection == null && page in listOf(LibraryPage.HOME, LibraryPage.LIBRARY),
                                ) },
                                snackbarHost = { if (!playerOpen) SnackbarHost(snackbar, Modifier.padding(bottom = floatingPlayerInset).widthIn(max = 680.dp)) },
                                bottomBar = {
                                    Column(Modifier.fillMaxWidth().then(if (compact) Modifier else Modifier.navigationBarsPadding()), horizontalAlignment = Alignment.CenterHorizontally) {
                                        if (compact) NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                                            destinations.forEach { destination ->
                                                val selected = if (destination == LibraryPage.LIBRARY) page !in listOf(LibraryPage.HOME, LibraryPage.SETTINGS) else page == destination
                                                NavigationBarItem(
                                                selected = selected,
                                                modifier = Modifier.testTag("navigation_${destination.name.lowercase()}"),
                                                onClick = { navigate(destination) }, icon = { Icon(destinationIcon(destination, selected), null) }, label = { Text(destination.label) },
                                            ) }
                                        }
                                    }
                                },
                            ) { padding ->
                                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                    androidx.compose.runtime.CompositionLocalProvider(
                                        LocalCompactPageTitle provides compactTitle.takeIf { compact },
                                        LocalFloatingPlayerInset provides floatingPlayerInset,
                                    ) {
                                        Column(Modifier.fillMaxSize()) {
                                            if (!compact && searchOpen && feed == null) OutlinedTextField(
                                                value = query, onValueChange = { query = it },
                                                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp).testTag("library_search"),
                                                placeholder = { Text("搜索${mode.label}资料库") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                                                trailingIcon = { IconButton({ query = ""; searchOpen = false }) { Icon(Icons.Outlined.Close, "关闭搜索") } },
                                                singleLine = true, shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
                                            )
                                            AnimatedContent(
                                                targetState = page,
                                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                                transitionSpec = {
                                                    val direction = if (targetState.ordinal >= initialState.ordinal) 1 else -1
                                                    if (!motionPolicy.enabled) {
                                                        fadeIn(tween(motionPolicy.stateDuration, easing = PlayerEaseOut)) togetherWith
                                                            fadeOut(tween(motionPolicy.stateDuration, easing = PlayerEaseOut))
                                                    } else {
                                                        val enter = fadeIn(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                                                            slideInHorizontally(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { it * direction / 18 }
                                                        val exit = fadeOut(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                                                            slideOutHorizontally(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { -it * direction / 18 }
                                                        enter togetherWith exit
                                                    }
                                                },
                                                contentKey = { it },
                                                label = "library_navigation",
                                            ) { destinationPage ->
                                                if (destinationPage == LibraryPage.SETTINGS && !searchOpen) SettingsScreen(
                                                    onDownloads = { navigate(LibraryPage.DOWNLOADS) }, onPlaylists = { navigate(LibraryPage.PLAYLISTS) },
                                                    importSettings = { if (transfers != null && transferPicker != null) LibraryImportSettings(transfers, transferPicker, mode) },
                                                    navigation = settingsNavigation,
                                                ) else Box(Modifier.fillMaxSize()) {
                                                    LibraryBrowser(library, mode, destinationPage, feed, query, offlineIds, downloadStatuses, playback, downloads, controller,
                                                        onFeed = { feedId = it.id; query = ""; searchOpen = false }, onImport = { importOpen = true },
                                                        collectionRequest = collectionRequest, onCollectionRequestConsumed = { collectionRequest = null },
                                                        onSearch = { searchOpen = true },
                                                        onQuery = if (!compact) ({ query = it; searchOpen = it.isNotBlank() }) else null,
                                                        onDeleteFeed = { deleteFeedId = feed?.id },
                                                        undockedContentWidth = availableWidth,
                                                        fullContentHeight = fullContentHeight,
                                                        sidePlayerVisible = dock,
                                                        navigation = libraryNavigation,
                                                        globalSearchOpen = searchOpen,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (showMiniPlayer) miniPlayer(
                                        Modifier.align(Alignment.BottomCenter).onSizeChanged { size ->
                                            miniPlayerHeight = with(density) { size.height.toDp() }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    // Align the player with the library's shell and content insets.
                    if (dock) Box(Modifier.width(dockSlotWidth).fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(start = PlayerPanelGap, end = PlayerPanelOuterInset, top = PlayerPanelVerticalInset, bottom = PlayerPanelVerticalInset)) {
                        SidePlayer(playback, downloads, library, offlineIds, controller, onOpen = { playerOpen = true }, onQueue = openQueue, onCollapse = { app.settings.update { it.copy(dockPlayer = false) } })
                    }
                }
                PlayerQueueOverlay(queueOpen, playback, library, { queueOpen = false }, queueBackgroundFocus, queueFocusSaved, restoreQueueFocus)
            }
            if (importOpen) ImportFeedDialog(mode, onDismiss = { importOpen = false }, onImport = { url -> importOpen = false; controller.importFeed(url, mode) })
            if (deletingFeed != null) FeedTuneAlertDialog(
                onDismissRequest = { if (controller.deletingId == null) deleteFeedId = null }, title = { Text("删除订阅？") },
                text = { Text("将移除「${deletingFeed.title}」及其单集记录。此操作无法撤销。") },
                confirmButton = { TextButton(enabled = controller.deletingId == null, modifier = Modifier.heightIn(min = 48.dp), onClick = { controller.delete(deletingFeed) { if (feedId == deletingFeed.id) feedId = null; deleteFeedId = null } }) { Text("删除订阅", color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(enabled = controller.deletingId == null, modifier = Modifier.heightIn(min = 48.dp), onClick = { deleteFeedId = null }) { Text("保留订阅") } },
            )
            if (playerOpen) FullPlayer(playback, downloads, library, offlineIds, controller, snackbar, onDismiss = { playerOpen = false })
            if (transfers != null && transferPicker != null) TransferDialogs(transfers, transferPicker)
            AppUpdateDialogs(app.updates)
        }
        }
    }
}

private fun destinationIcon(page: LibraryPage, selected: Boolean): androidx.compose.ui.graphics.vector.ImageVector = when (page) {
    LibraryPage.HOME -> if (selected) Icons.Filled.Home else Icons.Outlined.Home
    LibraryPage.SETTINGS -> androidx.compose.material.icons.Icons.Outlined.Settings
    else -> if (selected) Icons.Filled.LibraryMusic else Icons.Outlined.LibraryMusic
}

@Composable
private fun LibraryTopBar(
    mode: PlaybackMode,
    feed: Feed?,
    searchOpen: Boolean,
    query: String,
    importing: Boolean,
    refreshing: Boolean,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onQuery: (String) -> Unit,
    onImport: () -> Unit,
    onMode: (PlaybackMode) -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
    playlist: LibraryPlaylist? = null,
    wideLayout: Boolean = false,
    sidebarExpanded: Boolean = false,
    onToggleSidebar: (() -> Unit)? = null,
    libraryMenu: @Composable () -> Unit = {},
    compactTitle: String = mode.label,
    compactBack: (() -> Unit)? = null,
    compactBackDescription: String = "返回资料库",
    showCompactMode: Boolean = true,
    showCompactSearch: Boolean = true,
    showCompactImport: Boolean = true,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var modeMenuOpen by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val detailOpen = feed != null || playlist != null
    val searchHint = when {
        feed != null -> "搜索此订阅"
        playlist != null -> "搜索此播放列表"
        else -> "搜索${mode.label}、标题、作者与单集"
    }
    val actions: @Composable () -> Unit = {
        if (feed != null) {
            IconButton(onClick = onRefresh, enabled = !refreshing) {
                if (refreshing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Refresh, "刷新订阅")
            }
            Box {
                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.MoreVert, "订阅操作") }
                FeedTuneDropdownMenu(menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text("删除订阅", color = MaterialTheme.colorScheme.error) }, leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) }, onClick = { menuOpen = false; onDelete() })
                }
            }
        }
    }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (wideLayout) BoxWithConstraints(Modifier.fillMaxWidth()) {
                val inlineMode = maxWidth >= 620.dp
                Column {
                    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (onToggleSidebar != null) IconButton(onClick = onToggleSidebar, modifier = Modifier.testTag("toggle_sidebar")) {
                            Icon(if (sidebarExpanded) Icons.Outlined.MenuOpen else Icons.Outlined.Menu, if (sidebarExpanded) "收起导航栏" else "展开导航栏")
                        }
                        if (detailOpen) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回资料库") }
                        Spacer(Modifier.weight(.08f))
                        Surface(Modifier.weight(1f).heightIn(min = 48.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .55f)) {
                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.Outlined.Search, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                BasicTextField(
                                    value = query, onValueChange = onQuery,
                                    modifier = Modifier.weight(1f).padding(vertical = 12.dp).testTag("library_search").focusRequester(focus),
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                                    decorationBox = { inner -> Box {
                                        if (query.isEmpty()) Text(searchHint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        inner()
                                    } },
                                )
                                if (query.isNotEmpty()) IconButton(onClick = { onQuery(""); keyboard?.hide() }, modifier = Modifier.size(48.dp)) { Icon(Icons.Outlined.Close, "清除搜索", Modifier.size(18.dp)) }
                            }
                        }
                        Spacer(Modifier.weight(.08f))
                        if (inlineMode) Box {
                            TextButton(onClick = { modeMenuOpen = true }) { Text(mode.label); Icon(Icons.Outlined.KeyboardArrowDown, "切换内容模式", Modifier.padding(start = 4.dp).size(18.dp)) }
                            FeedTuneDropdownMenu(modeMenuOpen, onDismissRequest = { modeMenuOpen = false }) {
                                PlaybackMode.entries.forEach { choice ->
                                    DropdownMenuItem(
                                        text = { Text(choice.label) }, leadingIcon = { Icon(modeIcon(choice), null) },
                                        onClick = { modeMenuOpen = false; onMode(choice) },
                                    )
                                }
                            }
                        }
                        actions()
                    }
                    if (!inlineMode && !detailOpen) ModeChoices(mode, onMode)
                }
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = if (compactBack != null || searchOpen || showCompactMode) 8.dp else 24.dp, end = 8.dp).testTag("compact_top_bar"), verticalAlignment = Alignment.CenterVertically) {
                    if (searchOpen) {
                        IconButton(onClick = { keyboard?.hide(); onSearch() }) { Icon(Icons.Outlined.Close, "关闭搜索") }
                        BasicTextField(
                            value = query, onValueChange = onQuery,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 12.dp).focusRequester(focus).testTag("library_search"),
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                            decorationBox = { inner -> Box {
                                if (query.isEmpty()) Text(searchHint, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                inner()
                            } },
                        )
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    } else {
                        if (compactBack != null) IconButton(onClick = compactBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, compactBackDescription) }
                        else if (showCompactMode) ModePicker(mode, onMode)
                        Text(compactTitle, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).testTag("compact_page_title"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (showCompactSearch) IconButton(onClick = onSearch) { Icon(Icons.Outlined.Search, "搜索资料库") }
                        if (showCompactImport) libraryMenu()
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeChoices(mode: PlaybackMode, onMode: (PlaybackMode) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        PlaybackMode.entries.forEach { choice -> FilterChip(selected = mode == choice, onClick = { onMode(choice) }, label = { Text(choice.label) }) }
    }
}

@Composable
private fun PlaybackErrorMessages(playback: PlaybackActions, snackbar: SnackbarHostState) {
    LaunchedEffect(playback, snackbar) {
        playback.state.map { it.error }.distinctUntilChanged().filterNotNull().collect { error ->
            snackbar.showSnackbar("播放失败：${error.take(180)}", withDismissAction = true)
            if (playback.state.value.error == error) playback.clearError()
        }
    }
}
