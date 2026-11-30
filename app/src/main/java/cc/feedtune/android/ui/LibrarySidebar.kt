package cc.feedtune.android.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.PlaybackMode

private val SidebarRowHeight = 48.dp
private val SidebarIconSlotWidth = 56.dp

internal fun modeIcon(mode: PlaybackMode): ImageVector = when (mode) {
    PlaybackMode.PODCAST -> Icons.Outlined.Podcasts
    PlaybackMode.MUSIC -> Icons.Outlined.MusicNote
    PlaybackMode.AUDIOBOOK -> Icons.AutoMirrored.Outlined.MenuBook
}

/** Horizontal drags belong to the sidebar; vertical drags remain with its channel list. */
internal fun Modifier.sidebarSwipe(expanded: Boolean, enabled: Boolean, thresholdPx: Float, onExpanded: (Boolean) -> Unit): Modifier =
    if (!enabled) this else pointerInput(expanded, thresholdPx) {
        var distance = 0f
        detectHorizontalDragGestures(
            onDragStart = { distance = 0f },
            onHorizontalDrag = { change, amount -> distance += amount; change.consume() },
            onDragCancel = { distance = 0f },
            onDragEnd = {
                if (!expanded && distance >= thresholdPx) onExpanded(true)
                else if (expanded && distance <= -thresholdPx) onExpanded(false)
                distance = 0f
            },
        )
    }

