package cc.feedtune.android.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.DownloadProgress
import cc.feedtune.android.core.DownloadStatus
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.isPaid
import cc.feedtune.android.core.isBilibiliChargeExclusive
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.ShareText
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
internal fun LibraryFeatureCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    prominent: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Surface(
        modifier = modifier.fillMaxWidth().heightIn(min = if (compact) 68.dp else 104.dp)
            .motionPress(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        shape = LibraryShapes.Card,
        color = if (prominent) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        if (compact) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(icon, null, Modifier.size(22.dp), tint = if (prominent) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = if (prominent) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(26.dp), tint = if (prominent) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = if (prominent) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun Artwork(
    url: String?,
    title: String,
    modifier: Modifier = Modifier,
    corner: Dp = 18.dp,
    describe: Boolean = false,
) {
    Box(
        modifier.clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.surfaceVariant)
            .clearAndSetSemantics { if (describe) contentDescription = "$title 的封面" },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Headphones, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.secondary)
            if (title.isNotBlank()) {
                Text(
                    title.take(2), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!url.isNullOrBlank()) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
internal fun EmptyLibraryState(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Outlined.Headphones,
    actionLabel: String? = null,
    actionEnabled: Boolean = true,
    onAction: () -> Unit = {},
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Icon(icon, null, Modifier.padding(22.dp).size(32.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(
            detail, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (actionLabel != null) Button(onClick = onAction, enabled = actionEnabled) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(actionLabel)
        }
    }
}

@Composable
internal fun FeedTile(feed: Feed, episodeCount: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val count = feedEpisodeCount(feed.sourceEpisodeCount, episodeCount, feed.nextPage != null)
    val interaction = remember(feed.id) { MutableInteractionSource() }
    Column(
        modifier.testTag("feed:${feed.id}").motionPress(interaction)
            .clip(RoundedCornerShape(LibraryShapes.CardRadius + 4.dp))
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = "打开${feed.title}", onClick = onClick)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Artwork(feed.artworkUrl, feed.title, Modifier.fillMaxWidth().aspectRatio(1f), corner = LibraryShapes.CardRadius)
        Column(Modifier.padding(horizontal = 2.dp)) {
            Text(feed.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "$count${if (feed.author.isBlank()) "" else " · ${feed.author}"}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("feed_count:${feed.id}"),
            )
        }
    }
}

internal data class EpisodeListLayout(val table: Boolean, val dateColumn: Boolean)

private val HomeRecentArtworkTabletSize = 61.dp

internal fun episodeListLayout(width: Dp, fontScale: Float, mode: PlaybackMode): EpisodeListLayout {
    val scale = fontScale.coerceAtLeast(1f)
    val table = width >= 480.dp * scale && fontScale <= 1.3f
    return EpisodeListLayout(table, table && width >= 760.dp * scale && mode != PlaybackMode.MUSIC)
}

@Composable
internal fun EpisodeRow(
    episode: Episode,
    feed: Feed?,
    offline: Boolean,
    downloads: DownloadActions,
    controller: LibraryUiController,
    onPlay: () -> Unit,
    onEnqueue: () -> Unit,
    modifier: Modifier = Modifier,
    showDownloadAction: Boolean = false,
    showFeedTitle: Boolean = true,
    compact: Boolean = false,
    tableIndex: Int? = null,
    showTableIndex: Boolean = true,
    showDateColumn: Boolean = false,
    channelDetail: Boolean = false,
    shape: androidx.compose.ui.graphics.Shape? = null,
    minHeight: Dp = 0.dp,
    homeCard: Boolean = false,
    matchHomeArtworkAndTitle: Boolean = false,
    isCurrent: Boolean = false,
    isPlaying: Boolean = false,
) {
    // Each visible row observes only its own task; byte updates never invalidate the library screen.
    val progressFlow = remember(downloads, episode.id) {
        downloads.downloads.map { it[episode.id] }.distinctUntilChanged()
    }
    val progress by progressFlow.collectAsStateWithLifecycle(initialValue = null)
    var menuOpen by remember(episode.id) { mutableStateOf(false) }
    var playlistOpen by remember(episode.id) { mutableStateOf(false) }
    var detailsOpen by remember(episode.id) { mutableStateOf(false) }
    var lyricsOpen by remember(episode.id) { mutableStateOf(false) }
    val contentRepository = LocalContentRepository.current
    androidx.compose.runtime.LaunchedEffect(episode.id, feed?.mode) {
        if (feed?.mode == cc.feedtune.android.core.PlaybackMode.MUSIC) controller.autoMatchMusicMetadata(listOf(episode))
    }
    val context = LocalContext.current
    val shareTemplate = LocalAppSettings.current.shareTemplate
    val fallbackSnackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notice = LocalLibraryNotice.current ?: { message: String ->
        scope.launch { fallbackSnackbar.showSnackbar(message, withDismissAction = true) }
        Unit
    }
    val duration = episodeDuration(episode)
    val table = tableIndex != null
    val homeArtworkAndTitle = homeCard || matchHomeArtworkAndTitle
    val rowColors = MaterialTheme.colorScheme
    val currentDetail = channelDetail && isCurrent
    val paymentLabel = remember(episode.audioUrl, episode.compatibilityJson) {
        when {
            episode.isPaid -> "付费"
            episode.isBilibiliChargeExclusive -> "充电专属"
            else -> null
        }
    }
    val homeTitleLines = with(LocalDensity.current) {
        if (minHeight >= 24.sp.toDp() * 2 + MaterialTheme.typography.bodyMedium.lineHeight.toDp() + 19.dp) 2 else 1
    }
    val metadata = remember(episode.publishedAt, duration, episode.played, episode.positionMs, offline) {
        buildList {
            shortDate(episode.publishedAt).takeIf(String::isNotBlank)?.let(::add)
            when {
                episode.played -> add("已听完")
                episode.positionMs > 0 && duration > episode.positionMs -> add("剩余 ${durationLabel(duration - episode.positionMs)}")
                duration > 0 -> add(durationLabel(duration))
                episode.positionMs > 0 -> add("已听 ${durationLabel(episode.positionMs)}")
            }
            if (offline) add("离线可用")
        }.joinToString(" · ")
    }
    val tableMetadata = if (table) buildList {
        episode.author.ifBlank { feed?.author.orEmpty() }.takeIf(String::isNotBlank)?.let(::add)
        if (!showDateColumn && !(channelDetail && feed?.mode == cc.feedtune.android.core.PlaybackMode.MUSIC)) shortDate(episode.publishedAt).takeIf(String::isNotBlank)?.let(::add)
        when {
            episode.played -> add("已听完")
            episode.positionMs > 0 && duration > episode.positionMs -> add("剩余 ${durationLabel(duration - episode.positionMs)}")
            episode.positionMs > 0 -> add("已听 ${durationLabel(episode.positionMs)}")
        }
        if (offline) add("离线可用")
    }.joinToString(" · ") else ""
    val rowShape = shape ?: when {
        channelDetail -> RoundedCornerShape(4.dp)
        table -> RoundedCornerShape(0.dp)
        else -> LibraryShapes.Row
    }
    val rowInteraction = remember(episode.id) { MutableInteractionSource() }
    Column(
        modifier.fillMaxWidth()
            .animateContentSize(tween(LocalMotionPolicy.current.stateDuration, easing = PlayerEaseOut))
            .clip(rowShape)
            .background(when {
                currentDetail -> rowColors.primaryContainer.copy(alpha = .65f)
                channelDetail -> Color.Transparent
                homeCard -> rowColors.surfaceContainer
                table && !channelDetail -> Color.Transparent
                else -> rowColors.surfaceContainerLow
            }),
    ) {
        Row(
            Modifier.fillMaxWidth().testTag("episode:${episode.id}").motionPress(rowInteraction)
                .clickable(interactionSource = rowInteraction, indication = null, role = Role.Button, onClickLabel = "播放${episode.title}", onClick = onPlay)
                .then(if (currentDetail) Modifier.semantics { stateDescription = if (isPlaying) "正在播放" else "当前单集，已暂停" } else Modifier)
                .heightIn(min = maxOf(minHeight, if (channelDetail && table) 56.dp else if (compact || table) 64.dp else 0.dp))
                .padding(start = if (channelDetail || table) 0.dp else LibraryShapes.RowInset, end = if (channelDetail || table) 0.dp else 4.dp, top = if (channelDetail && table) 6.dp else LibraryShapes.RowInset, bottom = if (channelDetail && table) 6.dp else LibraryShapes.RowInset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (table && showTableIndex) Text(tableIndex.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.width(32.dp))
            Box {
                Artwork(episode.artworkUrl ?: feed?.artworkUrl, episode.title,
                    Modifier.size(when {
                        homeCard -> (minHeight - LibraryShapes.RowInset * 2).coerceIn(48.dp, 72.dp)
                        matchHomeArtworkAndTitle && table -> HomeRecentArtworkTabletSize
                        matchHomeArtworkAndTitle -> 56.dp
                        table -> 40.dp
                        compact || LocalDensity.current.fontScale >= 1.5f -> 48.dp
                        else -> 56.dp
                    }).testTag("episode_artwork:${episode.id}"),
                    corner = if (table) 6.dp else if (shape != null) LibraryShapes.CardRadius - LibraryShapes.RowInset else LibraryShapes.InsetArtworkRadius)
                if (currentDetail) Box(
                    Modifier.align(Alignment.BottomEnd).padding(3.dp).size(20.dp).background(rowColors.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (isPlaying) Icons.Outlined.PlayArrow else Icons.Outlined.Pause, null, Modifier.size(14.dp), tint = rowColors.onPrimary)
                }
            }
            Spacer(Modifier.width(if (compact && !homeCard) 10.dp else 12.dp))
            Column(Modifier.weight(1f).padding(end = if (channelDetail) 8.dp else if (table) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(if (channelDetail) 4.dp else 3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        episode.title, style = if (channelDetail || homeArtworkAndTitle) MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 24.sp) else if (compact || table) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                        fontWeight = if (currentDetail) FontWeight.SemiBold else if (channelDetail) FontWeight.Normal else if (homeArtworkAndTitle) FontWeight.Medium else if (compact) FontWeight.Normal else if (table) FontWeight.SemiBold else null,
                        color = if (currentDetail) rowColors.primary else if (channelDetail || homeArtworkAndTitle) rowColors.onSurface else Color.Unspecified,
                        maxLines = if (channelDetail) 2 else if (homeCard) homeTitleLines else if (compact || table) 1 else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).testTag("episode_title:${episode.id}"),
                    )
                    if (paymentLabel != null) Surface(
                        color = rowColors.tertiaryContainer, contentColor = rowColors.onTertiaryContainer,
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier.padding(start = 6.dp).testTag("episode_paid:${episode.id}"),
                    ) {
                        Text(paymentLabel, Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    if (table && !channelDetail && episode.favorite) Icon(Icons.Outlined.Favorite, "已收藏", Modifier.padding(start = 6.dp).size(15.dp), tint = MaterialTheme.colorScheme.primary)
                }
                if (table && tableMetadata.isNotBlank()) Text(tableMetadata, style = MaterialTheme.typography.bodySmall, color = if (offline) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (showFeedTitle && feed != null && feed.title.isNotBlank()) Text(
                    feed.title, style = if (homeCard) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    color = rowColors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (compact) FontWeight.Normal else null,
                )
                if (!compact && !table && metadata.isNotEmpty()) Text(
                    metadata, style = MaterialTheme.typography.bodySmall,
                    color = if (offline) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (!compact && progress != null && !(progress?.status == DownloadStatus.COMPLETED && offline)) {
                    DownloadStatusLabel(progress!!, offline)
                } else if (!compact && showDownloadAction && !offline && episode.localPath != null) {
                    Text("下载文件不可用", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (!compact && episode.positionMs > 0 && duration > 0 && !episode.played) {
                    LinearProgressIndicator(
                        progress = { (episode.positionMs.toFloat() / duration).coerceIn(0f, 1f) },
                        modifier = Modifier.padding(top = 4.dp).width(88.dp).height(3.dp).clip(RoundedCornerShape(2.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                }
            }
            if (table) {
                val columnScale = if (channelDetail) LocalDensity.current.fontScale.coerceAtLeast(1f) else 1f
                if (showDateColumn) Text(shortDate(episode.publishedAt).ifBlank { "—" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(104.dp * columnScale))
                Text(if (duration > 0) durationLabel(duration) else "—", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(64.dp * columnScale))
            }
            if (channelDetail) IconButton(
                onClick = { controller.favorite(episode) },
                modifier = Modifier.size(48.dp).testTag("episode_favorite:${episode.id}"),
            ) {
                Icon(if (episode.favorite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder,
                    if (episode.favorite) "取消收藏${episode.title}" else "收藏${episode.title}", Modifier.size(20.dp),
                    tint = if (episode.favorite) rowColors.primary else rowColors.onSurfaceVariant)
            }
            if (compact && duration > 0 && LocalDensity.current.fontScale <= 1.3f) Text(durationLabel(duration), style = if (homeCard) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Normal, color = rowColors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
            if (!table && !channelDetail && episode.favorite) Icon(
                Icons.Outlined.Favorite, "已收藏", Modifier.padding(start = 6.dp).size(15.dp),
                tint = rowColors.primary,
            )
            if (!table && (showDownloadAction || progress?.status in setOf(DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.PAUSED, DownloadStatus.FAILED))) {
                DownloadActionButton(episode, progress, offline, downloads)
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = if (channelDetail) Modifier.size(48.dp) else Modifier) { Icon(Icons.Outlined.MoreHoriz, "${episode.title}的更多操作", tint = if (channelDetail || homeCard) rowColors.onSurfaceVariant else LocalContentColor.current) }
                FeedTuneDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("查看单集详情") },
                        leadingIcon = { Icon(Icons.Outlined.Info, null) },
                        onClick = { menuOpen = false; detailsOpen = true },
                        modifier = Modifier.testTag("episode_details:${episode.id}"),
                    )
                    if (episode.isPaid) DropdownMenuItem(
                        text = { Text("前往小宇宙查看") }, leadingIcon = { Icon(Icons.Outlined.Headphones, null) },
                        onClick = {
                            menuOpen = false
                            val id = XiaoyuzhouPaidAudio.episodeId(episode.audioUrl)
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW,
                                    Uri.parse("https://www.xiaoyuzhoufm.com/episode/$id")))
                            } catch (_: android.content.ActivityNotFoundException) { notice("无法打开小宇宙页面，请安装浏览器后重试。") }
                        },
                    )
                    if (feed?.mode == cc.feedtune.android.core.PlaybackMode.MUSIC) DropdownMenuItem(
                        text = { Text("匹配歌曲与歌词") },
                        leadingIcon = { Icon(Icons.Outlined.Lyrics, null) },
                        onClick = { menuOpen = false; lyricsOpen = true },
                        modifier = Modifier.testTag("episode_match_music:${episode.id}"),
                    )
                    DropdownMenuItem(
                        text = { Text(if (episode.played) "标记为未播放" else "标记为已播完") },
                        leadingIcon = { Icon(if (episode.played) Icons.Outlined.Refresh else Icons.Outlined.CheckCircle, null) },
                        onClick = { menuOpen = false; controller.setPlayed(episode, !episode.played) },
                        modifier = Modifier.testTag("episode_played:${episode.id}"),
                    )
                    DropdownMenuItem(
                        text = { Text(if (episode.newEpisodesDismissedAt == null) "从新单集中移除" else "恢复到新单集") },
                        leadingIcon = { Icon(Icons.Outlined.History, null) },
                        onClick = { menuOpen = false; controller.dismissNew(episode, episode.newEpisodesDismissedAt == null) },
                        modifier = Modifier.testTag("episode_new:${episode.id}"),
                    )
                    DropdownMenuItem(
                        text = { Text(if (episode.favorite) "取消收藏" else "收藏") },
                        leadingIcon = { Icon(if (episode.favorite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder, null) },
                        onClick = { menuOpen = false; controller.favorite(episode) },
                    )
                    DropdownMenuItem(
                        text = { Text("加入待播") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.PlaylistAdd, null) },
                        onClick = { menuOpen = false; onEnqueue() },
                    )
                    if (feed != null) DropdownMenuItem(
                        text = { Text("加入播放列表") }, leadingIcon = { Icon(Icons.Outlined.Add, null) },
                        onClick = { menuOpen = false; playlistOpen = true },
                    )
                    DropdownMenuItem(
                        text = { Text("分享") }, leadingIcon = { Icon(Icons.Outlined.Share, null) },
                        onClick = {
                            menuOpen = false
                            try {
                                val text = ShareText.render(
                                    shareTemplate, episode.title, episode.author.ifBlank { feed?.author.orEmpty() },
                                    feed?.mode?.label.orEmpty(), XiaoyuzhouPaidAudio.episodeId(episode.audioUrl)
                                        ?.let { "https://www.xiaoyuzhoufm.com/episode/$it" } ?: episode.audioUrl,
                                )
                                if (text.isBlank()) notice("分享内容为空，请检查设置中的分享模板。") else {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, text)
                                        putExtra(Intent.EXTRA_TITLE, episode.title)
                                    }
                                    context.startActivity(Intent.createChooser(send, "分享声音").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            } catch (_: Exception) {
                                notice("无法打开系统分享，请稍后重试。")
                            }
                        },
                    )
                    if (offline || progress != null || episode.localPath != null) {
                        if (progress?.status == DownloadStatus.DOWNLOADING || progress?.status == DownloadStatus.QUEUED) {
                            DropdownMenuItem(
                                text = { Text("暂停下载") }, leadingIcon = { Icon(Icons.Outlined.Pause, null) },
                                onClick = { menuOpen = false; downloads.pause(episode.id) },
                            )
                        } else if (!offline) {
                            DropdownMenuItem(
                                text = { Text(if (progress?.status == DownloadStatus.PAUSED) "继续下载" else "重新下载") },
                                leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                                onClick = { menuOpen = false; downloads.download(episode) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (offline) "删除下载" else "移除下载任务") },
                            leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                            onClick = { menuOpen = false; downloads.remove(episode.id) },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("下载音频") }, leadingIcon = { Icon(Icons.Outlined.Download, null) },
                            onClick = { menuOpen = false; downloads.download(episode) },
                        )
                    }
                }
            }
        }
        if (LocalLibraryNotice.current == null) SnackbarHost(fallbackSnackbar)
    }
    if (playlistOpen && feed != null) CompositionLocalProvider(LocalLibraryNotice provides notice) {
        EpisodePlaylistDialog(episode, feed.mode, onDismiss = { playlistOpen = false })
    }
    if (lyricsOpen) LyricsSearchDialog(episode.title, episode.author,
        episode.durationSeconds.takeIf { it.isFinite() && it > 0 },
        onDismiss = { lyricsOpen = false }, onApply = { selection ->
            val persistence = contentRepository as? cc.feedtune.android.text.LyricsSelectionPersistence
                ?: error("当前资料库不支持保存歌曲信息")
            persistence.applyLyricsSelection(episode.id, selection)
            notice("已更新歌曲名称、歌手、封面与歌词")
        })
    if (detailsOpen) EpisodeDetailsDialog(episode, feed, onPlay, onDismiss = { detailsOpen = false },
        onRefresh = feed?.let { { controller.refresh(it) } }, refreshing = feed?.id in controller.refreshingIds)
}

@Composable
internal fun DownloadStatusLabel(progress: DownloadProgress, offline: Boolean) {
    val text = when (progress.status) {
        DownloadStatus.QUEUED -> "等待下载"
        DownloadStatus.DOWNLOADING -> if (progress.totalBytes > 0) {
            "下载中 ${(progress.bytes.toDouble() / progress.totalBytes * 100).toInt().coerceIn(0, 100)}% · ${bytesLabel(progress.bytes)} / ${bytesLabel(progress.totalBytes)}"
        } else "下载中 · ${bytesLabel(progress.bytes)}"
        DownloadStatus.PAUSED -> "已暂停 · ${bytesLabel(progress.bytes)}"
        DownloadStatus.COMPLETED -> if (offline) "离线可用" else "下载文件不可用，可重新下载"
        DownloadStatus.FAILED -> "下载失败${progress.error?.takeIf { it.isNotBlank() }?.let { "：${it.take(100)}" }.orEmpty()}"
    }
    Text(
        text, style = MaterialTheme.typography.bodySmall,
        color = if (progress.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun DownloadActionButton(episode: Episode, progress: DownloadProgress?, offline: Boolean, downloads: DownloadActions) {
    val working = progress?.status == DownloadStatus.DOWNLOADING || progress?.status == DownloadStatus.QUEUED
    val label = when {
        offline -> "删除${episode.title}的下载"
        working -> "暂停下载${episode.title}"
        progress?.status == DownloadStatus.PAUSED -> "继续下载${episode.title}"
        progress?.status == DownloadStatus.FAILED || progress?.status == DownloadStatus.COMPLETED -> "重新下载${episode.title}"
        else -> "下载${episode.title}"
    }
    IconButton(onClick = {
        when {
            offline -> downloads.remove(episode.id)
            working -> downloads.pause(episode.id)
            else -> downloads.download(episode)
        }
    }) {
        if (working) {
            Box(contentAlignment = Alignment.Center) {
                val fraction = progress?.takeIf { it.totalBytes > 0 }?.let {
                    (it.bytes.toFloat() / it.totalBytes).coerceIn(0f, 1f)
                }
                if (fraction != null) CircularProgressIndicator(progress = { fraction }, modifier = Modifier.size(30.dp), strokeWidth = 2.dp)
                else CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 2.dp)
                Icon(Icons.Outlined.Pause, label, Modifier.size(17.dp))
            }
        } else Icon(
            when {
                offline -> Icons.Outlined.CheckCircle
                progress?.status == DownloadStatus.PAUSED -> Icons.Outlined.PlayArrow
                progress != null -> Icons.Outlined.Refresh
                else -> Icons.Outlined.CloudDownload
            }, label, tint = if (offline) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
        )
    }
}
