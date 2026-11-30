package cc.feedtune.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.PlaybackActions

@Composable
internal fun ImportedPlaylistRow(playlist: LibraryPlaylist, onClick: () -> Unit) {
    val name = playlist.name.ifBlank { "未命名播放列表" }
    Surface(shape = LibraryShapes.Row, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 76.dp).clip(LibraryShapes.Row)
                .testTag("imported_playlist:${playlist.id}")
                .clickable(role = Role.Button, onClickLabel = "打开播放列表$name", onClick = onClick)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(Icons.AutoMirrored.Outlined.QueueMusic, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    playlistMemberCount(playlist.feedIds.size, playlist.episodeIds.size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ImportedPlaylistScreen(
    playlist: LibraryPlaylist,
    feeds: List<Feed>,
    episodes: List<Episode>,
    episodeCounts: Map<String, Int>,
    query: String,
    offlineIds: Set<String>,
    playback: PlaybackActions,
    downloads: DownloadActions,
    controller: LibraryUiController,
    onFeed: (Feed) -> Unit,
) {
    // Resolve IDs against current-mode content. Deleted/missing members never become placeholder subscriptions.
    val feedById = remember(feeds) { feeds.associateBy { it.id } }
    val episodeById = remember(episodes) { episodes.associateBy { it.id } }
    val feedIds = remember(playlist.feedIds) { playlist.feedIds.distinct() }
    val episodeIds = remember(playlist.episodeIds) { playlist.episodeIds.distinct() }
    val memberFeeds = remember(feedIds, feedById) { feedIds.mapNotNull(feedById::get) }
    val memberEpisodes = remember(episodeIds, episodeById) {
        episodeIds.mapNotNull(episodeById::get)
    }
    val visibleFeeds = remember(memberFeeds, query) { memberFeeds.filter { it.matches(query) } }
    val source = remember(memberEpisodes, query, feedById) { memberEpisodes.filter { it.matches(query, feedById[it.feedId]) } }
    val missing = feedIds.size - memberFeeds.size + episodeIds.size - memberEpisodes.size

    LazyVerticalGrid(
        columns = GridCells.Adaptive(152.dp),
        modifier = Modifier.testTag("imported_playlist_detail"),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp + LocalFloatingPlayerInset.current),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "playlist_header:${playlist.id}", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
            Column(Modifier.padding(horizontal = 4.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("已导入的播放列表 · ${playlist.mode.label}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text(
                    playlist.name.ifBlank { "未命名播放列表" }, style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    playlistMemberCount(memberFeeds.size, memberEpisodes.size),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (missing > 0) Text(
                    "有 $missing 项成员不在当前资料库中，暂时无法显示。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (visibleFeeds.isEmpty() && source.isEmpty()) {
            item(key = "playlist_empty", span = { GridItemSpan(maxLineSpan) }) {
                EmptyLibraryState(
                    if (query.isBlank()) "播放列表暂无可显示的内容" else "没有匹配的内容",
                    if (query.isBlank()) "这个已导入列表没有可用成员，部分内容可能已从资料库移除。" else "试试其他标题、作者或订阅名称。",
                    icon = if (query.isBlank()) Icons.AutoMirrored.Outlined.QueueMusic else Icons.Outlined.Search,
                )
            }
        }
        if (visibleFeeds.isNotEmpty()) {
            item(key = "playlist_feeds_heading", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                ImportedPlaylistSectionHeading("${playlist.mode.itemLabel} · ${visibleFeeds.size} 个订阅")
            }
            items(visibleFeeds, key = { "playlist_feed:${it.id}" }, contentType = { "feed" }) { feed ->
                Box(Modifier.animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec())) {
                    FeedTile(feed, episodeCounts[feed.id] ?: 0, onClick = { onFeed(feed) })
                }
            }
        }
        if (source.isNotEmpty()) {
            item(key = "playlist_episodes_heading", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                ImportedPlaylistSectionHeading("单集 · ${source.size} 集")
            }
            items(
                source, key = { "playlist_episode:${it.id}" },
                span = { GridItemSpan(maxLineSpan) }, contentType = { "episode" },
            ) { episode ->
                EpisodeRow(
                    episode, feedById[episode.feedId], episode.id in offlineIds, downloads, controller,
                    onPlay = { playback.play(episode, source) },
                    onEnqueue = { playback.enqueue(episode) },
                    modifier = Modifier.animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec()),
                )
            }
        }
    }
}

@Composable
private fun ImportedPlaylistSectionHeading(title: String) {
    Text(
        title, style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp).semantics { heading() },
    )
}

private fun playlistMemberCount(feeds: Int, episodes: Int): String = buildList {
    if (feeds > 0) add("$feeds 个订阅")
    if (episodes > 0) add("$episodes 集")
}.joinToString(" · ").ifEmpty { "空列表" }