@Composable
internal fun LibrarySidebar(
    expanded: Boolean,
    page: LibraryPage,
    mode: PlaybackMode,
    channels: List<Feed>,
    selectedFeedId: String?,
    onPlaylist: (LocalPlaylist) -> Unit,
    onMode: (PlaybackMode) -> Unit,
    onNavigate: (LibraryPage) -> Unit,
    onFeed: (Feed) -> Unit,
    onImport: () -> Unit,
    importEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val features by LocalContentRepository.current.features.collectAsStateWithLifecycle()
    val playlists = remember(features.playlists, mode) { features.playlists.filter { it.mode == mode } }
    Column(
        modifier.fillMaxHeight().statusBarsPadding().navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = PlayerPanelVerticalInset),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(SidebarIconSlotWidth), contentAlignment = Alignment.Center) { ModePicker(mode, onMode) }
            if (expanded) Text(mode.label, Modifier.weight(1f).padding(start = 8.dp).testTag("sidebar_mode_title"), style = MaterialTheme.typography.headlineLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SidebarDestination("首页", if (page == LibraryPage.HOME) Icons.Filled.Home else Icons.Outlined.Home, page == LibraryPage.HOME, expanded) { onNavigate(LibraryPage.HOME) }
        Spacer(Modifier.height(2.dp))
        val librarySelected = page !in listOf(LibraryPage.HOME, LibraryPage.SETTINGS)
        SidebarDestination("资料库", if (librarySelected) Icons.Filled.LibraryMusic else Icons.Outlined.LibraryMusic, librarySelected, expanded) { onNavigate(LibraryPage.LIBRARY) }
        Spacer(Modifier.height(2.dp))
        SidebarDestination("设置", Icons.Outlined.Settings, page == LibraryPage.SETTINGS, expanded) { onNavigate(LibraryPage.SETTINGS) }
        HorizontalDivider(Modifier.padding(vertical = 6.dp, horizontal = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
        // Share one row for the heading and add action in both sidebar widths.
        Row(Modifier.fillMaxWidth().height(48.dp).testTag("sidebar_channel_header"), verticalAlignment = Alignment.CenterVertically) {
            if (expanded) {
                Text("订阅的${mode.itemLabel}", Modifier.weight(1f).padding(start = 12.dp, end = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(channels.size.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AddContentButton(false, mode, importEnabled, onImport,
                modifier = Modifier.width(if (expanded) 48.dp else SidebarIconSlotWidth))
        }
        Spacer(Modifier.height(4.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxSize().testTag("library_sidebar"),
                contentPadding = PaddingValues(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                items(channels, key = { "feed:${it.id}" }) { feed ->
                    val interaction = remember(feed.id) { MutableInteractionSource() }
                    Surface(
                        modifier = Modifier.fillMaxWidth().height(56.dp).animateItem(
                            fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                        ).testTag("sidebar:feed:${feed.id}")
                            .motionPress(interaction)
                            .clickable(interactionSource = interaction, indication = null, onClickLabel = "打开订阅：${feed.title}", onClick = { onFeed(feed) })
                            .semantics { contentDescription = "打开订阅：${feed.title}" },
                        color = if (feed.id == selectedFeedId) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(SidebarIconSlotWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                                Artwork(feed.artworkUrl, feed.title, Modifier.size(48.dp), corner = 12.dp)
                            }
                            if (expanded) Column(Modifier.weight(1f).padding(start = 8.dp, end = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(feed.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (feed.author.isNotBlank()) Text(feed.author, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (channels.isEmpty() && expanded) item(key = "empty_channels") { Text("添加订阅后会显示在这里", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (playlists.isNotEmpty()) {
                    if (expanded) item(key = "playlist_heading") {
                        Text("播放列表", Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 2.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    lazyItems(playlists, key = { "playlist:${it.id}" }) { playlist ->
                        val interaction = remember(playlist.id) { MutableInteractionSource() }
                        Surface(
                            modifier = Modifier.fillMaxWidth().height(56.dp).animateItem(
                                fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                            ).testTag("sidebar:playlist:${playlist.id}")
                                .motionPress(interaction)
                                .clickable(interactionSource = interaction, indication = null, onClickLabel = "打开播放列表：${playlist.title}", onClick = { onPlaylist(playlist) })
                                .semantics { contentDescription = "打开播放列表：${playlist.title}" },
                            color = Color.Transparent,
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.width(SidebarIconSlotWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                                    Icon(Icons.AutoMirrored.Outlined.PlaylistPlay, null, Modifier.size(24.dp))
                                }
                                if (expanded) Text(playlist.title, Modifier.weight(1f).padding(start = 8.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModePicker(mode: PlaybackMode, onMode: (PlaybackMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.size(48.dp).testTag("mode_picker").semantics { stateDescription = mode.label }) {
            Icon(modeIcon(mode), "切换内容模式", Modifier.size(26.dp).testTag("mode_icon:${mode.name}"), tint = MaterialTheme.colorScheme.primary)
        }
        FeedTuneDropdownMenu(open, onDismissRequest = { open = false }) {
            PlaybackMode.entries.forEach { choice -> DropdownMenuItem(
                text = { Text(choice.label) }, leadingIcon = { Icon(modeIcon(choice), null) },
                trailingIcon = if (mode == choice) ({ Icon(Icons.Outlined.Check, null) }) else null,
                modifier = Modifier.testTag("mode_choice:${choice.name}"),
                onClick = { open = false; onMode(choice) },
            ) }
        }
    }
}

@Composable
internal fun AddContentButton(
    expanded: Boolean, mode: PlaybackMode, enabled: Boolean, onImport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Surface(modifier = modifier.fillMaxWidth().height(SidebarRowHeight).testTag("library_menu")
        .motionPress(interaction)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClickLabel = "添加${mode.label}订阅", onClick = onImport), color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else .38f), shape = RoundedCornerShape(24.dp)) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(SidebarIconSlotWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Add, if (expanded) null else "添加${mode.label}订阅", Modifier.size(24.dp))
            }
            if (expanded) Text("添加", Modifier.weight(1f).padding(start = 8.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SidebarDestination(title: String, icon: ImageVector, selected: Boolean, expanded: Boolean, onClick: () -> Unit) {
    val tag = when (title) { "首页" -> "navigation_home"; "资料库" -> "navigation_library"; "设置" -> "navigation_settings"; else -> "navigation_${title}" }
    val interaction = remember { MutableInteractionSource() }
    Surface(modifier = Modifier.fillMaxWidth().testTag(tag).height(SidebarRowHeight)
        .motionPress(interaction)
        .clickable(interactionSource = interaction, indication = null, onClick = onClick)
        .semantics { if (!expanded) contentDescription = title },
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(28.dp)) {
        Box(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(SidebarIconSlotWidth).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(24.dp).testTag("$tag:icon"))
                }
                if (expanded) Text(title, Modifier.weight(1f).padding(start = 8.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
